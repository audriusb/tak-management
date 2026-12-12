package com.takonboard.takx;

import com.sun.jna.Callback;
import com.sun.jna.Library;
import com.sun.jna.NativeLibrary;
import com.sun.jna.Pointer;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Java side of the native tailnet library (Go tsnet, built as a C shared
 * library from the same bridge.go as the Android plugin; see native/).
 *
 * Loading rules, same reasons as Android's Go.java:
 *  - A Go runtime must exist only once per process. A second copy (e.g. the
 *    plugin restarted in the same TAKX run, with a new class loader) would
 *    crash TAKX. So the library is extracted to a FIXED path named by its
 *    content hash and loaded from there: the OS then hands every later load
 *    the already-loaded copy instead of a second one.
 *  - The loaded binding is kept in a System property so a new plugin class
 *    loader finds and reuses it (and can stop a tunnel a previous plugin
 *    instance left running).
 */
final class Tailnet {

    /** Events from the tunnel; called on Go threads. */
    interface Listener {
        void onLoginURL(String url);

        void onState(String state);

        void onLog(String line);
    }

    /** One C callback: receives a single UTF-8 string. */
    public interface StrCallback extends Callback {
        void invoke(String s);
    }

    /** The C API of native/main.go. Strings returned must go to tn_free. */
    public interface Api extends Library {
        Pointer tn_start(String controlURL, String stateDir, String hostname,
                StrCallback onLogin, StrCallback onState, StrCallback onLog);

        Pointer tn_forward(int localPort, String remoteAddr);

        Pointer tn_forward_udp(int localPort, String remoteAddr);

        void tn_unforward(int localPort);

        Pointer tn_probe(String remoteAddr, int timeoutMs);

        void tn_stop();

        void tn_free(Pointer p);

        Pointer tn_secret_set(String service, String account, String secret);

        Pointer tn_secret_get(String service, String account);

        Pointer tn_secret_clear(String service);
    }

    /** System property holding the process-wide binding (see class doc). */
    private static final String HOLDER = "takonboard.tailnet.api";

    private static Api api;
    /**
     * Callbacks must stay strongly reachable while Go may call them, or
     * JNA's GC would free the native stubs under Go's feet.
     */
    private static StrCallback[] callbacks;
    /** Current listener; the native callbacks forward to it. */
    private static volatile Listener listener;

    private Tailnet() {
    }

    /** True if an earlier plugin instance in this process loaded it. */
    static synchronized boolean loadedEarlier() {
        return api == null && System.getProperties().get(HOLDER) != null;
    }

    /** Load (or reuse) the library. dataDir: where to extract it. */
    static synchronized Api api(File dataDir) throws IOException {
        if (api != null)
            return api;
        final Object held = System.getProperties().get(HOLDER);
        if (held instanceof Map) {
            // Loaded by an earlier instance of this plugin, possibly through
            // another class loader: rebind through the same native file.
            final Object path = ((Map<?, ?>) held).get("path");
            api = bind(new File(String.valueOf(path)));
            return api;
        }
        final File lib = extract(dataDir);
        api = bind(lib);
        final Map<String, String> m = new HashMap<>();
        m.put("path", lib.getAbsolutePath());
        System.getProperties().put(HOLDER, m);
        return api;
    }

    private static Api bind(File lib) {
        return com.sun.jna.Native.load(lib.getAbsolutePath(), Api.class);
    }

    /** JNA platform folder of this OS/CPU, e.g. linux-x86-64. */
    static String platform() {
        return com.sun.jna.Platform.RESOURCE_PREFIX;
    }

    /** Copy this platform's library out of the plugin jar to dataDir. */
    private static File extract(File dataDir) throws IOException {
        final String os = platform();
        final String name = os.startsWith("win32") ? "takonboard.dll"
                : os.startsWith("darwin") ? "libtakonboard.dylib"
                        : "libtakonboard.so";
        final String res = "/native/" + os + "/" + name;
        final byte[] bytes;
        try (InputStream in = Tailnet.class.getResourceAsStream(res)) {
            if (in == null)
                throw new IOException("TAK Onboard has no tunnel library for "
                        + os + " (" + System.getProperty("os.name") + ")");
            bytes = in.readAllBytes();
        }
        // Content-named, so a new plugin version gets a new file while the
        // same version always maps to the same (already loaded) one.
        final File dir = new File(dataDir, "native");
        Files.createDirectories(dir.toPath());
        final File out = new File(dir, sha256(bytes).substring(0, 16) + "-"
                + name);
        if (!out.isFile() || out.length() != bytes.length) {
            final File tmp = new File(dir, out.getName() + ".tmp");
            Files.write(tmp.toPath(), bytes);
            Files.move(tmp.toPath(), out.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        }
        return out;
    }

    private static String sha256(byte[] b) {
        try {
            final StringBuilder s = new StringBuilder();
            for (byte x : MessageDigest.getInstance("SHA-256").digest(b))
                s.append(String.format(Locale.ROOT, "%02x", x));
            return s.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Throw if the native call returned an error string. */
    private static void check(Pointer err) throws IOException {
        if (err == null)
            return;
        final String msg = err.getString(0, "UTF-8");
        api.tn_free(err);
        throw new IOException(msg);
    }

    static synchronized void start(File dataDir, String controlUrl,
            File stateDir, String hostname, Listener l) throws IOException {
        api(dataDir);
        listener = l;
        if (callbacks == null)
            callbacks = new StrCallback[] {
                    s -> { final Listener x = listener; if (x != null) x.onLoginURL(s); },
                    s -> { final Listener x = listener; if (x != null) x.onState(s); },
                    s -> { final Listener x = listener; if (x != null) x.onLog(s); } };
        check(api.tn_start(controlUrl, stateDir.getAbsolutePath(), hostname,
                callbacks[0], callbacks[1], callbacks[2]));
    }

    static void forward(int port, String target) throws IOException {
        check(api.tn_forward(port, target));
    }

    static void forwardUdp(int port, String target) throws IOException {
        check(api.tn_forward_udp(port, target));
    }

    static void unforward(int port) {
        if (api != null)
            api.tn_unforward(port);
    }

    static void probe(String target, int timeoutMs) throws IOException {
        check(api.tn_probe(target, timeoutMs));
    }

    // ------------------------------------------------ OS key store (via Go)

    static synchronized void secretSet(File dataDir, String service,
            String account, String secret) throws IOException {
        check(api(dataDir).tn_secret_set(service, account, secret));
    }

    /** The secret, or null if none is stored. Throws if no key store. */
    static synchronized String secretGet(File dataDir, String service,
            String account) throws IOException {
        final Pointer p = api(dataDir).tn_secret_get(service, account);
        final String r = p.getString(0, "UTF-8");
        api.tn_free(p);
        if (r.startsWith("ok:"))
            return r.substring(3);
        if (r.startsWith("none:"))
            return null;
        throw new IOException(r.substring(r.indexOf(':') + 1));
    }

    static synchronized void secretClear(File dataDir, String service)
            throws IOException {
        check(api(dataDir).tn_secret_clear(service));
    }

    /** Stop the tunnel (no-op if never loaded in this process). */
    static synchronized void stop(File dataDir) {
        try {
            if (api == null && System.getProperties().get(HOLDER) == null)
                return;
            api(dataDir).tn_stop();
        } catch (IOException e) {
            // Not loadable: nothing can be running.
        }
    }
}
