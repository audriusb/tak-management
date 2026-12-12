package com.takonboard.takx;

import gov.tak.api.comms.commo.ICommonCommoManager;
import gov.tak.api.comms.commo.ICotEventListener;
import gov.tak.api.cot.event.CotEvent;
import gov.tak.api.cot.importer.ImportResult;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Remote wipe of this TAKX install, when an admin marked it compromised
 * (TAKX counterpart of the Android WipeManager; same server protocol).
 *
 * When: on every connect, and whenever the server sends a hint CoT
 * ("t-x-takonboard-wipe"). Both only make us ask; the decision is the
 * server plugin's REST answer over our mTLS connection to the TAK server,
 * so a forged CoT cannot wipe anything.
 *
 * What, in order:
 *  1. confirm to the server ("ack"; it then disables the user, revokes the
 *     certificates and cuts the tunnel) and wait until it has it, so the
 *     account is shut even if the wipe is interrupted;
 *  2. TAK Onboard's own part: tunnel, our TAK entry and its certificate
 *     files, saved password (key store + fallback file), plugin data;
 *  3. TAKX's data: map objects (markers, drawings, routes), media, data
 *     packages, mission sync data and project attachments. Maps, imagery
 *     and layers stay (not confidential, slow to download again);
 *  4. lock the plugin ("This install was wiped"). TAKX does not let a
 *     plugin quit it; the user closes TAKX.
 */
final class TakxWipe {

    private static final String TAG = "TakOnboard";
    private static final long ACK_EVERY_MS = 3_000;
    private static final long ACK_MAX_MS = 60_000;

    /** Steps 2-4, supplied by the plugin. Run on the wipe thread. */
    interface Steps {
        void wipeOnboard();

        void wipeTakxData();

        void lock();
    }

    private final ICommonCommoManager commo;
    private final String deviceUid;
    private final Steps steps;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(
            r -> {
                final Thread t = new Thread(r, "takonboard-wipe");
                t.setDaemon(true);
                return t;
            });

    private volatile AdminClient admin;
    private volatile boolean wiping;

    /** Hint from the server: check now (the answer decides, not this). */
    private final ICotEventListener hint = event -> {
        if (event != null && AdminClient.TYPE_WIPE.equals(event.getType()))
            check();
        return CompletableFuture.completedFuture(ImportResult.IGNORE);
    };

    TakxWipe(ICommonCommoManager commo, String deviceUid, Steps steps) {
        this.commo = commo;
        this.deviceUid = deviceUid;
        this.steps = steps;
    }

    /** Connected to the TAK server: listen for hints, check now. */
    void attach(AdminClient a) {
        admin = a;
        try {
            commo.addCotEventListener(hint);
        } catch (Exception e) {
            Log.w(TAG, "wipe hint listener: " + e);
        }
        check();
    }

    void detach() {
        admin = null;
        try {
            commo.removeCotEventListener(hint);
        } catch (Exception ignored) {
        }
    }

    /** Ask the server; wipe if it says so. */
    void check() {
        worker.execute(() -> {
            final AdminClient a = admin;
            if (a == null || wiping)
                return;
            try {
                final String st = a.wipeStatus(deviceUid);
                if ("wipe".equals(st) || "acked".equals(st))
                    wipe(a, st);
            } catch (Exception e) {
                // Server without the plugin, or not reachable yet: the
                // next connect / hint asks again.
                Log.d(TAG, "wipe status: " + e.getMessage());
            }
        });
    }

    /** Wipe thread. */
    private void wipe(AdminClient a, String status) {
        wiping = true;
        Log.w(TAG, "this install was marked compromised: wiping");

        // 1. Confirm first (also when "acked": nothing more to wait for).
        // On receipt the server revokes our certificate and expires our
        // tunnel node, so a failing status request right after the
        // confirmation means the server acted on it. Only a clear "still
        // wipe" answer makes us resend.
        final long end = System.currentTimeMillis() + ACK_MAX_MS;
        boolean cutOff = false;
        while (!"acked".equals(status) && !cutOff
                && System.currentTimeMillis() < end) {
            try {
                a.sendWipeAck();
                Thread.sleep(ACK_EVERY_MS);
                status = a.wipeStatus(deviceUid);
            } catch (InterruptedException e) {
                break;
            } catch (Exception e) {
                Log.d(TAG, "wipe ack wait: " + e.getMessage());
                cutOff = true;
            }
        }
        Log.w(TAG, "wipe confirmation " + ("acked".equals(status)
                ? "received by server" : cutOff
                        ? "taken: server cut this install off"
                        : "not confirmed, wiping anyway"));
        detach();

        // 2.-4. Each step on its own: one failing must not stop the rest.
        try {
            steps.wipeOnboard();
        } catch (Throwable t) {
            Log.e(TAG, "wipe: TAK Onboard data", t);
        }
        try {
            steps.wipeTakxData();
        } catch (Throwable t) {
            Log.e(TAG, "wipe: TAKX data", t);
        }
        try {
            steps.lock();
        } catch (Throwable t) {
            Log.e(TAG, "wipe: lock", t);
        }
        Log.w(TAG, "wipe done");
    }
}
