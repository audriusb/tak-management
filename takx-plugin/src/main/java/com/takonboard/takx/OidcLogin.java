package com.takonboard.takx;


import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.HttpsURLConnection;

// Copied from the Android plugin (OidcLogin.java); keep both in step.
/**
 * Completes Headscale's OIDC login with a username and password, without a
 * browser or WebView.
 *
 * Headscale hands tsnet a login URL (".../register/<id>"). Opening it in a
 * browser would redirect to the identity provider (Keycloak), show the login
 * form, and after a successful POST redirect back to Headscale's OIDC
 * callback, which registers the node. We perform exactly those HTTP steps:
 *
 *   GET login URL ──3xx──▶ IdP authorize ──3xx──▶ login page (200, HTML form)
 *   POST form(username, password) ──3xx──▶ Headscale /oidc/callback (200)
 *
 * The only thing we read from the HTML is the login form's action URL, so the
 * dependency on the IdP's page layout is limited to: a form with
 * id="kc-form-login" and fields "username" / "password" (Keycloak default).
 *
 * Security notes:
 *  - only https URLs are followed, certificates are fully verified by the
 *    platform (no custom TrustManager / HostnameVerifier);
 *  - cookies live in a private per-login jar (see `jar`); we never
 *    install a process-wide CookieHandler (we run inside ATAK's process);
 *  - the password is only ever sent to the host serving the login form.
 */
final class OidcLogin {

    /** Thrown when the IdP rejects the credentials (form shown again). */
    static final class BadCredentialsException extends Exception {
        BadCredentialsException(String msg) {
            super(msg);
        }
    }

    private static final int MAX_HOPS = 20;
    private static final int TIMEOUT_MS = 15000;

    // <form id="kc-form-login" ... action="..."> - attribute order varies, so
    // grab the whole tag first and then the action attribute inside it.
    private static final Pattern FORM_TAG = Pattern.compile(
            "<form[^>]*id=\"kc-form-login\"[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern ACTION_ATTR = Pattern.compile(
            "action=\"([^\"]+)\"", Pattern.CASE_INSENSITIVE);
    // Keycloak puts the user-facing error ("Invalid username or password.")
    // in an element with id="input-error".
    private static final Pattern ERROR_MSG = Pattern.compile(
            "id=\"input-error\"[^>]*>\\s*([^<]+)", Pattern.CASE_INSENSITIVE);

    // Keycloak error page main message (<p class="instruction">/kc-page-title).
    private static final Pattern PAGE_MSG = Pattern.compile(
            "class=\"instruction\"[^>]*>\\s*([^<]+)|id=\"kc-page-title\"[^>]*>\\s*([^<]+)",
            Pattern.CASE_INSENSITIVE);
    private static final String TAG = "TakOnboard";

    // Cookie jar: host → (name → value), for this login only.
    //
    // Deliberately NOT java.net.CookieManager: it follows RFC 2965 and drops
    // any cookie whose Path is not a prefix of the URL that set it. Headscale
    // sets its state/nonce cookies on /register/... with Path=/oidc/callback,
    // so CookieManager silently discarded them and the callback failed with
    // HTTP 400. Browsers (RFC 6265) accept such cookies; we do the same.
    // Path is ignored on send as well: a login flow only touches a handful of
    // URLs on two hosts, all of which legitimately see these cookies.
    private final Map<String, Map<String, String>> jar = new HashMap<>();

    /** Store Set-Cookie headers from a response for the URL's host. */
    private void storeCookies(String url, List<String> setCookies) {
        if (setCookies == null)
            return;
        final Map<String, String> hostJar = jarFor(url);
        for (String sc : setCookies) {
            final String[] parts = sc.split(";");
            final int eq = parts[0].indexOf('=');
            if (eq <= 0)
                continue;
            final String name = parts[0].substring(0, eq).trim();
            final String value = parts[0].substring(eq + 1).trim();
            // Max-Age<=0 or an empty value means "delete this cookie".
            boolean delete = value.isEmpty();
            for (int i = 1; i < parts.length; i++) {
                final String a = parts[i].trim().toLowerCase();
                if (a.startsWith("max-age=")) {
                    try {
                        delete |= Long.parseLong(a.substring(8).trim()) <= 0;
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
            if (delete)
                hostJar.remove(name);
            else
                hostJar.put(name, value);
        }
    }

    /** The Cookie header value for url's host, or null if none. */
    private String cookieHeader(String url) {
        final StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : jarFor(url).entrySet())
            sb.append(sb.length() == 0 ? "" : "; ").append(e.getKey())
                    .append('=').append(e.getValue());
        return sb.length() == 0 ? null : sb.toString();
    }

    private Map<String, String> jarFor(String url) {
        final String h = host(url).toLowerCase();
        Map<String, String> m = jar.get(h);
        if (m == null) {
            m = new LinkedHashMap<>();
            jar.put(h, m);
        }
        return m;
    }

    /** Names (not values) of cookies we'd send to url - for the debug trace. */
    private String cookieNames(String url) {
        return jarFor(url).keySet().toString();
    }

    /**
     * Run the login. Returns normally once the final page (Headscale's
     * callback) loaded with HTTP 200; the caller should then wait for tsnet
     * to report the Running state, which is the real confirmation.
     */
    void login(String loginUrl, String username, String password)
            throws Exception {
        String url = loginUrl;
        String method = "GET";
        byte[] body = null;
        boolean posted = false;

        for (int hop = 0; hop < MAX_HOPS; hop++) {
            final Response r = request(url, method, body);
            // Debug trace: method, status, host+path only. Never the query
            // (codes/state) and never the body (contains the password).
            Log.d(TAG, "hop " + hop + ": " + method + " " + host(url)
                    + URI.create(url).getPath() + " -> " + r.code
                    + (r.location != null ? " (redirect)" : "")
                    + " cookies=" + cookieNames(url));

            if (r.code >= 300 && r.code < 400) {
                // Follow the redirect ourselves (HttpURLConnection does not
                // follow across hosts and would drop our cookies).
                if (r.location == null)
                    throw new IllegalStateException("redirect without Location");
                url = URI.create(url).resolve(r.location).toString();
                method = "GET";
                body = null;
                continue;
            }

            if (r.code != 200) {
                // Keycloak error pages carry a readable reason, e.g.
                // "Cookie not found..." - surface it instead of a bare code.
                final Matcher err = ERROR_MSG.matcher(r.body);
                final Matcher title = PAGE_MSG.matcher(r.body);
                final String why = err.find() ? err.group(1).trim()
                        : title.find() ? (title.group(1) != null ? title.group(1)
                                : title.group(2)).trim() : "";
                Log.w(TAG, "HTTP " + r.code + " body: " + why);
                throw new IllegalStateException("HTTP " + r.code + " from "
                        + host(url) + (why.isEmpty() ? ""
                                : ": " + htmlUnescape(why)));
            }

            final Matcher form = FORM_TAG.matcher(r.body);
            if (!form.find()) {
                // No login form: this is the page after the callback,
                // i.e. Headscale accepted the login.
                return;
            }

            if (posted) {
                // We already submitted and got the form back: rejected.
                final Matcher err = ERROR_MSG.matcher(r.body);
                throw new BadCredentialsException(err.find()
                        ? htmlUnescape(err.group(1).trim())
                        : "login rejected");
            }

            final Matcher action = ACTION_ATTR.matcher(form.group());
            if (!action.find())
                throw new IllegalStateException("login form without action");
            final String actionUrl = URI.create(url)
                    .resolve(htmlUnescape(action.group(1))).toString();

            // Refuse to send the password anywhere but the host that served
            // the form, and only over https.
            if (!host(actionUrl).equalsIgnoreCase(host(url))
                    || !actionUrl.startsWith("https://"))
                throw new SecurityException("login form posts to another host");

            body = ("username=" + enc(username)
                    + "&password=" + enc(password)
                    + "&credentialId=").getBytes(StandardCharsets.UTF_8);
            url = actionUrl;
            method = "POST";
            posted = true;
        }
        throw new IllegalStateException("too many redirects");
    }

    // ---- HTTP ------------------------------------------------------------

    private static final class Response {
        int code;
        String location;
        String body = "";
    }

    private Response request(String url, String method, byte[] body)
            throws Exception {
        if (!url.startsWith("https://"))
            throw new SecurityException("refusing non-https URL: " + host(url));

        final URI uri = URI.create(url);
        final HttpsURLConnection c = (HttpsURLConnection) new URL(url)
                .openConnection();
        try {
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(TIMEOUT_MS);
            c.setReadTimeout(TIMEOUT_MS);
            c.setRequestMethod(method);
            c.setRequestProperty("Accept", "text/html");

            // Attach cookies we collected for this host.
            final String cookieHeader = cookieHeader(url);
            if (cookieHeader != null)
                c.setRequestProperty("Cookie", cookieHeader);

            if (body != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type",
                        "application/x-www-form-urlencoded");
                try (OutputStream os = c.getOutputStream()) {
                    os.write(body);
                }
            }

            final Response r = new Response();
            r.code = c.getResponseCode();
            // Header names are case-insensitive; match Set-Cookie in any case.
            for (Map.Entry<String, List<String>> h : c.getHeaderFields()
                    .entrySet()) {
                if ("set-cookie".equalsIgnoreCase(h.getKey()))
                    storeCookies(url, h.getValue());
            }
            r.location = c.getHeaderField("Location");
            if (r.code == 200)
                r.body = readAll(c.getInputStream());
            else if (r.code >= 400 && c.getErrorStream() != null)
                r.body = readAll(c.getErrorStream()); // for the error reason
            return r;
        } finally {
            c.disconnect();
        }
    }

    private static String readAll(InputStream in) throws Exception {
        try (InputStream is = in) {
            final ByteArrayOutputStream b = new ByteArrayOutputStream();
            final byte[] buf = new byte[8192];
            int n;
            // Login pages are small; cap at 1 MiB to be safe.
            while ((n = is.read(buf)) > 0 && b.size() < (1 << 20))
                b.write(buf, 0, n);
            return b.toString("UTF-8");
        }
    }

    private static String enc(String s) throws Exception {
        return URLEncoder.encode(s, "UTF-8");
    }

    private static String host(String url) {
        final String h = URI.create(url).getHost();
        return h == null ? "" : h;
    }

    /** Undo the HTML entity escaping found in attribute values. */
    private static String htmlUnescape(String s) {
        return s.replace("&amp;", "&").replace("&quot;", "\"")
                .replace("&#39;", "'").replace("&lt;", "<")
                .replace("&gt;", ">");
    }
}
