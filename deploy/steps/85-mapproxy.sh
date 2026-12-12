# shellcheck shell=bash disable=SC2034  # template variables, read by render()
# MapProxy: tile cache (and reprojection) for maps on the tailnet, port 8100.
# Starts with an OpenStreetMap example layer; mapproxy.yaml is yours to edit.

step_mapproxy() {
    yes_ ENABLE_MAPPROXY || { log "MapProxy disabled"; return 0; }
    local dir=$STACK_DIR/mapproxy
    new_dir -m 0755 "$dir" "$dir/mobac"
    new_dir -m 0755 -o 1000 -g 1000 "$dir/config"
    # OSM wants a contact in the User-Agent: e-mail, else the public URL.
    MAPPROXY_CONTACT=${ACME_EMAIL:-https://$HEADSCALE_HOST}
    # Written once: the admin's to edit afterwards.
    [[ -f $dir/config/mapproxy.yaml ]] || render "$TPL/mapproxy/mapproxy.yaml" "$dir/config/mapproxy.yaml" 0644 1000:1000
    [[ -f $dir/config/seed.yaml ]] || render "$TPL/mapproxy/seed.yaml" "$dir/config/seed.yaml" 0644 1000:1000
    render "$TPL/mapproxy/compose.yaml" "$dir/compose.yaml"
    compose_up "$dir"

    # Map source files for the clients: one for TAK Onboard users (tunnel
    # forwards port 8100 on the device itself), one for plain Tailscale.
    MOBAC_NAME="OSM ($PUBLIC_DOMAIN)"; MOBAC_HOST=$ONBOARD_NAME
    render "$TPL/mapproxy/mobac.xml" "$dir/mobac/osm-takonboard.xml" 0644
    MOBAC_NAME="OSM ($PUBLIC_DOMAIN, tailnet)"; MOBAC_HOST=$TAILNET_HOST
    render "$TPL/mapproxy/mobac.xml" "$dir/mobac/osm-tailnet.xml" 0644
    ok "MapProxy on :8100 (tailnet); ATAK map sources in $dir/mobac/"
}
