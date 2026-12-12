# shellcheck shell=bash disable=SC2034  # template variables, read by render()
# nginx: TLS for Headscale and Keycloak (public) and for the admin UIs
# (tailnet only). See templates/nginx/nginx.conf for the exposure rules.

step_nginx() {
    local dir=$STACK_DIR/nginx
    new_dir -m 0755 "$dir"
    NGINX_HEADPLANE=""
    if yes_ ENABLE_HEADPLANE; then
        NGINX_HEADPLANE='        location /admin {
            proxy_pass http://127.0.0.1:3000;
            proxy_http_version 1.1;
            proxy_set_header Host $host;
            proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
            proxy_set_header X-Forwarded-Proto $scheme;
        }'
    fi
    RENDER_CHANGED=0
    render "$TPL/nginx/nginx.conf" "$dir/nginx.conf"
    render "$TPL/nginx/keycloak-proxy.conf" "$dir/keycloak-proxy.conf"
    render "$TPL/nginx/tailnet-only.conf" "$dir/tailnet-only.conf"
    render "$TPL/nginx/compose.yaml" "$dir/compose.yaml"
    local changed=$RENDER_CHANGED
    compose_up "$dir"
    [[ $DRY_RUN == 1 ]] && return 0
    docker exec tak-nginx nginx -t >/dev/null 2>&1 || { docker exec tak-nginx nginx -t; die "nginx configuration invalid"; }
    ((changed)) && docker exec tak-nginx nginx -s reload
    ok "nginx serving https://$HEADSCALE_HOST and https://$KEYCLOAK_HOST (public), admin UIs on the tailnet"
}
