# shellcheck shell=bash disable=SC2034  # template variables, read by render()
# TAK Onboard server plugin (OPTIONAL). Gives the ATAK/TAKX TAK Onboard
# apps their admin functions: users, channels (groups), devices, wipe.
# Without it everything else still works: users join the tailnet with the
# plain Tailscale app (login with their directory account) and enroll in TAK
# with username + password.
#
# This kit does not build the plugin: download takonboard-server-*.jar from
# the project's GitHub releases (or build it, see server-plugin/README.md)
# and set TAKONBOARD_SERVER_JAR in deploy.conf.

step_takonboard() {
    if [[ -z ${TAKONBOARD_SERVER_JAR:-} ]]; then
        log "TAKONBOARD_SERVER_JAR not set: TAK Onboard server plugin skipped (optional)"
        return 0
    fi
    [[ -f $TAKONBOARD_SERVER_JAR ]] || die "TAKONBOARD_SERVER_JAR $TAKONBOARD_SERVER_JAR not found"
    local dir=$STACK_DIR/takserver
    docker inspect takserver >/dev/null 2>&1 || die "run step takserver first"

    RENDER_CHANGED=0
    # One plugin jar in lib/: drop older versions of it.
    local j new; new=$(basename "$TAKONBOARD_SERVER_JAR")
    for j in "$dir"/lib/takonboard*.jar; do
        [[ -e $j && $(basename "$j") != "$new" ]] && run rm -f "$j" && RENDER_CHANGED=1
    done
    if ! cmp -s "$TAKONBOARD_SERVER_JAR" "$dir/lib/$new"; then
        run install -m 0640 -o 1001 -g 0 "$TAKONBOARD_SERVER_JAR" "$dir/lib/$new"
        RENDER_CHANGED=1
    fi
    SECRET_HEADSCALE_API_KEY_TAKONBOARD=$(secret headscale_api_key_takonboard)
    SECRET_KC_CLIENT_TAKONBOARD=$(secret keycloak_client_takonboard)
    SECRET_TAK_CERT_PASS=$(secret tak_cert_pass)
    render "$TPL/takserver/TakOnboardPlugin.yaml" \
        "$dir/plugins-conf/tak.server.plugins.takonboard.TakOnboardPlugin.yaml" 0640 1001:0
    if ((RENDER_CHANGED)); then
        if ! confirm "Restart TAK Server now to load the TAK Onboard plugin (connected clients reconnect)?"; then
            warn "not restarted: run 'docker restart takserver' later"; return 0
        fi
        run docker restart takserver >/dev/null
        wait_for 900 "TAK Server healthy" tak_ready
    fi
    ok "TAK Onboard server plugin $new installed"
}
