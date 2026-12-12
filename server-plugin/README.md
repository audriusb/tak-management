# TAK Onboard (TAK Server plugin)

The server side of TAK Onboard's admin features. Admins in ATAK or TAKX
manage users, channels, devices and missions from the app; this plugin runs
inside TAK Server 5.8 and carries out those actions in Keycloak, Headscale and
TAK Server itself.

Without the plugin, TAK Onboard still logs users in and connects them; only
the admin tab needs it.

## What it does

| Area | Actions |
|---|---|
| **Users** | list, create (returns a generated password), enable/disable, reset password, set channels |
| **Channels** | list, create, delete, set members (directory groups with the channel prefix, default `tak_`) |
| **Devices** | list (online, history, flagged), flag as compromised, unflag, forget |
| **Missions** (Data Sync) | list, show, create, delete, set channels, set member roles, remove content |

- **Who may use it:** members of an admin group (`adminGroups`, default
  `tak_admins`). Anyone may ask `whoami`, which only reports whether they
  are an admin.
- **Protections against locking yourself out:** admins cannot disable
  themselves, remove themselves from the admin group, delete an admin group,
  or flag their own device.
- **Flagging a compromised device:** the plugin removes the owner's channels
  at once and tells the device to wipe itself. The device acknowledges
  first, and then the plugin:
  - disables the user in Keycloak,
  - revokes all their TAK client certificates,
  - expires their tailnet nodes.

  "Unflag" gives the channels back before a wipe has happened.
- **What it touches:**
  - Keycloak: only users that come from the directory (federated), and only
    groups with the channel prefix.
  - Data Sync: only ordinary missions (tool `public`), never tool missions
    such as ExCheck.

## How the apps talk to it

The plugin uses TAK Server's existing connections, so it needs no extra port.

1. **Request:** the app sends a CoT event of type `t-x-takonboard-req` to
   the uid `takonboard-server`. The detail carries
   `<__takonboard op="…" reqId="…">{JSON}</__takonboard>`, with a random
   32-hex-character `reqId`.
2. **Who is asking:** the plugin works out the user and their channels from
   the TAK connection the event arrived on, not from anything in the request.
3. **Answer:** the app fetches the answer over TAK's plugin REST route,
   `GET /Marti/api/plugins/tak.server.plugins.takonboard.TakOnboardPlugin/submit?reqId=…`.
   - Each answer can be fetched once and is kept for 2 minutes.
   - The answer is JSON: `{"ok":true,…}` or `{"ok":false,"error":"…"}`, or
     `{"pending":true}` while the plugin is still working on it.
4. **Wipe:** a device asks `…/submit?op=status&uid=<device uid>` whether it
   must wipe.
   - A `t-x-takonboard-wipe` CoT is only a nudge to ask sooner. A forged
     nudge cannot make a device wipe.
   - The device answers with `t-x-takonboard-ack`.

Requests are handled one at a time.

## Configuration

`/opt/tak/conf/plugins/tak.server.plugins.takonboard.TakOnboardPlugin.yaml`
holds secrets: keep it readable by TAK only. Restart TAK Server after
changing it.

```yaml
adminGroups: [tak_admins]          # directory groups whose members are admins
headscale:
  url: http://headscale:8080       # empty = device features off
  apiKey: <Headscale API key>
keycloak:
  url: http://keycloak:8080        # empty = users/channels/devices off
  realm: tak
  clientId: tak-onboard-admin      # confidential client, service account
  clientSecret: <secret>
  groupPrefix: tak_                # channel prefix
takAdmin:
  url: https://127.0.0.1:8443      # TAK's own API, localhost only
  p12: /opt/tak/certs/files/admin-health.p12   # admin cert (the kit's AES copy of admin.p12)
  p12Password: <password>
stateFile: /opt/tak/conf/plugins/takonboard-state.json   # flagged devices
```

Rights each account needs:

| Account | Needs |
|---|---|
| Keycloak client `tak-onboard-admin` | service account with the realm-management roles `view-users`, `manage-users`, `query-groups` |
| Headscale API key | list nodes, expire nodes |
| TAK admin certificate | an admin client certificate (`UserManager.jar certmod -A`) |

The [deployment kit](../deploy/README.md) creates all of this and writes
the file for you (`TAKONBOARD_SERVER_JAR` in `deploy.conf`, step
`takonboard`).

## Security notes

- **Generated passwords:** three capitalised words plus three digits, from a
  634-word list with `SecureRandom` (about 37 bits). That is fine against
  online guessing with Keycloak's brute-force protection (on in the
  deployment kit), but too weak if a password hash ever leaks. Admins can
  set their own passwords in Keycloak.
- **Logging:**
  - Passwords and config secrets are never logged; startup logs only which
    features are on.
  - Admin actions are logged with who did what to whom.
- **Answer pickup:** the REST route carries no identity of its own. It is
  protected by the 128-bit random `reqId` and the one-time, 2-minute
  pickup.
- **TAK admin API:** the client accepts TAK's self-signed certificate
  without checking the host name. Keep `takAdmin.url` on localhost.
- **Stored state:** the state file holds the flagged-device records
  (device, user, removed channels, who flagged, when). It holds no secrets.

## Build

Requirements: JDK 17 or newer (the default `JAVA_HOME` is `~/jdk-21`). The
code is compiled for Java 17, which is what TAK 5.8 runs on.

```bash
./build.sh                  # → build/takonboard-server.jar
```

No Gradle and no dependencies of its own: everything it uses (TAK plugin
API, protobuf, slf4j, Jackson) comes from TAK Server at runtime.
Those jars are needed for compiling only and are **not in this repository**
(TAK Server's files are not ours to redistribute). Copy them from your TAK
Server into `libs/` first. They are in `BOOT-INF/lib` inside
`/opt/tak/takserver-pm.jar`:

```bash
mkdir -p libs && cd libs
unzip -j /path/to/takserver-pm.jar 'BOOT-INF/lib/takserver-*.jar' \
    'BOOT-INF/lib/protobuf-java-*.jar' 'BOOT-INF/lib/slf4j-api-*.jar' \
    'BOOT-INF/lib/jackson-*.jar' 'BOOT-INF/lib/dom4j-*.jar'
```

Use the jars of the TAK version you build for (tested: 5.8-RELEASE-103).

## Install by hand

1. Copy `takonboard-server.jar` to `/opt/tak/lib/` (owner: the TAK user).
2. Write the YAML above to `/opt/tak/conf/plugins/`.
3. Restart TAK Server. The log line `TAK Onboard plugin started:
   adminGroups=[…] headscale=on keycloak=on …` confirms it loaded.

The loader's warning "Could not load version file" is harmless.

Tested with TAK Server 5.8-RELEASE-103 (hardened Docker images).
