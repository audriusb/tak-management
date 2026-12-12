package tak.server.plugins.takonboard;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Data-sync missions, through TAK Server's own mission REST API with the
 * admin certificate (TakAdminClient).
 *
 * The REST API rather than the plugin's PluginMissionApi: only REST covers
 * groups and subscriber roles, and doing everything one way keeps TAK's own
 * checks and change notifications (subscribers get the updates) in play.
 *
 * Only ordinary missions (tool "public", what ATAK's Data Sync creates)
 * are listed or touched; tool missions (ExCheck, CITrap, ...) belong to
 * those tools. Groups offered are TAK groups with the configured prefix.
 */
final class MissionOps {

    /** Mission names we accept: what ATAK itself allows, roughly. */
    private static final Pattern NAME =
            Pattern.compile("[A-Za-z0-9][A-Za-z0-9 _.\\-]{0,63}");

    /** Subscriber roles TAK knows, lowest to highest. */
    static final Set<String> ROLES = Set.of("MISSION_READONLY_SUBSCRIBER",
            "MISSION_SUBSCRIBER", "MISSION_OWNER");

    private static final String TOOL = "public";

    private final TakAdminClient tak;
    private final String groupPrefix;
    private final ObjectMapper json = Http.JSON;

    MissionOps(TakAdminClient tak, String groupPrefix) {
        this.tak = tak;
        this.groupPrefix = groupPrefix;
    }

    /** All ordinary missions, plus the groups that can be assigned. */
    ObjectNode list() throws Exception {
        final ObjectNode out = json.createObjectNode();
        out.set("groups", json.valueToTree(groups()));
        final ArrayNode arr = out.putArray("missions");
        final JsonNode r = tak.get("/Marti/api/missions"
                + "?passwordProtected=true&defaultRole=true");
        for (JsonNode m : r.path("data")) {
            if (!TOOL.equals(m.path("tool").asText(TOOL)))
                continue;
            final ObjectNode o = arr.addObject();
            o.put("name", m.path("name").asText());
            o.put("description", m.path("description").asText(""));
            o.set("groups", m.path("groups"));
            o.put("files", m.path("contents").size());
            o.put("items", m.path("uids").size());
            o.put("passwordProtected", m.path("passwordProtected")
                    .asBoolean(false));
        }
        return out;
    }

    /** One mission with its contents and subscribers. */
    ObjectNode get(String name) throws Exception {
        final JsonNode m = mission(name);
        final ObjectNode out = json.createObjectNode();
        out.put("name", m.path("name").asText());
        out.put("description", m.path("description").asText(""));
        out.set("groups", m.path("groups"));
        out.set("allGroups", json.valueToTree(groups()));

        final ArrayNode contents = out.putArray("contents");
        for (JsonNode c : m.path("contents")) {
            final JsonNode d = c.path("data");
            final ObjectNode o = contents.addObject();
            o.put("kind", "file");
            o.put("key", d.path("hash").asText());
            o.put("label", d.path("name").asText());
            o.put("size", d.path("size").asLong(0));
            o.put("by", d.path("submitter").asText(""));
        }
        for (JsonNode u : m.path("uids")) {
            final ObjectNode o = contents.addObject();
            o.put("kind", "item");
            o.put("key", u.path("data").asText());
            final String callsign = u.path("details").path("callsign")
                    .asText("");
            o.put("label", callsign.isEmpty() ? u.path("data").asText()
                    : callsign);
            o.put("type", u.path("details").path("type").asText(""));
        }

        final ArrayNode subs = out.putArray("subscribers");
        final JsonNode r = tak.get("/Marti/api/missions/" + path(name)
                + "/subscriptions/roles");
        for (JsonNode s : r.path("data")) {
            final ObjectNode o = subs.addObject();
            o.put("clientUid", s.path("clientUid").asText());
            o.put("username", s.path("username").asText(""));
            o.put("role", s.path("role").path("type").asText(""));
        }
        return out;
    }

    /**
     * New mission. The admin's device is recorded as its creator, and the
     * default role for subscribers is plain subscriber (read + write).
     */
    void create(String name, String description, Collection<String> groups,
            String creatorUid) throws Exception {
        if (!NAME.matcher(name).matches())
            throw new IllegalArgumentException("mission name: 1-64 of"
                    + " letters, digits, space . _ -");
        if (exists(name))
            throw new IllegalArgumentException("mission exists: " + name);
        final StringBuilder q = new StringBuilder("?tool=" + TOOL
                + "&defaultRole=MISSION_SUBSCRIBER&creatorUid="
                + enc(creatorUid));
        if (!description.isEmpty())
            q.append("&description=").append(enc(description));
        for (String g : checkGroups(groups))
            q.append("&group=").append(enc(g));
        tak.send("PUT", "/Marti/api/missions/" + path(name) + q);
    }

    void delete(String name, String creatorUid) throws Exception {
        mission(name); // existence + tool check
        tak.send("DELETE", "/Marti/api/missions/" + path(name)
                + "?creatorUid=" + enc(creatorUid) + "&deepDelete=false");
    }

    /** Replace the mission's groups (TAK: allowGroupChange, as admin). */
    void setGroups(String name, Collection<String> groups, String creatorUid)
            throws Exception {
        final JsonNode m = mission(name);
        final StringBuilder q = new StringBuilder("?tool=" + TOOL
                + "&allowGroupChange=true&creatorUid=" + enc(creatorUid));
        // PUT on an existing mission updates it: keep its description.
        final String desc = m.path("description").asText("");
        if (!desc.isEmpty())
            q.append("&description=").append(enc(desc));
        for (String g : checkGroups(groups))
            q.append("&group=").append(enc(g));
        tak.send("PUT", "/Marti/api/missions/" + path(name) + q);
    }

    /** Role of one subscriber (by device uid). */
    void setRole(String name, String clientUid, String role)
            throws Exception {
        if (!ROLES.contains(role))
            throw new IllegalArgumentException("unknown role: " + role);
        mission(name);
        tak.send("PUT", "/Marti/api/missions/" + path(name) + "/role"
                + "?clientUid=" + enc(clientUid) + "&role=" + enc(role));
    }

    /** Remove a file (by hash) or a map item (by uid) from the mission. */
    void removeContent(String name, String kind, String key,
            String creatorUid) throws Exception {
        mission(name);
        final String param = "file".equals(kind) ? "hash" : "uid";
        tak.send("DELETE", "/Marti/api/missions/" + path(name) + "/contents"
                + "?" + param + "=" + enc(key) + "&creatorUid="
                + enc(creatorUid));
    }

    // -------------------------------------------------------------- helpers

    /** The mission; refuses unknown ones and tool missions. */
    private JsonNode mission(String name) throws Exception {
        final JsonNode r;
        try {
            r = tak.get("/Marti/api/missions/" + path(name));
        } catch (Http.HttpError e) {
            if (e.status == 404)
                throw new IllegalArgumentException("no such mission: "
                        + name);
            throw e;
        }
        final JsonNode m = r.path("data").path(0);
        if (m.isMissingNode())
            throw new IllegalArgumentException("no such mission: " + name);
        if (!TOOL.equals(m.path("tool").asText(TOOL)))
            throw new IllegalArgumentException(name
                    + " belongs to the " + m.path("tool").asText()
                    + " tool; not managed here");
        return m;
    }

    /** Any mission with this name, tool missions included. */
    private boolean exists(String name) throws Exception {
        try {
            tak.get("/Marti/api/missions/" + path(name));
            return true;
        } catch (Http.HttpError e) {
            if (e.status == 404)
                return false;
            throw e;
        }
    }

    /** TAK groups with our prefix, sorted. */
    private Set<String> groups() throws Exception {
        final Set<String> out = new TreeSet<>();
        for (JsonNode g : tak.get("/Marti/api/groups/all").path("data")) {
            final String n = g.path("name").asText();
            if (n.startsWith(groupPrefix))
                out.add(n);
        }
        return out;
    }

    /** At least one group, all of them ours. */
    private Set<String> checkGroups(Collection<String> want)
            throws Exception {
        final Set<String> known = groups();
        final Set<String> out = new TreeSet<>();
        for (String g : want) {
            if (!known.contains(g))
                throw new IllegalArgumentException("unknown channel: " + g);
            out.add(g);
        }
        if (out.isEmpty())
            throw new IllegalArgumentException(
                    "a mission needs at least one channel");
        return out;
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    /** Path segment: like enc, but spaces as %20 (not '+'). */
    private static String path(String s) {
        return enc(s).replace("+", "%20");
    }
}
