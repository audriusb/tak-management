package com.atakmap.android.takonboard.plugin;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.atakmap.android.maps.MapEvent;
import com.atakmap.android.maps.MapEventDispatcher;
import com.atakmap.android.maps.MapItem;
import com.atakmap.android.maps.MapView;
import com.atakmap.android.video.manager.VideoManager;
import com.atakmap.comms.CommsMapComponent;
import com.atakmap.coremap.cot.event.CotDetail;
import com.atakmap.coremap.cot.event.CotEvent;

import java.lang.reflect.Field;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import gov.tak.api.video.ConnectionEntry;
import gov.tak.api.video.IVideoConnectionManager;

/**
 * Client-side rerouting of video URLs that point into the tailnet.
 *
 * While the plugin is connected, every video URL ATAK holds whose host
 * resolves to a tailnet address (100.64.0.0/10, fd7a:115c:a1e0::/48) gets a
 * local forward, and ATAK's device-local copy of the URL is pointed at it:
 *
 *  - video feeds in ATAK's VideoManager (saved feeds, data packages, TAK
 *    server feed list, feeds attached to markers): rewritten in memory only.
 *    ATAK saves new feeds to disk before telling listeners, so the files
 *    keep the original URL;
 *  - map markers carrying a bare video URL (metadata "videoUrl"): rewritten
 *    on the marker itself, since ATAK rebuilds the feed from it on each play.
 *
 * Nothing changes on the server or for other users: outgoing CoT is passed
 * through ATAK's pre-send hook, which puts the original URLs back before a
 * marker or feed is shared. On stop() (plugin disconnect) every rewrite is
 * undone and all hooks are removed again.
 *
 * TCP-based URLs (rtsp, rtsps, rtmp, rtmps, http, https, tcp) get a TCP
 * forward, srt:// gets a UDP forward (device -> server). udp:// and rtp://
 * feeds are receive-only (the device listens), so they are left alone. The
 * player is not told which RTSP transport to use; it tries what it likes.
 *
 * The original URLs are kept in a small persistent table (per feed/marker
 * UID), so a crash while connected can still be undone, and the local port
 * per tailnet service is remembered so URLs stay stable across reconnects.
 *
 * Known gaps: shares into a TAK mission (data sync) and video feed exports
 * as data packages bypass the pre-send hook and would carry the local URL.
 */
final class VideoRouter implements
        IVideoConnectionManager.ConnectionListener,
        MapEventDispatcher.MapEventDispatchListener,
        CommsMapComponent.PreSendProcessor {

    private static final String TAG = "TakOnboard";
    private static final String PREFS = "takonboard_routes";
    private static final String META_URL = "videoUrl";

    // Prefixes in the persistent table.
    private static final String K_PORT = "port|";     // port|tcp|ip:port -> local port
    private static final String K_ENTRY = "entry|";   // entry|uid -> "addr|port"
    private static final String K_MARKER = "marker|"; // marker|uid -> original url

    /** scheme://[userinfo@]host[:port][rest] ; host may be [ipv6]. */
    private static final Pattern URL = Pattern.compile(
            "^([A-Za-z][A-Za-z0-9+.-]*)://([^/@?#]*@)?(\\[[^\\]]+\\]|[^/:?#]+)(?::(\\d+))?(.*)$",
            Pattern.DOTALL);

    private final Context atakContext;
    private final SharedPreferences prefs;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService exec = Executors.newSingleThreadExecutor();

    // Only touched on the exec thread.
    /** Forwards open in this session: "tcp|ip:port" -> local port. */
    private final Map<String, Integer> active = new HashMap<>();
    /** Local port -> "ip:port", for the generic fallback in outgoing CoT. */
    private final Map<Integer, String> reverse = new HashMap<>();
    private final Map<String, String> resolved = new HashMap<>();

    private volatile boolean running;
    private volatile String serverName; // the loopback name the user entered
    private volatile String takIp;      // tailnet IP of the TAK host
    private CommsMapComponent.PreSendProcessor previous;

    VideoRouter(Context atakContext) {
        this.atakContext = atakContext;
        this.prefs = atakContext.getSharedPreferences(PREFS,
                Context.MODE_PRIVATE);
    }

    // ------------------------------------------------------------ lifecycle

    /**
     * Start rerouting. Call after the tailnet is up and the fixed forwards
     * (TAK, TXT list) are open and registered via registerForward().
     */
    void start(String serverName, String takHost) {
        this.serverName = serverName;
        exec.execute(() -> {
            takIp = tailnetIp(takHost);
            running = true;
            main.post(this::hookAndSweep);
        });
    }

    /**
     * Stop rerouting: undo every rewrite, remove all hooks. Forwards
     * themselves are closed by Go.stop().
     */
    void stop() {
        running = false;
        main.post(() -> {
            unhook();
            restoreAll();
        });
        exec.execute(() -> {
            active.clear();
            reverse.clear();
        });
    }

    /**
     * Tell the router about a forward opened elsewhere (TAK ports, TXT
     * list), so feeds pointing at the same service reuse it.
     */
    void registerForward(boolean udp, String host, int port, int localPort) {
        exec.execute(() -> {
            final String ip = tailnetIp(host);
            if (ip == null)
                return;
            active.put(key(udp, ip, port), localPort);
            reverse.put(localPort, ip + ":" + port);
        });
    }

    /** Undo leftovers of a session that ended without stop() (crash). */
    void restoreLeftovers() {
        main.post(this::restoreAll);
    }

    // ----------------------------------------------------------------- hooks

    private void hookAndSweep() {
        if (!running)
            return;
        final VideoManager vm = VideoManager.getInstance();
        if (vm != null) {
            vm.addConnectionListener(this);
            for (ConnectionEntry e : vm.getConnectionEntries(null, false))
                routeEntryLater(e);
        }
        final MapView mv = MapView.getMapView();
        if (mv != null) {
            final MapEventDispatcher d = mv.getMapEventDispatcher();
            d.addMapEventListener(MapEvent.ITEM_ADDED, this);
            d.addMapEventListener(MapEvent.ITEM_REFRESH, this);
            mv.getRootGroup().deepForEachItem(item -> {
                routeMarkerLater(item);
                return false; // keep iterating
            });
        }
        // ATAK has a single pre-send slot: remember whoever was there and
        // call them after our fix-ups, and give the slot back on stop.
        final CommsMapComponent cmc = CommsMapComponent.getInstance();
        if (cmc != null) {
            CommsMapComponent.PreSendProcessor cur = currentPreSend(cmc);
            // Never chain to another VideoRouter (or ourselves): a second
            // instance (plugin reloaded, a second connect) would otherwise
            // link the two in a loop, and every outgoing CoT recursed until
            // ATAK died with a StackOverflowError. Take over whatever that
            // instance was chaining to instead.
            if (cur instanceof VideoRouter)
                cur = ((VideoRouter) cur).previous;
            previous = cur;
            cmc.registerPreSendProcessor(this);
        }
    }

    private void unhook() {
        final VideoManager vm = VideoManager.getInstance();
        if (vm != null)
            vm.removeConnectionListener(this);
        final MapView mv = MapView.getMapView();
        if (mv != null) {
            final MapEventDispatcher d = mv.getMapEventDispatcher();
            d.removeMapEventListener(MapEvent.ITEM_ADDED, this);
            d.removeMapEventListener(MapEvent.ITEM_REFRESH, this);
        }
        final CommsMapComponent cmc = CommsMapComponent.getInstance();
        if (cmc != null && currentPreSend(cmc) instanceof VideoRouter)
            // Ours (this or another stale VideoRouter): hand the slot back
            // to the non-VideoRouter processor that was there before.
            cmc.registerPreSendProcessor(previous);
        previous = null;
    }

    /** Read CommsMapComponent's private pre-send slot (found by type). */
    private static CommsMapComponent.PreSendProcessor currentPreSend(
            CommsMapComponent cmc) {
        try {
            for (Field f : CommsMapComponent.class.getDeclaredFields()) {
                if (f.getType() == CommsMapComponent.PreSendProcessor.class) {
                    f.setAccessible(true);
                    return (CommsMapComponent.PreSendProcessor) f.get(cmc);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "cannot read existing pre-send processor: " + e);
        }
        return null;
    }

    @Override
    public void onEntryAdded(ConnectionEntry entry) {
        routeEntryLater(entry);
    }

    @Override
    public void onEntryRemoved(ConnectionEntry entry) {
        if (entry != null)
            removeOriginal(K_ENTRY + entry.getUID());
    }

    @Override
    public void onMapEvent(MapEvent event) {
        final MapItem item = event.getItem();
        if (item != null)
            routeMarkerLater(item);
    }

    // ------------------------------------------------------------ video feeds

    private void routeEntryLater(ConnectionEntry e) {
        if (e == null || !running)
            return;
        exec.execute(() -> routeEntry(e));
    }

    private void routeEntry(ConnectionEntry e) {
        if (!running)
            return;
        final String uid = e.getUID();
        if (uid == null)
            return;
        // Protocol by name: its enum lives in a non-public SDK class.
        // Its toString() is the lower-case URL scheme ("rtsp", "srt", ...),
        // not the constant name; the constant names are obfuscated in
        // release ATAK anyway. Lower-case defensively in case that changes.
        final boolean udp;
        final String p = String.valueOf(e.getProtocol())
                .toLowerCase(java.util.Locale.ROOT);
        switch (p) {
            case "rtsp": case "rtmp": case "rtmps": case "http": case "https":
            case "tcp":
                udp = false;
                break;
            case "srt":
                udp = true;
                break;
            default:
                return; // udp/rtp listen locally, files/directories are local
        }

        // Already rewritten (e.g. leftover after a crash)? Work from the
        // stored original so the forward is recreated for it.
        String addr = e.getAddress();
        int port = e.getPort();
        final String orig = prefs.getString(K_ENTRY + uid, null);
        if (orig != null && isLocal(addr)) {
            final int bar = orig.lastIndexOf('|');
            addr = orig.substring(0, bar);
            port = Integer.parseInt(orig.substring(bar + 1));
        } else if (isLocal(addr)) {
            return; // points at the device itself, nothing to do
        }
        final int effPort = port > 0 ? port : defaultPort(p);
        if (effPort <= 0)
            return;

        final String ip = tailnetIp(addr);
        if (ip == null)
            return; // not a tailnet host: leave the URL alone

        final int local = ensureForward(udp, ip, effPort);
        if (local <= 0)
            return;

        final String host = localHost(ip, effPort, local);
        if (host.equals(e.getAddress()) && local == e.getPort())
            return; // already in place
        if (orig == null)
            putOriginal(K_ENTRY + uid, e.getAddress() + "|" + e.getPort());
        e.setAddress(host);
        e.setPort(local);
        Log.d(TAG, "video feed " + uid + " -> " + host + ":" + local);
    }

    // ---------------------------------------------------------- map markers

    private void routeMarkerLater(MapItem item) {
        if (!running)
            return;
        final String url = item.getMetaString(META_URL, null);
        if (url == null || url.isEmpty() || "None".equals(url))
            return;
        final String uid = item.getUID();
        exec.execute(() -> {
            final String routed = routeUrl(K_MARKER + uid, url);
            if (routed != null)
                main.post(() -> {
                    // Only if the marker still carries what we looked at.
                    if (running && url.equals(item.getMetaString(META_URL, null)))
                        item.setMetaString(META_URL, routed);
                });
        });
    }

    /**
     * Route a URL string. Returns the rewritten URL, or null to leave it.
     * Stores the original under origKey.
     */
    private String routeUrl(String origKey, String url) {
        if (!running)
            return null;
        String work = url;
        final String orig = prefs.getString(origKey, null);
        Matcher m = URL.matcher(work);
        if (!m.matches())
            return null;
        if (isLocal(stripBrackets(m.group(3)))) {
            if (orig == null)
                return null; // genuinely local URL
            work = orig;     // leftover rewrite: rebuild from the original
            m = URL.matcher(work);
            if (!m.matches())
                return null;
        }
        final String scheme = m.group(1).toLowerCase();
        final boolean udp;
        switch (scheme) {
            case "rtsp": case "rtsps": case "rtmp": case "rtmps":
            case "http": case "https": case "tcp":
                udp = false;
                break;
            case "srt":
                udp = true;
                break;
            default:
                return null; // udp://, rtp://, file://, ...
        }
        final int port = m.group(4) != null ? Integer.parseInt(m.group(4))
                : defaultPort(scheme);
        if (port <= 0)
            return null;
        final String ip = tailnetIp(stripBrackets(m.group(3)));
        if (ip == null)
            return null;
        final int local = ensureForward(udp, ip, port);
        if (local <= 0)
            return null;

        final String userinfo = m.group(2) == null ? "" : m.group(2);
        final String routed = m.group(1) + "://" + userinfo
                + localHost(ip, port, local) + ":" + local + m.group(5);
        if (routed.equals(url))
            return null;
        if (orig == null)
            putOriginal(origKey, url);
        Log.d(TAG, "video url " + origKey + " -> " + routed);
        return routed;
    }

    // --------------------------------------------------------- outgoing CoT

    /**
     * Called by ATAK for every CoT it sends: put original URLs back so
     * nothing local leaves the device. Then hand over to the processor
     * that was registered before us.
     */
    /** Re-entrancy guard: see processCotEvent. */
    private static final ThreadLocal<Boolean> IN_PRE_SEND =
            new ThreadLocal<>();

    @Override
    public void processCotEvent(CotEvent event, String[] toUIDs) {
        // Belt and braces against a processor chain that leads back here
        // (see hookAndSweep): never process the same send twice on a thread.
        if (Boolean.TRUE.equals(IN_PRE_SEND.get()))
            return;
        IN_PRE_SEND.set(Boolean.TRUE);
        try {
            processCotEventOnce(event, toUIDs);
        } finally {
            IN_PRE_SEND.remove();
        }
    }

    private void processCotEventOnce(CotEvent event, String[] toUIDs) {
        try {
            final CotDetail d = event == null ? null : event.getDetail();
            if (d != null)
                fixOutgoing(d, event.getUID());
        } catch (Exception e) {
            Log.w(TAG, "outgoing CoT fix failed", e);
        }
        final CommsMapComponent.PreSendProcessor prev = previous;
        if (prev != null)
            prev.processCotEvent(event, toUIDs);
    }

    private void fixOutgoing(CotDetail detail, String eventUid) {
        for (CotDetail video : detail.getChildrenByName("__video")) {
            final String url = video.getAttribute("url");
            final Matcher um = url == null ? null : URL.matcher(url);
            // Only touch URLs that point at this device, i.e. our rewrites;
            // a URL the user has since edited must go out as it is.
            if (um != null && um.matches()
                    && isLocal(stripBrackets(um.group(3)))) {
                final String orig = prefs.getString(K_MARKER + eventUid, null);
                final String fixed = orig != null ? orig : reverseUrl(url);
                if (fixed != null)
                    video.setAttribute("url", fixed);
            }
            for (CotDetail ce : video.getChildrenByName("ConnectionEntry")) {
                final String uid = ce.getAttribute("uid");
                final String orig = uid == null ? null
                        : prefs.getString(K_ENTRY + uid, null);
                if (orig != null) {
                    final int bar = orig.lastIndexOf('|');
                    ce.setAttribute("address", orig.substring(0, bar));
                    ce.setAttribute("port", orig.substring(bar + 1));
                } else if (isLocal(ce.getAttribute("address"))) {
                    // No record (shouldn't happen): fall back to the route
                    // table, which knows the tailnet IP behind a local port.
                    try {
                        final String target = reverse.get(
                                Integer.parseInt(ce.getAttribute("port")));
                        if (target != null) {
                            final int c = target.lastIndexOf(':');
                            ce.setAttribute("address", target.substring(0, c));
                            ce.setAttribute("port", target.substring(c + 1));
                        }
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        }
    }

    /** Map a routed URL back via the port table; null if not ours. */
    private String reverseUrl(String url) {
        final Matcher m = URL.matcher(url);
        if (!m.matches() || m.group(4) == null
                || !isLocal(stripBrackets(m.group(3))))
            return null;
        final String target = reverse.get(Integer.parseInt(m.group(4)));
        if (target == null)
            return null;
        final String userinfo = m.group(2) == null ? "" : m.group(2);
        return m.group(1) + "://" + userinfo + target + m.group(5);
    }

    // ---------------------------------------------------------------- restore

    /** Put every rewritten feed and marker back (main thread). */
    private void restoreAll() {
        final VideoManager vm = VideoManager.getInstance();
        final MapView mv = MapView.getMapView();
        final SharedPreferences.Editor ed = prefs.edit();
        int n = 0;
        for (Map.Entry<String, ?> kv : new HashMap<>(prefs.getAll()).entrySet()) {
            final String k = kv.getKey();
            final String v = String.valueOf(kv.getValue());
            if (k.startsWith(K_ENTRY)) {
                final ConnectionEntry e = vm == null ? null
                        : vm.getConnectionEntry(k.substring(K_ENTRY.length()));
                if (e != null && isLocal(e.getAddress())) {
                    final int bar = v.lastIndexOf('|');
                    e.setAddress(v.substring(0, bar));
                    e.setPort(Integer.parseInt(v.substring(bar + 1)));
                    n++;
                }
                ed.remove(k);
            } else if (k.startsWith(K_MARKER)) {
                final MapItem item = mv == null ? null
                        : mv.getRootGroup().deepFindUID(
                                k.substring(K_MARKER.length()));
                if (item != null) {
                    final String cur = item.getMetaString(META_URL, null);
                    final Matcher m = cur == null ? null : URL.matcher(cur);
                    if (m != null && m.matches()
                            && isLocal(stripBrackets(m.group(3)))) {
                        item.setMetaString(META_URL, v);
                        n++;
                    }
                }
                ed.remove(k);
            }
        }
        ed.apply();
        if (n > 0)
            Log.d(TAG, "restored " + n + " video URLs");
    }

    // ---------------------------------------------------------------- helpers

    /**
     * Make sure a forward to ip:port exists; returns the local port.
     * Prefers the port used last time, then the same number, then any.
     */
    private int ensureForward(boolean udp, String ip, int port) {
        final String key = key(udp, ip, port);
        final Integer open = active.get(key);
        if (open != null)
            return open;
        final List<Integer> candidates = new ArrayList<>();
        final int remembered = prefs.getInt(K_PORT + key, -1);
        if (remembered > 0)
            candidates.add(remembered);
        if (port >= 1024 && !candidates.contains(port))
            candidates.add(port);
        candidates.add(0); // 0 = pick a free one
        final String target = (ip.contains(":") ? "[" + ip + "]" : ip)
                + ":" + port;
        for (int c : candidates) {
            try {
                final int p = c == 0 ? freePort(udp) : c;
                if (reverse.containsKey(p) && !target.equals(reverse.get(p)))
                    continue; // used by another route this session
                if (udp)
                    Go.forwardUDP(p, target);
                else
                    Go.forward(p, target);
                active.put(key, p);
                reverse.put(p, ip + ":" + port);
                prefs.edit().putInt(K_PORT + key, p).apply();
                Log.d(TAG, (udp ? "udp" : "tcp") + " forward " + p + " -> "
                        + target);
                return p;
            } catch (Exception e) {
                // in use (by us or another app): try the next candidate
            }
        }
        Log.w(TAG, "no local port for " + target);
        return -1;
    }

    private static int freePort(boolean udp) throws Exception {
        if (udp) {
            try (DatagramSocket s = new DatagramSocket(0)) {
                return s.getLocalPort();
            }
        }
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    /**
     * Host to put in a rewritten URL: the loopback name the user entered
     * when the service is on the TAK host under its own port (so TLS names
     * like the wildcard certificate still match), else 127.0.0.1.
     */
    private String localHost(String ip, int port, int local) {
        final String name = serverName;
        if (name != null && ip.equals(takIp) && port == local)
            return name;
        return "127.0.0.1";
    }

    /** Tailnet IP of host, or null if it is not a tailnet host. Cached. */
    private String tailnetIp(String host) {
        if (host == null || host.isEmpty())
            return null;
        final String h = host.toLowerCase();
        if (resolved.containsKey(h))
            return resolved.get(h);
        String ip = null;
        try {
            for (InetAddress a : InetAddress.getAllByName(h)) {
                if (isTailnet(a)) {
                    ip = a.getHostAddress();
                    break;
                }
            }
        } catch (Exception e) {
            // unresolvable: not ours
        }
        resolved.put(h, ip);
        return ip;
    }

    /** 100.64.0.0/10 (IPv4) or fd7a:115c:a1e0::/48 (Tailscale IPv6). */
    private static boolean isTailnet(InetAddress a) {
        final byte[] b = a.getAddress();
        if (a instanceof Inet4Address)
            return (b[0] & 0xff) == 100 && (b[1] & 0xc0) == 64;
        if (a instanceof Inet6Address)
            return (b[0] & 0xff) == 0xfd && (b[1] & 0xff) == 0x7a
                    && (b[2] & 0xff) == 0x11 && (b[3] & 0xff) == 0x5c
                    && (b[4] & 0xff) == 0xa1 && (b[5] & 0xff) == 0xe0;
        return false;
    }

    /** Whether a host names this device (loopback or our loopback name). */
    private boolean isLocal(String host) {
        if (host == null)
            return false;
        final String h = host.toLowerCase();
        return h.equals("127.0.0.1") || h.equals("localhost")
                || h.equals("::1") || h.equals(serverName);
    }

    private static String stripBrackets(String host) {
        return host.startsWith("[") && host.endsWith("]")
                ? host.substring(1, host.length() - 1)
                : host;
    }

    private static int defaultPort(String scheme) {
        switch (scheme.toLowerCase()) {
            case "rtsp": return 554;
            case "rtsps": return 322;
            case "rtmp": return 1935;
            case "rtmps": return 443;
            case "http": return 80;
            case "https": return 443;
            default: return -1; // tcp, srt, ...: must carry a port
        }
    }

    private static String key(boolean udp, String ip, int port) {
        return (udp ? "udp|" : "tcp|") + ip + ":" + port;
    }

    private void putOriginal(String key, String value) {
        prefs.edit().putString(key, value).apply();
    }

    private void removeOriginal(String key) {
        prefs.edit().remove(key).apply();
    }
}
