package com.atakmap.android.takonboard.plugin;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.DnsResolver;
import android.net.LinkProperties;
import android.net.Network;
import android.os.Build;
import android.os.CancellationSignal;

import java.io.ByteArrayOutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Minimal DNS SRV lookup.
 *
 * Java on Android has no SRV API (no JNDI), and Go's own resolver does not
 * work inside an Android app (there is no /etc/resolv.conf), so we build the
 * query ourselves and send it through the platform:
 *  - Android 10+ : DnsResolver.rawQuery, which honours Private DNS, VPNs and
 *                  per-network DNS exactly like normal app lookups;
 *  - older       : plain UDP to the active network's DNS servers.
 *
 * Only what this plugin needs is implemented: one question, SRV answers,
 * lowest priority wins (weights are ignored, we expect a single record).
 */
final class SrvResolver {

    /** A resolved SRV target. */
    static final class Srv {
        final String host;
        final int port;

        Srv(String host, int port) {
            this.host = host;
            this.port = port;
        }

        @Override
        public String toString() {
            return host + ":" + port;
        }
    }

    private static final int TYPE_SRV = 33;
    private static final int TYPE_TXT = 16;
    private static final int CLASS_IN = 1;
    private static final int TIMEOUT_MS = 5000;

    private final Context context;

    SrvResolver(Context context) {
        this.context = context;
    }

    /**
     * Look up e.g. "_tak._tcp.server.example.com".
     *
     * @return the best SRV target, or null if the record does not exist
     *         (absence is normal: callers fall back to defaults)
     */
    Srv lookup(String name) throws Exception {
        return parseBestSrv(query(name, TYPE_SRV));
    }

    /**
     * Look up the TXT strings of a name, e.g. "_tailnet-forwards.server".
     * Each TXT record's character-strings are joined; one entry per record.
     *
     * @return the strings (empty if the record does not exist)
     */
    List<String> lookupTxt(String name) throws Exception {
        return parseTxt(query(name, TYPE_TXT));
    }

    private byte[] query(String name, int type) throws Exception {
        return Build.VERSION.SDK_INT >= 29
                ? queryPlatform(name, type)
                : queryUdp(name, type);
    }

    // ---- transport -------------------------------------------------------

    private byte[] queryPlatform(String name, int type) throws Exception {
        final CompletableFuture<byte[]> result = new CompletableFuture<>();
        // network = null means "the app's default network", same as a normal
        // InetAddress lookup would use.
        DnsResolver.getInstance().rawQuery(null, name, CLASS_IN, type,
                DnsResolver.FLAG_EMPTY, Runnable::run, new CancellationSignal(),
                new DnsResolver.Callback<byte[]>() {
                    @Override
                    public void onAnswer(byte[] answer, int rcode) {
                        result.complete(answer);
                    }

                    @Override
                    public void onError(DnsResolver.DnsException error) {
                        result.completeExceptionally(error);
                    }
                });
        return result.get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
    }

    private byte[] queryUdp(String name, int type) throws Exception {
        final ConnectivityManager cm = (ConnectivityManager) context
                .getSystemService(Context.CONNECTIVITY_SERVICE);
        final Network net = cm.getActiveNetwork();
        final LinkProperties lp = net == null ? null : cm.getLinkProperties(net);
        if (lp == null)
            throw new IllegalStateException("no active network");
        final List<InetAddress> servers = lp.getDnsServers();

        final byte[] query = buildQuery(name, type);
        Exception last = new IllegalStateException("no DNS servers");
        for (InetAddress server : servers) {
            try (DatagramSocket s = new DatagramSocket()) {
                // Bind to the active network so the query follows the same
                // path as the rest of the device's traffic.
                net.bindSocket(s);
                s.setSoTimeout(TIMEOUT_MS);
                s.send(new DatagramPacket(query, query.length, server, 53));
                final byte[] buf = new byte[4096];
                final DatagramPacket p = new DatagramPacket(buf, buf.length);
                s.receive(p);
                final byte[] out = new byte[p.getLength()];
                System.arraycopy(buf, 0, out, 0, out.length);
                return out;
            } catch (Exception e) {
                last = e; // try the next server
            }
        }
        throw last;
    }

    // ---- wire format -----------------------------------------------------

    /** Build a standard recursive query for (name, IN, type). */
    private static byte[] buildQuery(String name, int type) {
        final ByteArrayOutputStream b = new ByteArrayOutputStream();
        final byte[] id = new byte[2];
        new SecureRandom().nextBytes(id);
        b.write(id, 0, 2);
        b.write(0x01); // flags: RD (recursion desired)
        b.write(0x00);
        b.write(0); b.write(1); // QDCOUNT = 1
        b.write(0); b.write(0); // ANCOUNT
        b.write(0); b.write(0); // NSCOUNT
        b.write(0); b.write(0); // ARCOUNT
        for (String label : name.split("\\.")) {
            final byte[] l = label.getBytes(StandardCharsets.US_ASCII);
            b.write(l.length);
            b.write(l, 0, l.length);
        }
        b.write(0); // root label
        b.write(0); b.write(type);
        b.write(0); b.write(CLASS_IN);
        return b.toByteArray();
    }

    /** Parse the answer section and return the lowest-priority SRV record. */
    static Srv parseBestSrv(byte[] m) {
        if (m == null || m.length < 12)
            return null;
        final int rcode = m[3] & 0x0f;
        if (rcode != 0)
            return null; // NXDOMAIN etc.: record does not exist
        final int qd = u16(m, 4);
        final int an = u16(m, 6);

        int pos = 12;
        for (int i = 0; i < qd; i++) {
            pos = skipName(m, pos) + 4; // QTYPE + QCLASS
        }

        Srv best = null;
        int bestPrio = Integer.MAX_VALUE;
        for (int i = 0; i < an; i++) {
            pos = skipName(m, pos);
            final int type = u16(m, pos);
            final int rdlen = u16(m, pos + 8);
            final int rdata = pos + 10;
            if (type == TYPE_SRV && rdlen >= 7) {
                final int prio = u16(m, rdata);
                final int port = u16(m, rdata + 4);
                final String target = readName(m, rdata + 6);
                // "." as target means "service explicitly not available".
                if (!target.isEmpty() && prio < bestPrio) {
                    bestPrio = prio;
                    best = new Srv(target, port);
                }
            }
            pos = rdata + rdlen;
        }
        return best;
    }

    /** Parse all TXT answers; each record's character-strings are concatenated. */
    static List<String> parseTxt(byte[] m) {
        final List<String> out = new ArrayList<>();
        if (m == null || m.length < 12 || (m[3] & 0x0f) != 0)
            return out; // no record / NXDOMAIN
        final int qd = u16(m, 4);
        final int an = u16(m, 6);
        int pos = 12;
        for (int i = 0; i < qd; i++)
            pos = skipName(m, pos) + 4;
        for (int i = 0; i < an; i++) {
            pos = skipName(m, pos);
            final int type = u16(m, pos);
            final int rdlen = u16(m, pos + 8);
            final int rdata = pos + 10;
            if (type == TYPE_TXT) {
                // RDATA = one or more <length byte><bytes> character-strings
                final StringBuilder sb = new StringBuilder();
                int p = rdata;
                while (p < rdata + rdlen) {
                    final int len = m[p] & 0xff;
                    sb.append(new String(m, p + 1, len, StandardCharsets.UTF_8));
                    p += 1 + len;
                }
                out.add(sb.toString());
            }
            pos = rdata + rdlen;
        }
        return out;
    }

    private static int u16(byte[] m, int p) {
        return ((m[p] & 0xff) << 8) | (m[p + 1] & 0xff);
    }

    /** Skip a (possibly compressed) name and return the offset after it. */
    private static int skipName(byte[] m, int p) {
        while (true) {
            final int len = m[p] & 0xff;
            if (len == 0)
                return p + 1;
            if ((len & 0xc0) == 0xc0)
                return p + 2; // compression pointer ends the name
            p += 1 + len;
        }
    }

    /** Read a name, following compression pointers; returns it without trailing dot. */
    private static String readName(byte[] m, int p) {
        final StringBuilder sb = new StringBuilder();
        int jumps = 0;
        while (true) {
            final int len = m[p] & 0xff;
            if (len == 0)
                break;
            if ((len & 0xc0) == 0xc0) {
                // Guard against malicious pointer loops.
                if (++jumps > 16)
                    throw new IllegalArgumentException("DNS name loop");
                p = ((len & 0x3f) << 8) | (m[p + 1] & 0xff);
                continue;
            }
            if (sb.length() > 0)
                sb.append('.');
            sb.append(new String(m, p + 1, len, StandardCharsets.US_ASCII));
            p += 1 + len;
        }
        return sb.toString();
    }
}
