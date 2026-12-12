package com.atakmap.android.takonboard.plugin;

import android.util.Log;

import com.atakmap.comms.CommsMapComponent;
import com.atakmap.comms.NetConnectString;
import com.atakmap.coremap.cot.event.CotDetail;
import com.atakmap.coremap.cot.event.CotEvent;
import com.atakmap.coremap.cot.event.CotPoint;
import com.atakmap.coremap.maps.time.CoordinatedTime;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.SecureRandom;

import javax.net.ssl.HttpsURLConnection;

/**
 * Talks to the TAK Onboard server plugin on the TAK Server.
 *
 * A request goes out as CoT over our TAK stream, because that is the only
 * channel where the server learns who is asking (TAK attaches the sender's
 * authenticated identity and groups). The answer is fetched over the REST
 * API with the request's random id (see the server's ResultStore): answers
 * never travel as CoT, so they are neither archived nor visible to others.
 *
 * Blocking: call {@link #request} off the main thread.
 */
final class AdminClient {

    private static final String TAG = "TakOnboard";

    /** CoT type and destination the server plugin listens for. */
    private static final String TYPE_REQUEST = "t-x-takonboard-req";
    /** Device -> server: wipe confirmed (compromised device). */
    private static final String TYPE_ACK = "t-x-takonboard-ack";
    private static final String SERVER_UID = "takonboard-server";

    /** REST path of the server plugin (its class name is its plugin name). */
    private static final String PLUGIN_PATH =
            "/Marti/api/plugins/tak.server.plugins.takonboard.TakOnboardPlugin/submit";

    /** Result polling: every POLL_MS, give up after TIMEOUT_MS. */
    private static final long POLL_MS = 400;
    private static final long TIMEOUT_MS = 15_000;
    private static final int HTTP_TIMEOUT_MS = 10_000;

    private static final SecureRandom RANDOM = new SecureRandom();

    private final String host;
    private final int apiPort;
    private final int takPort;
    private final String connectString;

    /**
     * @param host     server name ATAK uses (our loopback name)
     * @param apiPort  local TAK API port
     * @param takPort  TAK streaming port (stream + client certificate key)
     */
    AdminClient(String host, int apiPort, int takPort) {
        this.host = host;
        this.apiPort = apiPort;
        this.takPort = takPort;
        this.connectString = new NetConnectString("ssl", host, takPort)
                .toString();
    }

    /**
     * Send one request and wait for its result.
     *
     * @param op     operation name, e.g. "whoami"
     * @param params operation parameters (never secrets: CoT may be archived)
     * @return the server's JSON answer
     */
    JSONObject request(String op, JSONObject params) throws Exception {
        final String reqId = newReqId();
        send(op, reqId, params == null ? new JSONObject() : params);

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

    /**
     * Wipe status of this device: "none", "wipe" (marked compromised) or
     * "acked" (server got our wipe confirmation). Plain REST answer from
     * the server plugin, over ATAK's mTLS connection to our own TAK server:
     * the only thing a wipe is ever based on.
     */
    String wipeStatus(String deviceUid) throws Exception {
        final JSONObject r = new JSONObject(get("?op=status&uid="
                + java.net.URLEncoder.encode(deviceUid, "UTF-8")));
        return r.optString("wipe", "none");
    }

    /** Tell the server this device is wiping now. */
    void sendWipeAck() {
        final CotEvent e = baseEvent("takonboard-ack-" + newReqId(),
                TYPE_ACK);
        CommsMapComponent.getInstance()
                .sendCoTToServersOnly(connectString, e);
        Log.w(TAG, "wipe confirmation sent");
    }

    /** CoT addressed only to the server plugin (see send()). */
    private static CotEvent baseEvent(String uid, String type) {
        final CoordinatedTime now = new CoordinatedTime();
        final CotEvent e = new CotEvent();
        e.setUID(uid);
        e.setType(type);
        e.setHow("h-g-i-g-o");
        e.setTime(now);
        e.setStart(now);
        e.setStale(now.addMinutes(2));
        e.setPoint(CotPoint.ZERO);
        final CotDetail detail = new CotDetail("detail");
        final CotDetail marti = new CotDetail("marti");
        final CotDetail dest = new CotDetail("dest");
        dest.setAttribute("uid", SERVER_UID);
        marti.addChild(dest);
        detail.addChild(marti);
        e.setDetail(detail);
        return e;
    }

    /** The request CoT, sent only to our TAK server stream. */
    private void send(String op, String reqId, JSONObject params) {
        final CoordinatedTime now = new CoordinatedTime();
        final CotEvent e = new CotEvent();
        e.setUID("takonboard-req-" + reqId);
        e.setType(TYPE_REQUEST);
        e.setHow("h-g-i-g-o");
        e.setTime(now);
        e.setStart(now);
        e.setStale(now.addMinutes(2));
        e.setPoint(CotPoint.ZERO);

        final CotDetail detail = new CotDetail("detail");
        // Address it to a uid no client has: TAK then delivers it to no
        // other device, only plugins see it.
        final CotDetail marti = new CotDetail("marti");
        final CotDetail dest = new CotDetail("dest");
        dest.setAttribute("uid", SERVER_UID);
        marti.addChild(dest);
        detail.addChild(marti);

        final CotDetail ours = new CotDetail("__takonboard");
        ours.setAttribute("op", op);
        ours.setAttribute("reqId", reqId);
        ours.setInnerText(params.toString());
        detail.addChild(ours);
        e.setDetail(detail);

        // Only to our TAK server stream: a broadcast would also go out on
        // the local network (mesh SA). Not dispatchToConnectString: that
        // one only sends to direct TCP/UDP endpoints and silently drops
        // anything addressed to a server stream.
        CommsMapComponent.getInstance()
                .sendCoTToServersOnly(connectString, e);
        Log.d(TAG, "admin request " + op);
    }

    /** GET on the server plugin's REST route, with ATAK's client cert. */
    private String get(String query) throws Exception {
        final HttpsURLConnection c = (HttpsURLConnection) new URL("https://"
                + host + ":" + apiPort + PLUGIN_PATH + query).openConnection();
        c.setSSLSocketFactory(
                ProfileFetcher.sslContext(host, takPort).getSocketFactory());
        // Same as ProfileFetcher: the TAK server cert is for "takserver",
        // trust is anchored on the TAK CA from enrollment.
        c.setHostnameVerifier((h, s) -> true);
        c.setConnectTimeout(HTTP_TIMEOUT_MS);
        c.setReadTimeout(HTTP_TIMEOUT_MS);
        // Required: TAK's plugin REST route (PluginDataApi) answers 500
        // "error retrieving data from plugin" when the request carries no
        // Accept header, and Android's HttpURLConnection sends none.
        c.setRequestProperty("Accept", "application/json");
        try {
            final int code = c.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                // Keep the start of TAK's error body: it usually says why.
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

    private static String readAll(InputStream in) throws Exception {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0)
            out.write(buf, 0, n);
        return out.toString("UTF-8");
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
