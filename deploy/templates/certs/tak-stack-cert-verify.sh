#!/bin/bash
# Check that every TLS endpoint of the stack serves the current Let's Encrypt
# certificate (installed by tak-management/deploy). Exit 1 if any does not.
# Run after renewals by the certbot hook; safe to run any time.
set -u
rc=0
log() { logger -t tak-stack-cert -- "$*"; echo "$*"; }

fp_file() { openssl x509 -in "$1" -noout -fingerprint -sha256 2>/dev/null; }
fp_port() { # host:port sni [starttls]
    echo | timeout 10 openssl s_client -connect "$1" -servername "$2" ${3:+-starttls $3} 2>/dev/null \
        | openssl x509 -noout -fingerprint -sha256 2>/dev/null
}
check() { # label host:port sni lineage [starttls]
    local want got
    want=$(fp_file "/etc/letsencrypt/live/$4/cert.pem")
    got=$(fp_port "$2" "$3" "${5:-}")
    if [[ -z $got ]]; then
        log "skip $1 ($2 not answering)"
    elif [[ $got == "$want" ]]; then
        log "ok   $1 serves the current certificate"
    else
        log "ERROR $1 ($2) serves an OLD certificate"; rc=1
    fi
}

check "Headscale (nginx)"      127.0.0.1:443 "@@HEADSCALE_HOST@@" "@@LE_PUBLIC@@"
check "Keycloak login (nginx)" 127.0.0.1:443 "@@KEYCLOAK_HOST@@"  "@@LE_PUBLIC@@"
check "FreeIPA UI (nginx)"     127.0.0.1:443 "@@IPA_HOST@@"       "@@LE_INTERNAL@@"
check "TAK enrollment 8446"    127.0.0.1:8446 "@@TAILNET_HOST@@"  "@@LE_INTERNAL@@"
check "FreeIPA LDAPS 636"      127.0.0.1:636 "@@IPA_HOST@@"       "@@LE_INTERNAL@@"
check "FreeIPA StartTLS 389"   127.0.0.1:389 "@@IPA_HOST@@"       "@@LE_INTERNAL@@" ldap
exit $rc
