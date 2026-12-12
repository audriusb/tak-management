package com.atakmap.android.takonboard.plugin;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Log;

import com.atakmap.android.importexport.ImportExportMapComponent;
import com.atakmap.android.ipc.AtakBroadcast;
import com.atakmap.android.maps.MapView;
import com.atakmap.coremap.filesystem.FileSystemUtils;
import com.atakmap.net.AtakAuthenticationCredentials;
import com.atakmap.net.AtakAuthenticationDatabase;
import com.atakmap.net.AtakCertificateDatabase;
import com.atakmap.net.AtakCertificateDatabaseIFace;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

/**
 * Fetches TAK Onboard's own device profile from the TAK Server and applies
 * it.
 *
 * TAK Server device profiles of type "Tool" are never pushed on enrollment
 * or connect; a client only gets them by asking for the tool name:
 * GET /Marti/api/device/profile/tool/{tool}. Plain ATAK never asks for
 * "takonboard", so whatever the server admin puts into that profile reaches
 * TAK Onboard users only (still limited by the profile's groups). Used for
 * map sources whose URLs go through our tunnel (vpn name), which would be
 * useless to devices on the Tailscale app.
 *
 * The response is a zip like a data package (fileN/&lt;name&gt; + MANIFEST).
 * Map source XMLs are written straight into ATAK's map source folder and a
 * layer rescan is triggered: no dialogs, an updated source simply replaces
 * the old one. Anything else is handed to ATAK's normal import.
 *
 * Nothing is removed on disconnect (by design: the maps stay, already viewed
 * tiles stay cached and usable offline).
 *
 * Only changes are fetched: the server filters by "updated since"
 * (syncSecago), counted from our last successful fetch.
 */
final class ProfileFetcher {

    private static final String TAG = "TakOnboard";

    /** Tool name of our device profile on the TAK Server. */
    static final String TOOL = "takonboard";

    /** ATAK's layer scanner trigger (ScanLayersService). */
    private static final String SCAN_LAYERS =
            "com.atakmap.android.layers.SCAN_LAYERS_START";

    /** Where ATAK picks up online map sources. */
    private static final String MAPSOURCES = "imagery/mobile/mapsources";

    /** ATAK's default keystore password, used when none is stored. */
    private static final String DEFAULT_PASSWORD = "atakatak";

    private static final String STORE = "takonboard_profile";
    private static final String KEY_LAST_SYNC = "last_sync_ms";

    private static final int TIMEOUT_MS = 20_000;

    private ProfileFetcher() {
    }

    /**
     * Fetch and apply the profile. Blocking network call: run off the main
     * thread. Failures are logged and otherwise ignored; the TAK connection
     * does not depend on this.
     *
     * @param host      the server name ATAK uses (our loopback name)
     * @param apiPort   local port of the TAK API (forwarded)
     * @param takPort   TAK streaming port (the client cert is stored under it)
     */
    static void fetchAndApply(Context atakContext, String host, int apiPort,
            int takPort) {
        try {
            final SharedPreferences store = atakContext
                    .getSharedPreferences(STORE, Context.MODE_PRIVATE);
            // Always the full profile (a few KB), never "changes since":
            // files the device lost (wipe, Clear Content) or files of a
            // group the user was added to later would otherwise never come.
            // The last-sync time is only kept for the log.
            final long last = 0L;
            final long now = System.currentTimeMillis();

            final byte[] zip = fetch(host, apiPort, takPort, last, now);
            if (zip != null)
                apply(atakContext, zip);
            // 204 (nothing new) counts as success too.
            store.edit().putLong(KEY_LAST_SYNC, now).apply();
        } catch (Exception e) {
            Log.w(TAG, "device profile fetch failed: " + e);
        }
    }

    /** GET the tool profile; null when there is nothing (new) for us. */
    private static byte[] fetch(String host, int apiPort, int takPort,
            long lastSyncMs, long nowMs) throws Exception {
        final String uid = MapView.getDeviceUid();
        final StringBuilder url = new StringBuilder("https://").append(host)
                .append(':').append(apiPort)
                .append("/Marti/api/device/profile/tool/").append(TOOL)
                .append("?clientUid=")
                .append(URLEncoder.encode(uid == null ? "" : uid, "UTF-8"));
        if (lastSyncMs > 0) {
            // Seconds since the last sync; +60 s overlap against clock skew
            // between device and server.
            final long secs = (nowMs - lastSyncMs) / 1000 + 60;
            url.append("&syncSecago=").append(secs);
        }

        final HttpsURLConnection c = (HttpsURLConnection) new URL(
                url.toString()).openConnection();
        c.setSSLSocketFactory(sslContext(host, takPort).getSocketFactory());
        // The TAK server's certificate is issued by the TAK CA for its own
        // name ("takserver"), not for our loopback name. Trust is anchored
        // on the TAK CA from enrollment only (trust manager above), the
        // same as ATAK's own API calls, so skip the hostname check.
        c.setHostnameVerifier((h, s) -> true);
        c.setConnectTimeout(TIMEOUT_MS);
        c.setReadTimeout(TIMEOUT_MS);
        try {
            final int code = c.getResponseCode();
            if (code == HttpURLConnection.HTTP_NO_CONTENT) {
                Log.d(TAG, "device profile: nothing new");
                return null;
            }
            if (code != HttpURLConnection.HTTP_OK)
                throw new IllegalStateException("HTTP " + code);
            try (InputStream in = c.getInputStream()) {
                final ByteArrayOutputStream out = new ByteArrayOutputStream();
                final byte[] buf = new byte[16 * 1024];
                int n;
                while ((n = in.read(buf)) > 0)
                    out.write(buf, 0, n);
                Log.d(TAG, "device profile: " + out.size() + " bytes");
                return out.toByteArray();
            }
        } finally {
            c.disconnect();
        }
    }

    /**
     * TLS with ATAK's enrolled client certificate and the TAK CA trust store
     * for this server, both from ATAK's certificate database.
     */
    static SSLContext sslContext(String host, int takPort)
            throws Exception {
        final byte[] client = AtakCertificateDatabase
                .getCertificateForServerAndPort(
                        AtakCertificateDatabaseIFace.TYPE_CLIENT_CERTIFICATE,
                        host, takPort);
        final byte[] trust = AtakCertificateDatabase
                .getCertificateForServerAndPort(
                        AtakCertificateDatabaseIFace.TYPE_TRUST_STORE_CA,
                        host, takPort);
        if (client == null || trust == null)
            throw new IllegalStateException("no enrolled certificates for "
                    + host);

        final KeyStore ks = KeyStore.getInstance("PKCS12");
        final char[] clientPw = password(
                AtakAuthenticationCredentials.TYPE_clientPassword, host);
        ks.load(new ByteArrayInputStream(client), clientPw);
        final KeyManagerFactory kmf = KeyManagerFactory
                .getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, clientPw);

        final KeyStore ts = KeyStore.getInstance("PKCS12");
        ts.load(new ByteArrayInputStream(trust), password(
                AtakAuthenticationCredentials.TYPE_caPassword, host));
        final TrustManagerFactory tmf = TrustManagerFactory
                .getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ts);

        final SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), tmf.getTrustManagers(), null);
        return ctx;
    }

    /** Keystore password ATAK saved at enrollment, or its default. */
    private static char[] password(String type, String host) {
        try {
            final AtakAuthenticationCredentials cred = AtakAuthenticationDatabase
                    .getCredentials(type, host);
            if (cred != null && cred.password != null
                    && !cred.password.isEmpty())
                return cred.password.toCharArray();
        } catch (Exception e) {
            // fall through to the default
        }
        return DEFAULT_PASSWORD.toCharArray();
    }

    /** Unpack the profile zip and hand each file to the right place. */
    private static void apply(Context atakContext, byte[] zip)
            throws Exception {
        final File mapSources = FileSystemUtils.getItem(MAPSOURCES);
        //noinspection ResultOfMethodCallIgnored
        mapSources.mkdirs();
        final File other = new File(atakContext.getCacheDir(),
                "takonboard-profile");
        //noinspection ResultOfMethodCallIgnored
        other.mkdirs();

        int maps = 0;
        try (ZipInputStream z = new ZipInputStream(
                new ByteArrayInputStream(zip))) {
            ZipEntry e;
            while ((e = z.getNextEntry()) != null) {
                if (e.isDirectory() || e.getName().startsWith("MANIFEST/"))
                    continue;
                // Entries are "fileN/<name>": keep only the file name, and
                // never let a name climb out of the target folder.
                final String name = new File(e.getName()).getName();
                if (name.isEmpty() || name.startsWith("."))
                    continue;
                final byte[] data = readAll(z);
                if (isMapSource(name, data)) {
                    write(new File(mapSources, name), data);
                    maps++;
                } else {
                    final File f = new File(other, name);
                    write(f, data);
                    importWithAtak(f);
                }
            }
        }
        if (maps > 0) {
            Log.d(TAG, "device profile: " + maps + " map sources");
            final Intent scan = new Intent(SCAN_LAYERS);
            AtakBroadcast.getInstance().sendBroadcast(scan);
        }
    }

    /** An ATAK online map source definition (custom*MapSource XML). */
    private static boolean isMapSource(String name, byte[] data) {
        if (!name.toLowerCase().endsWith(".xml"))
            return false;
        final String head = new String(data, 0, Math.min(data.length, 512),
                StandardCharsets.UTF_8);
        return head.contains("<customMapSource")
                || head.contains("<customWmsMapSource")
                || head.contains("<customMultiLayerMapSource");
    }

    /** Hand a file to ATAK's import (same as the user importing it). */
    private static void importWithAtak(File f) {
        final Intent i = new Intent(
                ImportExportMapComponent.USER_HANDLE_IMPORT_FILE_ACTION);
        i.putExtra("filepath", f.getAbsolutePath());
        i.putExtra("promptOnMultipleMatch", false);
        AtakBroadcast.getInstance().sendBroadcast(i);
        Log.d(TAG, "device profile: importing " + f.getName());
    }

    private static byte[] readAll(InputStream in) throws Exception {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final byte[] buf = new byte[16 * 1024];
        int n;
        while ((n = in.read(buf)) > 0)
            out.write(buf, 0, n);
        return out.toByteArray();
    }

    private static void write(File f, byte[] data) throws Exception {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(data);
        }
    }
}
