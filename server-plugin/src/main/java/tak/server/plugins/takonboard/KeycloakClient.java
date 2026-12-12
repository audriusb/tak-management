package tak.server.plugins.takonboard;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Keycloak admin REST API, as the service account of the confidential
 * client "tak-onboard-admin" (client-credentials grant).
 *
 * All user management goes through Keycloak, never directly to the
 * directory behind it: Keycloak's user federation (writable, groups mapper
 * LDAP_ONLY) carries the changes on to the directory that TAK reads.
 *
 * Only directory users (federationLink set) and only groups with the
 * configured prefix (tak_) are ever listed or changed: Keycloak's own
 * accounts (admin, service accounts) stay out of reach of the plugin.
 */
final class KeycloakClient {

    private final Config cfg;
    private final Http http = new Http();

    private String token;
    private long tokenExpiresAt;

    KeycloakClient(Config cfg) {
        this.cfg = cfg;
    }

    boolean configured() {
        return !cfg.keycloakUrl.isEmpty()
                && !cfg.keycloakClientSecret.isEmpty();
    }

    /** One directory user as the ATAK plugin shows it. */
    static final class User {
        String id, username, firstName, lastName, email;
        boolean enabled;
        final List<String> groups = new ArrayList<>();
    }

    // ---------------------------------------------------------------- reads

    /** tak_* groups: name -> id, sorted by name. */
    Map<String, String> groups() throws IOException, InterruptedException {
        final JsonNode arr = get("/groups?briefRepresentation=true&max=500"
                + "&search=" + Http.enc(cfg.groupPrefix));
        final Map<String, String> out = new TreeMap<>();
        if (arr != null)
            for (JsonNode g : arr) {
                // search also matches inside names and returns parents of
                // matching subgroups: keep top-level names with the prefix.
                final String name = g.path("name").asText();
                if (name.startsWith(cfg.groupPrefix))
                    out.put(name, g.path("id").asText());
            }
        return out;
    }

    /** All directory users with their tak_* groups, sorted by username. */
    List<User> users() throws IOException, InterruptedException {
        final Map<String, User> byId = new LinkedHashMap<>();
        final JsonNode arr = get("/users?briefRepresentation=false&max=1000");
        if (arr != null)
            for (JsonNode u : arr) {
                if (!u.hasNonNull("federationLink"))
                    continue; // Keycloak-local account: not ours to manage
                byId.put(u.path("id").asText(), user(u));
            }
        // Membership per group (a handful of groups) instead of per user.
        for (Map.Entry<String, String> g : groups().entrySet()) {
            final JsonNode members = get("/groups/" + g.getValue()
                    + "/members?briefRepresentation=true&max=1000");
            if (members == null)
                continue;
            for (JsonNode m : members) {
                final User u = byId.get(m.path("id").asText());
                if (u != null)
                    u.groups.add(g.getKey());
            }
        }
        final List<User> out = new ArrayList<>(byId.values());
        out.sort((a, b) -> a.username.compareToIgnoreCase(b.username));
        return out;
    }

    /**
     * A directory user by exact username.
     *
     * @throws IllegalArgumentException if there is none (or it is a
     *         Keycloak-local account)
     */
    User user(String username) throws IOException, InterruptedException {
        final JsonNode arr = get("/users?exact=true&briefRepresentation=false"
                + "&username=" + Http.enc(username));
        if (arr != null)
            for (JsonNode u : arr)
                if (username.equalsIgnoreCase(u.path("username").asText())
                        && u.hasNonNull("federationLink")) {
                    final User out = user(u);
                    final JsonNode gs = get("/users/" + out.id
                            + "/groups?briefRepresentation=true");
                    if (gs != null)
                        for (JsonNode g : gs) {
                            final String n = g.path("name").asText();
                            if (n.startsWith(cfg.groupPrefix))
                                out.groups.add(n);
                        }
                    return out;
                }
        throw new IllegalArgumentException("no such user: " + username);
    }

    // --------------------------------------------------------------- writes

    /** Create an enabled directory user with a password, in one group. */
    /**
     * New user with a permanent password, member of the given groups.
     * Group ids are resolved first, so an unknown group fails before the
     * user exists.
     */
    void create(String username, String firstName, String lastName,
            String email, java.util.Collection<String> groups,
            String password) throws IOException, InterruptedException {
        final java.util.List<String> groupIds = new java.util.ArrayList<>();
        for (String g : groups)
            groupIds.add(groupId(g));
        final ObjectNode u = Http.JSON.createObjectNode();
        u.put("username", username);
        u.put("enabled", true);
        u.put("firstName", firstName);
        u.put("lastName", lastName);
        if (email != null && !email.isEmpty()) {
            u.put("email", email);
            u.put("emailVerified", true);
        }
        final ArrayNode creds = u.putArray("credentials");
        creds.add(credential(password));
        send("POST", "/users", u);
        final User created = user(username);
        for (String id : groupIds)
            send("PUT", "/users/" + created.id + "/groups/" + id, null);
    }

    void setEnabled(User u, boolean enabled)
            throws IOException, InterruptedException {
        final ObjectNode body = Http.JSON.createObjectNode();
        body.put("enabled", enabled);
        send("PUT", "/users/" + u.id, body);
    }

    void setPassword(User u, String password)
            throws IOException, InterruptedException {
        send("PUT", "/users/" + u.id + "/reset-password", credential(password));
    }

    /**
     * New top-level group. Through the directory federation's group mapper
     * it is created in the LDAP directory as well (same as memberships).
     */
    void createGroup(String name) throws IOException, InterruptedException {
        if (groups().containsKey(name))
            throw new IllegalArgumentException("channel exists: " + name);
        final ObjectNode g = Http.JSON.createObjectNode();
        g.put("name", name);
        send("POST", "/groups", g);
    }

    /** Delete a managed group (and with it every membership). */
    void deleteGroup(String name) throws IOException, InterruptedException {
        send("DELETE", "/groups/" + groupId(name), null);
    }

    void addToGroup(User u, String group)
            throws IOException, InterruptedException {
        send("PUT", "/users/" + u.id + "/groups/" + groupId(group), null);
    }

    void removeFromGroup(User u, String group)
            throws IOException, InterruptedException {
        send("DELETE", "/users/" + u.id + "/groups/" + groupId(group), null);
    }

    // -------------------------------------------------------------- helpers

    /** Id of a tak_* group; refuses anything else. */
    private String groupId(String name)
            throws IOException, InterruptedException {
        final String id = groups().get(name);
        if (id == null)
            throw new IllegalArgumentException("unknown channel: " + name);
        return id;
    }

    private static ObjectNode credential(String password) {
        final ObjectNode c = Http.JSON.createObjectNode();
        c.put("type", "password");
        c.put("value", password);
        // Permanent: the user logs in from the ATAK plugin, which cannot
        // walk Keycloak's "update password" page.
        c.put("temporary", false);
        return c;
    }

    private static User user(JsonNode u) {
        final User out = new User();
        out.id = u.path("id").asText();
        out.username = u.path("username").asText();
        out.firstName = u.path("firstName").asText("");
        out.lastName = u.path("lastName").asText("");
        out.email = u.path("email").asText("");
        out.enabled = u.path("enabled").asBoolean(true);
        return out;
    }

    private JsonNode get(String path) throws IOException, InterruptedException {
        return send("GET", path, null);
    }

    private JsonNode send(String method, String path, Object body)
            throws IOException, InterruptedException {
        return http.send(method, cfg.keycloakUrl + "/admin/realms/"
                + cfg.keycloakRealm + path, "Bearer " + token(), body);
    }

    /** Service-account token, reused until shortly before it expires. */
    private synchronized String token() throws IOException,
            InterruptedException {
        if (token != null && System.currentTimeMillis() < tokenExpiresAt)
            return token;
        final Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "client_credentials");
        form.put("client_id", cfg.keycloakClientId);
        form.put("client_secret", cfg.keycloakClientSecret);
        final JsonNode r = http.postForm(cfg.keycloakUrl + "/realms/"
                + cfg.keycloakRealm + "/protocol/openid-connect/token", form);
        token = r.path("access_token").asText();
        // 30 s margin so a token never expires mid-operation.
        tokenExpiresAt = System.currentTimeMillis()
                + Math.max(10, r.path("expires_in").asLong(60) - 30) * 1000L;
        return token;
    }
}
