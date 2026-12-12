package com.takonboard.takx;

import gov.tak.api.comms.commo.StreamingConnectionConfiguration;
import gov.tak.api.comms.takserver.ITakServerConnection;
import gov.tak.api.comms.takserver.ITakServerConnectionManager;

import java.io.File;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import javax.swing.SwingUtilities;

/**
 * The connect sequence for TAKX (desktop counterpart of the Android
 * plugin's TailnetManager), from the three user inputs:
 *
 *  1. the server name must resolve to loopback (TAKX connects to that name
 *     and has to land on our forwards);
 *  2. discovery via DNS SRV on the server name:
 *       _headscale._tcp → Headscale URL   (default https://server)
 *       _tak._tcp       → TAK streaming   (default server:8089)
 *       _takenroll._tcp → TAK enrollment  (default server:8446)
 *       _takapi._tcp    → TAK REST API    (default streaming host:8443)
 *     plus TXT _tailnet-forwards.server for extra ports ("8554 5600/udp");
 *  3. start the tunnel; when it asks for a login, complete Keycloak's OIDC
 *     login over HTTP with the same username/password;
 *  4. open loopback forwards (same port numbers as on the server);
 *  5. add/enable our TAK Server connection in TAKX (username/password,
 *     certificate enrollment through the forwards).
 *
 * All network work runs on one worker thread; status goes to the listener
 * on the Swing thread.
 */
final class Connector {

    /** Connection state, shown as colored text in the panel. */
    enum State {
        DISCONNECTED, CONNECTING, CONNECTED, ERROR
    }

    interface Listener {
        /** Swing thread. */
        void onStatus(State state, String status);
    }

    private static final String TAG = "TakOnboard";
    private static final int DEFAULT_TAK_PORT = 8089;
    private static final int DEFAULT_ENROLL_PORT = 8446;
    private static final int DEFAULT_API_PORT = 8443;
    private static final long LOGIN_TIMEOUT_S = 60;
    private static final int PROBE_TIMEOUT_MS = 45_000;
    /** How long TAKX gets to enroll and open the stream. */
    private static final long TAK_CONNECT_TIMEOUT_MS = 90_000;
    /** A saved entry over a working tunnel connects in seconds; else re-enroll. */
    private static final long REUSE_TIMEOUT_MS = 30_000;

    private final File dataDir;
    private final Settings settings;
    private final ITakServerConnectionManager servers;
    private final Listener listener;
    /** Video feed rerouting (set by the plugin; may be null). */
    volatile VideoRouter video;
    /** The thread running a connect, for Cancel; null when idle. */
    private volatile Thread connecting;
    private volatile boolean cancelled;
    /** A connect turned our TAK entry on (the startup switch-off skips it). */
    private volatile boolean weEnabled;
    /**
     * The password, kept between TAKX runs (OS key store, else encrypted
     * file). Only used by this plugin: tailnet login when the node key
     * expired, and certificate enrollment when the client certificate is
     * missing or about to expire. TAKX's TAK entry never gets it.
     */
    final CredentialStore credentials;
    /** Re-enroll when the client certificate expires within this time. */
    private static final long RENEW_BEFORE_MS = 7L * 24 * 3600 * 1000;

    private final ExecutorService worker = Executors.newSingleThreadExecutor(
            r -> new Thread(r, "takonboard-worker"));

    private volatile boolean running;
    private volatile boolean disposed;

    /** Endpoints of the current connection (for admin/REST, later steps). */
    volatile String server;
    volatile int apiPort, takPort;

    /** Called with true/false when the TAK connection comes up / goes. */
    private volatile Consumer<Boolean> onTak = ok -> { };

    Connector(File dataDir, Settings settings,
            ITakServerConnectionManager servers, Listener listener) {
        this.dataDir = dataDir;
        this.settings = settings;
        this.servers = servers;
        this.listener = listener;
        this.credentials = new CredentialStore(dataDir);

        // Our TAK entry must stay off until the tunnel is up. It is saved
        // off at exit (dispose), but after a crash TAKX may load it on:
        // switch it off as soon as TAKX has loaded its server list,
        // unless a connect already turned it on. Own thread: the worker
        // must stay free for a connect.
        final Thread offAtStart = new Thread(() -> {
            try {
                final ITakServerConnection c = awaitOurEntry();
                if (c != null && c.isEnabled() && !weEnabled) {
                    Log.i(TAG, "TAK entry off until the tunnel is up");
                    setTakEnabled(false);
                }
                // Crash while connected: other servers still switched off.
                if (!weEnabled)
                    releaseTakeover();
            } catch (InterruptedException ignored) {
            }
        }, "takonboard-startup");
        offAtStart.setDaemon(true);
        offAtStart.start();

        // A tunnel left running by an earlier instance of this plugin in
        // the same TAKX run (plugin restarted) holds our ports: stop it.
        worker.execute(() -> {
            if (Tailnet.loadedEarlier()) {
                Log.w(TAG, "stopping tunnel left by a previous plugin instance");
                Tailnet.stop(dataDir);
            }
        });
    }

    void setOnTak(Consumer<Boolean> c) {
        onTak = c;
    }

    boolean isRunning() {
        return running;
    }

    /** Executor for follow-up work that must not overlap a (dis)connect. */
    ExecutorService worker() {
        return worker;
    }

    /**
     * Connect. password may be null for an automatic reconnect: the tunnel
     * then relies on its saved node key, and a needed login fails with
     * "log in again".
     */
    void connect(String server, String username, String password) {
        if (disposed)
            return;
        worker.execute(() -> {
            if (disposed)
                return;
            cancelled = false;
            connecting = Thread.currentThread();
            try {
                doConnect(server.trim().toLowerCase(Locale.ROOT),
                        username.trim(), password);
            } catch (Throwable e) {
                // Throwable: a missing native library is a LinkageError;
                // report it here instead of killing the worker.
                if (!cancelled)
                    Log.e(TAG, "connect failed", e);
                teardown();
                if (cancelled)
                    status(State.DISCONNECTED, "Cancelled");
                else if (e instanceof OidcLogin.BadCredentialsException)
                    status(State.ERROR, "Login rejected: " + e.getMessage());
                else
                    status(State.ERROR, "Failed: " + e.getMessage());
            } finally {
                connecting = null;
                Thread.interrupted(); // clear a late cancel interrupt
            }
        });
    }

    /**
     * Interrupt a connect in progress (its waits end at once). The worker
     * then tears down; disconnect()/dispose() queue behind it.
     */
    private void cancelConnect() {
        final Thread t = connecting;
        if (t != null) {
            cancelled = true;
            t.interrupt();
        }
    }

    void disconnect() {
        // Cancel while connecting: without this, the request would wait
        // behind the connect (up to minutes of waiting for TAKX).
        if (connecting != null) {
            status(State.CONNECTING, "Cancelling …");
            cancelConnect();
        }
        worker.execute(() -> {
            teardown();
            status(State.DISCONNECTED, "Disconnected");
        });
    }

    /** Plugin stop: disconnect for good (no auto-connect flag change). */
    void dispose() {
        // TAKX calls stop() and then shutdown(): only the first one counts.
        if (disposed)
            return;
        disposed = true;
        cancelConnect();
        // Right now, on TAKX's thread: TAKX saves its server list at exit,
        // and our entry must be saved off (else TAKX connects it at the
        // next start, before the tunnel exists).
        setTakEnabled(false);
        releaseTakeover(); // others back on, saved as on at exit
        worker.execute(this::teardown);
        worker.shutdown();
    }

    /** Stop everything a connect started. Worker thread. */
    void teardown() {
        weEnabled = false;
        final boolean wasRunning = running;
        running = false;
        // TAK connection off first (keeps its config + certificate, so the
        // next connect needs no new enrollment), then the tunnel.
        setTakEnabled(false);
        stopGuard();
        releaseTakeover();
        if (wasRunning)
            onTak.accept(false);
        if (video != null)
            video.stop(); // restore feeds before the forwards go away
        Tailnet.stop(dataDir);
    }

    private void doConnect(String server, String username, String given)
            throws Exception {
        if (running)
            teardown();
        // Normally the tunnel node key and the enrolled client certificate
        // do everything. The password is only needed when one of them
        // expired: then the saved one (automatic reconnect, or Connect with
        // the "saved" placeholder) logs in / enrolls again by itself.
        final boolean manual = given != null;
        final String password = manual ? given
                : credentials.load(server, username);

        // 1. loopback check
        status(State.CONNECTING, "Checking " + server + " …");
        final InetAddress addr = InetAddress.getByName(server);
        if (!addr.isLoopbackAddress())
            throw new IllegalStateException(server
                    + " does not resolve to 127.0.0.1 on this network"
                    + " (DNS filtering?)");

        // 2. discovery
        status(State.CONNECTING, "Discovering services …");
        final Dns.Srv hs = Dns.srv("_headscale._tcp." + server);
        final Dns.Srv tak = Dns.srv("_tak._tcp." + server);
        final Dns.Srv enroll = Dns.srv("_takenroll._tcp." + server);
        final Dns.Srv api = Dns.srv("_takapi._tcp." + server);
        final String controlUrl = hs == null ? "https://" + server
                : "https://" + hs.host + (hs.port == 443 ? "" : ":" + hs.port);
        final int takPort = tak == null ? DEFAULT_TAK_PORT : tak.port;
        final int enrollPort = enroll == null ? DEFAULT_ENROLL_PORT
                : enroll.port;
        final String takHost = tak == null ? server : tak.host;
        final String takTarget = takHost + ":" + takPort;
        final String enrollTarget = enroll == null
                ? server + ":" + DEFAULT_ENROLL_PORT : enroll.toString();
        final String apiTarget = api != null ? api.toString()
                : takHost + ":" + DEFAULT_API_PORT;
        final int apiPort = api == null ? DEFAULT_API_PORT : api.port;
        Log.i(TAG, "control=" + controlUrl + " tak=" + takTarget
                + " enroll=" + enrollTarget + " api=" + apiTarget);

        // 3. tunnel + login
        status(State.CONNECTING, "Connecting to tailnet …");
        final CountDownLatch up = new CountDownLatch(1);
        final String[] loginError = new String[1];
        final File stateDir = new File(dataDir, "tailnet");
        stateDir.mkdirs();
        Tailnet.start(dataDir, controlUrl, stateDir, hostname(username),
                new Tailnet.Listener() {
                    @Override
                    public void onLoginURL(String url) {
                        // Go thread; the login does blocking HTTP.
                        new Thread(() -> {
                            if (password == null) {
                                loginError[0] = "Session expired: log in again";
                                up.countDown();
                                return;
                            }
                            try {
                                status(State.CONNECTING, "Logging in as "
                                        + username + " …");
                                new OidcLogin().login(url, username, password);
                            } catch (OidcLogin.BadCredentialsException e) {
                                loginError[0] = "Login rejected: "
                                        + e.getMessage();
                                up.countDown();
                            } catch (Exception e) {
                                Log.e(TAG, "login failed", e);
                                loginError[0] = "Login failed: "
                                        + e.getMessage();
                                up.countDown();
                            }
                        }, "takonboard-login").start();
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
        running = true;
        if (!up.await(LOGIN_TIMEOUT_S, TimeUnit.SECONDS))
            throw new IllegalStateException("tailnet did not come up in time");
        if (loginError[0] != null)
            throw new IllegalStateException(loginError[0]);

        // 4. forwards (same port locally as on the server)
        status(State.CONNECTING, "Opening TAK forwards …");
        Tailnet.forward(takPort, takTarget);
        Tailnet.forward(enrollPort, enrollTarget);
        if (video != null) {
            video.registerForward(false, takHost, takPort, takPort);
            video.registerForward(false, takHost, enrollPort, enrollPort);
        }
        try {
            Tailnet.forward(apiPort, apiTarget);
        } catch (Exception e) {
            // Only admin/profile features need the API.
            Log.w(TAG, "API forward " + apiPort + " failed: " + e.getMessage());
        }
        for (int[] fwd : extraPorts(server)) {
            final int port = fwd[0];
            final boolean udp = fwd[1] == 1;
            if (!udp && (port == takPort || port == enrollPort
                    || port == apiPort))
                continue;
            try {
                if (udp)
                    Tailnet.forwardUdp(port, takHost + ":" + port);
                else
                    Tailnet.forward(port, takHost + ":" + port);
                if (video != null)
                    video.registerForward(udp, takHost, port, port);
                Log.d(TAG, "extra " + (udp ? "udp" : "tcp") + " forward "
                        + port);
            } catch (Exception e) {
                // Port busy on this computer (another program): the TAK
                // link does not need it, and video feeds for it get their
                // own forward on a free port (VideoRouter).
                Log.i(TAG, "port " + port + " is in use on this computer;"
                        + " video for it uses its own forward");
            }
        }

        // Data must flow before TAKX enrolls, or it fails generically.
        status(State.CONNECTING, "Reaching TAK server …");
        Tailnet.probe(enrollTarget, PROBE_TIMEOUT_MS);

        // 5. TAKX connection
        status(State.CONNECTING, "Connecting to TAK server …");
        this.server = server;
        this.takPort = takPort;
        this.apiPort = apiPort;
        // ONE entry, always the same: reuse it; enroll it in place when its
        // certificate is missing, expiring or not accepted. A new entry is
        // only ever added when there is none at all.
        final ITakServerConnection entry = ourEntry(server, takPort);
        // While connected ours is the only enabled TAK server (as on
        // Android); the others come back on at disconnect.
        if (entry != null)
            settings.setConnectionId(entry.getId().toString());
        takeOver();
        final String why = entry == null ? "no TAK entry" : unusable(entry);
        ITakServerConnection conn = null;
        if (why == null) {
            conn = useCertificate(entry);
            try {
                waitConnected(conn.getId(), REUSE_TIMEOUT_MS);
            } catch (IllegalStateException e) {
                Log.w(TAG, "saved TAK certificate did not connect");
                conn = null;
            }
        }
        if (conn == null) {
            if (password == null) {
                settings.setCertSaved(false);
                throw new IllegalStateException("Enter the password once to"
                        + " enroll a new TAK certificate (" + (why == null
                                ? "saved certificate not accepted" : why)
                        + ")");
            }
            status(State.CONNECTING, "Enrolling TAK certificate …");
            conn = enroll(entry, server, takPort, username, password);
            waitConnected(conn.getId(), TAK_CONNECT_TIMEOUT_MS);
        }
        if (manual)
            credentials.save(server, username, password); // it worked
        settings.setCertSaved(true);
        settings.setLogin(server, username);
        takeOver(); // also covers an entry created just now
        startGuard();
        if (video != null)
            video.start();
        status(State.CONNECTED, "Connected to " + server + " as " + username);
        onTak.accept(true);
    }

    /**
     * Our TAK entry, or null if there is none. By remembered id (waiting
     * for TAKX to load its server list after startup); else an entry for
     * this server under our name (adopted). Extra copies left by earlier
     * plugin versions are removed so exactly one remains.
     */
    private ITakServerConnection ourEntry(String server, int port)
            throws InterruptedException {
        final String name = "TAK Onboard (" + server + ")";
        ITakServerConnection keep = awaitOurEntry();
        final List<ITakServerConnection> same = new ArrayList<>();
        for (ITakServerConnection c : new ArrayList<>(servers
                .getTakServerConnections(true)))
            if (name.equals(c.getDisplayName()))
                same.add(c);
        if (keep == null && !same.isEmpty()) {
            // Prefer one that already holds a good certificate.
            keep = same.get(0);
            for (ITakServerConnection c : same)
                if (unusable(c) == null) {
                    keep = c;
                    break;
                }
            Log.i(TAG, "using existing TAK entry " + keep.getId());
            settings.setConnectionId(keep.getId().toString());
        }
        for (ITakServerConnection c : same)
            if (keep != null && !c.getId().equals(keep.getId())) {
                Log.i(TAG, "removing duplicate TAK entry " + c.getId());
                servers.removeTakServerConnection(c.getId());
            }
        return keep;
    }

    /** Turn the entry on with its certificate only (no username). */
    private ITakServerConnection useCertificate(ITakServerConnection c) {
        final StreamingConnectionConfiguration cfg = copy(
                c.getConnectionConfig(), true);
        certificateOnlyFlags(cfg);
        weEnabled = true;
        cfg.setEnabled(true);
        servers.updateTakServerConnection(cfg.getId(), cfg);
        return servers.findConnectionByUuid(cfg.getId());
    }

    /**
     * A NEW settings object for the same entry. Never change TAKX's own
     * object and hand it back: TAKX compares old and new settings, sees no
     * difference (same object) and does nothing, e.g. never connects.
     * withCerts=false leaves out client certificate and CA, so the next
     * enrollment starts clean (an old TAK CA would make TAKX reject the
     * enrollment port's public certificate: SSL_UNTRUSTED_SERVER).
     */
    private static StreamingConnectionConfiguration copy(
            StreamingConnectionConfiguration o, boolean withCerts) {
        final StreamingConnectionConfiguration n =
                new StreamingConnectionConfiguration(o.getId());
        n.setDisplayName(o.getDisplayName());
        n.setUri(o.getUri());
        n.setEnabled(o.isEnabled());
        if (withCerts && o.getCertificateFileName() != null)
            n.setCertificate(o.getCertificateFileName(),
                    o.getCertificatePassword());
        if (withCerts && o.getCertificateAuthorityFileName() != null)
            n.setCertificateAuthority(o.getCertificateAuthorityFileName(),
                    o.getCertificateAuthorityPassword());
        n.setUseAuthentication(o.isUseAuthentication());
        n.setUseTokenAuthentication(o.isUseTokenAuthentication());
        n.setUsername(o.getUsername());
        n.setPassword(o.getPassword());
        n.setEnrollForClientCert(o.isEnrollForClientCert());
        return n;
    }

    /**
     * Enroll for a new client certificate: in the existing entry if there
     * is one (never a second entry), else in a new one. TAKX enrolls with
     * the entry's username/password (its only credential fields); they are
     * cleared again the moment the new certificate is there.
     */
    private ITakServerConnection enroll(ITakServerConnection existing,
            String server, int port, String username, String password)
            throws Exception {
        Log.i(TAG, "enrolling for a new TAK certificate");
        final StreamingConnectionConfiguration cfg;
        final String oldCert;
        if (existing != null) {
            oldCert = existing.getConnectionConfig().getCertificateFileName();
            // Same entry, without its old certificate and CA.
            cfg = copy(existing.getConnectionConfig(), false);
        } else {
            cfg = new StreamingConnectionConfiguration(UUID.randomUUID());
            cfg.setDisplayName("TAK Onboard (" + server + ")");
            oldCert = null;
        }
        cfg.setUri("ssl", server, port);
        cfg.setUseAuthentication(true);
        cfg.setUsername(username);
        cfg.setPassword(password);
        cfg.setEnrollForClientCert(true);
        weEnabled = true;
        cfg.setEnabled(true);
        settings.setCertSaved(false);
        settings.setConnectionId(cfg.getId().toString());
        if (existing != null)
            servers.updateTakServerConnection(cfg.getId(), cfg);
        else
            servers.addTakServerConnection(cfg);

        // Wait for the new certificate, then drop the credentials at once.
        final long deadline = System.currentTimeMillis()
                + TAK_CONNECT_TIMEOUT_MS;
        while (true) {
            final ITakServerConnection c = servers.findConnectionByUuid(
                    cfg.getId());
            final String cert = c == null ? null
                    : c.getConnectionConfig().getCertificateFileName();
            if (cert != null && !cert.equals(oldCert)) {
                final StreamingConnectionConfiguration now = copy(c
                        .getConnectionConfig(), true);
                certificateOnlyFlags(now);
                servers.updateTakServerConnection(now.getId(), now);
                Log.i(TAG, "enrolled; TAK entry is certificate-only");
                return servers.findConnectionByUuid(now.getId());
            }
            if (System.currentTimeMillis() > deadline) {
                // Never leave the credentials in TAKX's entry.
                if (c != null) {
                    final StreamingConnectionConfiguration now = copy(c
                            .getConnectionConfig(), true);
                    now.setUseAuthentication(false);
                    now.setUsername("");
                    now.setPassword("");
                    servers.updateTakServerConnection(now.getId(), now);
                }
                throw new IllegalStateException("TAK certificate enrollment"
                        + " did not finish (see TAKX notifications)");
            }
            Thread.sleep(300);
        }
    }

    /**
     * Certificate only: no enrollment, no username/password. With a
     * username set, TAKX's REST client logs in with username+password
     * before contact list and mission calls; without, it uses the
     * client certificate.
     */
    private static void certificateOnlyFlags(
            StreamingConnectionConfiguration cfg) {
        cfg.setEnrollForClientCert(false);
        cfg.setUseAuthentication(false);
        cfg.setUsername("");
        cfg.setPassword("");
    }

    /**
     * Whether TAKX's saved settings (ProjectData/ProgramProperties.xml next
     * to our data folder) still list the entry. True if unreadable, so
     * that the caller then just waits for TAKX.
     */
    private boolean savedByTakx(String id) {
        final File f = new File(new File(dataDir.getParentFile(),
                "ProjectData"), "ProgramProperties.xml");
        try {
            return new String(java.nio.file.Files.readAllBytes(f.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8).contains(id);
        } catch (Exception e) {
            return true;
        }
    }

    /** Why an existing entry cannot be reused, or null if it can. */
    private String unusable(ITakServerConnection c) {
        if (c == null)
            return "no saved TAK entry";
        final StreamingConnectionConfiguration cfg = c.getConnectionConfig();
        // A leftover "enroll" flag (crash right after enrolling) does not
        // matter: the certificate decides.
        if (cfg.getCertificateFileName() == null
                || cfg.getCertificateBytes() == null)
            return "no saved TAK certificate";
        try {
            final char[] cpw = pw(cfg.getCertificatePassword());
            final java.security.KeyStore ks = java.security.KeyStore
                    .getInstance("PKCS12");
            ks.load(new java.io.ByteArrayInputStream(
                    cfg.getCertificateBytes()), cpw);
            for (String alias : java.util.Collections.list(ks.aliases())) {
                if (!ks.isKeyEntry(alias))
                    continue;
                final java.security.cert.X509Certificate x =
                        (java.security.cert.X509Certificate) ks
                                .getCertificate(alias);
                if (x.getNotAfter().getTime() - System.currentTimeMillis()
                        < RENEW_BEFORE_MS)
                    return "TAK certificate expires " + x.getNotAfter();
                return null;
            }
            return "no key in the TAK certificate";
        } catch (Exception e) {
            return "TAK certificate unreadable (" + e.getMessage() + ")";
        }
    }

    /**
     * Our saved entry, waiting up to 30 s for TAKX to load its server
     * list after startup; null if there is none.
     */
    private ITakServerConnection awaitOurEntry() throws InterruptedException {
        final String id = settings.connectionId();
        if (id == null)
            return null;
        final UUID uuid = UUID.fromString(id);
        final ITakServerConnection now = servers.findConnectionByUuid(uuid);
        if (now != null)
            return now;
        // Not loaded (yet)? Only wait if TAKX's saved server list has it:
        // an entry the user deleted will never appear.
        if (!savedByTakx(id))
            return null;
        final long deadline = System.currentTimeMillis() + 30_000;
        while (true) {
            final ITakServerConnection c = servers.findConnectionByUuid(uuid);
            if (c != null || System.currentTimeMillis() > deadline)
                return c;
            Thread.sleep(500);
        }
    }

    // ----------------------------------------------------- server takeover

    /** Re-check every few seconds: an entry switched on again goes off. */
    private java.util.concurrent.ScheduledExecutorService guard;

    private synchronized void startGuard() {
        stopGuard();
        guard = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
                r -> {
                    final Thread t = new Thread(r, "takonboard-takeover");
                    t.setDaemon(true);
                    return t;
                });
        guard.scheduleWithFixedDelay(() -> {
            if (running)
                takeOver();
        }, 5, 5, TimeUnit.SECONDS);
    }

    private synchronized void stopGuard() {
        if (guard != null)
            guard.shutdownNow();
        guard = null;
    }

    /**
     * Switch off every other enabled TAK server and remember it (in our
     * settings, so a crash can be undone at the next start).
     */
    private synchronized void takeOver() {
        final String ours = settings.connectionId();
        final java.util.Set<String> off = new java.util.LinkedHashSet<>(
                settings.takenOver());
        for (ITakServerConnection c : new ArrayList<>(servers
                .getTakServerConnections(true))) {
            final String id = c.getId().toString();
            if (id.equals(ours) || !c.isEnabled())
                continue;
            final StreamingConnectionConfiguration cfg = copy(
                    c.getConnectionConfig(), true);
            cfg.setEnabled(false);
            servers.updateTakServerConnection(cfg.getId(), cfg);
            off.add(id);
            Log.i(TAG, "switched off other TAK server " + c.getDisplayName());
        }
        settings.setTakenOver(off);
    }

    /** Switch the servers we switched off back on (deleted ones: skip). */
    private synchronized void releaseTakeover() {
        final java.util.Set<String> off = settings.takenOver();
        if (off.isEmpty())
            return;
        for (String id : off) {
            try {
                final ITakServerConnection c = servers.findConnectionByUuid(
                        UUID.fromString(id));
                if (c == null || c.isEnabled())
                    continue;
                final StreamingConnectionConfiguration cfg = copy(
                        c.getConnectionConfig(), true);
                cfg.setEnabled(true);
                servers.updateTakServerConnection(cfg.getId(), cfg);
                Log.i(TAG, "switched other TAK server back on: "
                        + c.getDisplayName());
            } catch (Exception e) {
                Log.w(TAG, "restore TAK server " + id + ": " + e);
            }
        }
        settings.setTakenOver(java.util.Collections.emptySet());
    }

    // ------------------------------------------------------------------ wipe

    /**
     * Wipe: TAK Onboard's own part. Tunnel down, other servers back on,
     * our TAK entries and their certificate files gone, saved password
     * gone (key store + fallback file and key). Caller's thread; blocks
     * until the worker has torn down.
     */
    void wipeOnboard() throws Exception {
        cancelConnect();
        final java.util.concurrent.CountDownLatch done =
                new java.util.concurrent.CountDownLatch(1);
        try {
            worker.execute(() -> {
                try {
                    teardown();
                } finally {
                    done.countDown();
                }
            });
            done.await(30, TimeUnit.SECONDS);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            teardown(); // plugin stopping: do it here
        }
        settings.setAutoConnect(false);
        final String name = "TAK Onboard (" + settings.server() + ")";
        for (ITakServerConnection c : new ArrayList<>(servers
                .getTakServerConnections(true)))
            if (c.getId().toString().equals(settings.connectionId())
                    || (c.getDisplayName() != null
                            && c.getDisplayName().startsWith("TAK Onboard ("))) {
                servers.removeTakServerConnection(c.getId());
                Log.w(TAG, "wipe: removed TAK entry " + c.getDisplayName());
            }
        // Certificate files TAKX saved for our entries (any of them).
        final File certs = new File(new File(dataDir.getParentFile(),
                "ProjectData"), "Globals/Files/SslCerts");
        final File[] files = certs.listFiles();
        if (files != null)
            for (File f : files)
                if (f.getName().startsWith("TAK Onboard (") && !f.delete())
                    Log.w(TAG, "wipe: could not delete " + f.getName());
        credentials.clear();
        Log.w(TAG, "wipe: TAK Onboard login, certificates and tunnel gone");
    }

    /** Wait until TAKX reports our entry connected. */
    private void waitConnected(UUID id, long timeoutMs) throws Exception {
        final long deadline = System.currentTimeMillis() + timeoutMs;
        while (true) {
            final ITakServerConnection c = servers.findConnectionByUuid(id);
            if (c != null && c.isConnected())
                return;
            if (System.currentTimeMillis() > deadline)
                throw new IllegalStateException("TAK server connection did"
                        + " not come up (see TAKX notifications)");
            Thread.sleep(500);
        }
    }

    /** Our TAK entry on/off (no-op if we never created one). */
    private void setTakEnabled(boolean on) {
        try {
            final String id = settings.connectionId();
            if (id == null)
                return;
            final ITakServerConnection c = servers
                    .findConnectionByUuid(UUID.fromString(id));
            if (c == null || c.isEnabled() == on)
                return;
            final StreamingConnectionConfiguration cfg = copy(c
                    .getConnectionConfig(), true);
            cfg.setEnabled(on);
            servers.updateTakServerConnection(cfg.getId(), cfg);
        } catch (Exception e) {
            Log.w(TAG, "TAK connection on/off failed: " + e);
        }
    }

    /**
     * TLS context with the client certificate TAKX enrolled for our TAK
     * entry and the TAK CA as the only trust anchor (for our own REST
     * calls: admin results, wipe status, map profile). Built from the
     * connection's stored configuration, the same material TAKX uses.
     */
    javax.net.ssl.SSLContext sslContext() throws Exception {
        final String id = settings.connectionId();
        final ITakServerConnection c = id == null ? null
                : servers.findConnectionByUuid(UUID.fromString(id));
        if (c == null)
            throw new IllegalStateException("no TAK connection");
        final StreamingConnectionConfiguration cfg = c.getConnectionConfig();
        final byte[] client = cfg.getCertificateBytes();
        final byte[] ca = cfg.getCertificateAuthorityBytes();
        if (client == null || ca == null)
            throw new IllegalStateException("not enrolled yet");
        final char[] cpw = pw(cfg.getCertificatePassword());
        final java.security.KeyStore ks = java.security.KeyStore
                .getInstance("PKCS12");
        ks.load(new java.io.ByteArrayInputStream(client), cpw);
        final javax.net.ssl.KeyManagerFactory kmf = javax.net.ssl
                .KeyManagerFactory.getInstance(
                        javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, cpw);
        // Trust = every CA certificate TAKX got at enrollment. TAK's trust
        // store may hold them as plain certificate entries or inside a
        // chain; collect both, plus the CA part of our own chain.
        final java.security.KeyStore src = java.security.KeyStore
                .getInstance("PKCS12");
        src.load(new java.io.ByteArrayInputStream(ca),
                pw(cfg.getCertificateAuthorityPassword()));
        final java.security.KeyStore ts = java.security.KeyStore
                .getInstance(java.security.KeyStore.getDefaultType());
        ts.load(null, null);
        int n = 0;
        for (java.security.KeyStore store : new java.security.KeyStore[] {
                src, ks })
            for (String alias : java.util.Collections.list(store.aliases())) {
                final java.security.cert.Certificate[] chain =
                        store.getCertificateChain(alias);
                if (chain != null) {
                    // Skip our own leaf; keep the issuers.
                    for (int i = store == ks ? 1 : 0; i < chain.length; i++)
                        ts.setCertificateEntry("ca" + n++, chain[i]);
                } else if (store.getCertificate(alias) != null) {
                    ts.setCertificateEntry("ca" + n++,
                            store.getCertificate(alias));
                }
            }
        if (n == 0)
            throw new IllegalStateException("no TAK CA certificate found");
        final javax.net.ssl.TrustManagerFactory tmf = javax.net.ssl
                .TrustManagerFactory.getInstance(
                        javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ts);
        final javax.net.ssl.SSLContext ctx = javax.net.ssl.SSLContext
                .getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), tmf.getTrustManagers(), null);
        return ctx;
    }

    /** Keystore password, or TAK's usual default when none is stored. */
    private static char[] pw(String p) {
        return (p == null || p.isEmpty() ? "atakatak" : p).toCharArray();
    }

    /** Remove our TAK entry entirely (wipe). */
    void removeTakConnection() {
        final String id = settings.connectionId();
        if (id != null)
            servers.removeTakServerConnection(UUID.fromString(id));
    }

    /** "8554 1935 5600/udp" from TXT _tailnet-forwards → {port, udp?1:0}. */
    private static List<int[]> extraPorts(String server) {
        final List<int[]> ports = new ArrayList<>();
        final Set<String> seen = new HashSet<>();
        try {
            for (String txt : Dns.txt("_tailnet-forwards." + server))
                for (String tok : txt.trim().split("[\\s,]+")) {
                    final String t = tok.toLowerCase(Locale.ROOT);
                    final boolean udp = t.endsWith("/udp");
                    try {
                        final int p = Integer.parseInt(
                                t.replaceFirst("/(udp|tcp)$", ""));
                        if (p >= 1024 && p <= 65535 && seen.add(p + "/" + udp))
                            ports.add(new int[] { p, udp ? 1 : 0 });
                    } catch (NumberFormatException ignored) {
                    }
                }
        } catch (Exception e) {
            Log.w(TAG, "forward list lookup failed: " + e.getMessage());
        }
        return ports;
    }

    /** Node name in Headscale: "takx-<user>-<computer>", DNS-safe. */
    private static String hostname(String username) {
        String host;
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            host = "desktop";
        }
        return ("takx-" + username + "-" + host).toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9-]", "-").replaceAll("-+", "-");
    }

    private void status(State state, String s) {
        // Each connect step reports progress here: stop the connect at the
        // next step once cancelled (native calls cannot be interrupted).
        if (cancelled && state == State.CONNECTING
                && Thread.currentThread() == connecting)
            throw new java.util.concurrent.CancellationException();
        SwingUtilities.invokeLater(() -> listener.onStatus(state, s));
    }
}
