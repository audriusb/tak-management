# shellcheck disable=SC2034  # variables used by the step files
# shellcheck shell=bash
# Shared helpers for deploy.sh and the steps (sourced, not executed).
#
# Conventions used everywhere:
#  - Every step is idempotent: it checks what exists and only changes what is
#    missing or different, so ./deploy.sh all can be re-run at any time.
#  - Secrets never appear on the terminal, in argv of host processes or in
#    logs. They live in $SECRETS_DIR/<name> (0600) and are read from there
#    (or passed to containers through stdin / environment files).
#  - DRY_RUN=1 prints what would be written/run instead of doing it.

# bash >= 5.2 treats "&" in ${var//pat/rep} as "the match"; templates may
# contain "&" (URLs), so keep the replacement literal.
shopt -u patsub_replacement 2>/dev/null || true

# ------------------------------------------------------------------ output

if [[ -t 1 ]]; then
    C_RED=$'\e[31m'; C_GRN=$'\e[32m'; C_YEL=$'\e[33m'; C_BLU=$'\e[34m'
    C_BLD=$'\e[1m'; C_OFF=$'\e[0m'
else
    C_RED=; C_GRN=; C_YEL=; C_BLU=; C_BLD=; C_OFF=
fi

log()  { printf '%s\n' "  $*"; }
info() { printf '%s\n' "${C_BLU}==>${C_OFF} ${C_BLD}$*${C_OFF}"; }
ok()   { printf '%s\n' "  ${C_GRN}ok${C_OFF} $*"; }
warn() { printf '%s\n' "  ${C_YEL}warning:${C_OFF} $*" >&2; }
die()  { printf '%s\n' "${C_RED}error:${C_OFF} $*" >&2; exit 1; }

# Ask a yes/no question (default no). --yes answers yes to everything.
confirm() {
    [[ ${ASSUME_YES:-0} == 1 ]] && return 0
    local a
    read -r -p "  $* [y/N] " a </dev/tty || return 1
    [[ $a == [yY]* ]]
}

# Run a command, or only print it in dry-run mode.
run() {
    if [[ ${DRY_RUN:-0} == 1 ]]; then
        printf '  [dry-run] %q' "$1"; shift; printf ' %q' "$@"; printf '\n'
        return 0
    fi
    "$@"
}

# ------------------------------------------------------------------ config

# Load deploy.conf, then fill in every derived default. Values set in the
# file always win.
load_config() {
    local conf=$1
    [[ -f $conf ]] || die "config file $conf not found (copy deploy.conf.example)"
    # shellcheck disable=SC1090
    source "$conf"

    : "${PUBLIC_DOMAIN:?PUBLIC_DOMAIN must be set in $conf}"
    : "${INTERNAL_DOMAIN:?INTERNAL_DOMAIN must be set in $conf}"

    HEADSCALE_HOST=${HEADSCALE_HOST:-hs.$PUBLIC_DOMAIN}
    KEYCLOAK_HOST=${KEYCLOAK_HOST:-sso.$PUBLIC_DOMAIN}
    KEYCLOAK_ADMIN_HOST=${KEYCLOAK_ADMIN_HOST:-sso.$INTERNAL_DOMAIN}
    IPA_HOST=${IPA_HOST:-ipa.$INTERNAL_DOMAIN}
    TAILNET_HOST=${TAILNET_HOST:-$INTERNAL_DOMAIN}
    ONBOARD_NAME=${ONBOARD_NAME:-vpn.$INTERNAL_DOMAIN}
    TAILNET_BASE_DOMAIN=${TAILNET_BASE_DOMAIN:-ts.$INTERNAL_DOMAIN}
    TZ=${TZ:-UTC}

    IPA_DOMAIN=${IPA_DOMAIN:-$INTERNAL_DOMAIN}
    IPA_REALM=${IPA_REALM:-${IPA_DOMAIN^^}}
    # dc=int,dc=tak,dc=example,dc=org
    IPA_BASE_DN=${IPA_BASE_DN:-dc=${IPA_DOMAIN//./,dc=}}
    IPA_USERS_DN="cn=users,cn=accounts,$IPA_BASE_DN"
    IPA_GROUPS_DN="cn=groups,cn=accounts,$IPA_BASE_DN"
    IPA_HTTPS_PORT=${IPA_HTTPS_PORT:-6443}
    IPA_CONTAINER=${IPA_CONTAINER:-freeipa}
    KC_SVC_USER=${KC_SVC_USER:-svc-keycloak}
    TAK_SVC_USER=${TAK_SVC_USER:-svc-tak}
    KC_SVC_DN="uid=$KC_SVC_USER,$IPA_USERS_DN"
    TAK_SVC_DN="uid=$TAK_SVC_USER,cn=sysaccounts,cn=etc,$IPA_BASE_DN"

    KC_REALM=${KC_REALM:-tak}
    GROUP_PREFIX=${GROUP_PREFIX:-tak_}
    INITIAL_GROUPS=${INITIAL_GROUPS:-admins users}
    ADMIN_GROUP=${ADMIN_GROUP:-admins}
    INITIAL_ADMIN_USER=${INITIAL_ADMIN_USER:-takadmin}
    INITIAL_ADMIN_FIRST=${INITIAL_ADMIN_FIRST:-TAK}
    INITIAL_ADMIN_LAST=${INITIAL_ADMIN_LAST:-Admin}
    KC_CLIENT_HEADSCALE=${KC_CLIENT_HEADSCALE:-headscale}
    KC_CLIENT_TAKONBOARD=${KC_CLIENT_TAKONBOARD:-tak-onboard-admin}

    TAILNET_DNS=${TAILNET_DNS:-1.1.1.1 1.0.0.1}
    TAILNET_SERVER_USER=${TAILNET_SERVER_USER:-server}
    TAILNET_SERVER_NAME=${TAILNET_SERVER_NAME:-takserver}

    TAK_CA_NAME=${TAK_CA_NAME:-TAK-Root-CA}
    TAK_CERT_STATE=${TAK_CERT_STATE:-State}
    TAK_CERT_CITY=${TAK_CERT_CITY:-City}
    TAK_CERT_ORG=${TAK_CERT_ORG:-TAK}
    TAK_CERT_OU=${TAK_CERT_OU:-TAK}
    TAK_API_HEAP=${TAK_API_HEAP:-2048}
    TAK_MESSAGING_HEAP=${TAK_MESSAGING_HEAP:-1536}
    TAK_CONFIG_HEAP=${TAK_CONFIG_HEAP:-256}
    TAK_PLUGINS_HEAP=${TAK_PLUGINS_HEAP:-256}
    TAK_RETENTION_HEAP=${TAK_RETENTION_HEAP:-256}

    ENABLE_HEADPLANE=${ENABLE_HEADPLANE:-yes}
    ENABLE_MEDIAMTX=${ENABLE_MEDIAMTX:-yes}
    ENABLE_MAPPROXY=${ENABLE_MAPPROXY:-yes}
    ENABLE_FIREWALL=${ENABLE_FIREWALL:-yes}
    SSH_PORT=${SSH_PORT:-22}
    CERTBOT_DNS_PLUGIN=${CERTBOT_DNS_PLUGIN:-cloudflare}
    ACME_STAGING=${ACME_STAGING:-no}

    KEYCLOAK_IMAGE=${KEYCLOAK_IMAGE:-quay.io/keycloak/keycloak:26.7.2}
    KEYCLOAK_DB_IMAGE=${KEYCLOAK_DB_IMAGE:-docker.io/library/postgres:17-alpine}
    HEADSCALE_IMAGE=${HEADSCALE_IMAGE:-docker.io/headscale/headscale:0.25.1}
    HEADPLANE_IMAGE=${HEADPLANE_IMAGE:-ghcr.io/tale/headplane:0.5.1}
    FREEIPA_IMAGE=${FREEIPA_IMAGE:-docker.io/freeipa/freeipa-server:almalinux-9}
    MEDIAMTX_IMAGE=${MEDIAMTX_IMAGE:-docker.io/bluenviron/mediamtx:1.11.3}
    MAPPROXY_IMAGE=${MAPPROXY_IMAGE:-ghcr.io/mapproxy/mapproxy/mapproxy:8.1.1-nginx}
    NGINX_IMAGE=${NGINX_IMAGE:-docker.io/library/nginx:1.27-alpine}

    STACK_DIR=${STACK_DIR:-/opt/tak-stack}
    SECRETS_DIR=$STACK_DIR/secrets
    STATE_FILE=$STACK_DIR/state.env
    # Docker network shared by Keycloak, Headscale, Headplane and TAK Server
    # (plugin -> Keycloak/Headscale admin APIs without leaving the host).
    STACK_NET=${STACK_NET:-tak-stack}

    # Let's Encrypt lineages: one wildcard per zone.
    LE_PUBLIC=${LE_PUBLIC:-tak-public}
    LE_INTERNAL=${LE_INTERNAL:-tak-internal}
    LE_LIVE=/etc/letsencrypt/live

    # Ports TAK Onboard forwards through its tunnel (TXT _tailnet-forwards).
    local fw="8443"
    [[ $ENABLE_MEDIAMTX == yes ]] && fw+=" 8554 1935"
    [[ $ENABLE_MAPPROXY == yes ]] && fw+=" 8100"
    TAILNET_FORWARDS="$fw${EXTRA_FORWARDS:+ $EXTRA_FORWARDS}"

    # Values found at run time by earlier steps (tailnet IP, ...).
    # shellcheck disable=SC1090
    [[ -f $STATE_FILE ]] && source "$STATE_FILE"
    return 0
}

# Remember a value for later runs/steps (KEY=value in $STATE_FILE).
state_set() {
    local key=$1 val=$2
    [[ ${DRY_RUN:-0} == 1 ]] && { printf -v "$key" '%s' "$val"; return 0; }
    mkdir -p "$STACK_DIR"
    touch "$STATE_FILE"
    sed -i "/^$key=/d" "$STATE_FILE"
    printf '%s=%q\n' "$key" "$val" >>"$STATE_FILE"
    printf -v "$key" '%s' "$val"
}

yes_() { [[ ${!1:-no} == yes ]]; }

# ----------------------------------------------------------------- secrets

# secret NAME [LENGTH]: print the secret NAME, generating it on first use.
# Alphanumeric only, so it is safe in XML, YAML, URLs and shell.
secret() {
    local name=$1 len=${2:-32} f=$SECRETS_DIR/$1
    if [[ ! -s $f ]]; then
        if [[ ${DRY_RUN:-0} == 1 ]]; then
            printf '%s' "DRYRUN-$name"; return 0
        fi
        install -d -m 0700 "$SECRETS_DIR"
        # openssl output is finite: no reader closes the pipe early (a
        # "tr </dev/urandom | head" pipe ends with "tr: Broken pipe").
        local v=""
        while ((${#v} < len)); do
            v+=$(openssl rand -base64 96 | LC_ALL=C tr -dc 'A-Za-z0-9')
        done
        (umask 077; printf '%s' "${v:0:len}" >"$f")
    fi
    cat "$f"
}

# Store a secret that was produced elsewhere (e.g. a Headscale API key).
secret_store() {
    local name=$1 value=$2
    [[ ${DRY_RUN:-0} == 1 ]] && return 0
    install -d -m 0700 "$SECRETS_DIR"
    (umask 077; printf '%s' "$value" >"$SECRETS_DIR/$name")
}

secret_exists() { [[ -s $SECRETS_DIR/$1 ]]; }

# --------------------------------------------------------------- templates

# render TEMPLATE DEST [MODE] [OWNER]
# Replaces @@NAME@@ with the value of variable NAME (any variable, including
# exported secrets the caller put into SECRET_* variables). Fails on an
# unset name, so a typo never ships an empty value. Writes only when the
# content changed; sets RENDER_CHANGED=1 in that case.
RENDER_CHANGED=0
render() {
    local tpl=$1 dst=$2 mode=${3:-0644} owner=${4:-} content var
    [[ -f $tpl ]] || die "template $tpl missing"
    content=$(<"$tpl")
    while [[ $content =~ @@([A-Za-z_][A-Za-z0-9_]*)@@ ]]; do
        var=${BASH_REMATCH[1]}
        [[ -v $var ]] || die "template ${tpl#"$DEPLOY_DIR"/}: variable $var is not set"
        content=${content//"@@${var}@@"/${!var}}
    done
    write_file "$dst" "$content"$'\n' "$mode" "$owner"
}

# write_file DEST CONTENT [MODE] [OWNER] — only when different.
write_file() {
    local dst=$1 content=$2 mode=${3:-0644} owner=${4:-}
    if [[ -f $dst ]] && [[ $(<"$dst")$'\n' == "$content" || $(<"$dst") == "$content" ]]; then
        return 0
    fi
    if [[ ${DRY_RUN:-0} == 1 ]]; then
        log "[dry-run] would write $dst"
        RENDER_CHANGED=1
        return 0
    fi
    install -d "$(dirname "$dst")"
    local tmp
    tmp=$(mktemp "$dst.XXXXXX")
    printf '%s' "$content" >"$tmp"
    chmod "$mode" "$tmp"
    [[ -n $owner ]] && chown "$owner" "$tmp"
    mv -f "$tmp" "$dst"
    log "wrote $dst"
    RENDER_CHANGED=1
}

# new_dir [install options] DIR...: create the directories that do not
# exist yet. Existing ones are left alone: "install -d -m" would reset their
# mode/owner, which breaks services already writing in them (FreeIPA's
# install died that way when its data dir went 0700 under it).
new_dir() {
    local opts=() d
    while [[ ${1:-} == -* ]]; do opts+=("$1" "$2"); shift 2; done
    for d in "$@"; do
        [[ -d $d ]] || run install -d "${opts[@]}" "$d"
    done
}

# ----------------------------------------------------------------- waiting

# wait_for SECONDS DESCRIPTION COMMAND...: retry COMMAND every 3 s.
wait_for() {
    local timeout=$1 what=$2; shift 2
    [[ ${DRY_RUN:-0} == 1 ]] && return 0
    local end=$((SECONDS + timeout))
    until "$@" >/dev/null 2>&1; do
        ((SECONDS < end)) || die "timed out after ${timeout}s waiting for $what"
        sleep 3
    done
    ok "$what"
}

# ----------------------------------------------------------------- docker

# Bring a compose project up (pull + up -d); recreates only what changed.
compose_up() {
    local dir=$1
    run docker compose --project-directory "$dir" -f "$dir/compose.yaml" up -d --remove-orphans
}

ensure_stack_network() {
    docker network inspect "$STACK_NET" >/dev/null 2>&1 \
        || run docker network create "$STACK_NET" >/dev/null
}

# The host's tailnet IPv4 (from the tailscale client), or empty.
tailnet_ip() {
    command -v tailscale >/dev/null && tailscale ip -4 2>/dev/null | head -1
}
