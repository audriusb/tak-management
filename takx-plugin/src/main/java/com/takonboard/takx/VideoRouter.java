package com.takonboard.takx;

import gov.tak.api.comms.commo.ICommonCommoManager;
import gov.tak.api.comms.commo.ICotEventInterceptor;
import gov.tak.api.cot.event.CotDetail;
import gov.tak.api.cot.event.CotEvent;
import gov.tak.api.video.ConnectionEntry;
import gov.takx.api.media.IMedia;
import gov.takx.api.media.IMediaManager;
import gov.takx.api.media.IMediaManagerListener;
import gov.takx.api.media.IVideo;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * TAKX counterpart of the Android VideoRouter: video feeds whose host
 * resolves to a tailnet address get a local forward through our tunnel,
 * and TAKX's copy of the feed is pointed at it.
 *
 * Which URLs: decided by address, not by a list. A feed's host is looked
 * up in DNS; if it is in 100.64.0.0/10 or fd7a:115c:a1e0::/48 (tailnet),
 * it is rewritten to 127.0.0.1:&lt;local port&gt;, else left alone.
 * TCP schemes (rtsp, rtsps, rtmp, rtmps, http, https, tcp) get a TCP
 * forward, srt:// a UDP one; udp:// and rtp:// (the client listens) and
 * local files are never touched.
 *
 * Where: TAKX keeps every feed as an IVideo in its media manager; its
 * player opens {@link IMedia#getSourceUri()}. We rewrite that URI and the
 * feed's ConnectionEntry (address/port), for feeds already there when we
 * start and for every feed added later (markers with __video, data
 * packages, manual entries).
 *
 * Nothing leaves this computer rewritten: a CoT interceptor puts the
 * original URL/address back into outgoing __video details, and stop()
 * (disconnect) restores every feed. Originals are also kept in a small
 * file, so a TAKX crash while connected is undone on the next start.
 */
final class VideoRouter implements IMediaManagerListener,
        ICotEventInterceptor {

    private static final String TAG = "TakOnboard";

    // Keys in the persistent table.
    private static final String K_PORT = "port|"; // port|tcp|ip:port -> local
    private static final String K_URI = "uri|";   // uri|key -> original URI
    private static final String K_CE = "ce|";     // ce|uid -> "addr|port"

    /** scheme://[userinfo@]host[:port][rest]; host may be [ipv6]. */
    private static final Pattern URL = Pattern.compile(
            "^([A-Za-z][A-Za-z0-9+.-]*)://([^/@?#]*@)?(\\[[^\\]]+\\]|[^/:?#]+)"
                    + "(?::(\\d+))?(.*)$", Pattern.DOTALL);

    private final IMediaManager media;
    private final ICommonCommoManager commo;
    private final File tableFile;
    private final Properties table = new Properties();
    /** All rewrites and forwards happen on this one thread. */
    private final ExecutorService exec = Executors.newSingleThreadExecutor(
            r -> {
                // Daemon: the connector's teardown (on TAKX exit) still
                // queues stop() here, so this pool is never shut down.
                final Thread t = new Thread(r, "takonboard-video");
                t.setDaemon(true);
                return t;
            });

    // exec thread only
    /** Forwards open in this session: "tcp|ip:port" -> local port. */
    private final Map<String, Integer> active = new HashMap<>();
    /** Local port -> "ip:port", to map local URLs back. */
    private final Map<Integer, String> reverse = new HashMap<>();
    private final Map<String, String> resolved = new HashMap<>();

    private volatile boolean running;

    VideoRouter(File dataDir, IMediaManager media,
            ICommonCommoManager commo) {
        this.media = media;
        this.commo = commo;
        this.tableFile = new File(dataDir, "video-routes.properties");
        try (FileInputStream in = new FileInputStream(tableFile)) {
            table.load(in);
        } catch (Exception ignored) {
            // first run
        }
    }

    // ------------------------------------------------------------ lifecycle

    /**
     * Tell the router about a forward the connector opened (TAK ports, TXT
     * extras), so feeds for the same service reuse it.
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

    /** Start rerouting (tunnel up, fixed forwards registered). */
    void start() {
        exec.execute(() -> {
            running = true;
            media.addMediaManagerListener(this);
            commo.addCotEventInterceptor(this);
            for (IMedia m : media.getAllMedia())
                route(m);
        });
    }

    /** Stop: undo every rewrite, drop hooks. Forwards close with the tunnel. */
    void stop() {
        running = false;
        exec.execute(() -> {
            try {
                media.removeMediaManagerListener(this);
                commo.removeCotEventInterceptor(this);
            } catch (Exception e) {
                Log.w(TAG, "video hooks removal failed: " + e);
            }
            restoreAll();
            active.clear();
            reverse.clear();
            resolved.clear();
        });
    }

    /** Undo leftovers of a session that ended without stop() (crash). */
    void restoreLeftovers() {
        exec.execute(this::restoreAll);
    }

    // ------------------------------------------------------- media manager

    @Override
    public void mediaAdded(IMedia m) {
        if (running)
            exec.execute(() -> route(m));
    }

    @Override
    public void mediaRemoved(IMedia m) {
        // keep originals: the same feed may come back (marker update)
    }

    @Override
    public void mediaDownloadRequested(IMedia m) {
    }

    @Override
    public void mediaCleared() {
    }

    @Override
    public void serviceStopped() {
    }

    /** Rewrite one feed if it points into the tailnet. exec thread. */
    private void route(IMedia m) {
        if (!running || !(m instanceof IVideo))
            return;
        final IVideo v = (IVideo) m;
        try {
            final URI src = v.getSourceUri();
            final String key = K_URI + m.getKeyOfSource() + "|" + m.getKey();
            if (src != null) {
                final String routed = routeUrl(key, src.toString());
                if (routed != null) {
                    v.setSourceUri(new URI(routed));
                    Log.i(TAG, "video " + m.getName() + " -> " + routed);
                }
            }
            final ConnectionEntry ce = v.getConnectionEntry();
            if (ce != null)
                routeEntry(ce);
        } catch (Exception e) {
            Log.w(TAG, "video reroute failed for " + m.getName() + ": " + e);
        }
    }

    private void routeEntry(ConnectionEntry e) {
        final String uid = e.getUID();
        if (uid == null)
            return;
        final String p = String.valueOf(e.getProtocol())
                .toLowerCase(Locale.ROOT);
        final Boolean udp = transport(p);
        if (udp == null)
            return;
        String addr = e.getAddress();
        int port = e.getPort();
        final String orig = table.getProperty(K_CE + uid);
        if (orig != null && isLocal(addr)) {
            final int bar = orig.lastIndexOf('|');
            addr = orig.substring(0, bar);
            port = Integer.parseInt(orig.substring(bar + 1));
        } else if (isLocal(addr)) {
            return;
        }
        final int effPort = port > 0 ? port : defaultPort(p);
        final String ip = effPort > 0 ? tailnetIp(addr) : null;
        if (ip == null)
            return;
        final int local = ensureForward(udp, ip, effPort);
        if (local <= 0)
            return;
        if ("127.0.0.1".equals(e.getAddress()) && local == e.getPort())
            return;
        if (orig == null)
            put(K_CE + uid, e.getAddress() + "|" + e.getPort());
        e.setAddress("127.0.0.1");
        e.setPort(local);
    }

    /** Rewritten URL, or null to leave it. Stores the original. */
    private String routeUrl(String origKey, String url) {
        String work = url;
        final String orig = table.getProperty(origKey);
        Matcher m = URL.matcher(work);
        if (!m.matches())
            return null;
        if (isLocal(strip(m.group(3)))) {
            if (orig == null)
                return null; // genuinely local
            work = orig;     // leftover: rebuild from the original
            m = URL.matcher(work);
            if (!m.matches())
                return null;
        }
        final String scheme = m.group(1).toLowerCase(Locale.ROOT);
        final Boolean udp = transport(scheme);
        if (udp == null)
            return null;
        final int port = m.group(4) != null ? Integer.parseInt(m.group(4))
                : defaultPort(scheme);
        if (port <= 0)
            return null;
        final String ip = tailnetIp(strip(m.group(3)));
        if (ip == null)
            return null;
        final int local = ensureForward(udp, ip, port);
        if (local <= 0)
            return null;
        final String userinfo = m.group(2) == null ? "" : m.group(2);
        final String routed = m.group(1) + "://" + userinfo + "127.0.0.1:"
                + local + m.group(5);
        if (routed.equals(url))
            return null;
        if (orig == null)
            put(origKey, url);
        return routed;
    }

    // --------------------------------------------------------- outgoing CoT

    /** Put original URLs back before a marker/feed leaves this computer. */
    @Override
    public void onSend(CotEvent event) {
        try {
            final CotDetail d = event == null ? null : event.getDetail();
            if (d == null)
                return;
            for (CotDetail video : d.getChildrenByName("__video")) {
                final String url = video.getAttribute("url");
                final String fixed = url == null ? null : originalUrl(url);
                if (fixed != null)
                    video.setAttribute("url", fixed);
                for (CotDetail ce : video.getChildrenByName("ConnectionEntry")) {
                    final String uid = ce.getAttribute("uid");
                    String orig = uid == null ? null
                            : table.getProperty(K_CE + uid);
                    if (orig == null && isLocal(ce.getAttribute("address"))) {
                        try {
                            final String t = reverse.get(Integer.parseInt(
                                    ce.getAttribute("port")));
                            if (t != null)
                                orig = t.substring(0, t.lastIndexOf(':')) + "|"
                                        + t.substring(t.lastIndexOf(':') + 1);
                        } catch (NumberFormatException ignored) {
                        }
                    }
                    if (orig != null && isLocal(ce.getAttribute("address"))) {
                        final int bar = orig.lastIndexOf('|');
                        ce.setAttribute("address", orig.substring(0, bar));
                        ce.setAttribute("port", orig.substring(bar + 1));
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "outgoing video fix failed: " + e);
        }
    }

    /** Original of a local URL we produced, or null. */
    private String originalUrl(String url) {
        final Matcher m = URL.matcher(url);
        if (!m.matches() || !isLocal(strip(m.group(3))))
            return null;
        for (String k : table.stringPropertyNames())
            if (k.startsWith(K_URI)) {
                final String orig = table.getProperty(k);
                final String routed = routeLookup(orig);
                if (url.equals(routed))
                    return orig;
            }
        if (m.group(4) == null)
            return null;
        final String t = reverse.get(Integer.parseInt(m.group(4)));
        if (t == null)
            return null;
        final String userinfo = m.group(2) == null ? "" : m.group(2);
        return m.group(1) + "://" + userinfo + t + m.group(5);
    }

    /** The local URL an original maps to right now (no new forwards). */
    private String routeLookup(String orig) {
        final Matcher m = URL.matcher(orig);
        if (!m.matches())
            return null;
        final String scheme = m.group(1).toLowerCase(Locale.ROOT);
        final Boolean udp = transport(scheme);
        final String ip = resolved.get(strip(m.group(3)).toLowerCase(Locale.ROOT));
        if (udp == null || ip == null)
            return null;
        final int port = m.group(4) != null ? Integer.parseInt(m.group(4))
                : defaultPort(scheme);
        final Integer local = active.get(key(udp, ip, port));
        if (local == null)
            return null;
        final String userinfo = m.group(2) == null ? "" : m.group(2);
        return m.group(1) + "://" + userinfo + "127.0.0.1:" + local
                + m.group(5);
    }

    // ---------------------------------------------------------------- restore

    private void restoreAll() {
        int n = 0;
        try {
            for (IMedia m : media.getAllMedia()) {
                if (!(m instanceof IVideo))
                    continue;
                final IVideo v = (IVideo) m;
                final String orig = table.getProperty(K_URI
                        + m.getKeyOfSource() + "|" + m.getKey());
                final URI cur = v.getSourceUri();
                if (orig != null && cur != null) {
                    final Matcher cm = URL.matcher(cur.toString());
                    if (cm.matches() && isLocal(strip(cm.group(3)))) {
                        v.setSourceUri(new URI(orig));
                        n++;
                    }
                }
                final ConnectionEntry ce = v.getConnectionEntry();
                final String co = ce == null || ce.getUID() == null ? null
                        : table.getProperty(K_CE + ce.getUID());
                if (co != null && isLocal(ce.getAddress())) {
                    final int bar = co.lastIndexOf('|');
                    ce.setAddress(co.substring(0, bar));
                    ce.setPort(Integer.parseInt(co.substring(bar + 1)));
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "video restore failed: " + e);
        }
        // Keep the remembered local ports, drop the originals.
        table.stringPropertyNames().stream()
                .filter(k -> !k.startsWith(K_PORT))
                .forEach(table::remove);
        save();
        if (n > 0)
            Log.i(TAG, "restored " + n + " video URLs");
    }

    // ---------------------------------------------------------------- helpers

    /** false = TCP forward, true = UDP forward, null = leave alone. */
    private static Boolean transport(String scheme) {
        switch (scheme) {
            case "rtsp": case "rtsps": case "rtmp": case "rtmps":
            case "http": case "https": case "tcp":
                return false;
            case "srt":
                return true;
            default:
                return null;
        }
    }

    /**
     * A forward to ip:port; returns the local port. Prefers the port used
     * last time, then the same number, then any free one (8554 may well be
     * taken on a desktop).
     */
    private int ensureForward(boolean udp, String ip, int port) {
        final String key = key(udp, ip, port);
        final Integer open = active.get(key);
        if (open != null)
            return open;
        final List<Integer> candidates = new ArrayList<>();
        final String remembered = table.getProperty(K_PORT + key);
        if (remembered != null)
            candidates.add(Integer.parseInt(remembered));
        if (port >= 1024 && !candidates.contains(port))
            candidates.add(port);
        candidates.add(0);
        final String target = (ip.contains(":") ? "[" + ip + "]" : ip) + ":"
                + port;
        for (int c : candidates) {
            try {
                final int p = c == 0 ? freePort(udp) : c;
                if (reverse.containsKey(p) && !target.equals(reverse.get(p)))
                    continue;
                if (udp)
                    Tailnet.forwardUdp(p, target);
                else
                    Tailnet.forward(p, target);
                active.put(key, p);
                reverse.put(p, ip + ":" + port);
                put(K_PORT + key, String.valueOf(p));
                Log.i(TAG, (udp ? "udp" : "tcp") + " video forward " + p
                        + " -> " + target);
                return p;
            } catch (Exception e) {
                // busy: next candidate
            }
        }
        Log.w(TAG, "no local port for " + target);
        return -1;
    }

    private static int freePort(boolean udp) throws Exception {
        if (udp)
            try (DatagramSocket s = new DatagramSocket(0)) {
                return s.getLocalPort();
            }
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    /** Tailnet IP of host, or null if it is not a tailnet host. Cached. */
    private String tailnetIp(String host) {
        if (host == null || host.isEmpty())
            return null;
        final String h = host.toLowerCase(Locale.ROOT);
        if (resolved.containsKey(h))
            return resolved.get(h);
        String ip = null;
        try {
            for (InetAddress a : InetAddress.getAllByName(h))
                if (isTailnet(a)) {
                    ip = a.getHostAddress();
                    break;
                }
        } catch (Exception e) {
            // unresolvable: not ours
        }
        resolved.put(h, ip);
        return ip;
    }

    /** 100.64.0.0/10 or fd7a:115c:a1e0::/48. */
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

    private static boolean isLocal(String host) {
        if (host == null)
            return false;
        final String h = host.toLowerCase(Locale.ROOT);
        return h.equals("127.0.0.1") || h.equals("localhost")
                || h.equals("::1");
    }

    private static String strip(String host) {
        return host.startsWith("[") && host.endsWith("]")
                ? host.substring(1, host.length() - 1) : host;
    }

    private static int defaultPort(String scheme) {
        switch (scheme) {
            case "rtsp": return 554;
            case "rtsps": return 322;
            case "rtmp": return 1935;
            case "rtmps": return 443;
            case "http": return 80;
            case "https": return 443;
            default: return -1;
        }
    }

    private static String key(boolean udp, String ip, int port) {
        return (udp ? "udp|" : "tcp|") + ip + ":" + port;
    }

    private void put(String k, String v) {
        table.setProperty(k, v);
        save();
    }

    private void save() {
        try (FileOutputStream out = new FileOutputStream(tableFile)) {
            table.store(out, "TAK Onboard video reroutes");
        } catch (Exception e) {
            Log.w(TAG, "cannot save video routes: " + e);
        }
    }
}
