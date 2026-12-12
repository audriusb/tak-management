# shellcheck shell=bash
# Keycloak: the login every user sees (tailnet join through Headscale's
# OIDC; the TAK Onboard apps log in on its pages). Users come from FreeIPA.
#
# Realm setup (all idempotent, through kcadm inside the container):
#  - realm KC_REALM (the bootstrap "admin" stays in master for maintenance)
#  - LDAP federation "freeipa": writable, so users/groups created in
#    Keycloak (or by the TAK Onboard admin plugin) land in FreeIPA, where
#    TAK Server sees them. Bind as svc-keycloak over LDAPS.
#  - group mapper: only GROUP_PREFIX* groups, LDAP_ONLY (groups live in
#    FreeIPA; Keycloak never keeps its own copies, which the periodic sync
#    would otherwise delete again)
#  - client "headscale": OIDC for the tailnet + Headplane, with a "groups"
#    claim (full path, e.g. /tak_users) for TAILNET_ALLOWED_GROUPS
#  - client "tak-onboard-admin": service account for the TAK Onboard
#    server plugin (view/manage users, query groups — nothing else)

kc_ready() { curl -fsS "http://127.0.0.1:7080/realms/master" >/dev/null; }

step_keycloak() {
    local dir=$STACK_DIR/keycloak
    new_dir -m 0750 "$dir"
    ensure_stack_network
    write_file "$dir/db.env" "POSTGRES_PASSWORD=$(secret keycloak_db_password)"$'\n' 0600
    write_file "$dir/keycloak.env" "$(printf 'KC_DB_PASSWORD=%s\nKC_BOOTSTRAP_ADMIN_PASSWORD=%s\n' \
        "$(secret keycloak_db_password)" "$(secret keycloak_admin_password)")"$'\n' 0600
    render "$TPL/keycloak/compose.yaml" "$dir/compose.yaml"
    compose_up "$dir"
    wait_for 300 "Keycloak up" kc_ready
    [[ $DRY_RUN == 1 ]] && return 0

    local hs_redirects="\"https://$HEADSCALE_HOST/oidc/callback\""
    yes_ ENABLE_HEADPLANE && hs_redirects+=", \"https://$TAILNET_HOST/admin/oidc/callback\""

    # Script runs inside the container; secrets travel on stdin only.
    docker exec -i keycloak bash -s <<EOF || die "Keycloak realm setup failed"
set -eu
K=/opt/keycloak/bin/kcadm.sh
C="--config /tmp/kcadm.cfg"
R='$KC_REALM'
\$K config credentials \$C --server http://localhost:8080 --realm master \
    --user admin --password "\$KC_BOOTSTRAP_ADMIN_PASSWORD" >/dev/null
trap 'rm -f /tmp/kcadm.cfg' EXIT
id_of() { \$K get "\$1" \$C -r "\$R" -q "\$2" --fields id --format csv --noquotes 2>/dev/null | head -1; }
upsert() { # path query json
    local id; id=\$(id_of "\$1" "\$2")
    if [ -n "\$id" ]; then echo "\$3" | \$K update "\$1/\$id" \$C -r "\$R" -f - >/dev/null
    else echo "\$3" | \$K create "\$1" \$C -r "\$R" -f - >/dev/null; fi
    id_of "\$1" "\$2"
}

# --- realm
if ! \$K get "realms/\$R" \$C >/dev/null 2>&1; then
    \$K create realms \$C -s realm="\$R" -s enabled=true -s displayName='TAK' \
        -s bruteForceProtected=true -s registrationAllowed=false \
        -s loginWithEmailAllowed=true -s duplicateEmailsAllowed=false >/dev/null
    echo "realm \$R created"
fi
RID=\$(\$K get "realms/\$R" \$C --fields id --format csv --noquotes)

# --- LDAP federation (FreeIPA)
LID=\$(upsert components name=freeipa '{
  "name": "freeipa", "providerId": "ldap", "parentId": "'"\$RID"'",
  "providerType": "org.keycloak.storage.UserStorageProvider",
  "config": {
    "enabled": ["true"], "vendor": ["other"], "editMode": ["WRITABLE"],
    "connectionUrl": ["ldaps://$IPA_HOST:636"], "startTls": ["false"],
    "authType": ["simple"], "bindDn": ["$KC_SVC_DN"],
    "bindCredential": ["$(secret ipa_svc_keycloak_password)"],
    "usersDn": ["$IPA_USERS_DN"], "searchScope": ["1"],
    "usernameLDAPAttribute": ["uid"], "rdnLDAPAttribute": ["uid"],
    "uuidLDAPAttribute": ["ipaUniqueID"],
    "userObjectClasses": ["top, inetorgperson, ipaobject, organizationalPerson"],
    "importEnabled": ["true"], "syncRegistrations": ["true"],
    "changedSyncPeriod": ["5"], "fullSyncPeriod": ["60"],
    "trustEmail": ["true"], "useTruststoreSpi": ["always"],
    "usePasswordModifyExtendedOp": ["false"], "validatePasswordPolicy": ["false"],
    "pagination": ["true"], "connectionPooling": ["false"],
    "allowKerberosAuthentication": ["false"], "useKerberosForPasswordAuthentication": ["false"],
    "cachePolicy": ["DEFAULT"]
  }}')

# --- group mapper: only GROUP_PREFIX* groups, kept in FreeIPA
MID=\$(\$K get components \$C -r "\$R" -q parent="\$LID" -q name=groups --fields id --format csv --noquotes | head -1)
GJSON='{
  "name": "groups", "providerId": "group-ldap-mapper", "parentId": "'"\$LID"'",
  "providerType": "org.keycloak.storage.ldap.mappers.LDAPStorageMapper",
  "config": {
    "groups.dn": ["$IPA_GROUPS_DN"], "group.name.ldap.attribute": ["cn"],
    "group.object.classes": ["groupofnames, ipausergroup"],
    "groups.ldap.filter": ["(cn=$GROUP_PREFIX*)"],
    "membership.ldap.attribute": ["member"], "membership.attribute.type": ["DN"],
    "membership.user.ldap.attribute": ["dn"], "memberof.ldap.attribute": ["memberOf"],
    "user.roles.retrieve.strategy": ["LOAD_GROUPS_BY_MEMBER_ATTRIBUTE"],
    "mode": ["LDAP_ONLY"], "preserve.group.inheritance": ["false"],
    "ignore.missing.groups": ["false"], "drop.non.existing.groups.during.sync": ["true"],
    "groups.path": ["/"]
  }}'
if [ -n "\$MID" ]; then echo "\$GJSON" | \$K update "components/\$MID" \$C -r "\$R" -f - >/dev/null
else echo "\$GJSON" | \$K create components \$C -r "\$R" -f - >/dev/null
     MID=\$(\$K get components \$C -r "\$R" -q parent="\$LID" -q name=groups --fields id --format csv --noquotes | head -1); fi

\$K create "user-storage/\$LID/sync?action=triggerFullSync" \$C -r "\$R" >/dev/null
\$K create "user-storage/\$LID/mappers/\$MID/sync?direction=fedToKeycloak" \$C -r "\$R" >/dev/null

# --- OIDC client for Headscale (+ Headplane)
upsert clients clientId='$KC_CLIENT_HEADSCALE' '{
  "clientId": "$KC_CLIENT_HEADSCALE", "name": "Tailnet (Headscale)", "enabled": true,
  "publicClient": false, "secret": "$(secret keycloak_client_headscale)",
  "standardFlowEnabled": true, "directAccessGrantsEnabled": false,
  "serviceAccountsEnabled": false, "redirectUris": [$hs_redirects],
  "protocolMappers": [{
    "name": "groups", "protocol": "openid-connect",
    "protocolMapper": "oidc-group-membership-mapper",
    "config": {"claim.name": "groups", "full.path": "true", "id.token.claim": "true",
               "access.token.claim": "true", "userinfo.token.claim": "true"}}]
}' >/dev/null

# --- service account for the TAK Onboard server plugin
upsert clients clientId='$KC_CLIENT_TAKONBOARD' '{
  "clientId": "$KC_CLIENT_TAKONBOARD", "name": "TAK Onboard server plugin", "enabled": true,
  "publicClient": false, "secret": "$(secret keycloak_client_takonboard)",
  "standardFlowEnabled": false, "directAccessGrantsEnabled": false,
  "serviceAccountsEnabled": true
}' >/dev/null
\$K add-roles \$C -r "\$R" --uusername 'service-account-$KC_CLIENT_TAKONBOARD' \
    --cclientid realm-management --rolename view-users --rolename manage-users \
    --rolename query-groups >/dev/null

# --- check: the first admin came over from FreeIPA
\$K get users \$C -r "\$R" -q username='$INITIAL_ADMIN_USER' --fields username --format csv --noquotes | grep -q . \
    && echo "user $INITIAL_ADMIN_USER visible in realm \$R" \
    || { echo "user $INITIAL_ADMIN_USER NOT visible: LDAP federation problem"; exit 1; }
EOF
    ok "Keycloak realm $KC_REALM configured"
}
