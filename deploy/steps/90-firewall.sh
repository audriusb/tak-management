# shellcheck shell=bash disable=SC2034  # template variables, read by render()
# Host firewall (nftables): only SSH, 80, 443 and Tailscale's UDP port are
# public; everything else is reachable over the tailnet only.
#
# Applied with a safety net: unless you confirm within 60 seconds that you
# can still reach the server (e.g. open a NEW ssh session), the rules are
# removed again. With --yes there is no wait.

step_firewall() {
    yes_ ENABLE_FIREWALL || { log "firewall disabled"; return 0; }
    command -v nft >/dev/null || die "nft not installed"
    TAILSCALE_UDP=${TAILSCALE_UDP:-41641}
    new_dir -m 0755 /etc/tak-stack
    RENDER_CHANGED=0
    render "$TPL/firewall/tak-stack.nft" /etc/tak-stack/firewall.nft 0644
    render "$TPL/firewall/tak-stack-firewall.service" /etc/systemd/system/tak-stack-firewall.service 0644
    [[ $DRY_RUN == 1 ]] && return 0
    nft -c -f /etc/tak-stack/firewall.nft || die "firewall rules invalid"
    if ! ((RENDER_CHANGED)) && nft list table inet tak_stack >/dev/null 2>&1; then
        ok "firewall active, unchanged"; return 0
    fi

    nft -f /etc/tak-stack/firewall.nft
    if [[ $ASSUME_YES != 1 ]]; then
        # Safety net: roll back unless confirmed.
        ( sleep 60; nft delete table inet tak_stack 2>/dev/null \
            && logger -t tak-stack "firewall rolled back (not confirmed)" ) &
        local guard=$!
        warn "firewall applied. Check NOW in a new terminal that ssh still works."
        local ans=""
        read -r -t 55 -p "  Keep the firewall? Type yes within 55 s: " ans || true
        if [[ $ans != yes ]]; then
            wait "$guard" 2>/dev/null
            die "firewall rolled back (not confirmed). Fix SSH_PORT or rules and rerun ./deploy.sh firewall"
        fi
        kill "$guard" 2>/dev/null
    fi
    systemctl daemon-reload
    systemctl enable tak-stack-firewall.service >/dev/null
    ok "firewall active (public: ssh $SSH_PORT, 80, 443, $TAILSCALE_UDP/udp; rest tailnet only)"
}
