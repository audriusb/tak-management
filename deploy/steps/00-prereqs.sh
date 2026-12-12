# shellcheck shell=bash
# check: validate deploy.conf (no changes). prereqs: host packages.

# Commands the stack needs on the host, and the Ubuntu package for each.
declare -A PKG_FOR=(
    [docker]=docker.io
    [podman]=podman
    [certbot]=certbot
    [jq]=jq
    [unzip]=unzip
    [openssl]=openssl
    [curl]=curl
    [nft]=nftables

)

step_check() {
    local quiet=${1:-} bad=0
    local v
    # Host names must be plain DNS names under the zones.
    for v in PUBLIC_DOMAIN INTERNAL_DOMAIN HEADSCALE_HOST KEYCLOAK_HOST \
             KEYCLOAK_ADMIN_HOST IPA_HOST TAILNET_HOST ONBOARD_NAME; do
        [[ ${!v} =~ ^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$ ]] \
            || { warn "$v='${!v}' is not a valid lower-case DNS name"; bad=1; }
    done
    [[ $PUBLIC_DOMAIN != *example.org ]] || { warn "PUBLIC_DOMAIN is still the example value"; bad=1; }
    [[ $TAILNET_BASE_DOMAIN != "$INTERNAL_DOMAIN" && $TAILNET_BASE_DOMAIN != "$PUBLIC_DOMAIN" ]] \
        || { warn "TAILNET_BASE_DOMAIN must differ from both domains"; bad=1; }
    [[ $GROUP_PREFIX =~ ^[a-z][a-z0-9_]*$ ]] || { warn "GROUP_PREFIX must be lower-case letters/digits/_"; bad=1; }
    [[ $KC_REALM =~ ^[a-z0-9][a-z0-9_-]*$ && $KC_REALM != master ]] \
        || { warn "KC_REALM must be a simple name other than 'master'"; bad=1; }
    [[ ${ACME_EMAIL:-} != admin@example.org ]] || { warn "ACME_EMAIL is still the example value"; bad=1; }
    [[ -n ${ACME_EMAIL:-} ]] || [[ $quiet == quiet ]] \
        || warn "ACME_EMAIL empty: Let's Encrypt account without e-mail (no expiry warnings)"
    if [[ $CERTBOT_DNS_PLUGIN == cloudflare && -z ${CLOUDFLARE_API_TOKEN:-} ]]; then
        warn "CERTBOT_DNS_PLUGIN=cloudflare needs CLOUDFLARE_API_TOKEN"; bad=1
    fi
    if [[ -z ${TAK_ZIP:-} ]]; then
        warn "TAK_ZIP not set: download the TAK Server hardened Docker package from tak.gov"; bad=1
    elif [[ ! -f $TAK_ZIP ]]; then
        warn "TAK_ZIP $TAK_ZIP not found on this server"; bad=1
    fi
    if [[ -n ${TAKONBOARD_SERVER_JAR:-} && ! -f $TAKONBOARD_SERVER_JAR ]]; then
        warn "TAKONBOARD_SERVER_JAR $TAKONBOARD_SERVER_JAR not found"; bad=1
    fi
    if [[ $quiet != quiet ]]; then
        info "configuration"
        log "public:   Headscale https://$HEADSCALE_HOST   login https://$KEYCLOAK_HOST/realms/$KC_REALM"
        log "tailnet:  TAK $TAILNET_HOST:8089   FreeIPA https://$IPA_HOST   Keycloak admin https://$KEYCLOAK_ADMIN_HOST/admin"
        log "users type into TAK Onboard: $ONBOARD_NAME"
        log "directory: realm $IPA_REALM, base $IPA_BASE_DN, groups ${GROUP_PREFIX}*"
        log "install dir: $STACK_DIR"
        local c missing=()
        for c in "${!PKG_FOR[@]}"; do command -v "$c" >/dev/null || missing+=("$c"); done
        docker compose version >/dev/null 2>&1 || missing+=("docker compose")
        docker buildx version >/dev/null 2>&1 || missing+=("docker buildx")
        ((${#missing[@]} == 0)) && ok "all host commands present" \
            || warn "missing on this host: ${missing[*]} (./deploy.sh --install-deps prereqs)"
        dns_print
    fi
    ((bad == 0)) || die "fix deploy.conf first"
    [[ $quiet == quiet ]] || ok "configuration valid"
}

step_prereqs() {
    [[ $(uname -s) == Linux ]] || die "Linux only"
    local arch; arch=$(uname -m)
    [[ $arch == x86_64 || $arch == aarch64 ]] || die "unsupported architecture $arch"

    local c pkgs=()
    for c in "${!PKG_FOR[@]}"; do command -v "$c" >/dev/null || pkgs+=("${PKG_FOR[$c]}"); done
    docker compose version >/dev/null 2>&1 || pkgs+=(docker-compose-v2)
    # BuildKit (buildx plugin): TAK's hardened Dockerfiles are written for it;
    # docker's legacy builder fails on the DB image (TARGETARCH unset, initdb
    # permissions).
    docker buildx version >/dev/null 2>&1 || pkgs+=(docker-buildx)
    [[ $CERTBOT_DNS_PLUGIN == cloudflare ]] && ! dpkg -s python3-certbot-dns-cloudflare >/dev/null 2>&1 \
        && pkgs+=(python3-certbot-dns-cloudflare)
    if ((${#pkgs[@]})); then
        if [[ $DRY_RUN == 1 ]]; then
            log "[dry-run] would install: ${pkgs[*]}"; return 0
        fi
        [[ $INSTALL_DEPS == 1 ]] || die "missing packages: ${pkgs[*]} — rerun with --install-deps, or install them yourself"
        command -v apt-get >/dev/null || die "no apt-get: install ${pkgs[*]} yourself"
        confirm "Install ${pkgs[*]} with apt?" || die "aborted"
        run apt-get -qq update
        run env DEBIAN_FRONTEND=noninteractive apt-get -qq install -y "${pkgs[@]}"
    fi
    # Quadlets (systemd-managed podman containers) need podman >= 4.4.
    local pv; pv=$(podman version --format '{{.Client.Version}}' 2>/dev/null || echo 0)
    [[ $(printf '%s\n4.4\n' "$pv" | sort -V | head -1) == 4.4 ]] \
        || die "podman $pv is too old (need >= 4.4 for FreeIPA as a systemd quadlet)"
    run systemctl enable --now docker >/dev/null
    new_dir -m 0755 "$STACK_DIR"
    ok "host ready ($(. /etc/os-release; echo "$PRETTY_NAME"), $arch, podman $pv)"
}
