# shellcheck shell=bash
# FreeIPA: the user directory. Users and groups live here; Keycloak
# (login for the tailnet and the admin plugins) and TAK Server (LDAP auth,
# certificate enrollment) both read it.
#
# What is configured beyond a stock install, and why:
#  - LE certificate on httpd/LDAPS (clients connect by name, public trust).
#  - Global password policy: no expiry. Users are created and their passwords
#    set by Keycloak or an admin; FreeIPA would otherwise expire them, and an
#    expired password is not something the apps can show or fix.
#  - Groups GROUP_PREFIX* ("channels"): the only groups TAK Server and the
#    admin plugins look at.
#  - svc-keycloak: Keycloak's LDAP account. Instead of the FreeIPA admin it
#    gets a role with exactly: create/delete/modify entries under cn=users
#    (incl. passwords) and create groups / change membership under cn=groups.
#    Keycloak creates users as inetOrgPerson + ipaobject with an LDAP password
#    (no Kerberos, no POSIX account) — enough for LDAP logins.
#  - svc-tak: read-only system account for TAK Server's LDAP lookups.
#  - First admin user, member of the admin group.
# No schema changes are needed.

# Run a bash script inside the FreeIPA container. The script comes on stdin,
# so passwords in it never appear in a process list.
ipa_exec() { podman exec -i "$IPA_CONTAINER" bash -s; }

ipa_ready() {
    podman exec "$IPA_CONTAINER" test -f /etc/ipa/default.conf \
        && podman exec "$IPA_CONTAINER" systemctl is-active --quiet ipa
}

step_freeipa() {
    local dir=$STACK_DIR/freeipa
    new_dir -m 0755 "$dir/data"

    # First run: unattended install options (incl. passwords) for the
    # container's installer; deleted again once the install is done.
    if [[ ! -f $dir/data/etc/ipa/default.conf ]]; then
        local opts
        opts=$(printf '%s\n' --unattended --no-ntp --no-host-dns \
            "--realm=$IPA_REALM" "--domain=$IPA_DOMAIN" \
            "--ds-password=$(secret ipa_dm_password)" \
            "--admin-password=$(secret ipa_admin_password)")
        write_file "$dir/data/ipa-server-install-options" "$opts"$'\n' 0600
    fi

    RENDER_CHANGED=0
    render "$TPL/freeipa/freeipa.container" /etc/containers/systemd/freeipa.container
    if ((RENDER_CHANGED)); then
        run systemctl daemon-reload
        run systemctl restart freeipa.service
    else
        run systemctl start freeipa.service
    fi
    log "waiting for FreeIPA (the first start installs it: 10-20 minutes)"
    wait_for 1800 "FreeIPA running" ipa_ready
    [[ $DRY_RUN == 1 ]] && return 0
    rm -f "$dir/data/ipa-server-install-options"

    # Let's Encrypt certificate on httpd + LDAPS (only if not served yet).
    if [[ $(echo | timeout 10 openssl s_client -connect 127.0.0.1:636 2>/dev/null \
            | openssl x509 -noout -fingerprint -sha256 2>/dev/null) \
          != $(openssl x509 -in "$LE_LIVE/$LE_INTERNAL/cert.pem" -noout -fingerprint -sha256) ]]; then
        /usr/local/sbin/tak-stack-ipa-cert || die "installing the certificate into FreeIPA failed"
    else
        ok "FreeIPA serves the Let's Encrypt certificate"
    fi

    local groups="" g
    for g in $INITIAL_GROUPS; do groups+=" $GROUP_PREFIX$g"; done

    # Directory setup: one "ipa console" run of templates/freeipa/setup.py
    # (one process, one login), input as JSON with jq so any value is quoted
    # correctly. Own Kerberos cache: never touches another login's tickets.
    local cfg
    cfg=$(jq -n \
        --arg kc_user "$KC_SVC_USER" --arg kc_password "$(secret ipa_svc_keycloak_password)" \
        --arg admin_user "$INITIAL_ADMIN_USER" --arg admin_password "$(secret initial_admin_password 20)" \
        --arg admin_first "$INITIAL_ADMIN_FIRST" --arg admin_last "$INITIAL_ADMIN_LAST" \
        --arg admin_group "$GROUP_PREFIX$ADMIN_GROUP" \
        --arg users_dn "$IPA_USERS_DN" --arg groups_dn "$IPA_GROUPS_DN" \
        --arg groups "$groups" \
        '{kc_user:$kc_user, kc_password:$kc_password, admin_user:$admin_user,
          admin_password:$admin_password, admin_first:$admin_first, admin_last:$admin_last,
          admin_group:$admin_group, users_dn:$users_dn, groups_dn:$groups_dn,
          groups:($groups | split(" ") | map(select(length > 0)))}')
    podman cp "$TPL/freeipa/setup.py" "$IPA_CONTAINER:/root/tak-stack-setup.py" \
        || die "copying the FreeIPA setup script failed"
    podman exec -i "$IPA_CONTAINER" bash -c 'umask 077; cat >/root/tak-stack-setup.json' <<<"$cfg"
    podman exec -i -e KRB5CCNAME=FILE:/root/.tak-stack-krbcc "$IPA_CONTAINER" bash -c '
        kinit admin >/dev/null || { echo "kinit admin failed"; exit 1; }
        ipa console /root/tak-stack-setup.py; rc=$?
        kdestroy >/dev/null 2>&1
        rm -f /root/tak-stack-setup.json
        exit $rc' <<<"$(secret ipa_admin_password)" \
        || die "FreeIPA configuration failed (see FAILED lines above)"

    # TAK Server's read-only system account (cn=sysaccounts): plain LDAP over
    # the local socket as root (FreeIPA's API has no sysaccount command).
    ipa_exec <<EOF || die "creating TAK's LDAP account failed"
set -u
S=\$(ls /var/run/slapd-*.socket | head -1)
U="ldapi://\$(printf '%s' "\$S" | sed 's,/,%2F,g')"
if ldapsearch -Y EXTERNAL -H "\$U" -LLL -b '$TAK_SVC_DN' -s base dn >/dev/null 2>&1; then
    ldapmodify -Y EXTERNAL -H "\$U" -Q >/dev/null <<LDIF
dn: $TAK_SVC_DN
changetype: modify
replace: userPassword
userPassword: $(secret ipa_svc_tak_password)
LDIF
else
    ldapadd -Y EXTERNAL -H "\$U" -Q >/dev/null <<LDIF
dn: $TAK_SVC_DN
objectClass: account
objectClass: simplesecurityobject
uid: $TAK_SVC_USER
userPassword: $(secret ipa_svc_tak_password)
passwordExpirationTime: 20380119031407Z
nsIdleTimeout: 0
LDIF
fi
EOF
    ok "FreeIPA configured: groups$groups, accounts $KC_SVC_USER, $TAK_SVC_USER, $INITIAL_ADMIN_USER"
}
