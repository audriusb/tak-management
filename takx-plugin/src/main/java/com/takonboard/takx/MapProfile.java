package com.takonboard.takx;

import gov.takx.api.layer.ILayerService;
import gov.takx.api.layer.builder.OnlineImageryLayerBuilder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.swing.SwingUtilities;

/**
 * Map sources for TAKX from TAK Onboard's own device profile (TAKX
 * counterpart of the Android ProfileFetcher).
 *
 * The TAK Server "Tool" profile "takonboard" is fetched with
 * GET /Marti/api/device/profile/tool/takonboard (TAKX itself does not use
 * TAK device profiles at all). Its map source XMLs (MOBAC customMapSource,
 * the same files ATAK gets) are added as online imagery layers in TAKX
 * through the layer service; a source that is already there is replaced,
 * so a changed URL on the server takes effect. Other files in the profile
 * are ATAK-specific and skipped here.
 *
 * Like on ATAK, nothing is removed on disconnect: the layers stay, cached
 * tiles stay usable.
 */
final class MapProfile {

    private static final String TAG = "TakOnboard";
    private static final String TOOL = "takonboard";
    private static final int TIMEOUT_MS = 20_000;
    /** Layer names we create start with this (to find/replace them). */
    private static final String PREFIX = "takonboard-";
    private static final Pattern NAME = Pattern.compile(
            "<name>\\s*([^<]*?)\\s*</name>");

    private MapProfile() {
    }

    /**
     * Fetch and apply. Blocking network call: worker thread. Failures are
     * logged only; the TAK connection does not depend on this.
     */
    static void fetchAndApply(String host, int apiPort, SSLContext ssl,
            String deviceUid, ILayerService layers, File dataDir) {
        try {
            final byte[] zip = fetch(host, apiPort, ssl, deviceUid);
            if (zip == null) {
                Log.i(TAG, "device profile: nothing for us");
                return;
            }
            int n = 0;
            try (ZipInputStream z = new ZipInputStream(
                    new ByteArrayInputStream(zip))) {
                ZipEntry e;
                while ((e = z.getNextEntry()) != null) {
                    if (e.isDirectory() || e.getName().startsWith("MANIFEST/"))
                        continue;
                    final String file = new File(e.getName()).getName();
                    final String xml = new String(z.readAllBytes(),
                            StandardCharsets.UTF_8);
                    if (!xml.contains("<customMapSource")
                            && !xml.contains("<customWmsMapSource")
                            && !xml.contains("<customMultiLayerMapSource"))
                        continue;
                    if (addLayer(layers, file, xml, dataDir))
                        n++;
                }
            }
            Log.i(TAG, "device profile: " + n + " map sources");
        } catch (Exception e) {
            Log.w(TAG, "device profile fetch failed: " + e);
        }
    }

    /** Add (or replace) one map source as a TAKX layer. */
    private static boolean addLayer(ILayerService layers, String file,
            String xml, File dataDir) throws Exception {
        final Matcher m = NAME.matcher(xml);
        final String display = m.find() ? m.group(1) : file;
        final String name = PREFIX + file.replaceAll("\\.xml$", "")
                .replaceAll("[^A-Za-z0-9_.-]", "_");
        // Keep a copy (also what TAKX reads when it re-creates the layer).
        final File dir = new File(dataDir, "mapsources");
        dir.mkdirs();
        final File f = new File(dir, file.replaceAll("[^A-Za-z0-9_.-]", "_"));
        Files.writeString(f.toPath(), xml);
        final boolean[] ok = { false };
        // Layer changes belong on the Swing thread (the globe UI).
        SwingUtilities.invokeAndWait(() -> {
            try {
                if (layers.getLayer(name) != null)
                    layers.removeLayer(name);
                layers.addLayer(OnlineImageryLayerBuilder.builder()
                        .setConfigurationFile(f)
                        .setName(name)
                        .setDisplayName(display)
                        .setVisible(false) // listed; the user turns it on
                        .build());
                ok[0] = true;
            } catch (Exception ex) {
                Log.w(TAG, "map source " + file + " not added: " + ex);
            }
        });
        if (ok[0])
            Log.d(TAG, "map source " + display + " (" + name + ")");
        return ok[0];
    }

    /** GET the tool profile; null when there is nothing for us (204). */
    private static byte[] fetch(String host, int apiPort, SSLContext ssl,
            String uid) throws Exception {
        final URL url = new URL("https://" + host + ":" + apiPort
                + "/Marti/api/device/profile/tool/" + TOOL + "?clientUid="
                + URLEncoder.encode(uid == null ? "" : uid,
                        StandardCharsets.UTF_8));
        final HttpsURLConnection c = (HttpsURLConnection) url.openConnection();
        c.setSSLSocketFactory(ssl.getSocketFactory());
        // Server cert is for "takserver"; trust is the TAK CA (see
        // AdminClient.get).
        c.setHostnameVerifier((h, s) -> true);
        c.setConnectTimeout(TIMEOUT_MS);
        c.setReadTimeout(TIMEOUT_MS);
        try {
            final int code = c.getResponseCode();
            if (code == HttpURLConnection.HTTP_NO_CONTENT)
                return null;
            if (code != HttpURLConnection.HTTP_OK)
                throw new IllegalStateException("HTTP " + code);
            try (InputStream in = c.getInputStream()) {
                final ByteArrayOutputStream out = new ByteArrayOutputStream();
                in.transferTo(out);
                return out.toByteArray();
            }
        } finally {
            c.disconnect();
        }
    }
}
