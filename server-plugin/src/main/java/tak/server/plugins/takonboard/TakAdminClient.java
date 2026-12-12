package tak.server.plugins.takonboard;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.FileInputStream;
import java.io.InputStream;
import java.net.URL;
import java.security.KeyStore;
import java.security.cert.X509Certificate;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * TAK Server's own admin REST API, on localhost, with the webadmin client
 * certificate.
 *
 * The plugin API does not say which TAK user sent a message, only the
 * device (clientId). The subscriptions list maps device to user, which we
 * need to log who did what and to stop admins locking themselves out.
 */
final class TakAdminClient {

    private final Config cfg;
    private SSLContext ssl;

    TakAdminClient(Config cfg) {
        this.cfg = cfg;
    }

    /** TAK username logged in on this device, or null if not connected. */
    String usernameOf(String clientUid) throws Exception {
        final JsonNode r = get("/Marti/api/subscriptions/all");
        if (r != null)
            for (JsonNode s : r.path("data"))
                if (clientUid.equals(s.path("clientUid").asText()))
                    return s.path("username").asText(null);
        return null;
    }

    /**
     * Every device TAK has seen (connected or not): uid, callsign,
     * username, lastEventTime, lastStatus.
     */
    JsonNode clientEndPoints() throws Exception {
        // secago: TAK's default window is short; take all of its history.
        final JsonNode r = get("/Marti/api/clientEndPoints?secago=315360000");
        return r == null ? Http.JSON.createArrayNode() : r.path("data");
    }

    /** Live client connections (TAK's subscription list). */
    JsonNode subscriptions() throws Exception {
        final JsonNode r = get("/Marti/api/subscriptions/all");
        return r == null ? Http.JSON.createArrayNode() : r.path("data");
    }

    /**
     * Ids of the user's certificates that are not revoked yet. All of
     * them, not only the device's: a compromised phone may hold any.
     */
    java.util.List<Long> activeCertIds(String username) throws Exception {
        final JsonNode r = get("/Marti/api/certadmin/cert?username="
                + java.net.URLEncoder.encode(username,
                        java.nio.charset.StandardCharsets.UTF_8));
        final java.util.List<Long> out = new java.util.ArrayList<>();
        if (r != null)
            for (JsonNode c : r.path("data"))
                if (c.path("revocationDate").isNull()
                        || c.path("revocationDate").isMissingNode())
                    out.add(c.path("id").asLong());
        return out;
    }

    /** Device uid -> username via TAK's certificate records (offline). */
    String usernameOfDevice(String clientUid) throws Exception {
        final JsonNode r = get("/Marti/api/certadmin/cert");
        String found = null;
        if (r != null)
            for (JsonNode c : r.path("data"))
                if (clientUid.equals(c.path("clientUid").asText()))
                    found = c.path("userDn").asText(null); // newest last
        return found;
    }

    /** Revoke certificates by id (TAK updates its CRL and drops them). */
    void revokeCerts(java.util.List<Long> ids) throws Exception {
        if (ids.isEmpty())
            return;
        final StringBuilder b = new StringBuilder();
        for (Long id : ids)
            b.append(b.length() == 0 ? "" : ",").append(id);
        send("DELETE", "/Marti/api/certadmin/cert/revoke/" + b);
    }

    /** GET on TAK's API. */
    JsonNode get(String path) throws Exception {
        return send("GET", path);
    }

    /**
     * One request to TAK's API (no body: TAK's mission API takes its
     * arguments as query parameters). HttpsURLConnection so the relaxed
     * TLS settings stay local to these connections.
     *
     * @return parsed JSON answer, or null for an empty one
     */
    JsonNode send(String method, String path) throws Exception {
        final HttpsURLConnection c = (HttpsURLConnection) new URL(
                cfg.takAdminUrl + path).openConnection();
        c.setSSLSocketFactory(ssl().getSocketFactory());
        // TAK's cert names its hostname, not 127.0.0.1. Only for this
        // connection (the JDK HttpClient switch would be process-wide and
        // also weaken our Headscale/Keycloak connections).
        c.setHostnameVerifier((h, s) -> true);
        c.setConnectTimeout(10_000);
        c.setReadTimeout(30_000);
        c.setRequestMethod(method);
        c.setRequestProperty("Accept", "application/json");
        final int code = c.getResponseCode();
        if (code / 100 != 2) {
            String body = null;
            try (InputStream err = c.getErrorStream()) {
                if (err != null)
                    body = new String(err.readAllBytes(),
                            java.nio.charset.StandardCharsets.UTF_8);
            } catch (Exception ignored) {
            }
            throw new Http.HttpError(method + " " + pathOnly(path), code,
                    body);
        }
        try (InputStream in = c.getInputStream()) {
            final byte[] b = in.readAllBytes();
            return b.length == 0 ? null : Http.JSON.readTree(b);
        }
    }

    /** Path without query, for error messages. */
    private static String pathOnly(String path) {
        final int q = path.indexOf('?');
        return q < 0 ? path : path.substring(0, q);
    }

    private synchronized SSLContext ssl() throws Exception {
        if (ssl != null)
            return ssl;
        final KeyStore ks = KeyStore.getInstance("PKCS12");
        final char[] pw = cfg.takAdminP12Password.toCharArray();
        try (InputStream in = new FileInputStream(cfg.takAdminP12)) {
            ks.load(in, pw);
        }
        final KeyManagerFactory kmf = KeyManagerFactory
                .getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, pw);
        // Localhost only, to TAK's own API at a URL from our config: no
        // need to anchor trust on TAK's CA here.
        final TrustManager[] trustAll = { new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] c, String a) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] c, String a) {
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        } };
        final SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), trustAll, null);
        ssl = ctx;
        return ssl;
    }
}
