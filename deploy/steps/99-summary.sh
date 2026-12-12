# shellcheck shell=bash
# What was set up, where to go, what to tell users. Prints no passwords:
# ./deploy.sh show-secret <name> shows one when needed.

step_summary() {
    info "TAK stack ready"
    cat <<EOF2

  PUBLIC
    Tailnet control (Headscale)    https://$HEADSCALE_HOST
    Login (Keycloak, realm $KC_REALM)   https://$KEYCLOAK_HOST/realms/$KC_REALM/account

  TAILNET ONLY (join the tailnet first)
    TAK Server                     $TAILNET_HOST  streaming 8089, enrollment 8446, API/UI 8443
    Keycloak admin console         https://$KEYCLOAK_ADMIN_HOST/admin/   (user admin, realm master)
    FreeIPA                        https://$IPA_HOST/ipa/ui/              (user admin)
$(yes_ ENABLE_HEADPLANE && echo "    Headplane                      https://$TAILNET_HOST/admin")
$(yes_ ENABLE_MEDIAMTX && echo "    Video (MediaMTX)               rtsp://$TAILNET_HOST:8554/<stream>  user ${MEDIAMTX_USER:-tak}")
$(yes_ ENABLE_MAPPROXY && echo "    Maps (MapProxy)                http://$TAILNET_HOST:8100/mapproxy/   map sources: $STACK_DIR/mapproxy/mobac/")

  DNS (create by hand; full list: ./deploy.sh check)
    $TAILNET_HOST, $IPA_HOST, $KEYCLOAK_ADMIN_HOST  →  A ${TAILNET_IP:-$(tailnet_ip)}

  FIRST LOGIN
    $INITIAL_ADMIN_USER (member of $GROUP_PREFIX$ADMIN_GROUP)   ./deploy.sh show-secret initial_admin_password
    Keycloak admin                     ./deploy.sh show-secret keycloak_admin_password
    FreeIPA admin                      ./deploy.sh show-secret ipa_admin_password
    TAK admin certificate              $STACK_DIR/takserver/certs/admin.p12  (./deploy.sh show-secret tak_cert_pass)
    All secrets: $SECRETS_DIR (root only). Back it up together with $STACK_DIR.

  USERS
    With TAK Onboard (ATAK plugin / TAKX plugin): enter  $ONBOARD_NAME  and log in.
    Without it: Tailscale app → custom server https://$HEADSCALE_HOST → log in;
      then in ATAK/TAKX add server $TAILNET_HOST, port 8089, "enroll for client
      certificate", same username + password.
    Users and groups: Keycloak admin console (realm $KC_REALM) or FreeIPA; TAK
    sees groups named $GROUP_PREFIX*.
EOF2
    [[ -z ${TAKONBOARD_SERVER_JAR:-} ]] && log "  TAK Onboard server plugin not installed (optional; TAKONBOARD_SERVER_JAR)."
    return 0
}
