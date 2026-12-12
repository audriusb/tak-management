package tak.server.plugins.takonboard;

import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Results of requests, waiting to be fetched over REST.
 *
 * Why a store: requests arrive as CoT over the client's authenticated TAK
 * stream (that is where we learn who is asking), but answers must not go
 * back as CoT: CoT can be archived and other clients could see a reply
 * addressed by uid. So the answer is parked here under the request's random
 * reqId and the client picks it up via REST (mutual TLS). Only the requester
 * knows the reqId (128 random bits it generated).
 *
 * Each result can be read exactly once and expires after TTL_MS, so
 * generated passwords do not linger in memory.
 */
final class ResultStore {

    /** How long an unfetched result is kept. */
    static final long TTL_MS = 2 * 60_000;

    private static final class Entry {
        final String json;
        final long expires;

        Entry(String json) {
            this.json = json;
            this.expires = System.currentTimeMillis() + TTL_MS;
        }
    }

    private final Map<String, Entry> results = new ConcurrentHashMap<>();

    void put(String reqId, String json) {
        purge();
        results.put(reqId, new Entry(json));
    }

    /** The result for reqId (removed by this call), or null if none/expired. */
    String take(String reqId) {
        purge();
        final Entry e = results.remove(reqId);
        return e == null ? null : e.json;
    }

    private void purge() {
        final long now = System.currentTimeMillis();
        for (Iterator<Entry> it = results.values().iterator(); it.hasNext();)
            if (it.next().expires < now)
                it.remove();
    }
}
