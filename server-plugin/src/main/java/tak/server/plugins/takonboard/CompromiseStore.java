package tak.server.plugins.takonboard;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Devices marked compromised, by ATAK device uid.
 *
 * Kept in a small JSON file so a flag survives TAK restarts: a stolen
 * phone may stay offline for days, and must still be wiped when it comes
 * back. Only device uid, username, callsign, the groups taken away (to give
 * them back on unflag before the wipe) and timestamps; no secrets.
 *
 * States:
 *  - FLAGGED: groups stripped, waiting for the device to confirm the wipe;
 *  - WIPED:   device confirmed; user disabled, certificates revoked,
 *             tunnel nodes expired. Kept as a record.
 *
 * All methods are synchronized: the admin worker and TAK's message thread
 * (isFlagged on every message) both use it.
 */
final class CompromiseStore {

    private static final Logger log = LoggerFactory
            .getLogger(CompromiseStore.class);

    static final String FLAGGED = "flagged";
    static final String WIPED = "wiped";

    static final class Entry {
        String uid;
        String username;
        String callsign;
        List<String> strippedGroups = new ArrayList<>();
        String state;
        String flaggedBy;
        String flaggedAt;
        String wipedAt;
        /** Results of the post-wipe steps, for the admin to see. */
        String outcome;
    }

    private final Path file;
    private final ObjectMapper json = Http.JSON;
    private final Map<String, Entry> entries = new LinkedHashMap<>();

    CompromiseStore(String file) {
        this.file = Path.of(file);
        load();
    }

    synchronized boolean isFlagged(String uid) {
        final Entry e = entries.get(uid);
        return e != null && FLAGGED.equals(e.state);
    }

    synchronized Entry get(String uid) {
        return entries.get(uid);
    }

    synchronized Collection<Entry> all() {
        return new ArrayList<>(entries.values());
    }

    synchronized void flag(String uid, String username, String callsign,
            List<String> stripped, String by) throws IOException {
        final Entry e = new Entry();
        e.uid = uid;
        e.username = username;
        e.callsign = callsign;
        e.strippedGroups = new ArrayList<>(stripped);
        e.state = FLAGGED;
        e.flaggedBy = by;
        e.flaggedAt = Instant.now().toString();
        entries.put(uid, e);
        save();
    }

    /** Remove a flag that has not been acted on yet. */
    synchronized Entry unflag(String uid) throws IOException {
        final Entry e = entries.get(uid);
        if (e == null || !FLAGGED.equals(e.state))
            return null;
        entries.remove(uid);
        save();
        return e;
    }

    synchronized void markWiped(String uid, String outcome)
            throws IOException {
        final Entry e = entries.get(uid);
        if (e == null)
            return;
        e.state = WIPED;
        e.wipedAt = Instant.now().toString();
        e.outcome = outcome;
        save();
    }

    /** Forget a finished (wiped) record. */
    synchronized boolean forget(String uid) throws IOException {
        final Entry e = entries.get(uid);
        if (e == null || !WIPED.equals(e.state))
            return false;
        entries.remove(uid);
        save();
        return true;
    }

    ObjectNode toJson(Entry e) {
        final ObjectNode o = json.createObjectNode();
        o.put("uid", e.uid);
        o.put("username", e.username);
        o.put("callsign", e.callsign);
        o.set("strippedGroups", json.valueToTree(e.strippedGroups));
        o.put("state", e.state);
        o.put("flaggedBy", e.flaggedBy);
        o.put("flaggedAt", e.flaggedAt);
        if (e.wipedAt != null)
            o.put("wipedAt", e.wipedAt);
        if (e.outcome != null)
            o.put("outcome", e.outcome);
        return o;
    }

    // ------------------------------------------------------------ file ----

    private void load() {
        if (!Files.exists(file))
            return;
        try {
            for (JsonNode n : json.readTree(file.toFile()).path("devices")) {
                final Entry e = new Entry();
                e.uid = n.path("uid").asText();
                e.username = n.path("username").asText();
                e.callsign = n.path("callsign").asText("");
                for (JsonNode g : n.path("strippedGroups"))
                    e.strippedGroups.add(g.asText());
                e.state = n.path("state").asText(FLAGGED);
                e.flaggedBy = n.path("flaggedBy").asText("");
                e.flaggedAt = n.path("flaggedAt").asText("");
                e.wipedAt = n.path("wipedAt").asText(null);
                e.outcome = n.path("outcome").asText(null);
                if (!e.uid.isEmpty())
                    entries.put(e.uid, e);
            }
            log.info("takonboard: {} compromised-device records loaded",
                    entries.size());
        } catch (IOException e) {
            // Refuse silently losing flags: keep the file, log loudly.
            log.error("takonboard: cannot read {}: {}", file, e.toString());
        }
    }

    /** Write via a temp file and rename, so a crash never leaves half. */
    private void save() throws IOException {
        final ObjectNode root = json.createObjectNode();
        final ArrayNode arr = root.putArray("devices");
        for (Entry e : entries.values())
            arr.add(toJson(e));
        final Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.createDirectories(file.toAbsolutePath().getParent());
        json.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), root);
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE);
    }
}
