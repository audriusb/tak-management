package tak.server.plugins.takonboard;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;

/**
 * Headscale REST API (v0.25), with an API key.
 *
 * Used to cut a user off the tailnet at once: expiring a node drops its
 * session, and getting back on needs a fresh login, which Keycloak refuses
 * for a disabled user.
 */
final class HeadscaleClient {

    private final Config cfg;
    private final Http http = new Http();

    HeadscaleClient(Config cfg) {
        this.cfg = cfg;
    }

    boolean configured() {
        return !cfg.headscaleUrl.isEmpty() && !cfg.headscaleApiKey.isEmpty();
    }

    /**
     * Expire every node of every Headscale user with this name.
     *
     * By name, not id: Headscale can hold several users with one name
     * (one per OIDC identity it saw), and all of them must go.
     *
     * @return number of nodes expired
     */
    int expireNodes(String username) throws IOException, InterruptedException {
        final JsonNode r = http.send("GET", cfg.headscaleUrl + "/api/v1/node",
                auth(), null);
        int n = 0;
        if (r != null)
            for (JsonNode node : r.path("nodes")) {
                if (!username.equalsIgnoreCase(
                        node.path("user").path("name").asText()))
                    continue;
                http.send("POST", cfg.headscaleUrl + "/api/v1/node/"
                        + node.path("id").asText() + "/expire", auth(), null);
                n++;
            }
        return n;
    }

    private String auth() {
        return "Bearer " + cfg.headscaleApiKey;
    }
}
