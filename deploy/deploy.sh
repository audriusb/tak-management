#!/usr/bin/env bash
# tak-management server stack: deploy everything on THIS server.
#
#   ./deploy.sh check              validate deploy.conf and the host, change nothing
#   ./deploy.sh all                run every step in order (safe to re-run)
#   ./deploy.sh <step> [<step>..]  run single steps (see list below)
#   ./deploy.sh show-secret NAME   print one generated secret (e.g. initial_admin_password)
#
# Options (before the command):
#   --config FILE   config file (default: deploy.conf next to this script)
#   --dry-run       print what would be written/run, change nothing
#   --yes           answer yes to every question (packages, firewall)
#   --install-deps  install missing packages with apt (asks unless --yes)
#
# Run as root. Every step is idempotent: it creates what is missing, updates
# what differs from deploy.conf and leaves the rest alone.
set -euo pipefail

DEPLOY_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
TPL=$DEPLOY_DIR/templates
export DEPLOY_DIR TPL

# shellcheck source=lib/common.sh
source "$DEPLOY_DIR/lib/common.sh"
# shellcheck source=lib/dns.sh
source "$DEPLOY_DIR/lib/dns.sh"
for f in "$DEPLOY_DIR"/steps/*.sh; do
    # shellcheck disable=SC1090
    source "$f"
done

# Order of "all". dns runs twice: public names first (Headscale must be
# reachable before this server joins the tailnet), all names once the
# tailnet address is known.
# DNS is manual: "check" prints the records to create; no step touches DNS.
# Order matters: nginx before headscale (Headscale fetches Keycloak's OIDC
# configuration through nginx on 443 at start-up; nginx starts fine without
# its upstreams running).
ALL_STEPS=(prereqs certs freeipa keycloak nginx headscale tailnet
           takserver takonboard mediamtx mapproxy firewall summary)

usage() { sed -n '2,17p' "$0" | sed 's/^# \{0,1\}//'; echo "Steps (all): ${ALL_STEPS[*]}"; exit "${1:-0}"; }

CONFIG=$DEPLOY_DIR/deploy.conf
DRY_RUN=0 ASSUME_YES=0 INSTALL_DEPS=0
while [[ $# -gt 0 ]]; do
    case $1 in
        --config) CONFIG=$2; shift 2 ;;
        --dry-run) DRY_RUN=1; shift ;;
        --yes) ASSUME_YES=1; shift ;;
        --install-deps) INSTALL_DEPS=1; shift ;;
        -h|--help) usage 0 ;;
        --*) die "unknown option $1" ;;
        *) break ;;
    esac
done
export DRY_RUN ASSUME_YES INSTALL_DEPS
[[ $# -gt 0 ]] || usage 1

load_config "$CONFIG"

cmd=$1; shift
case $cmd in
    show-secret)
        [[ $# -eq 1 ]] || die "usage: $0 show-secret NAME (one of: $(ls "$SECRETS_DIR" 2>/dev/null | tr '\n' ' '))"
        [[ -s $SECRETS_DIR/$1 ]] || die "no secret named $1"
        cat "$SECRETS_DIR/$1"; echo
        exit 0 ;;
    check)
        step_check
        exit 0 ;;
    all)
        steps=("${ALL_STEPS[@]}") ;;
    *)
        steps=("$cmd" "$@") ;;
esac

[[ $DRY_RUN == 1 || $EUID -eq 0 ]] || die "run as root (or use --dry-run)"
step_check quiet
for s in "${steps[@]}"; do
    declare -F "step_$s" >/dev/null || die "unknown step '$s' (steps: ${ALL_STEPS[*]})"
    info "step: $s"
    "step_$s"
done
