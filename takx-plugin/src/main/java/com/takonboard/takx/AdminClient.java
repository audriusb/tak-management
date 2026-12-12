package com.takonboard.takx;

import com.atakmap.commoncommo.CoTSendMethod;

import gov.tak.api.comms.commo.ICommonCommoManager;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.function.Supplier;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;

/**
 * Talks to the TAK Onboard server plugin (TAKX counterpart of the Android
 * AdminClient; same protocol, see ~/dev/takonboard-server-plugin).
 *
 * A request goes out as CoT over our TAK stream: that is the only channel
 * where the server learns who is asking (TAK attaches the sender's
 * authenticated identity and groups). The answer is fetched over the REST
 * API with the request's random id, so answers (e.g. generated passwords)
 * never travel as CoT.
 *
 * Blocking: call {@link #request} off the Swing thread.
 */
final class AdminClient {

    private static final String TAG = "TakOnboard";

    static final String TYPE_REQUEST = "t-x-takonboard-req";
    static final String TYPE_ACK = "t-x-takonboard-ack";
    static final String TYPE_WIPE = "t-x-takonboard-wipe";
    private static final String SERVER_UID = "takonboard-server";

    private static final String PLUGIN_PATH =
            "/Marti/api/plugins/tak.server.plugins.takonboard.TakOnboardPlugin/submit";

    private static final long POLL_MS = 400;
    private static final long TIMEOUT_MS = 15_000;
    private static final int HTTP_TIMEOUT_MS = 10_000;

    private static final SecureRandom RANDOM = new SecureRandom();

    private final ICommonCommoManager commo;
    private final String host;
    private final int apiPort;
    /** TAKX's SSL context for our TAK connection (client cert + TAK CA). */
    private final Supplier<SSLContext> ssl;

    AdminClient(ICommonCommoManager commo, String host, int apiPort,
            Supplier<SSLContext> ssl) {
        this.commo = commo;
        this.host = host;
        this.apiPort = apiPort;
        this.ssl = ssl;
    }

    /** One request; returns the server's JSON answer. */
    JSONObject request(String op, JSONObject params) throws Exception {
        final String reqId = newReqId();
        final String json = (params == null ? new JSONObject() : params)
                .toString();
        send(cot("takonboard-req-" + reqId, TYPE_REQUEST,
                "<__takonboard op=\"" + xml(op) + "\" reqId=\"" + reqId
                        + "\">" + xml(json) + "</__takonboard>"));
        Log.d(TAG, "admin request " + op);
        final long deadline = System.currentTimeMillis() + TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(POLL_MS);
            final JSONObject r = new JSONObject(get("?reqId=" + reqId));
            if (!r.optBoolean("pending", false))
                return r;
        }
        throw new IllegalStateException("no answer from the TAK server ("
                + op + ")");
    }

    /** "none", "wipe" or "acked" for this install's device uid. */
    String wipeStatus(String deviceUid) throws Exception {
        final JSONObject r = new JSONObject(get("?op=status&uid="
                + URLEncoder.encode(deviceUid, StandardCharsets.UTF_8)));
        return r.optString("wipe", "none");
    }

    /** Tell the server this install is wiping now. */
    void sendWipeAck() throws Exception {
        send(cot("takonboard-ack-" + newReqId(), TYPE_ACK, ""));
        Log.w(TAG, "wipe confirmation sent");
    }

    /**
     * To TAK servers only (never the local network mesh). The marti dest
     * is a uid no client has: TAK delivers it to no device, only plugins
     * see it.
     */
    private void send(String xml) throws Exception {
        commo.broadcastCoT(xml, CoTSendMethod.TAK_SERVER);
    }

    private static String cot(String uid, String type, String extra) {
        final Instant now = Instant.now();
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<event version=\"2.0\" uid=\"" + uid + "\" type=\"" + type
                + "\" how=\"h-g-i-g-o\" time=\"" + now + "\" start=\"" + now
                + "\" stale=\"" + now.plusSeconds(120) + "\">"
                + "<point lat=\"0\" lon=\"0\" hae=\"0\" ce=\"9999999\""
                + " le=\"9999999\"/>"
                + "<detail><marti><dest uid=\"" + SERVER_UID + "\"/></marti>"
                + extra + "</detail></event>";
    }

    private static String xml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;")
                .replace(">", "&gt;").replace("\"", "&quot;");
    }

    /** GET on the server plugin's REST route, with TAKX's client cert. */
    private String get(String query) throws Exception {
        final HttpsURLConnection c = (HttpsURLConnection) new URL("https://"
                + host + ":" + apiPort + PLUGIN_PATH + query).openConnection();
        c.setSSLSocketFactory(ssl.get().getSocketFactory());
        // The TAK server certificate is issued for "takserver", not for
        // our loopback name; trust is anchored on the TAK CA from
        // enrollment (TAKX's SSL context), so the name check is skipped.
        c.setHostnameVerifier((h, s) -> true);
        c.setConnectTimeout(HTTP_TIMEOUT_MS);
        c.setReadTimeout(HTTP_TIMEOUT_MS);
        // TAK's plugin route answers 500 without an Accept header.
        c.setRequestProperty("Accept", "application/json");
        try {
            final int code = c.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                String why = "";
                try (InputStream err = c.getErrorStream()) {
                    if (err != null)
                        why = readAll(err);
                } catch (Exception ignored) {
                }
                throw new IllegalStateException("HTTP " + code + " "
                        + why.substring(0, Math.min(300, why.length())));
            }
            try (InputStream in = c.getInputStream()) {
                return readAll(in);
            }
        } finally {
            c.disconnect();
        }
    }

    static String readAll(InputStream in) throws Exception {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        in.transferTo(out);
        return out.toString(StandardCharsets.UTF_8);
    }

    /** 128 random bits as 32 hex chars (the server checks this format). */
    private static String newReqId() {
        final byte[] b = new byte[16];
        RANDOM.nextBytes(b);
        final StringBuilder s = new StringBuilder(32);
        for (byte x : b)
            s.append(String.format("%02x", x));
        return s.toString();
    }
}
