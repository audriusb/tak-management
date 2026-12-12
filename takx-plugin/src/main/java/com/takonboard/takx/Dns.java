package com.takonboard.takx;

import java.util.ArrayList;
import java.util.Hashtable;
import java.util.List;

import javax.naming.NameNotFoundException;
import javax.naming.directory.Attribute;
import javax.naming.directory.Attributes;
import javax.naming.directory.DirContext;
import javax.naming.directory.InitialDirContext;

/**
 * DNS SRV/TXT lookups for service discovery (desktop counterpart of the
 * Android SrvResolver). Desktop Java has this built in: JNDI's DNS provider
 * uses the operating system's configured DNS servers on Linux, Windows and
 * macOS, so no packet code is needed here.
 */
final class Dns {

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

    private Dns() {
    }

    private static Attribute query(String name, String type) throws Exception {
        final Hashtable<String, String> env = new Hashtable<>();
        env.put("java.naming.factory.initial",
                "com.sun.jndi.dns.DnsContextFactory");
        env.put("com.sun.jndi.dns.timeout.initial", "2000");
        env.put("com.sun.jndi.dns.timeout.retries", "2");
        final DirContext ctx = new InitialDirContext(env);
        try {
            final Attributes a = ctx.getAttributes(name, new String[] { type });
            return a.get(type);
        } catch (NameNotFoundException e) {
            return null; // record absent: callers fall back to defaults
        } finally {
            ctx.close();
        }
    }

    /**
     * Best SRV target of e.g. "_tak._tcp.server", or null if there is none.
     * Lowest priority wins (we expect a single record anyway).
     */
    static Srv srv(String name) throws Exception {
        final Attribute a = query(name, "SRV");
        if (a == null)
            return null;
        Srv best = null;
        int bestPrio = Integer.MAX_VALUE;
        for (int i = 0; i < a.size(); i++) {
            // "priority weight port target."
            final String[] f = String.valueOf(a.get(i)).trim().split("\\s+");
            if (f.length < 4)
                continue;
            final int prio = Integer.parseInt(f[0]);
            if (prio < bestPrio) {
                bestPrio = prio;
                String host = f[3];
                if (host.endsWith("."))
                    host = host.substring(0, host.length() - 1);
                best = new Srv(host, Integer.parseInt(f[2]));
            }
        }
        return best;
    }

    /** TXT strings of a name (one per record, empty if none). */
    static List<String> txt(String name) throws Exception {
        final List<String> out = new ArrayList<>();
        final Attribute a = query(name, "TXT");
        for (int i = 0; a != null && i < a.size(); i++) {
            // JNDI gives the record's strings joined by spaces, quoted
            // when they contain spaces.
            out.add(String.valueOf(a.get(i)).replace("\"", ""));
        }
        return out;
    }
}
