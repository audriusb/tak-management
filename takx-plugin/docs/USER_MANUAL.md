# TAK Onboard for TAKX — user manual

TAK Onboard connects TAKX to your organisation's TAK Server with one login.
It joins the private network (tailnet) the server sits on, sets up the TAK
Server connection with a client certificate, and loads the organisation's
map sources. Nothing else has to be installed or configured.

Supported: TAKX 5.8 or newer on Linux (x86-64, ARM64) and Windows (x86-64).
macOS works only with a jar built on a Mac (the standard jar has no macOS
library).

## Installing

1. Close TAKX.
2. Copy `takonboard-takx-<version>.jar` into the `plugins` folder of the TAKX
   installation (for example `/opt/TAKX/plugins` on Linux,
   `C:\Program Files\TAKX\plugins` on Windows).
3. Start TAKX. The TAK Onboard icon (a shield with a check mark) appears in
   the toolbar on the right; it opens the TAK Onboard panel.

## Connecting

The **Connect** tab:

| Field | What to enter |
|---|---|
| Server | The server name you were given, e.g. `tak.example.com` (no `https://`, no port). |
| Username | Your username. |
| Password | Your password. **Show password** displays what you typed. |

Press **Connect**. The coloured dot shows the state: grey = not connected,
amber = connecting, green = connected, red = error (the text next to it
says why). While connecting the button reads **Cancel**; when connected,
**Disconnect**.

What happens on the first connect:

1. The plugin joins the tailnet (your login is checked by the organisation's
   identity server).
2. TAKX enrolls for a client certificate; the TAK Server entry
   "TAK Onboard (server name)" is created and connects.
3. From then on the entry uses the certificate only; it holds no username
   or password.
4. The organisation's map sources appear as layers (switched off; turn them
   on in the layer manager).

**Connect automatically when TAKX starts** (on by default) reconnects at
every start without asking for anything. After a successful login the
password field shows `••••••••  (saved)`; Connect with the field left empty
uses the saved login.

### Where the password is kept

Only after a successful login, and only for this plugin: it is used when the
tailnet login or the TAK certificate has expired, to log in again and enroll
a new certificate without asking you. TAKX itself never gets it.

- Linux: the desktop key store (GNOME Keyring / KWallet).
- Windows: Windows Credential Manager.
- macOS: the login Keychain.
- No key store available: an encrypted file in the plugin folder, its key in
  a separate file in your home folder.

### While connected

- The TAK Onboard server is the only enabled TAK Server; other server entries
  are switched off and switched back on when you disconnect.
- Video feeds that point at servers on the tailnet are played through the
  tunnel automatically. Markers and feeds you share still carry the original
  address.
- **Callsign:** if your callsign is the one TAKX picked automatically (a word
  like "BANDWAGON"), you are asked once whether to use your username, type a
  new one, or keep it.

### When something does not work

| Message | Meaning / what to do |
|---|---|
| "… does not resolve to 127.0.0.1 on this network" | A DNS filter or VPN changes the server name. Disconnect the VPN or ask IT. |
| "tailnet did not come up in time" | A VPN or firewall blocks the tailnet. Try without VPN. |
| "Login rejected" | Wrong username or password. |
| "Enter the password once to enroll a new TAK certificate" | The certificate was missing or expired and no saved password exists: type the password and press Connect. |
| "port … is in use on this computer" (log only) | Another program uses that port; video uses its own forward instead. Harmless. |

## Administrators

Members of the admin group see four more tabs while connected:

- **Users** — list, create, enable/disable users, set their channels, reset
  passwords. Enabling a user whose device was wiped shows a warning.
- **Missions** — list, create, delete missions; set their channels, member
  roles, remove content.
- **Devices** — all devices with their user and last contact; filter by
  username. **Mark compromised** wipes a device at its next connection (see
  below); **Unmark** undoes it, **Remove from list** forgets the record.
- **Channels** — create and delete channels and set their members.

## Remote wipe

When an administrator marks this TAKX install as compromised, the next
connection (or immediately, if connected):

1. confirms to the server, which then disables the user, revokes the
   certificate and cuts the tunnel;
2. removes the TAK Onboard login (saved password), the tunnel identity, the
   TAK Server entry and its certificate files;
3. deletes TAKX's TAK data: markers and drawings, media, data packages,
   mission sync data, attachments, contacts. **Maps, imagery and layers are
   kept**;
4. shows "This install was wiped" instead of the plugin's tabs.

To use the install again: an administrator enables the account again and
removes the device's wipe record (**Devices** tab: **Unmark** or **Remove
from list**; otherwise the device is wiped again at its next connection).
Then press **Set up again** (or restart TAKX) and log in as on a new
install.

## Removing the plugin

Disconnect, close TAKX, delete the jar from the `plugins` folder. The plugin's
own folder (`TAKOnboard` in TAKX's program data folder) can be deleted too.

## Miscellaneous

### Running a second TAKX instance (testing)

TAKX allows one running copy per user account: a second launch only brings
the first window forward. A second, independent instance needs its own data
folder, lock folder and temporary folder. TAKX unpacks its native libraries
into the temporary folder at every start, and overwriting the files a running
TAKX uses crashes it. Linux example:

```
mkdir -p ~/takx2/locks ~/takx2/tmp
TMPDIR=$HOME/takx2/tmp /opt/TAKX/TAKX \
  -J-Dprojectdata.dir=$HOME/takx2 \
  -J-Dinstall4j.lockFileDir=$HOME/takx2/locks \
  -J-Djava.io.tmpdir=$HOME/takx2/tmp
```

The second instance behaves like a fresh install: its own projects, server
list, device ID, callsign and TAK Onboard login. Both instances write to the
same log file in the TAKX install folder.

Limits with TAK Onboard:

- Only one instance can be connected at a time. The tunnel forwards use the
  server's port numbers on this computer (for example 8089, 8446, 8443), so
  the second connection cannot open them.
- Turn off **Connect automatically when TAKX starts** in one of them.
- TAKX's own local ports (4242, 8087) are also shared; the second instance
  loses local network contacts, nothing else.

Possible later: give each connection free local ports, so that two instances
(or two servers with different port numbers) can be connected at the same
time. TAKX has a single global enrollment port setting, so the plugin would
set it just before each enrollment. Two servers inside one TAKX would need
one tunnel per server and a different Connect panel.
