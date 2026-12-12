# shellcheck shell=bash
# Let's Encrypt wildcard certificates for both zones (DNS-01) and the
# renewal hooks that push renewed certificates into every service.
#
# Which service uses which certificate:
#   tak-public   (*.PUBLIC_DOMAIN)   nginx: Headscale, Keycloak login
#   tak-internal (*.INTERNAL_DOMAIN) nginx: FreeIPA UI, Keycloak admin,
#                                    Headplane; TAK enrollment port 8446;
#                                    FreeIPA LDAPS/StartTLS (Keycloak and TAK
#                                    connect to it by name)
# Services that read a certificate only at start must be told about a
# renewal; the hook does that and then checks every port really serves the
# new certificate (Headscale once kept an old one for weeks this way).

step_certs() {
    local creds=/etc/letsencrypt/tak-stack-dns.ini dns_args=()
    case $CERTBOT_DNS_PLUGIN in
        cloudflare)
            write_file "$creds" "dns_cloudflare_api_token = $CLOUDFLARE_API_TOKEN"$'\n' 0600
            dns_args=(--dns-cloudflare --dns-cloudflare-credentials "$creds"
                      --dns-cloudflare-propagation-seconds 30) ;;
        *)
            [[ -n ${CERTBOT_DNS_ARGS:-} ]] || die "set CERTBOT_DNS_ARGS for plugin $CERTBOT_DNS_PLUGIN"
            read -r -a dns_args <<<"$CERTBOT_DNS_ARGS" ;;
    esac
    local staging=()
    [[ $ACME_STAGING == yes ]] && staging=(--staging)

    # Account contact; none (like --register-unsafely-without-email) if empty.
    local acct=(--register-unsafely-without-email)
    [[ -n ${ACME_EMAIL:-} ]] && acct=(-m "$ACME_EMAIL")

    local lineage zone
    for lineage in "$LE_PUBLIC:$PUBLIC_DOMAIN" "$LE_INTERNAL:$INTERNAL_DOMAIN"; do
        zone=${lineage#*:}; lineage=${lineage%%:*}
        if [[ -f $LE_LIVE/$lineage/fullchain.pem ]]; then
            ok "certificate $lineage present ($(openssl x509 -in "$LE_LIVE/$lineage/cert.pem" -noout -enddate | cut -d= -f2))"
            continue
        fi
        run certbot certonly --non-interactive --agree-tos "${acct[@]}" \
            --cert-name "$lineage" -d "$zone" -d "*.$zone" --key-type ecdsa \
            "${dns_args[@]}" "${staging[@]}"
        ok "certificate $lineage issued"
    done

    # Scripts used by the renewal hook AND by later steps on first install.
    render "$TPL/certs/tak-stack-tak-cert.sh" /usr/local/sbin/tak-stack-tak-cert 0750
    render "$TPL/certs/tak-stack-ipa-cert.sh" /usr/local/sbin/tak-stack-ipa-cert 0750
    render "$TPL/certs/tak-stack-cert-verify.sh" /usr/local/sbin/tak-stack-cert-verify 0750
    render "$TPL/certs/renewal-hook.sh" /etc/letsencrypt/renewal-hooks/deploy/70-tak-stack.sh 0750
    # certbot's own timer does the renewals (apt package ships it).
    systemctl list-unit-files certbot.timer >/dev/null 2>&1 \
        && run systemctl enable --now certbot.timer >/dev/null
    ok "renewal hooks installed"
}
