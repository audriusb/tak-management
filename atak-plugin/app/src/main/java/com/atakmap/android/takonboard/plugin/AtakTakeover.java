package com.atakmap.android.takonboard.plugin;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.preference.PreferenceManager;
import android.util.Log;
import android.widget.Toast;

import com.atakmap.comms.CommsMapComponent;
import com.atakmap.comms.CotService;
import com.atakmap.comms.CotServiceRemote;
import com.atakmap.comms.TAKServer;
import com.atakmap.comms.TAKServerListener;

import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Everything TAK Onboard changes in ATAK while connected, and how it is put
 * back.
 *
 * While connected the plugin owns ATAK's TAK connection:
 *
 *  - Ports: ATAK's global port settings are set to what the server uses
 *    (API, certificate enrollment), and ATAK's own local file-sharing
 *    servers are moved off any port we forward (they listen on 0.0.0.0, so
 *    they would block our loopback forward on the same port).
 *  - Servers: our TAK server entry is the only enabled one. Every other
 *    enabled entry is switched off, and switched off again if it gets
 *    enabled while we are connected.
 *
 * On disconnect everything goes back as it was: each port setting gets its
 * original value (or is removed again if the user never had one), every
 * entry we switched off is switched on again, and our own entry is switched
 * off. Entries the user deleted in the meantime are simply skipped.
 *
 * The originals are written to a private prefs file (commit, before ATAK's
 * values change), so a crash or kill while connected is undone the next
 * time the plugin starts. Values are only backed up once per session: a
 * reconnect while connected must not "back up" our own values.
 */
final class AtakTakeover {

    private static final String TAG = "TakOnboard";

    // ATAK's port preferences (all stored as strings).
    /** TAK Server REST API port (Data Sync, channels, packages, ...). */
    static final String PREF_API_PORT = "apiSecureServerPort";
    /** TAK Server certificate enrollment port. */
    static final String PREF_ENROLL_PORT = "apiCertEnrollmentPort";
    /** ATAK's local HTTPS file-sharing server (device-to-device). */
    private static final String PREF_FILESHARE_SECURE =
            "filesharingSecureWebServerPort";
    /** ATAK's local HTTP file-sharing server. */
    private static final String PREF_FILESHARE_PLAIN =
            "filesharingWebServerPort";

    // ATAK's defaults for the above.
    static final int DEFAULT_API_PORT = 8443;
    static final int DEFAULT_ENROLL_PORT = 8446;
    private static final int DEFAULT_FILESHARE_SECURE = 8443;
    private static final int DEFAULT_FILESHARE_PLAIN = 8080;

    /** First port tried when moving a file-sharing server out of the way. */
    private static final int MOVED_PORT_BASE = 18443;

    // Our backup store.
    private static final String STORE = "takonboard_takeover";
    /** Prefix for "original value of ATAK preference X". */
    private static final String KEY_PREF = "pref.";
    /** Marker for "ATAK had no value": restore = remove the key again. */
    private static final String ABSENT = "\u0000absent";
    /** Prefix of a saved original that was a boolean (restored as one). */
    private static final String BOOL = "\u0000bool:";

    /**
     * ATAK only downloads the server's "on connection" device profiles
     * (e.g. default_settings) when this is on; ATAK's default is off.
     */
    private static final String PREF_PROFILE_ON_CONNECT =
            "deviceProfileEnableOnConnect";
    /** Connect strings of the entries we switched off. */
    private static final String KEY_STREAMS = "streams_disabled";
    /** Connect string of our own entry, switched off on restore. */
    private static final String KEY_OWN = "own_stream";

    // Store of the earlier FileShareMover (previous plugin version), so an
    // update installed while connected still restores the user's port.
    private static final String LEGACY_STORE = "takonboard_fileshare";
    private static final String LEGACY_KEY = "original_port";

    private final Context atakContext;
    private final SharedPreferences atak;
    private final SharedPreferences store;
    private final Handler main = new Handler(Looper.getMainLooper());

    /** Our connect string while we hold the server list, else null. */
    private volatile String ownStream;

    /** Keeps other entries off while connected (see holdStreams). */
    private final CotServiceRemote.OutputsChangedListener guard =
            new CotServiceRemote.OutputsChangedListener() {
                @Override
                public void onCotOutputUpdated(Bundle b) {
                    final String own = ownStream;
                    if (own == null || b == null)
                        return;
                    final String cs = b.getString(TAKServer.CONNECT_STRING_KEY);
                    if (cs == null || cs.equals(own)
                            || !b.getBoolean(TAKServer.ENABLED_KEY, true))
                        return;
                    // Someone enabled another server while we are
                    // connected: switch it off again (remembered, so it
                    // comes back on after disconnect).
                    main.post(() -> {
                        if (ownStream == null)
                            return;
                        if (disableStream(cs))
                            Toast.makeText(atakContext,
                                    "TAK Onboard is connected: other TAK"
                                            + " servers stay off until you"
                                            + " disconnect",
                                    Toast.LENGTH_LONG).show();
                    });
                }

                @Override
                public void onCotOutputRemoved(Bundle b) {
                    // Nothing to do; a removed entry is skipped on restore.
                }
            };

    /** @param atakContext ATAK's own (MapView) context */
    AtakTakeover(Context atakContext) {
        this.atakContext = atakContext;
        this.atak = PreferenceManager.getDefaultSharedPreferences(atakContext);
        this.store = atakContext.getSharedPreferences(STORE,
                Context.MODE_PRIVATE);
    }

    // ------------------------------------------------------------------
    // Ports
    // ------------------------------------------------------------------

    /**
     * Point ATAK's port settings at the server's ports and move ATAK's own
     * file-sharing servers off every TCP port we are about to forward.
     *
     * @param apiPort      TAK Server API port (local = server side)
     * @param enrollPort   enrollment port (local = server side)
     * @param forwarded    every TCP port that will get a loopback forward
     * @return true if a file-sharing server was moved: ATAK restarts it
     *         asynchronously, so its old port frees up only shortly after
     */
    boolean applyPorts(int apiPort, int enrollPort,
            Collection<Integer> forwarded) {
        setPort(PREF_API_PORT, apiPort, DEFAULT_API_PORT);
        setPort(PREF_ENROLL_PORT, enrollPort, DEFAULT_ENROLL_PORT);

        // Ports the file-sharing servers must not use: all forwards, plus
        // each other's port (both moving onto the same port would clash).
        final Set<Integer> taken = new HashSet<>(forwarded);
        boolean moved = false;
        moved |= moveOff(PREF_FILESHARE_SECURE, DEFAULT_FILESHARE_SECURE,
                taken);
        moved |= moveOff(PREF_FILESHARE_PLAIN, DEFAULT_FILESHARE_PLAIN,
                taken);
        return moved;
    }

    /**
     * Move one file-sharing server to a free port if its current port is
     * in {@code taken}. Its final port is added to {@code taken} either way.
     */
    private boolean moveOff(String key, int def, Set<Integer> taken) {
        final int current = readPort(key, def);
        if (!taken.contains(current)) {
            taken.add(current);
            return false; // no collision: leave the user's setting alone
        }
        int target = MOVED_PORT_BASE;
        while (taken.contains(target))
            target++;
        taken.add(target);
        setPort(key, target, def);
        Log.d(TAG, "ATAK " + key + " moved " + current + " -> " + target
                + " (frees the port for a forward)");
        return true;
    }

    /** Set an ATAK port preference, backing up the original first. */
    private void setPort(String key, int port, int def) {
        if (readPort(key, def) == port)
            return; // already right: nothing to change, nothing to back up
        backupPref(key);
        // ATAK stores its port preferences as strings.
        atak.edit().putString(key, String.valueOf(port)).apply();
        Log.d(TAG, "ATAK " + key + " = " + port);
    }

    /**
     * Let ATAK fetch the server's on-connection device profiles while we
     * are connected (restored with everything else on disconnect). Must be
     * set before ATAK's TAK connection comes up: ATAK checks it then.
     */
    void enableConnectionProfiles() {
        backupPref(PREF_PROFILE_ON_CONNECT);
        atak.edit().putBoolean(PREF_PROFILE_ON_CONNECT, true).apply();
        Log.d(TAG, "ATAK " + PREF_PROFILE_ON_CONNECT + " = true");
    }

    /**
     * Remember ATAK's value of {@code key} before we change it. Only the
     * first time per session, so the value saved is always the user's.
     */
    private void backupPref(String key) {
        final String k = KEY_PREF + key;
        if (store.contains(k))
            return;
        final Object v = atak.getAll().get(key);
        // commit(): the original is on disk before ATAK's value changes.
        store.edit().putString(k, v == null ? ABSENT
                : v instanceof Boolean ? BOOL + v : String.valueOf(v))
                .commit();
    }

    /** ATAK's port preference as ATAK reads it (string, default if bad). */
    private int readPort(String key, int def) {
        try {
            final int p = Integer.parseInt(
                    atak.getString(key, String.valueOf(def)));
            return p > 0 ? p : def;
        } catch (Exception e) {
            // Not a parsable string (or not a string at all): ATAK falls
            // back to its default in that case, so do we.
            return def;
        }
    }

    // ------------------------------------------------------------------
    // Server list
    // ------------------------------------------------------------------

    /**
     * Make our entry the only enabled TAK server: switch off every other
     * enabled entry (remembered for restore) and keep them off until
     * {@link #restore()}. Main thread. Our own entry is enabled by
     * AtakServerSetup.
     */
    void holdStreams(String ownConnectString) {
        store.edit().putString(KEY_OWN, ownConnectString).commit();
        if (ownStream == null)
            CommsMapComponent.getInstance()
                    .addOutputsChangedListener(guard);
        ownStream = ownConnectString;

        for (TAKServer s : servers()) {
            final String cs = s.getConnectString();
            if (cs != null && !cs.equals(ownConnectString) && s.isEnabled())
                disableStream(cs);
        }
    }

    /**
     * Switch off one entry, recording it for restore. Main thread.
     *
     * @return true if it was enabled and is now off
     */
    private boolean disableStream(String connectString) {
        final TAKServer s = findServer(connectString);
        if (s == null || !s.isEnabled())
            return false;
        // Record first (commit): a crash right after must still restore it.
        final Set<String> off = new HashSet<>(
                store.getStringSet(KEY_STREAMS, new HashSet<>()));
        off.add(connectString);
        store.edit().putStringSet(KEY_STREAMS, off).commit();
        setEnabled(s, false);
        Log.d(TAG, "TAK server " + connectString + " switched off");
        return true;
    }

    /**
     * Update an entry's enabled flag the way ATAK's own server list does:
     * addStreaming with the entry's full settings, which updates it in
     * place (and connects or disconnects it).
     */
    private static void setEnabled(TAKServer s, boolean enabled) {
        final TAKServer copy = new TAKServer(s);
        copy.setEnabled(enabled);
        final CotService cot = CommsMapComponent.getInstance().getCotService();
        cot.addStreaming(copy);
    }

    /**
     * ATAK's TAK server entries; empty (never null) when the list is not up
     * yet or holds no entries (ATAK returns null then, e.g. on a fresh
     * install).
     */
    private static TAKServer[] servers() {
        final TAKServerListener l = TAKServerListener.getInstance();
        final TAKServer[] s = l == null ? null : l.getServers();
        return s == null ? new TAKServer[0] : s;
    }

    private static TAKServer findServer(String connectString) {
        for (TAKServer s : servers())
            if (connectString.equals(s.getConnectString()))
                return s;
        return null;
    }

    // ------------------------------------------------------------------
    // Restore
    // ------------------------------------------------------------------

    /**
     * Put everything back: ports, other servers on, our entry off. Safe to
     * call any time (also with nothing to restore). Call after the tailnet
     * forwards are closed, so the file-sharing servers can bind their
     * ports again. The server list part runs on the main thread.
     */
    void restore() {
        restorePorts();
        main.post(this::restoreStreams);
    }

    private void restorePorts() {
        final SharedPreferences.Editor atakEdit = atak.edit();
        final SharedPreferences.Editor storeEdit = store.edit();
        boolean any = false;
        for (Map.Entry<String, ?> e : store.getAll().entrySet()) {
            if (!e.getKey().startsWith(KEY_PREF))
                continue;
            final String key = e.getKey().substring(KEY_PREF.length());
            final String original = String.valueOf(e.getValue());
            if (ABSENT.equals(original))
                atakEdit.remove(key);
            else if (original.startsWith(BOOL))
                // Put back with its own type: ATAK reads it as a boolean.
                atakEdit.putBoolean(key, Boolean.parseBoolean(
                        original.substring(BOOL.length())));
            else
                atakEdit.putString(key, original);
            storeEdit.remove(e.getKey());
            Log.d(TAG, "ATAK " + key + " restored"
                    + (ABSENT.equals(original) ? " (default)"
                            : " to " + original));
            any = true;
        }

        // Earlier plugin version's backup of the file-sharing port.
        final SharedPreferences legacy = atakContext
                .getSharedPreferences(LEGACY_STORE, Context.MODE_PRIVATE);
        final String old = legacy.getString(LEGACY_KEY, null);
        if (old != null) {
            atakEdit.putString(PREF_FILESHARE_SECURE, old);
            legacy.edit().remove(LEGACY_KEY).apply();
            any = true;
        }

        if (any) {
            atakEdit.apply();
            storeEdit.apply();
        }
    }

    /** Main thread. */
    private void restoreStreams() {
        if (ownStream != null) {
            CommsMapComponent.getInstance()
                    .removeOutputsChangedListener(guard);
            ownStream = null;
        }

        final TAKServerListener l = TAKServerListener.getInstance();
        if (l == null) {
            // ATAK's server list is not up yet (very early start): keep
            // the record, the next restore() call does it.
            Log.w(TAG, "TAK server list not available, restore postponed");
            return;
        }

        // Our entry off: without the tailnet it would only sit in a
        // reconnect loop. Entry, certificates, credentials are kept.
        final String own = store.getString(KEY_OWN, null);
        if (own != null) {
            final TAKServer s = findServer(own);
            if (s != null && s.isEnabled())
                setEnabled(s, false);
        }

        // Everything we switched off goes back on.
        for (String cs : store.getStringSet(KEY_STREAMS, new HashSet<>())) {
            final TAKServer s = findServer(cs);
            if (s == null) {
                Log.d(TAG, "TAK server " + cs + " no longer exists");
                continue;
            }
            if (!s.isEnabled())
                setEnabled(s, true);
            Log.d(TAG, "TAK server " + cs + " switched back on");
        }
        store.edit().remove(KEY_OWN).remove(KEY_STREAMS).apply();
    }
}
