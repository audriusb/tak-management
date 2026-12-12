# Server deployment kit

Builds the complete TAK Onboard server side on one Linux host from **one
config file** with **one script**:

| Component | Role | Runs as |
|---|---|---|
| **TAK Server** (hardened) | CoT streaming, Data Sync, certificate enrollment | docker compose (images built from *your* tak.gov package) |
| **FreeIPA** | user directory (users, groups = TAK channels) | podman, systemd quadlet |
| **Keycloak** | login for the tailnet and the apps; writes users/groups to FreeIPA | docker compose + PostgreSQL |
| **Headscale** | tailnet control server (self-hosted Tailscale coordination) | docker compose |
| **Headplane** | Headscale web UI (optional) | docker compose |
| **Tailscale client** | puts this server on its own tailnet | host package |
| **MediaMTX** | RTSP/RTMP video relay (optional) | docker compose, host network |
| **MapProxy** | map tile cache / reprojection (optional) | docker compose |
| **nginx** | TLS entry point, public vs tailnet-only split | docker compose, host network |
| **certbot** | Let's Encrypt wildcard certificates (DNS-01) + renewal hooks | host package |
| **nftables** | host firewall (optional) | own table, systemd unit |
| **DNS** | **manual**: you create the records; `check` prints the list | — |

The script is idempotent: run it again after changing the config, after an
upgrade, or when something failed — it only changes what differs.

> **TAK Server is not included.** Download the *TAK Server hardened Docker*
> package (`takserver-docker-hardened-<version>.zip`) from
> [tak.gov](https://tak.gov) with your own account and point `TAK_ZIP` at it.
> This project does not ship, download or redistribute TAK Server.

## What is public and what is not

```
 internet                                    tailnet (devices that joined)
 ─────────                                   ─────────────────────────────
 https://hs.<public>     Headscale           <internal>:8089   TAK streaming
 https://sso.<public>    Keycloak login      <internal>:8446   TAK enrollment
                         pages only          <internal>:8443   TAK API / web UI
 tcp 80                  → https redirect    <internal>:8554   RTSP video   1935 RTMP
 udp 41641               WireGuard (direct)  <internal>:8100   MapProxy
 tcp SSH_PORT            SSH                 https://<internal>/admin      Headplane
                                             https://sso.<internal>/admin  Keycloak admin
                                             https://ipa.<internal>        FreeIPA
```

Only what a device needs **before** it is on the tailnet is public: the
Headscale control server and Keycloak's login pages (`/realms/…`; the admin
console is blocked there). Everything else answers only to tailnet
addresses — enforced three times: the names resolve to the tailnet address,
nginx allows only tailnet source addresses on those vhosts, and the firewall
drops the ports elsewhere.

## Requirements

- **Server**: Ubuntu 24.04 or 26.04 (Debian-based should work), x86-64 or
  arm64, root access. Recommended 4 vCPU / 8 GB RAM / 60 GB disk; 16 GB RAM
  for many users (TAK Server alone may use 6 GB). More disk for map caches.
  Small test servers work: 2 vCPU / 4 GB RAM + 4 GB swap / 40 GB disk ran
  the whole stack with smaller TAK heaps (`TAK_*_HEAP` in `deploy.conf`:
  API 768, messaging 512, others 128–192 MB). It is slow to start there,
  and the images and build cache use about 25 GB of disk.
- **Public IPv4** reachable on tcp 80, 443 and udp 41641.
- **Two DNS zones you control** — one public, one for tailnet names. They can
  be subdomains of one domain, e.g. `tak.example.org` and
  `int.tak.example.org`.
- **certbot DNS plugin** for your DNS provider (Let's Encrypt DNS-01, needed
  for wildcards). Cloudflare is built in (API token, used by certbot only);
  others via `CERTBOT_DNS_ARGS`.
- **The TAK Server package** from tak.gov (see above).
- Optional: `takonboard-server*.jar` from this project's GitHub releases.

## Quick start

```bash
# on the server, as root
git clone <this repository> && cd <repo>/deploy
cp deploy.conf.example deploy.conf
$EDITOR deploy.conf             # domains, e-mail, certbot DNS token, TAK_ZIP
./deploy.sh check               # validates the config, prints the DNS records
# → create the DNS records in your DNS (see "DNS records" below)
./deploy.sh --install-deps all  # everything; asks before installing packages
```

A first run takes 30–60 minutes, longer on small servers (FreeIPA installs itself on first start,
TAK Server images are built from the package). At the end it prints every
URL and where to find the passwords.

`deploy.conf` holds secrets (DNS token) and is git-ignored. Generated
passwords and keys go to `$STACK_DIR/secrets/` (default
`/opt/tak-stack/secrets`, root only); they are never printed. Show one with:

```bash
./deploy.sh show-secret initial_admin_password
```

### Commands

```
./deploy.sh [options] check            validate deploy.conf, show DNS records
./deploy.sh [options] all              every step in order
./deploy.sh [options] <step> [step…]   selected steps only
./deploy.sh show-secret NAME           print one generated secret

  --config FILE    other config file (default ./deploy.conf)
  --dry-run        print what would be done, change nothing
  --yes            do not ask (package installs, restarts, firewall check)
  --install-deps   allow installing missing packages with apt
```

### Steps

| Step | What it does |
|---|---|
| `prereqs` | checks/installs docker, compose, buildx (BuildKit), podman (≥ 4.4), certbot, jq, nftables… |
| `certs` | two wildcard certificates (`*.<public>`, `*.<internal>`), renewal hooks |
| `freeipa` | installs FreeIPA, LE certificate on LDAPS/web UI, groups, service accounts, first admin user |
| `keycloak` | realm, LDAP federation to FreeIPA, group mapping, OIDC client for Headscale, service account for the TAK Onboard plugin |
| `nginx` | TLS proxy, public/tailnet-only vhosts |
| `headscale` | Headscale (+ Headplane) with Keycloak login, API keys |
| `tailnet` | installs Tailscale on the host and joins it to the tailnet; records its tailnet IP |
| `takserver` | builds TAK images from `TAK_ZIP`, creates the TAK CA, CoreConfig (LDAP → FreeIPA), starts TAK |
| `takonboard` | installs the TAK Onboard server plugin if `TAKONBOARD_SERVER_JAR` is set |
| `mediamtx` | video relay |
| `mapproxy` | map cache with an OpenStreetMap starter layer, ATAK map-source files |
| `firewall` | nftables rules; rolled back after 60 s unless you confirm |
| `summary` | URLs, logins, what to tell users |

## DNS records

**DNS is entirely manual.** You create these records yourself; the kit
never queries or writes DNS (the Cloudflare token is only for certbot's
challenge records). `./deploy.sh check` prints the list for your config. With the defaults
(`PUBLIC_DOMAIN=tak.example.org`, `INTERNAL_DOMAIN=int.tak.example.org`):

| Type | Name | Value | |
|---|---|---|---|
| A | `hs.tak.example.org` | public IP | Headscale |
| A | `sso.tak.example.org` | public IP | Keycloak login |
| A | `int.tak.example.org` | server's tailnet IP | TAK, video, maps, Headplane |
| A | `ipa.int.tak.example.org` | tailnet IP | FreeIPA |
| A | `sso.int.tak.example.org` | tailnet IP | Keycloak admin |
| A | `vpn.int.tak.example.org` | `127.0.0.1` | **the name users type** (`ONBOARD_NAME`) |
| SRV | `_headscale._tcp.vpn.int.tak.example.org` | `0 0 443 hs.tak.example.org` | tailnet login |
| SRV | `_tak._tcp.vpn.int.tak.example.org` | `0 0 8089 int.tak.example.org` | TAK streaming |
| SRV | `_takenroll._tcp.vpn.int.tak.example.org` | `0 0 8446 int.tak.example.org` | enrollment |
| SRV | `_takapi._tcp.vpn.int.tak.example.org` | `0 0 8443 int.tak.example.org` | TAK API |
| TXT | `_tailnet-forwards.vpn.int.tak.example.org` | `8443 8554 1935 8100` (+ `EXTRA_FORWARDS`) | ports TAK Onboard forwards |

Why `ONBOARD_NAME` points to 127.0.0.1: TAK Onboard runs the tunnel inside
the app and forwards the listed ports on the device itself, so ATAK talks to
"`vpn.…` port 8089" locally. The SRV/TXT records under that name tell the
app where everything really is.

The tailnet IP is known only after the `tailnet` step (the summary prints
it). The server is the first node on a new Headscale, so it is
usually `100.64.0.1` — you can create those three records up front and let
the check confirm them.

**Cloudflare proxy (orange cloud): keep every record "DNS only".** Headscale
does not work behind Cloudflare's proxy, tailnet and 127.0.0.1 addresses
cannot be proxied, and proxying the login only hides an address that
Headscale's record shows anyway. A proxied `sso.<public>` also fails
outright when `<public>` is itself a subdomain (e.g. `sso.tak.example.org`):
Cloudflare's free edge certificate covers one level (`*.example.org`), so
the TLS handshake fails at Cloudflare and apps cannot log in. A proxied
record also answers with Cloudflare's IPv4 *and* IPv6 addresses, whatever
your server has.

## Users and groups

- Users live in **FreeIPA**; Keycloak federates them (writable), so create
  users in the Keycloak admin console, in FreeIPA, or with the TAK Onboard
  admin tab — they all end up in the same place.
- **Channels** are directory groups named `GROUP_PREFIX*` (default `tak_`).
  TAK Server maps them to TAK groups; `<name>_read` / `<name>_write` give
  read-only / write-only access. Keycloak sees only these groups.
- Members of `GROUP_PREFIX` + `ADMIN_GROUP` (default `tak_admins`) get the
  admin functions in TAK Onboard. The first one, `INITIAL_ADMIN_USER`, is
  created by the script.
- Passwords do not expire (FreeIPA policy changed on purpose: users never
  see FreeIPA, an expired password would just lock them out).
- `TAILNET_ALLOWED_GROUPS` limits who may join the tailnet (Keycloak group
  paths, e.g. `/tak_users`); empty = every directory user.

Service accounts created by the script — each with only the rights it needs:

| Account | Used by | Rights |
|---|---|---|
| `svc-keycloak` (FreeIPA user) | Keycloak LDAP federation | create/modify users incl. passwords; create groups, change membership |
| `svc-tak` (FreeIPA system account) | TAK Server LDAP | read-only |
| `tak-onboard-admin` (Keycloak client) | TAK Onboard server plugin | view/manage users, query groups |
| Headscale API key | Headplane, TAK Onboard server plugin | Headscale API |

## Certificates

Two Let's Encrypt wildcard certificates (`tak-public`, `tak-internal` in
`/etc/letsencrypt/live/`). Renewal runs from certbot's timer; the hook
`/etc/letsencrypt/renewal-hooks/deploy/70-tak-stack.sh`:

1. reloads nginx (Headscale, Keycloak, FreeIPA UI, Headplane);
2. internal certificate: rebuilds TAK's enrollment keystore (port 8446) and
   restarts TAK; swaps FreeIPA's web and LDAPS certificate in place (with
   automatic rollback if a service does not come back);
3. checks every TLS port serves the new certificate and logs an error if not
   (`journalctl -t tak-stack-cert`). Run the check any time:
   `tak-stack-cert-verify`.

TAK's own CA (root + intermediate, created by the script with TAK's tools)
signs client certificates at enrollment; streaming (8089) and the API (8443)
use TAK's server certificate. The admin client certificate is
`$STACK_DIR/takserver/certs/admin.p12` (password: `show-secret tak_cert_pass`).

TAK Server's LDAPS connection to FreeIPA trusts the JDK's built-in CA list
(Let's Encrypt roots), not a copy of FreeIPA's certificate, so renewals need
nothing on TAK's side.

## Maps

The `mapproxy` step starts with one example layer, **OpenStreetMap**, cached
on the server, and writes two ATAK/TAKX map-source files to
`$STACK_DIR/mapproxy/mobac/`:

- `osm-takonboard.xml` — URL on `ONBOARD_NAME` (through TAK Onboard's tunnel)
- `osm-tailnet.xml` — URL on the server's tailnet name (Tailscale app users)

OpenStreetMap's tile servers have a [usage policy](https://operations.osmfoundation.org/policies/tiles/):
no bulk downloading. Add your own sources to
`$STACK_DIR/mapproxy/config/mapproxy.yaml` (yours to edit; the script never
overwrites it). [`examples/mapproxy-national-grid/`](examples/mapproxy-national-grid/)
shows how to serve a tile service in a national projection (reprojected,
cached, with an overlay layer) — the pattern used in production, with
placeholders instead of real sources.

**Pushing maps to TAK Onboard users.** TAK Onboard asks TAK Server for the
*tool* device profile `takonboard`; plain ATAK never does, so map sources
that only work through the tunnel reach only TAK Onboard users. In TAK
Server's web UI (`https://<internal>:8443`, admin certificate):
*Device Profiles* → create a profile, set **Tool** to `takonboard`, leave
"apply on enrollment/connection" off, upload the map-source XMLs, optionally
limit it to groups. Devices pick up changes on their next connect.

## Video

MediaMTX relays RTSP (8554) and RTMP (1935) on the tailnet. One account
(`MEDIAMTX_USER`, password `show-secret mediamtx_password`) publishes and
reads every stream:

```
ffmpeg … -f rtsp rtsp://tak:<password>@<internal>:8554/drone1
```

In ATAK add the feed as `rtsp://<internal>:8554/drone1`; TAK Onboard routes
tailnet video URLs through its tunnel automatically.

## Operating

| Task | How |
|---|---|
| Change configuration | edit `deploy.conf`, run `./deploy.sh <step>` (or `all`) |
| Logs | `docker logs -f takserver` (keycloak, headscale, mediamtx, mapproxy, tak-nginx); `journalctl -u freeipa` |
| TAK Server logs | `$STACK_DIR/takserver/logs/` |
| Restart a service | `docker restart <name>`; FreeIPA: `systemctl restart freeipa` |
| Tailnet nodes | `docker exec headscale headscale nodes list` (or Headplane) |
| Upgrade TAK Server | download the new package, set `TAK_ZIP`, `./deploy.sh takserver` (new images are built; data and CA are kept) |
| Upgrade other images | change the `*_IMAGE` variable in `deploy.conf`, run the step |
| Backup | `$STACK_DIR` (all data, configs, secrets), `/etc/letsencrypt`, the TAK database volume (`docker exec takserver-db pg_dump …`) |
| Firewall off | `systemctl disable --now tak-stack-firewall` |

Files the script writes **once** and then leaves to you: Headscale
`policy.hujson` (tailnet access rules; default allow-all),
`mapproxy.yaml`, `seed.yaml`, TAK's `UserAuthenticationFile.xml`. Everything
else is regenerated from `deploy.conf` and templates (`templates/`); change
those rather than the generated files.

## Troubleshooting

- **`./deploy.sh check` fails** — it says which setting; nothing was changed.
- **Certificate request fails** — DNS token permissions (Zone → DNS → Edit),
  or `ACME_STAGING=yes` while testing to avoid Let's Encrypt rate limits.
- **Devices cannot log in** — `https://hs.<public>` must be reachable from
  outside, and Keycloak's login (`https://sso.<public>/realms/<realm>`) too;
  check `docker logs headscale` for OIDC errors.
- **User exists in FreeIPA but not in Keycloak** — the federation syncs
  every 5 minutes; Keycloak admin → User federation → freeipa → *Sync all
  users*.
- **Device joined but TAK does not connect** — check the SRV records
  (`dig SRV _tak._tcp.<ONBOARD_NAME>`) and that `<internal>` resolves to
  the server's tailnet IP.
- **Login rejected, Keycloak log says `user_temporarily_disabled`** —
  brute-force protection (two logins less than a second apart, or repeated
  wrong passwords); it unlocks by itself after a minute, longer after
  repeated failures. Keycloak admin → realm → Users → the user shows it.
- **Tailnet login works, TAK enrollment says "invalid credentials"** — TAK
  Server checks passwords against FreeIPA over LDAPS itself. Look in
  `$STACK_DIR/takserver/logs/takserver-api.log` for `LdapAuthenticator`
  errors (FreeIPA unreachable, certificate not trusted).
- **TAK image build fails in the DB image** (`404` for a PostgreSQL
  package, or `initdb … Operation not permitted`) — Docker built without
  BuildKit; the `prereqs` step installs `docker-buildx`, which fixes both.
- **Locked out by the firewall** — it rolls back by itself after 60 s unless
  confirmed. From the provider console: `nft delete table inet tak_stack`.

## Tested

The kit reproduces a TAK Onboard server that runs in production (versions
in the [main README](../README.md#tested-versions)). The kit itself:

| Check | Result |
|---|---|
| shellcheck, `bash -n` on all scripts | pass |
| `--dry-run all` (Ubuntu host, example config) | pass |
| Generated configs validated by their own tools: `nginx -t`, `nft -c`, `docker compose config`, Headscale start, MediaMTX start, MapProxy config + seed dry-run, XML/YAML parse | pass |
| Full install on a fresh server: Ubuntu 26.04, x86-64, 2 vCPU / 4 GB RAM + 4 GB swap, Docker 29, podman 5.7 | pass — every step, with the fixes this test found now in the kit |
| End to end on that server: ATAK (SDK build, emulator) with TAK Onboard → tailnet login through Keycloak → certificate enrollment against FreeIPA → connected to TAK Server | pass |
| Rerun of single steps after a change (`freeipa`, `headscale`, `takserver`) | pass — unchanged services are not restarted |
| Full second run of `all` on an installed server (idempotency) | not tested yet |
| Ubuntu 24.04, arm64 | not tested with the kit (the production setup it was derived from runs there) |

Pinned image versions are in `deploy.conf.example`; newer versions will
usually work, but are not tested.
