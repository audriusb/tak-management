# TAK Onboard (ATAK plugin)

One login screen in ATAK. The user enters a server name, username and
password once. The plugin joins the tailnet, finds the TAK server, enrolls
for a client certificate and connects, with no VPN app and no manual server
setup.

## What happens on Connect

1. **Name check.** The name the user types (e.g. `vpn.int.example.org`)
   must resolve to `127.0.0.1`. ATAK connects to that name and its
   certificates match it. If it doesn't resolve there, the plugin stops with
   "does not resolve to 127.0.0.1 on this network (DNS filtering?)".
2. **Discovery.** The plugin reads DNS records under that name:

   | Record | Meaning | Default |
   |---|---|---|
   | SRV `_headscale._tcp` | tailnet control server (Headscale) | `https://<name>` |
   | SRV `_tak._tcp` | TAK streaming | `<name>:8089` |
   | SRV `_takenroll._tcp` | certificate enrollment | `<name>:8446` |
   | SRV `_takapi._tcp` | TAK API (optional) | `<TAK host>:8443` |
   | TXT `_tailnet-forwards` | extra ports, e.g. `"8100 8554 5600/udp"` | none |

3. **Tailnet login.** An embedded, userspace Tailscale node (`tsnet`; no
   Android VpnService, no Tailscale app) starts. It logs in through the
   identity provider's web login (Keycloak) over plain HTTPS, with no
   WebView, and gives up after 60 s.
4. **Port forwards.** The TAK ports (and the extra ports) are forwarded
   from the phone's loopback to the TAK server on the tailnet, using the
   same port numbers.
5. **ATAK setup.** The plugin enrolls for a client certificate with the same
   username and password, adds the server connection and makes it the only
   enabled one. While connected it also moves ATAK's own file-sharing
   servers off the forwarded ports. Everything is restored on disconnect,
   and after a crash. With a valid certificate already in place it just
   reconnects.
6. **After connecting:**
   - The plugin loads the `takonboard` tool profile (map sources) from the
     server.
   - It rewrites tailnet video URLs to the local forwards.
   - It offers to replace ATAK's auto-generated callsign.

## Screens

One toolbar button opens the pane.

- **Connect:**
  - status dot (grey/amber/green/red);
  - server, username, password ("Show password");
  - "Connect automatically when ATAK starts";
  - Connect/Disconnect.
- **Admin tabs** (only for members of the server's admin group; they need
  the [server plugin](../server-plugin/README.md)):
  - **Users:** create, enable/disable, reset password, set channels.
    Generated passwords are shown once.
  - **Channels:** create, delete, members.
  - **Devices:** online and past devices. Flag a device as compromised to
    have it wiped remotely, or unflag it.
  - **Missions:** create, delete, channels, member roles, contents.
- **Remote wipe** (on a flagged device): acknowledges to the server, forgets
  the saved login and tunnel keys, runs ATAK's *Clear Content* and exits.

Settings live in ATAK's private storage:
- server, username and auto-connect (on by default) as preferences;
- the password AES-GCM-encrypted with a key in the Android Keystore;
- the tailnet node keys in ATAK's files folder.

## Requirements

- **ATAK 5.6.0 or newer.** The plugin is built against the 5.6.0 SDK, so it
  loads in 5.6 and later.
- **Devices:** Android 7 (API 24) or newer, **arm64** phones/tablets. **x86_64**
  is for emulators only. 32-bit devices are not supported: the Go tunnel
  library exists for arm64-v8a and x86_64 only.
- **Release ATAK (Play Store, ATAK-CIV)** loads only TAK.gov-signed plugins.
  Builds from this repository are signed with the SDK's debug key and load
  only in the SDK's ATAK (`atak.apk`). For release ATAK, submit the
  source to the TAK.gov signing pipeline.
- **The server side:** set it up with the [deployment kit](../deploy/README.md).

## Layout

| Path | What |
|---|---|
| `app/` | the ATAK plugin, package `com.atakmap.android.takonboard.plugin` (flavors `civ`, `mil`, `gov`) |
| `tsnet/` | Go bridge (`bridge.go`): the embedded Tailscale node. Built into `app/libs/tailnet.aar`; the TAKX plugin uses the same code |
| `docs/user_manual/` | user manual (Typst) |
| `local.properties` | machine paths, not versioned: `sdk.dir` (Android SDK), `sdk.path` (unpacked ATAK SDK), `takdev.plugin` (takdev Gradle plugin jar) |

## Build

Toolchain:
- JDK 17 or newer
- Android SDK (platform 36, build-tools, NDK)
- the ATAK 5.6.0 SDK
- Go 1.27 and `gomobile`

```bash
# 1. Go bridge → AAR (only when tsnet/ changed)
cd tsnet
gomobile bind -tags ts_omit_logtail -target=android/arm64,android/amd64 -androidapi 24 \
    -javapkg com.atakmap.android.takonboard -o ../app/libs/tailnet.aar .
cd ..

# 2. Plugin APK → app/build/outputs/apk/civ/debug/
./gradlew assembleCivDebug
```

Notes:
- **Tailscale version:** `tailscale.com` in `tsnet/go.mod` (v1.106.4) must
  speak the same WireGuard handshake as the server's tailnet. Upgrade it
  together with Headscale.
- **No logs to Tailscale Inc.:** the node never uploads logs to Tailscale's
  log server. `ts_omit_logtail` alone doesn't guarantee that in this
  Tailscale version, so `bridge.go` also turns log upload off in code.
- **Restart after Go changes:** the Go library loads once per ATAK process.
  After changing it, restart ATAK; reloading the plugin is not enough.
- **Android 11+ network monitoring:** handled in `bridge.go`, which supplies
  its own interface list where Android blocks netlink.

Install the APK alongside the SDK's `atak.apk` (`adb install …`); ATAK
then offers to load the plugin.
