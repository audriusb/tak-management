package com.atakmap.android.takonboard.plugin;

import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;


import java.io.File;
import java.net.InetAddress;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Orchestrates the whole connect sequence from the three user inputs.
 *
 *  1. check that the server name resolves to loopback (it must: ATAK will
 *     connect to that name and has to land on our forwards);
 *  2. discover via SRV on the server name:
 *       _headscale._tcp.<server>  → Headscale URL     (default https://<server>)
 *       _tak._tcp.<server>        → TAK streaming     (default <server>:8089)
 *       _takenroll._tcp.<server>  → TAK enrollment    (default <server>:8446)
 *  3. start tsnet against Headscale; when it asks for a login, complete the
 *     OIDC login over HTTP with the same username/password;
 *  4. when tsnet reports Running, open loopback forwards to the TAK targets;
 *  5. let ATAK enroll and add the server connection (AtakServerSetup).
 *
 * All network work runs on a single background thread; status updates are
 * delivered to the listener on the main thread.
 */
final class TailnetManager {

    /** Overall connection state, shown as the colored indicator in the pane. */
    enum State {
        DISCONNECTED, // grey
        CONNECTING,   // amber: any step of the sequence is in progress
        CONNECTED,    // green: tailnet up and TAK server configured
        ERROR         // red: the last attempt failed (text says why)
    }

    interface Listener {
        /** Always called on the main thread. */
        void onStatus(State state, String status);

        /**
         * Admin rights changed (main thread). Called with the client for
         * admin requests when the TAK Onboard server plugin says we are an
         * admin, and with null when not (or no longer) connected as one.
         */
        void onAdmin(AdminClient admin);

        /**
         * This device is being wiped (marked compromised): forget the saved
         * login now. Called on the worker thread, right before the tunnel
         * is torn down and ATAK's content is cleared.
         */
        void onWiping();
    }

    private static final String TAG = "TakOnboard";
    private static final int DEFAULT_TAK_PORT = 8089;
    private static final int DEFAULT_ENROLL_PORT = 8446;
    private static final long LOGIN_TIMEOUT_S = 60;

    /** TAK Server REST API port on the server (ATAK's default). */
    private static final int DEFAULT_API_PORT = AtakTakeover.DEFAULT_API_PORT;

    /**
     * How long to keep retrying a forward while ATAK moves its file-sharing
     * server off the port (see AtakTakeover.applyPorts).
     */
    private static final long BIND_WAIT_MS = 5_000;

    private final Context pluginContext;
    private final Context atakContext;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    /** Remote wipe (compromised device); checks on every connect. */
    private final WipeManager wipe = new WipeManager(worker, this::wipeCleanup);

    /** How long to wait for the TAK server to answer through the tunnel. */
    private static final int PROBE_TIMEOUT_MS = 45_000;

    private volatile boolean running;

    /** Set on plugin unload; a disposed instance never connects again. */
    private volatile boolean disposed;

    /**
     * ATAK settings we take over while connected (ports, server list) and
     * put back on disconnect (see AtakTakeover).
     */
    private final AtakTakeover takeover;

    /** Reroutes tailnet video URLs while connected (see VideoRouter). */
    private final VideoRouter videoRouter;

    TailnetManager(Context pluginContext, Context atakContext, Listener listener) {
        this.pluginContext = pluginContext;
        this.atakContext = atakContext;
        this.listener = listener;
        this.videoRouter = new VideoRouter(atakContext);
        this.takeover = new AtakTakeover(atakContext);
        // On the worker, so it runs before any connect():
        //  1. stop a tunnel left running by a previous instance of this
        //     plugin in this ATAK process (plugin reinstalled or reloaded
        //     while connected; see Go), which frees its ports;
        //  2. then (ports free again) undo ATAK changes left behind by a
        //     crash, kill or reload while connected.
        worker.execute(() -> {
            stopPreviousInstance();
            takeover.restore();
        });
    }

    boolean isRunning() {
        return running;
    }

    void connect(String server, String username, String password) {
        if (disposed) {
            // Unloaded plugin instance (e.g. a stale pane after a plugin
            // reinstall): must never start a second tunnel next to the
            // new instance's one.
            Log.w(TAG, "connect ignored: plugin instance was unloaded");
            return;
        }
        worker.execute(() -> {
            if (disposed)
                return;
            try {
                doConnect(server.trim().toLowerCase(), username.trim(), password);
            } catch (OidcLogin.BadCredentialsException e) {
                fail("Login rejected: " + e.getMessage());
            } catch (LinkageError e) {
                // The Go library has no build for this CPU (e.g. a 32-bit
                // ARM device): loading it throws UnsatisfiedLinkError the
                // first time and NoClassDefFoundError afterwards. Both are
                // Errors, not Exceptions; uncaught on this thread they would
                // take all of ATAK down, so report it in the pane instead.
                Log.e(TAG, "native library unavailable", e);
                fail("This device is not supported (CPU "
                        + Build.SUPPORTED_ABIS[0] + ")");
            } catch (Exception e) {
                Log.e(TAG, "connect failed", e);
                // Never leave a half-started tunnel behind: it would keep
                // our node identity online and hold ports nobody serves.
                if (running)
                    teardown();
                fail("Failed: " + e.getMessage());
            }
        });
    }

    void disconnect() {
        worker.execute(() -> {
            teardown();
            status(State.DISCONNECTED, "Disconnected");
        });
    }

    /**
     * Plugin unload (onStop): disconnect and make this instance inert, so
     * nothing left over from it (a pane still on screen, a queued task) can
     * start a tunnel next to the one of the plugin instance that replaces
     * it.
     */
    void dispose() {
        disposed = true;
        worker.execute(this::teardown);
        worker.shutdown();
    }

    /**
     * Wipe: TAK Onboard's own data. Worker thread. Saved login (plugin),
     * tunnel (stopped, port takeover restored) and the tunnel's node keys,
     * so this device can never rejoin the tailnet by itself.
     */
    private void wipeCleanup() {
        disposed = true; // no reconnect from here on
        listener.onWiping();
        teardown();
        deleteTree(new File(atakContext.getFilesDir(), "tailnet"));
        // Our settings files: ATAK's Clear Content does not touch them.
        // After teardown, so the takeover/video restores have run first.
        for (String name : new String[] { "takonboard", "takonboard_profile",
                "takonboard_routes", "takonboard_takeover",
                "takonboard_fileshare", CallsignCheck.STORE })
            atakContext.deleteSharedPreferences(name);
        Log.w(TAG, "TAK Onboard data removed");
    }

    private static void deleteTree(File f) {
        final File[] kids = f.listFiles();
        if (kids != null)
            for (File k : kids)
                deleteTree(k);
        f.delete();
    }

    /** Stop everything a connect started. Worker thread. */
    private void teardown() {
        wipe.detach();
        // Admin tabs go away with the connection.
        main.post(() -> listener.onAdmin(null));
        // Undo all video URL rewrites first, while ATAK still has them.
        videoRouter.stop();
        try {
            Go.stop();
        } catch (LinkageError e) {
            // Go library never loaded on this device (see connect());
            // nothing is running, so there is nothing to stop.
        }
        running = false;
        // After Go.stop(): our forwards are closed now, so ATAK's
        // file-sharing servers can take their ports back. Also turns our
        // TAK entry off and the user's other servers back on.
        takeover.restore();
    }

    private void doConnect(String server, String username, String password)
            throws Exception {
        if (running) {
            videoRouter.stop();
            Go.stop();
            // The takeover (ports, server list) stays in place: this is a
            // reconnect, and applying it again is idempotent.
            running = false;
        }

        // 1. The name must point at loopback, otherwise ATAK would bypass us
        // (or fail). Most common cause: DNS-rebinding protection on the
        // current network filtering 127.0.0.1 answers.
        status(State.CONNECTING, "Checking " + server + " …");
        final InetAddress addr = InetAddress.getByName(server);
        if (!addr.isLoopbackAddress())
            throw new IllegalStateException(server
                    + " does not resolve to 127.0.0.1 on this network"
                    + " (DNS filtering?)");

        // 2. discovery
        status(State.CONNECTING, "Discovering services …");
        final SrvResolver srv = new SrvResolver(pluginContext);
        final SrvResolver.Srv hs = srv.lookup("_headscale._tcp." + server);
        final SrvResolver.Srv tak = srv.lookup("_tak._tcp." + server);
        final SrvResolver.Srv enroll = srv.lookup("_takenroll._tcp." + server);
        // Optional: where the TAK Server REST API lives, if not on the TAK
        // streaming host at 8443.
        final SrvResolver.Srv api = srv.lookup("_takapi._tcp." + server);

        final String controlUrl = hs == null ? "https://" + server
                : "https://" + hs.host + (hs.port == 443 ? "" : ":" + hs.port);
        final String takTarget = tak == null ? server + ":" + DEFAULT_TAK_PORT
                : tak.toString();
        final String enrollTarget = enroll == null
                ? server + ":" + DEFAULT_ENROLL_PORT
                : enroll.toString();
        final int takPort = tak == null ? DEFAULT_TAK_PORT : tak.port;
        final int enrollPort = enroll == null ? DEFAULT_ENROLL_PORT : enroll.port;
        final String apiTarget = api != null ? api.toString()
                : (tak == null ? server : tak.host) + ":" + DEFAULT_API_PORT;
        // Same port locally as on the server, like every other forward;
        // ATAK's API port setting is pointed at it (AtakTakeover).
        final int apiPort = api == null ? DEFAULT_API_PORT : api.port;
        Log.d(TAG, "control=" + controlUrl + " tak=" + takTarget
                + " enroll=" + enrollTarget + " api=" + apiTarget);

        // 3. tailnet + login
        status(State.CONNECTING, "Connecting to tailnet …");
        final CountDownLatch up = new CountDownLatch(1);
        final String[] loginError = new String[1];
        // Must be under ATAK's data dir: the plugin code runs in ATAK's
        // process/UID, which cannot write to the plugin package's own
        // /data/user/0/<plugin> directory (that's what pluginContext gives).
        final File stateDir = new File(atakContext.getFilesDir(), "tailnet");
        //noinspection ResultOfMethodCallIgnored
        stateDir.mkdirs();

        Go.start(controlUrl, stateDir.getAbsolutePath(), hostname(username),
                new Go.Listener() {
                    @Override
                    public void onLoginURL(String url) {
                        // Called on a Go thread; the login does blocking
                        // HTTP, so run it on its own thread rather than
                        // the (busy) worker.
                        new Thread(() -> {
                            try {
                                status(State.CONNECTING, "Logging in as " + username + " …");
                                new OidcLogin().login(url, username, password);
                            } catch (OidcLogin.BadCredentialsException e) {
                                loginError[0] = "Login rejected: " + e.getMessage();
                                up.countDown();
                            } catch (Exception e) {
                                Log.e(TAG, "login failed", e);
                                loginError[0] = "Login failed: " + e.getMessage();
                                up.countDown();
                            }
                        }, "tailnet-login").start();
                    }

                    @Override
                    public void onState(String state) {
                        Log.d(TAG, "tailnet state " + state);
                        if ("Running".equals(state))
                            up.countDown();
                    }

                    @Override
                    public void onLog(String line) {
                        Log.v(TAG, line);
                    }
                });

        if (!up.await(LOGIN_TIMEOUT_S, TimeUnit.SECONDS)) {
            Go.stop();
            throw new IllegalStateException("tailnet did not come up in time");
        }
        if (loginError[0] != null) {
            Go.stop();
            fail(loginError[0]);
            return;
        }
        running = true;

        // 4. forwards: same port numbers locally as on the server, so the
        // name+port ATAK uses maps 1:1 onto the real service.
        status(State.CONNECTING, "Opening TAK forwards …");
        final java.util.List<int[]> extras = extraPorts(srv, server);

        // 4a. Point ATAK at these ports (API, enrollment) and move ATAK's
        // own file-sharing servers off every port we forward; originals
        // are backed up and restored on disconnect.
        final java.util.Set<Integer> tcpPorts = new java.util.HashSet<>();
        tcpPorts.add(takPort);
        tcpPorts.add(enrollPort);
        tcpPorts.add(apiPort);
        for (int[] fwd : extras)
            if (fwd[1] == 0)
                tcpPorts.add(fwd[0]);
        final boolean moved = takeover.applyPorts(apiPort, enrollPort,
                tcpPorts);
        // Server-side "on connection" device profiles (default_settings):
        // ATAK fetches them when its TAK connection comes up, if allowed.
        takeover.enableConnectionProfiles();

        // A moved file-sharing server frees its port asynchronously, so
        // these retry for a moment. TAK streaming and enrollment are
        // required; the API is not (only feeds, channels, ... need it).
        forwardTcp(takPort, takTarget, moved, true);
        forwardTcp(enrollPort, enrollTarget, moved, true);
        forwardTcp(apiPort, apiTarget, moved, false);

        // Optional extra forwards for other services on the TAK host (maps,
        // video, ...): TXT "_tailnet-forwards.<server>" = "port port ...".
        // Each port is forwarded 1:1 to the same host as TAK streaming, so
        // e.g. rtsp://<server>:8554/... works in ATAK (and in other apps on
        // the device while ATAK runs). A missing record just means none.
        // "<port>/udp" entries are UDP forwards in the same direction
        // (device -> server, e.g. SRT or MPEG-TS pushed by a drone app).
        final String takHost = tak == null ? server : tak.host;
        videoRouter.registerForward(false, takHost, takPort, takPort);
        videoRouter.registerForward(false, takHost, enrollPort, enrollPort);
        for (int[] fwd : extras) {
            final int port = fwd[0];
            final boolean udp = fwd[1] == 1;
            if (!udp && (port == takPort || port == enrollPort
                    || port == apiPort))
                continue; // already forwarded (the API via its own port)
            final String proto = udp ? "udp" : "tcp";
            try {
                if (udp)
                    Go.forwardUDP(port, takHost + ":" + port);
                else if (!forwardTcp(port, takHost + ":" + port, moved, false))
                    continue; // already logged
                videoRouter.registerForward(udp, takHost, port, port);
                Log.d(TAG, "extra " + proto + " forward " + port + " -> "
                        + takHost + ":" + port);
            } catch (Exception e) {
                // Most likely the port is already in use on this device;
                // keep going, the TAK connection itself does not need it.
                Log.w(TAG, "extra " + proto + " forward " + port + " failed: "
                        + e.getMessage());
            }
        }

        // Video URLs pointing into the tailnet get routed through local
        // forwards from now on; undone again on disconnect.
        videoRouter.start(server, takHost);

        // 4b. Wait until the TAK server actually answers through the tunnel.
        // Right after Running (or a network change) WireGuard can need a few
        // seconds before data flows; ATAK's enrollment would otherwise time
        // out and fail with a generic error. Throws -> reported as ERROR.
        status(State.CONNECTING, "Reaching TAK server …");
        Go.probe(enrollTarget, PROBE_TIMEOUT_MS);

        // 5. ATAK configuration (enrollment UI runs on ATAK's main thread)
        status(State.CONNECTING, "Connecting to TAK server …");
        final String connectString = new com.atakmap.comms.NetConnectString(
                "ssl", server, takPort).toString();

        // AtakServerSetup delivers the result exactly once: from ATAK's
        // callback, or from its own watch of the enrollment progress.
        // Before it: our entry becomes the only enabled TAK server (the
        // others go off, and back on at disconnect).
        main.post(() -> takeover.holdStreams(connectString));
        main.post(() -> new AtakServerSetup(atakContext).configure(server,
                takPort, enrollPort, username, password,
                (ok, msg) -> {
                    status(ok ? State.CONNECTED : State.ERROR, msg);
                    // 6. Our own device profile (map sources etc.), now
                    // that the client certificate exists. Network call:
                    // worker thread. Failures are only logged.
                    if (ok)
                        worker.execute(() -> {
                            ProfileFetcher.fetchAndApply(atakContext,
                                    server, apiPort, takPort);
                            // 7. Ask the TAK Onboard server plugin who we
                            // are (admin tabs). Optional: servers without
                            // the plugin just never answer.
                            // Retried: right after a TAK Server restart its
                            // API cannot reach the plugin process for a
                            // few minutes (HTTP 500 / no answer).
                            final AdminClient admin = new AdminClient(
                                    server, apiPort, takPort);
                            // First of all: is this device to be wiped?
                            wipe.attach(admin);
                            for (int attempt = 1; attempt <= 3; attempt++) {
                                try {
                                    final org.json.JSONObject who =
                                            admin.request("whoami", null);
                                    Log.d(TAG, "whoami: " + who);
                                    if (who.optBoolean("admin", false))
                                        main.post(() -> listener
                                                .onAdmin(admin));
                                    break;
                                } catch (Exception e) {
                                    Log.w(TAG, "whoami attempt " + attempt
                                            + " failed: " + e);
                                    try {
                                        Thread.sleep(10_000);
                                    } catch (InterruptedException ie) {
                                        return;
                                    }
                                }
                            }
                        });
                }));
    }

    /**
     * Open a TCP forward on {@code port}. When ATAK's file-sharing server
     * was just moved off a port, ATAK releases it asynchronously (restart
     * on its main thread), so retry for a few seconds.
     *
     * @param required throw if it cannot be opened (connection fails);
     *                 otherwise just log it and carry on
     * @return true if the forward is open
     */
    private static boolean forwardTcp(int port, String target,
            boolean waitForRelease, boolean required) throws Exception {
        final long deadline = System.currentTimeMillis()
                + (waitForRelease ? BIND_WAIT_MS : 0);
        while (true) {
            try {
                Go.forward(port, target);
                Log.d(TAG, "forward " + port + " -> " + target);
                return true;
            } catch (Exception e) {
                if (System.currentTimeMillis() >= deadline) {
                    if (required)
                        throw e;
                    Log.w(TAG, "forward " + port + " failed: "
                            + e.getMessage());
                    return false;
                }
                Thread.sleep(250);
            }
        }
    }

    /**
     * Ports listed in the optional "_tailnet-forwards" TXT record:
     * "8554 1935 5600/udp" -> {port, 0=tcp|1=udp} pairs.
     */
    private static java.util.List<int[]> extraPorts(SrvResolver srv,
            String server) {
        final java.util.List<int[]> ports = new java.util.ArrayList<>();
        final java.util.Set<String> seen = new java.util.HashSet<>();
        try {
            for (String txt : srv.lookupTxt("_tailnet-forwards." + server)) {
                for (String tok : txt.trim().split("[\\s,]+")) {
                    final String t = tok.toLowerCase();
                    final boolean udp = t.endsWith("/udp");
                    final String num = t.replaceFirst("/(udp|tcp)$", "");
                    try {
                        final int p = Integer.parseInt(num);
                        // Only unprivileged ports can be bound by an app.
                        if (p >= 1024 && p <= 65535 && seen.add(p + "/" + udp))
                            ports.add(new int[] { p, udp ? 1 : 0 });
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "forward list lookup failed: " + e.getMessage());
        }
        return ports;
    }

    /**
     * Stop a tunnel a previous plugin instance in this ATAK process left
     * running (plugin reloaded while connected; ATAK does not always call
     * onStop on unload). Worker thread.
     */
    private static void stopPreviousInstance() {
        if (Go.loadedEarlier()) {
            Log.w(TAG, "stopping tunnel left by a previous plugin instance");
            Go.stop();
        }
    }

    /** Node name in Headscale: "atak-<user>-<device model>", DNS-safe. */
    private static String hostname(String username) {
        final String raw = "atak-" + username + "-" + Build.MODEL;
        return raw.toLowerCase().replaceAll("[^a-z0-9-]", "-")
                .replaceAll("-+", "-");
    }

    private void status(State state, String s) {
        main.post(() -> listener.onStatus(state, s));
    }

    private void fail(String s) {
        status(State.ERROR, s);
    }
}
