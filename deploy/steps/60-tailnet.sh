# shellcheck shell=bash
# This server joins its own tailnet (Tailscale client on the host). TAK
# Server, MediaMTX, MapProxy and the admin UIs are then reachable on its
# tailnet address — the address TAILNET_HOST, IPA_HOST and
# KEYCLOAK_ADMIN_HOST resolve to.
#
# Version note: keep the host's Tailscale client current. Clients that
# update themselves (phone apps) start new handshake variants; an old server
# client then never completes the WireGuard handshake although Headscale
# shows both sides online.

step_tailnet() {
    if ! command -v tailscale >/dev/null; then
        confirm "Install the Tailscale client from Tailscale's apt repository?" || die "Tailscale client needed"
        local codename; codename=$(. /etc/os-release; echo "$VERSION_CODENAME")
        local distro; distro=$(. /etc/os-release; echo "$ID")
        new_dir -m 0755 /usr/share/keyrings
        run sh -c "curl -fsSL https://pkgs.tailscale.com/stable/$distro/$codename.noarmor.gpg >/usr/share/keyrings/tailscale-archive-keyring.gpg"
        run sh -c "curl -fsSL https://pkgs.tailscale.com/stable/$distro/$codename.tailscale-keyring.list >/etc/apt/sources.list.d/tailscale.list"
        run apt-get -qq update
        run env DEBIAN_FRONTEND=noninteractive apt-get -qq install -y tailscale
    fi
    run systemctl enable --now tailscaled >/dev/null

    local st control
    st=$(tailscale status --json 2>/dev/null || echo '{}')
    control=$(tailscale debug prefs 2>/dev/null | jq -r '.ControlURL // empty' || true)
    if [[ $(jq -r '.BackendState // empty' <<<"$st") == Running && $control == "https://$HEADSCALE_HOST" ]]; then
        ok "this server is on the tailnet already"
    else
        [[ $DRY_RUN == 1 ]] && { log "[dry-run] would join the tailnet"; return 0; }
        # One-time key, valid 10 minutes, for this server's own user.
        local uid key
        uid=$(hs users list -o json | jq -r --arg u "$TAILNET_SERVER_USER" '.[] | select(.name == $u) | .id')
        key=$(hs preauthkeys create --user "$uid" --expiration 10m 2>/dev/null | tail -1) \
            || key=$(hs preauthkeys create --user "$TAILNET_SERVER_USER" --expiration 10m 2>/dev/null | tail -1)
        [[ -n $key ]] || die "could not create a pre-auth key in Headscale"
        # --accept-dns=false: the server keeps its own resolver (MagicDNS is
        # for the devices); the key goes through a file, not argv.
        local kf; kf=$(mktemp); chmod 600 "$kf"; printf '%s' "$key" >"$kf"
        tailscale up --login-server "https://$HEADSCALE_HOST" --auth-key "file:$kf" \
            --hostname "$TAILNET_SERVER_NAME" --accept-dns=false --reset \
            || { rm -f "$kf"; die "tailscale up failed"; }
        rm -f "$kf"
        ok "joined the tailnet as $TAILNET_SERVER_NAME"
    fi
    local ip; ip=$(tailnet_ip)
    [[ -n $ip ]] || die "no tailnet address after joining"
    state_set TAILNET_IP "$ip"
    ok "tailnet address $ip ($TAILNET_HOST, $IPA_HOST, $KEYCLOAK_ADMIN_HOST point here)"
}
