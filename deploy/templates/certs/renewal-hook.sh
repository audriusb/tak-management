#!/bin/bash
# certbot deploy hook — installed by tak-management/deploy (step certs).
#
# certbot runs it once per renewed lineage with RENEWED_LINEAGE set. Each
# service that loads its certificate only at start is reloaded/restarted,
# each step on its own (one failing must not stop the others), then every
# TLS port is checked to really serve the new certificate.
set -u
rc=0
log() { logger -t tak-stack-cert -- "$*"; echo "$*"; }

case "${RENEWED_LINEAGE:-}" in
    */live/@@LE_PUBLIC@@|*/live/@@LE_INTERNAL@@)
        # nginx terminates TLS for Headscale, Keycloak, FreeIPA UI, Headplane.
        if docker exec tak-nginx nginx -t >/dev/null 2>&1 \
           && docker exec tak-nginx nginx -s reload; then
            log "nginx reloaded"
        else
            log "ERROR: nginx config test or reload failed"; rc=1
        fi
        ;;
    *) log "lineage ${RENEWED_LINEAGE:-<unset>} is not ours"; exit 0 ;;
esac

case "$RENEWED_LINEAGE" in
    */live/@@LE_INTERNAL@@)
        # TAK enrollment port 8446 (keystore rebuilt, TAK restarted).
        /usr/local/sbin/tak-stack-tak-cert || { log "ERROR: TAK enrollment certificate"; rc=1; }
        # FreeIPA httpd + LDAPS (in-container swap with rollback).
        /usr/local/sbin/tak-stack-ipa-cert || { log "ERROR: FreeIPA certificate"; rc=1; }
        ;;
esac

/usr/local/sbin/tak-stack-cert-verify || rc=1
exit $rc
