# shellcheck shell=bash disable=SC2034  # template variables, read by render()
# MediaMTX: RTSP/RTMP video relay on the tailnet (ports 8554, 1935).

step_mediamtx() {
    yes_ ENABLE_MEDIAMTX || { log "MediaMTX disabled"; return 0; }
    local dir=$STACK_DIR/mediamtx
    new_dir -m 0750 "$dir"
    MEDIAMTX_USER=${MEDIAMTX_USER:-tak}
    SECRET_MEDIAMTX=$(secret mediamtx_password)
    RENDER_CHANGED=0
    render "$TPL/mediamtx/mediamtx.yml" "$dir/mediamtx.yml" 0640
    render "$TPL/mediamtx/compose.yaml" "$dir/compose.yaml"
    local changed=$RENDER_CHANGED
    compose_up "$dir"
    ((changed)) && [[ $DRY_RUN != 1 ]] && docker restart mediamtx >/dev/null
    ok "MediaMTX: rtsp://$TAILNET_HOST:8554/<stream> (user $MEDIAMTX_USER)"
}
