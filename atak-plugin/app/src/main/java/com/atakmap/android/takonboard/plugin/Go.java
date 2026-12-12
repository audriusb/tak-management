package com.atakmap.android.takonboard.plugin;

import com.atakmap.android.takonboard.tailnet.Callback;
import com.atakmap.android.takonboard.tailnet.Tailnet;

import java.util.function.BiConsumer;
import java.util.function.BiFunction;

/**
 * The only way the plugin talks to the Go (tsnet) library. Use this
 * instead of {@link Tailnet} everywhere.
 *
 * Why it exists: ATAK can unload and load the plugin again while it keeps
 * running (plugin reinstalled or updated, or reloaded by the user). Each
 * load gets a new class loader and a new APK path, so calling
 * {@link Tailnet} from the new instance would load a second copy of the Go
 * library, with a second Go runtime, into ATAK's process. Two Go runtimes
 * in one process crash it ("fatal error: unknown caller pc"), taking ATAK
 * down.
 *
 * So the Go library is loaded once per ATAK process, by the first plugin
 * instance. That instance leaves a bridge to it in a process-wide slot
 * (System properties, a Hashtable every class loader sees); later
 * instances find it there and use the same Go runtime. The bridge's type
 * is a boot class ({@link BiFunction}) and it only passes boot types
 * (String, Long, BiConsumer) across, since the plugin's own classes differ
 * between class loaders.
 *
 * Consequence: changes to the Go library itself only take effect after
 * ATAK restarts; Java changes take effect on reload.
 */
final class Go {

    /** Process-wide slot holding the bridge (see class comment). */
    private static final String BRIDGE_KEY =
            "com.atakmap.android.takonboard.tailnet.bridge";

    /** Message of a BridgeException; never change it (see call()). */
    private static final String BRIDGE_MARK = "takonboard-go-bridge";

    /** Receives tsnet events; mirrors the Go library's Callback. */
    interface Listener {
        void onLog(String line);

        void onLoginURL(String url);

        void onState(String state);
    }

    private Go() {
    }

    /**
     * True if an earlier plugin instance in this ATAK process already
     * loaded the Go library (its tunnel may still be running).
     */
    static boolean loadedEarlier() {
        final Object b = System.getProperties().get(BRIDGE_KEY);
        return b != null && !(b instanceof Impl);
    }

    static void start(String controlUrl, String stateDir, String hostname,
            Listener l) throws Exception {
        // The listener crosses as (event, value) pairs: a boot type.
        final BiConsumer<String, String> events = (event, value) -> {
            switch (event) {
                case "log":
                    l.onLog(value);
                    break;
                case "login":
                    l.onLoginURL(value);
                    break;
                case "state":
                    l.onState(value);
                    break;
                default:
                    break;
            }
        };
        call("start", controlUrl, stateDir, hostname, events);
    }

    static void stop() {
        try {
            call("stop");
        } catch (Exception e) {
            // Tailnet.stop() throws nothing; only a broken bridge gets here.
        }
    }

    static void forward(long localPort, String remote) throws Exception {
        call("forward", localPort, remote);
    }

    static void forwardUDP(long localPort, String remote) throws Exception {
        call("forwardUDP", localPort, remote);
    }

    static void probe(String remote, long timeoutMs) throws Exception {
        call("probe", remote, timeoutMs);
    }

    /** Calls the bridge, giving back the Go side's exception as thrown. */
    @SuppressWarnings("unchecked")
    private static void call(String op, Object... args) throws Exception {
        final BiFunction<String, Object[], Object> b =
                (BiFunction<String, Object[], Object>) bridge();
        try {
            b.apply(op, args);
        } catch (BridgeException e) {
            // Same class loader: thrown by our own Impl.
            throw (Exception) e.getCause();
        } catch (RuntimeException e) {
            // From an earlier instance's Impl: its BridgeException is a
            // different class (and obfuscated names differ between
            // builds), so recognise it by its fixed message.
            if (e.getCause() instanceof Exception
                    && BRIDGE_MARK.equals(e.getMessage()))
                throw (Exception) e.getCause();
            throw e;
        }
    }

    /** The process's bridge, created on first use. */
    private static Object bridge() {
        final Object existing = System.getProperties().get(BRIDGE_KEY);
        if (existing != null)
            return existing;
        // putIfAbsent: Properties is a synchronized Hashtable, so two
        // threads racing here still end up with one bridge.
        final Object mine = new Impl();
        final Object prev = System.getProperties().putIfAbsent(BRIDGE_KEY, mine);
        return prev != null ? prev : mine;
    }

    /** Carries a checked exception from the Go side through apply(). */
    private static final class BridgeException extends RuntimeException {
        BridgeException(Exception cause) {
            super(BRIDGE_MARK, cause);
        }
    }

    /**
     * The bridge itself; runs in the class loader of the instance that
     * created it, and only that one ever touches {@link Tailnet}.
     */
    private static final class Impl
            implements BiFunction<String, Object[], Object> {

        Impl() {
            // Load the classes apply() needs now: after a plugin reinstall
            // this class loader's APK is gone, and a class first needed
            // then could no longer be loaded.
            //noinspection unused
            final Class<?>[] keep = { Adapter.class, BridgeException.class };
        }

        @Override
        @SuppressWarnings("unchecked")
        public Object apply(String op, Object[] a) {
            try {
                switch (op) {
                    case "start":
                        Tailnet.start((String) a[0], (String) a[1],
                                (String) a[2], new Adapter(
                                        (BiConsumer<String, String>) a[3]));
                        break;
                    case "stop":
                        Tailnet.stop();
                        break;
                    case "forward":
                        Tailnet.forward((Long) a[0], (String) a[1]);
                        break;
                    case "forwardUDP":
                        Tailnet.forwardUDP((Long) a[0], (String) a[1]);
                        break;
                    case "probe":
                        Tailnet.probe((String) a[0], (Long) a[1]);
                        break;
                    default:
                        throw new IllegalArgumentException("unknown op " + op);
                }
                return null;
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new BridgeException(e);
            }
        }
    }

    /** Go's Callback, forwarding to whichever instance started the tunnel. */
    private static final class Adapter implements Callback {
        private final BiConsumer<String, String> events;

        Adapter(BiConsumer<String, String> events) {
            this.events = events;
        }

        @Override
        public void onLog(String line) {
            events.accept("log", line);
        }

        @Override
        public void onLoginURL(String url) {
            events.accept("login", url);
        }

        @Override
        public void onState(String state) {
            events.accept("state", state);
        }
    }
}
