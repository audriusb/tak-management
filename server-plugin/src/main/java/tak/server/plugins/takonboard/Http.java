package tak.server.plugins.takonboard;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.StringJoiner;

/**
 * Small JSON-over-HTTP helper on the JDK client (no extra dependencies:
 * the plugin jar must only use what TAK's plugin manager provides).
 */
final class Http {

    static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration TIMEOUT = Duration.ofSeconds(15);

    private final HttpClient client;

    Http(HttpClient client) {
        this.client = client;
    }

    Http() {
        this(HttpClient.newBuilder().connectTimeout(TIMEOUT).build());
    }

    /** Thrown for any non-2xx answer; carries the status for callers. */
    static final class HttpError extends IOException {
        private static final long serialVersionUID = 1L;
        final int status;

        HttpError(String what, int status, String body) {
            // Body start only: enough to see the reason, never huge.
            super(what + " -> HTTP " + status + " "
                    + (body == null ? "" : body.substring(0,
                            Math.min(200, body.length()))));
            this.status = status;
        }
    }

    /**
     * One request.
     *
     * @param auth  full Authorization header value, or null
     * @param body  JSON body (Jackson-serialised) or null
     * @return parsed JSON answer, or null for an empty body
     */
    JsonNode send(String method, String url, String auth, Object body)
            throws IOException, InterruptedException {
        final HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .timeout(TIMEOUT).header("Accept", "application/json");
        if (auth != null)
            b.header("Authorization", auth);
        if (body != null) {
            b.header("Content-Type", "application/json");
            b.method(method, HttpRequest.BodyPublishers
                    .ofString(JSON.writeValueAsString(body)));
        } else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return parse(method + " " + path(url),
                client.send(b.build(), HttpResponse.BodyHandlers.ofString()));
    }

    /** POST application/x-www-form-urlencoded (OAuth token endpoint). */
    JsonNode postForm(String url, Map<String, String> form)
            throws IOException, InterruptedException {
        final StringJoiner j = new StringJoiner("&");
        for (Map.Entry<String, String> e : form.entrySet())
            j.add(enc(e.getKey()) + "=" + enc(e.getValue()));
        final HttpRequest r = HttpRequest.newBuilder(URI.create(url))
                .timeout(TIMEOUT)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(j.toString()))
                .build();
        return parse("POST " + path(url),
                client.send(r, HttpResponse.BodyHandlers.ofString()));
    }

    static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static JsonNode parse(String what, HttpResponse<String> r)
            throws IOException {
        if (r.statusCode() / 100 != 2)
            throw new HttpError(what, r.statusCode(), r.body());
        final String body = r.body();
        return body == null || body.isBlank() ? null : JSON.readTree(body);
    }

    /** URL without query: logged in errors, so no tokens in it. */
    private static String path(String url) {
        final int q = url.indexOf('?');
        return q < 0 ? url : url.substring(0, q);
    }
}
