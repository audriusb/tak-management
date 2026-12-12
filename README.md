# TAK Onboard

**One login. Full TAK.** A user types one name, their username and password —
and their ATAK phone or TAKX desktop is on a private network with your TAK
Server, enrolled with a client certificate, with video feeds and maps
working. No VPN app, no certificate files to hand out, no QR codes, no
per-device setup by an admin.

```
                    ┌──────────────── phone / laptop ─────────────────┐
  username +        │  ATAK or TAKX                                   │
  password   ─────► │   └─ TAK Onboard plugin                         │
                    │        ├─ joins your tailnet (built-in, no VPN) │
                    │        ├─ finds the TAK Server via DNS          │
                    │        ├─ enrolls a client certificate          │
                    │        └─ connects streaming, video, maps       │
                    └─────────────────────────────────────────────────┘
                                         │ WireGuard (Headscale tailnet)
                    ┌──────────────── your server ────────────────────┐
                    │  TAK Server · Keycloak · FreeIPA · Headscale    │
                    │  MediaMTX (video) · MapProxy (maps)             │
                    └─────────────────────────────────────────────────┘
```

Everything is self-hosted. Nothing of your TAK traffic leaves your own
server and tailnet.

## What is in this repository

| Folder | What it is |
|---|---|
| [`atak-plugin/`](atak-plugin/) | **ATAK plugin** (Android). One login screen; embedded Tailscale node (userspace, no VpnService, works next to other VPNs); TAK enrollment; admin tabs. |
| [`takx-plugin/`](takx-plugin/) | **TAKX plugin** (desktop: Linux, Windows; macOS buildable on a Mac). Same features as the ATAK plugin. [User manual](takx-plugin/docs/USER_MANUAL.md). |
| [`server-plugin/`](server-plugin/) | **TAK Server plugin**. Backend of the admin functions: users, channels, devices, remote wipe. Optional. |
| [`deploy/`](deploy/) | **Server deployment kit.** One config file, one script: TAK Server, FreeIPA, Keycloak, Headscale, Headplane, MediaMTX, MapProxy, certificates, firewall; prints the DNS records you create. |

## Features

**For users**
- One login for everything: tailnet, TAK enrollment, admin functions — the
  same directory account everywhere.
- Zero configuration: the user types one name (e.g. `vpn.int.example.org`);
  the server, ports and video/map forwarding come from DNS records.
- Built-in tunnel: no Tailscale app needed, no Android VPN slot used.
- Video feeds and map sources published on the tailnet just work (the
  plugin rewrites/forwards them through the tunnel).
- Maps pushed by the server (TAK device profile for TAK Onboard users).
- Server takeover: while connected, other TAK server entries are disabled so
  the device cannot leak data elsewhere; restored on disconnect.
- Callsign check: warns about a callsign already used by someone else.

**For admins** (in the apps, members of the admin group)
- Users: list and create directory users.
- Channels: list, create and delete TAK groups (`<prefix>*` in the
  directory).
- Missions (Data Sync): list, create, delete.
- Devices: see the devices on the tailnet; **flag a device as compromised**
  → its access to channels is removed at once, and when it next comes online
  it is **remotely wiped** (TAK data, certificates, credentials). After the
  wipe the user is disabled, their TAK certificates revoked and their tunnel
  nodes expired. A flag can be withdrawn before the wipe.

**For operators**
- [`deploy/`](deploy/) builds the whole server side from one config file,
  idempotently (re-run any time).
- Only the login and the tailnet control server are public; TAK Server,
  directory, admin consoles, video and maps are reachable on the tailnet only.
- Let's Encrypt certificates with renewal hooks that update every service and
  verify each port afterwards.

## Getting started

1. **Server.** Follow [`deploy/README.md`](deploy/README.md). You need a
   Linux server, a domain, and the TAK Server package — **you download TAK
   Server yourself from [tak.gov](https://tak.gov)**; this project does not
   ship or redistribute it.
2. **Plugins.** Download from this repository's
   [GitHub releases](../../releases):
   - `ATAK-Plugin-TakOnboard-*.apk` — signed through the TAK.gov third-party
     pipeline, so it loads in the official ATAK (Play Store / tak.gov).
   - `takonboard-takx-*.jar` — copy into TAKX's `plugins/` folder.
   - `takonboard-server*.jar` — optional, for the admin functions
     (`TAKONBOARD_SERVER_JAR` in the deploy config).
3. **Users.** Install ATAK (or TAKX) and the plugin, open TAK Onboard, enter
   the name you published (`ONBOARD_NAME`) and their username and password.

Building from source: see the README in each plugin folder.

## The plugins are optional

The server stack is standard: Headscale, Keycloak, FreeIPA, TAK Server. Users
without TAK Onboard can do the same by hand:

1. Install the official **Tailscale** app, choose *custom coordination
   server* → `https://hs.<your public domain>`, log in with their directory
   username and password.
2. In ATAK/TAKX add a TAK server: address `<your internal domain>` (the
   server's tailnet name), port `8089`, *Enroll for client certificate*, same
   username and password.

TAK Onboard automates exactly this (and adds the admin and safety features).

## Tested versions

| Component | Version | Status |
|---|---|---|
| TAK Server | 5.8-RELEASE-103, hardened Docker images | in production use |
| ATAK-CIV | 5.6.0 (Play Store), Pixel 9 | plugin (TAK.gov-signed, API 5.6.0) in use |
| ATAK (SDK build) | 5.7, Android emulator | full flow tested (also against a server built by the deployment kit) |
| TAKX | 5.8, Linux x86-64 | plugin tested |
| TAKX on Windows / macOS | — | Windows build exists, untested; macOS not built yet |
| Keycloak | 26.7.2 | in production use |
| FreeIPA | `freeipa-server:almalinux-9` in podman | in production use |
| Headscale / Headplane | 0.25.1 / 0.5.1 | in production use |
| MediaMTX | 1.11.3 | in production use |
| MapProxy | 8.1.1 (official image) | configuration validated |
| Server OS | Ubuntu 24.04, arm64 | in production use |
| Server OS | Ubuntu 26.04, x86-64 | full install with the deployment kit tested, ATAK connected end to end |
| Server OS | Ubuntu 24.04, x86-64 | expected to work (all images multi-arch), untested |

"In production use" = the setup the deployment kit was derived from. For the
kit itself see [Tested](deploy/README.md#tested) in its README.

## License

[MIT](LICENSE); third-party components: [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md). This covers the code in this repository only — not TAK
Server, ATAK or TAKX, which you obtain under their own terms.

## Disclaimer

TAK, ATAK, TAKX and TAK Server are products of the TAK Product Center. This
project is independent and not affiliated with or endorsed by it. Tailscale
is a trademark of Tailscale Inc.; this project uses the open-source Tailscale
client library and the independent Headscale control server.
