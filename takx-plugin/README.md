# TAK Onboard (TAKX plugin)

The desktop counterpart of the [ATAK plugin](../atak-plugin/README.md): one
login in TAKX joins the tailnet, finds the TAK server, enrolls a client
certificate and connects. It uses the same discovery records and admin
features as the ATAK plugin and the same tunnel code (`tsnet/bridge.go`,
built as a native library).

User documentation: [docs/USER_MANUAL.md](docs/USER_MANUAL.md) (installing,
connecting, error messages, admin tabs, remote wipe, removal).

## What it does

- **Connect.** Same steps as on ATAK:
  - checks that the name resolves to `127.0.0.1`;
  - reads the SRV records `_headscale._tcp`, `_tak._tcp`, `_takenroll._tcp`
    and `_takapi._tcp`, and the TXT record `_tailnet-forwards`;
  - logs in to the tailnet through the identity provider;
  - forwards the ports to loopback;
  - enrolls for a certificate and connects.
- **One TAK Server entry** ("TAK Onboard (server name)"), reused on every
  connect. It is certificate-only. A new certificate is enrolled only when
  the old one is missing, expiring or rejected.
- **Map sources:** the server's `takonboard` tool profile is added as TAKX
  imagery layers.
- **Video:** tailnet video URLs in TAKX media feeds are rewritten to the
  local forwards.
- **Callsign:** offers to replace TAKX's auto-generated callsign.
- **Admin tabs** (Users, Missions, Devices, Channels): shown to members of
  the server's admin group, with the same features as on ATAK. Devices also
  has "Remove from list" and a username filter. They need the
  [server plugin](../server-plugin/README.md).
- **Remote wipe:** TAKX cannot quit itself, so after a wipe the panel locks
  with "This install was wiped" and a **Set up again** button.

Where settings are kept:
- **Settings:** `<TAKX data folder>/TAKOnboard/settings.properties`, holding
  the server, username and auto-connect (on by default).
- **Password:** in the operating system's key store:
  - Linux: Secret Service (GNOME Keyring / KWallet);
  - Windows: Credential Manager;
  - macOS: Keychain.

  Without one, it goes to an AES-GCM-encrypted file, with the key in a
  file in the home folder.

## Requirements

- **TAKX 5.8 or newer.**
- **Platforms:** Linux x86-64 and ARM64 (glibc 2.28 or newer), Windows
  x86-64. A macOS library is built only when `native/build.sh` runs on a
  Mac; the standard jar has none.
- **One connected instance per computer:** the forwards use fixed loopback
  ports.
- **The server side:** set it up with the [deployment kit](../deploy/README.md).

## Build

Toolchain:
- JDK 17 or newer (`JAVA_HOME`, default `~/jdk-21`)
- an installed TAKX (`TAKX_HOME`, default `/opt/TAKX`): the plugin compiles
  against its jars and packages none of them
- for the native library: Go (`GO_HOME`, default `~/go-sdk`) and
  [zig](https://ziglang.org) as the cross C compiler (`ZIG`, default
  `~/opt/zig/zig`)

```bash
./build.sh            # → build/takonboard-takx-<version>.jar
./build.sh native     # rebuild the native libraries first (native/build.sh)
./build.sh install    # build, then replace the jar in $TAKX_HOME/plugins
```

JNA is not in this repository. Put `jna-5.19.1.jar` into `libs/bundled/`
first, from Maven Central (`net.java.dev.jna:jna:5.19.1`):

```bash
mkdir -p libs/bundled
curl -fLo libs/bundled/jna-5.19.1.jar \
    https://repo1.maven.org/maven2/net/java/dev/jna/jna/5.19.1/jna-5.19.1.jar
```

The jar contains:
- the plugin classes and its icon;
- JNA (`lib/jna-*.jar`, Apache-2.0; not part of TAKX);
- the native tunnel library per platform (`native/<os-arch>/`, from
  `native/out/`).

`native/build.sh` builds the libraries:
- **On Linux:** `linux-x86-64`, `linux-aarch64` and `win32-x86-64`,
  cross-compiled with zig.
- **On a Mac:** `darwin-aarch64` and `darwin-x86-64`. macOS cannot be
  cross-built, because Tailscale's macOS code needs Apple's SDK.

The Go module uses the ATAK plugin's `tsnet/` code (a `replace` in
`native/go.mod`), so a Tailscale upgrade there applies to both plugins. The
library is loaded once per TAKX process: after rebuilding it, restart TAKX.

## Install

Copy the jar into `<TAKX>/plugins` (e.g. `/opt/TAKX/plugins`,
`C:\Program Files\TAKX\plugins`) while TAKX is closed, then start TAKX.
The shield icon in the right toolbar opens the panel.

Tested: TAKX 5.8 on Linux x86-64. The Windows build exists but is untested.
