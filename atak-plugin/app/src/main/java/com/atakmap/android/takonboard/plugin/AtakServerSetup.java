package com.atakmap.android.takonboard.plugin;

import android.content.Context;
import android.app.Dialog;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.atakmap.comms.CommsMapComponent;
import com.atakmap.comms.CotService;
import com.atakmap.comms.NetConnectString;
import com.atakmap.comms.TAKServer;
import com.atakmap.comms.TAKServerListener;
import com.atakmap.net.AtakAuthenticationCredentials;
import com.atakmap.net.AtakAuthenticationDatabase;
import com.atakmap.net.AtakCertificateDatabase;
import com.atakmap.net.AtakCertificateDatabaseIFace;
import com.atakmap.net.CertificateEnrollmentClient;
import com.atakmap.net.CertificateEnrollmentClient.CertificateEnrollmentStatus;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;

/**
 * Configures the TAK server connection in ATAK, using ATAK's own APIs:
 *
 *  1. store the username/password as ATAK's COT_SERVICE credentials for the
 *     server host - ATAK's CertificateEnrollmentClient picks them up from
 *     there and enrolls without showing its credentials dialog;
 *  2. run ATAK's certificate enrollment against the server name (which
 *     resolves to the loopback forward), so the client certificate and the
 *     server's CA end up in ATAK's certificate database as usual;
 *  3. add (or re-enable) the streaming connection "host:port:ssl".
 *
 * Nothing here talks to the network directly: ATAK connects to the name the
 * user typed, which resolves to 127.0.0.1 where TailnetManager's forwards
 * listen, so TLS certificate names match the name.
 */
final class AtakServerSetup {

    interface Result {
        void onDone(boolean ok, String message);
    }

    private static final String DESCRIPTION = "TAK (TAK Onboard)";
    private static final String TAG = "TakOnboard";

    /** How often the enrollment watcher checks ATAK's state. */
    private static final long WATCH_INTERVAL_MS = 1000;
    /** If ATAK's progress dialog never appears within this, assume it ended. */
    private static final long WATCH_START_GRACE_MS = 15_000;
    /** After the progress dialog closes, give ATAK's callback this long. */
    private static final long WATCH_END_GRACE_MS = 1500;
    /** How long an existing certificate gets to bring the stream up. */
    private static final long RECONNECT_TIMEOUT_MS = 30_000;
    /** Absolute upper bound, also the only guard if the check is unavailable. */
    private static final long WATCH_MAX_MS = 5 * 60_000;

    private final Context atakContext;

    /** @param atakContext ATAK's own (MapView) context, not the plugin context */
    AtakServerSetup(Context atakContext) {
        this.atakContext = atakContext;
    }

    void configure(String host, int streamPort, int enrollPort,
            String username, String password, Result result) {
        final String connectString = new NetConnectString("ssl", host,
                streamPort).toString();

        // 1. credentials for enrollment (no expiry: they're also our login)
        AtakAuthenticationDatabase.saveCredentials(
                AtakAuthenticationCredentials.TYPE_COT_SERVICE,
                host, username, password, false);

        // ATAK enrolls on its single, global port preference: already set
        // to enrollPort (with backup) by AtakTakeover.applyPorts.

        // Already enrolled (client certificate + our server entry exist)?
        // Then just switch the entry on and see whether it connects. Only
        // if it does not (expired/revoked certificate, server reset, ...)
        // enroll again with the username and password.
        if (clientCert(host, streamPort) != null
                && streamExists(connectString)) {
            Log.d(TAG, "existing TAK certificate, reconnecting " + connectString);
            setStream(connectString, true);
            new ReconnectWatch(connectString, result, () -> {
                Log.w(TAG, "TAK stream did not connect, re-enrolling");
                enroll(host, streamPort, connectString, result);
            }).start();
            return;
        }
        enroll(host, streamPort, connectString, result);
    }

    /** Run ATAK's certificate enrollment, then add/enable the stream. */
    private void enroll(String host, int streamPort, String connectString,
            Result result) {
        // ATAK only calls the enrollment callback once the user taps OK on
        // its result dialog (success or failure). If that dialog is dismissed
        // the callback never comes, so we also watch the enrollment ourselves
        // (EnrollmentWatch below). Whichever finishes first decides; the
        // result is delivered exactly once.
        final byte[] certBefore = clientCert(host, streamPort);
        final boolean[] finished = { false };
        final Result once = (ok, msg) -> {
            if (finished[0])
                return;
            finished[0] = true;
            if (ok)
                addOrEnableStream(connectString);
            result.onDone(ok, msg);
        };

        // 2. enrollment; 3. connection once we have a certificate
        final CertificateEnrollmentClient client = CertificateEnrollmentClient
                .getInstance();
        client.enroll(atakContext,
                DESCRIPTION, connectString, "true", -1L,
                status -> {
                    if (status == CertificateEnrollmentStatus.SUCCESS) {
                        once.onDone(true, "TAK server configured");
                    } else if (status == CertificateEnrollmentStatus.BAD_CREDENTIALS) {
                        once.onDone(false, "TAK rejected the username or password");
                    } else {
                        once.onDone(false, "TAK enrollment failed: " + status);
                    }
                },
                // getProfile: ask the server for the enrollment Device Profile,
                // which is how optional extra settings are pushed to devices.
                true,
                // isQuickConnect: trust public CAs (+ hostname verification)
                // for the enrollment endpoint. Normal mode only trusts a CA
                // stored for this server beforehand, and we have none - our
                // enrollment port uses a publicly trusted (Let's Encrypt)
                // cert. Quick Connect also stores the TAK CA returned by the
                // server for the streaming connection.
                true);

        new EnrollmentWatch(client, host, streamPort, certBefore, once,
                () -> finished[0]).start();
    }

    /** Whether ATAK has a saved stream entry with this connect string. */
    private boolean streamExists(String connectString) {
        final List<Properties> existing = CotService
                .loadCotStreamProperties(atakContext);
        if (existing != null)
            for (Properties p : existing)
                if (connectString.equals(
                        p.getProperty(TAKServer.CONNECT_STRING_KEY)))
                    return true;
        return false;
    }

    /**
     * Waits up to RECONNECT_TIMEOUT_MS for ATAK to report the stream as
     * connected. Success -> result; timeout -> onFailed (re-enroll).
     */
    private static final class ReconnectWatch implements Runnable {
        private final Handler main = new Handler(Looper.getMainLooper());
        private final String connectString;
        private final Result result;
        private final Runnable onFailed;
        private final long start = System.currentTimeMillis();

        ReconnectWatch(String connectString, Result result, Runnable onFailed) {
            this.connectString = connectString;
            this.result = result;
            this.onFailed = onFailed;
        }

        void start() {
            main.postDelayed(this, WATCH_INTERVAL_MS);
        }

        @Override
        public void run() {
            final TAKServerListener l = TAKServerListener.getInstance();
            final TAKServer srv = l == null ? null : l.findServer(connectString);
            if (srv != null && srv.isConnected()) {
                result.onDone(true, "TAK server connected");
                return;
            }
            if (System.currentTimeMillis() - start > RECONNECT_TIMEOUT_MS) {
                onFailed.run();
                return;
            }
            main.postDelayed(this, WATCH_INTERVAL_MS);
        }
    }

    /** ATAK's stored client certificate for host:port, or null. */
    private static byte[] clientCert(String host, int port) {
        try {
            return AtakCertificateDatabase.getCertificateForServerAndPort(
                    AtakCertificateDatabaseIFace.TYPE_CLIENT_CERTIFICATE,
                    host, port);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Checks once a second whether ATAK's enrollment is still running.
     *
     * ATAK has no public API for that, but it shows a progress dialog for
     * exactly the duration of the enrollment (its private ProgressDialog
     * field, "progressDialog" in the source, shown at start and dismissed when it
     * ends, before ATAK's result dialog). Once it is gone and ATAK's callback
     * has not arrived, the outcome is read from the certificate database: a
     * new or changed client certificate for host:port means it succeeded.
     *
     * If the field cannot be read (renamed in another ATAK version), only
     * the callback and the WATCH_MAX_MS timeout remain.
     */
    private static final class EnrollmentWatch implements Runnable {
        interface Done {
            boolean get();
        }

        private final Handler main = new Handler(Looper.getMainLooper());
        private final CertificateEnrollmentClient client;
        private final String host;
        private final int port;
        private final byte[] certBefore;
        private final Result result;
        private final Done done;
        private final long start = System.currentTimeMillis();
        private Field progressField;
        private boolean seenRunning;
        private long endedAt;

        EnrollmentWatch(CertificateEnrollmentClient client, String host,
                int port, byte[] certBefore, Result result, Done done) {
            this.client = client;
            this.host = host;
            this.port = port;
            this.certBefore = certBefore;
            this.result = result;
            this.done = done;
            // Find the field by type, not by name: release ATAK builds are
            // obfuscated, so "progressDialog" may be called "a" there. It is
            // the class's only Dialog-typed field.
            for (Field f : CertificateEnrollmentClient.class
                    .getDeclaredFields()) {
                if (Dialog.class.isAssignableFrom(f.getType())) {
                    try {
                        f.setAccessible(true);
                        progressField = f;
                    } catch (Exception ignored) {
                    }
                    break;
                }
            }
            if (progressField == null)
                Log.w(TAG, "enrollment progress not observable");
        }

        void start() {
            main.postDelayed(this, WATCH_INTERVAL_MS);
        }

        /** True/false = dialog showing or not; null = cannot tell. */
        private Boolean running() {
            if (progressField == null)
                return null;
            try {
                final Object d = progressField.get(client);
                return d instanceof Dialog && ((Dialog) d).isShowing();
            } catch (Exception e) {
                return null;
            }
        }

        @Override
        public void run() {
            if (done.get())
                return; // callback already delivered the result
            final long now = System.currentTimeMillis();
            final long elapsed = now - start;

            if (elapsed > WATCH_MAX_MS) {
                result.onDone(false, "TAK enrollment timed out");
                return;
            }

            final Boolean running = running();
            if (running != null) {
                if (running) {
                    seenRunning = true;
                    endedAt = 0;
                } else if (seenRunning || elapsed > WATCH_START_GRACE_MS) {
                    // Enrollment is over. Give ATAK's own callback a moment
                    // (in case the user taps OK right away), then decide.
                    if (endedAt == 0) {
                        endedAt = now;
                    } else if (now - endedAt >= WATCH_END_GRACE_MS) {
                        final byte[] after = clientCert(host, port);
                        if (after != null && !Arrays.equals(after, certBefore))
                            result.onDone(true, "TAK server configured");
                        else
                            result.onDone(false,
                                    "TAK enrollment failed (see ATAK's message)");
                        return;
                    }
                }
            }
            main.postDelayed(this, WATCH_INTERVAL_MS);
        }
    }

    private void addOrEnableStream(String connectString) {
        setStream(connectString, true);
    }

    /**
     * Add or update our stream entry. CotService.addStreaming with an
     * existing connect string updates that entry in place (this is also
     * how ATAK's own server editor saves), including its enabled flag.
     */
    private void setStream(String connectString, boolean enabled) {
        final CotService cot = CommsMapComponent.getInstance().getCotService();
        final Bundle b = new Bundle();
        b.putString(TAKServer.CONNECT_STRING_KEY, connectString);
        b.putString(TAKServer.DESCRIPTION_KEY, DESCRIPTION);
        b.putBoolean(TAKServer.ENABLED_KEY, enabled);
        b.putBoolean(TAKServer.COMPRESSION_KEY, false);
        // The streaming port authenticates with the client certificate;
        // no username/password needed on the stream itself.
        b.putBoolean(TAKServer.USEAUTH_KEY, false);
        b.putBoolean(TAKServer.ENROLL_FOR_CERT_KEY, true);
        b.putString(TAKServer.CACHECREDS_KEY, "true");
        cot.addStreaming(new TAKServer(b));
    }
}
