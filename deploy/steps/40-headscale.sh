# shellcheck shell=bash disable=SC2034  # template variables, read by render()
# Headscale: the tailnet control server (self-hosted Tailscale coordination).
# Devices log in through Keycloak (OIDC); this server joins as a node too
# (step tailnet), so TAK Server, video and maps are reachable on the tailnet.

hs() { docker exec headscale headscale "$@"; }
hs_ready() { curl -fsS http://127.0.0.1:8080/health >/dev/null; }

step_headscale() {
    local dir=$STACK_DIR/headscale
    new_dir -m 0750 "$dir" "$dir/config" "$dir/data"
    ensure_stack_network

    # YAML fragments that depend on deploy.conf lists.
    local d
    TAILNET_DNS_YAML=""
    for d in $TAILNET_DNS; do TAILNET_DNS_YAML+="      - $d"$'\n'; done
    TAILNET_DNS_YAML=${TAILNET_DNS_YAML%$'\n'}
    TAILNET_ALLOWED_GROUPS_YAML=""
    if [[ -n ${TAILNET_ALLOWED_GROUPS:-} ]]; then
        TAILNET_ALLOWED_GROUPS_YAML="  allowed_groups:"
        for d in $TAILNET_ALLOWED_GROUPS; do TAILNET_ALLOWED_GROUPS_YAML+=$'\n'"    - $d"; done
    fi

    # Headscale's own files: a change here needs a Headscale restart.
    RENDER_CHANGED=0
    write_file "$dir/config/oidc_client_secret" "$(secret keycloak_client_headscale)" 0640
    render "$TPL/headscale/config.yaml" "$dir/config/config.yaml"
    # The policy is the admin's to edit: written only once.
    [[ -f $dir/config/policy.hujson ]] || render "$TPL/headscale/policy.hujson" "$dir/config/policy.hujson"
    local hs_changed=$RENDER_CHANGED

    # compose.yaml is rendered once, complete (with Headplane when enabled).
    # It holds no secrets, so it can be written before Headplane's API key
    # exists. (Rendering it twice per run, first without Headplane, removed
    # and re-created the Headplane container on every run.)
    HEADPLANE_SERVICE=""
    yes_ ENABLE_HEADPLANE && HEADPLANE_SERVICE=$(<"$TPL/headscale/headplane-service.yaml")
    RENDER_CHANGED=0
    render "$TPL/headscale/compose.yaml" "$dir/compose.yaml"
    local compose_changed=$RENDER_CHANGED

    # Headscale first (Headplane needs an API key that Headscale issues).
    # "up headscale" starts only that service; compose re-creates it only
    # when its own definition changed.
    if ((hs_changed || compose_changed)) || ! docker inspect headscale >/dev/null 2>&1; then
        run docker compose --project-directory "$dir" -f "$dir/compose.yaml" up -d headscale
    fi
    # Its config is read only at start: restart when it changed.
    if ((hs_changed)); then
        run docker restart headscale >/dev/null
    fi
    wait_for 120 "Headscale up" hs_ready
    [[ $DRY_RUN == 1 ]] && return 0

    # API keys (long-lived) for Headplane and the TAK Onboard server plugin.
    local k
    for k in headscale_api_key_headplane headscale_api_key_takonboard; do
        secret_exists "$k" && continue
        secret_store "$k" "$(hs apikeys create --expiration 3650d 2>/dev/null | tail -1)"
        secret_exists "$k" || die "could not create Headscale API key $k"
        log "Headscale API key $k created"
    done

    local hp_changed=0
    if yes_ ENABLE_HEADPLANE; then
        SECRET_HEADPLANE_COOKIE=$(secret headplane_cookie_secret 32)
        SECRET_KC_CLIENT_HEADSCALE=$(secret keycloak_client_headscale)
        SECRET_HEADSCALE_API_KEY_HEADPLANE=$(secret headscale_api_key_headplane)
        RENDER_CHANGED=0
        render "$TPL/headscale/headplane.yaml" "$dir/headplane.yaml" 0600
        hp_changed=$RENDER_CHANGED
    fi
    # Everything in compose.yaml (Headplane included; removes leftovers).
    # Unchanged containers are left running.
    compose_up "$dir"
    # Headplane reads its config file only at start (a changed file does not
    # change compose.yaml, so compose would not re-create the container).
    if ((hp_changed)) && docker inspect headplane >/dev/null 2>&1; then
        run docker restart headplane >/dev/null
    fi
    # Users of this server's own node (step tailnet).
    hs users list -o json 2>/dev/null | jq -e --arg u "$TAILNET_SERVER_USER" '.[] | select(.name == $u)' >/dev/null \
        || hs users create "$TAILNET_SERVER_USER" >/dev/null
    ok "Headscale ready at https://$HEADSCALE_HOST$(yes_ ENABLE_HEADPLANE && echo ", Headplane at https://$TAILNET_HOST/admin (tailnet)")"
}
