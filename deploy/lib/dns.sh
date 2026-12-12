# shellcheck shell=bash
# The DNS records the stack needs. Reference only: the admin creates them
# by hand; nothing in this kit queries or writes DNS.
#
# How clients find everything (contract with the TAK Onboard apps, see
# atak-plugin TailnetManager / takx-plugin Connector): the user types
# ONBOARD_NAME. The apps then look up, under that name,
#   SRV _headscale._tcp   -> Headscale (public)
#   SRV _tak._tcp         -> TAK streaming (tailnet host, 8089)
#   SRV _takenroll._tcp   -> TAK certificate enrollment (tailnet host, 8446)
#   SRV _takapi._tcp      -> TAK REST API (tailnet host, 8443)
#   TXT _tailnet-forwards -> extra ports to forward through the tunnel
# and ONBOARD_NAME itself resolves to 127.0.0.1: the apps forward the TAK
# ports to loopback, so the TLS name of the TAK enrollment certificate
# (wildcard of INTERNAL_DOMAIN) matches what TAK clients connect to.

# Print records as "TYPE<TAB>NAME<TAB>VALUE" (SRV value: "prio weight port target").
dns_records() {
    local pub_ip=${PUBLIC_IPV4:-} tn_ip=${TAILNET_IP:-}
    if [[ -z $pub_ip ]]; then
        pub_ip=$(ip -4 route get 1.1.1.1 2>/dev/null | awk '{for(i=1;i<NF;i++) if($i=="src") print $(i+1)}')
        # Behind NAT the outgoing address is private: never publish that
        # (it would overwrite correct records). Leave it unknown instead.
        [[ $pub_ip =~ ^(10\.|192\.168\.|172\.(1[6-9]|2[0-9]|3[01])\.|100\.(6[4-9]|[7-9][0-9]|1[01][0-9]|12[0-7])\.|127\.) ]] \
            && pub_ip=""
    fi
    printf 'A\t%s\t%s\n' "$HEADSCALE_HOST" "${pub_ip:-<public IPv4: set PUBLIC_IPV4>}"
    printf 'A\t%s\t%s\n' "$KEYCLOAK_HOST" "${pub_ip:-<public IPv4: set PUBLIC_IPV4>}"
    local h
    for h in "$TAILNET_HOST" "$IPA_HOST" "$KEYCLOAK_ADMIN_HOST"; do
        printf 'A\t%s\t%s\n' "$h" "${tn_ip:-<tailnet IPv4, known after step tailnet>}"
    done
    printf 'A\t%s\t%s\n' "$ONBOARD_NAME" "127.0.0.1"
    printf 'SRV\t_headscale._tcp.%s\t0 0 443 %s\n' "$ONBOARD_NAME" "$HEADSCALE_HOST"
    printf 'SRV\t_tak._tcp.%s\t0 0 8089 %s\n' "$ONBOARD_NAME" "$TAILNET_HOST"
    printf 'SRV\t_takenroll._tcp.%s\t0 0 8446 %s\n' "$ONBOARD_NAME" "$TAILNET_HOST"
    printf 'SRV\t_takapi._tcp.%s\t0 0 8443 %s\n' "$ONBOARD_NAME" "$TAILNET_HOST"
    printf 'TXT\t_tailnet-forwards.%s\t%s\n' "$ONBOARD_NAME" "$TAILNET_FORWARDS"
}

dns_print() {
    info "DNS records for this stack"
    printf '  %-5s %-52s %s\n' TYPE NAME VALUE
    local t n v
    while IFS=$'\t' read -r t n v; do
        printf '  %-5s %-52s %s\n' "$t" "$n" "$v"
    done < <(dns_records)
}
