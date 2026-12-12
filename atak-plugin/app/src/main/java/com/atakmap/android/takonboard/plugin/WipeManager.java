package com.atakmap.android.takonboard.plugin;

import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.atakmap.android.maps.MapView;
import com.atakmap.comms.CommsMapComponent;
import com.atakmap.comms.CotServiceRemote;
import com.atakmap.coremap.cot.event.CotEvent;

import java.lang.reflect.Constructor;
import java.util.concurrent.Executor;

/**
 * Remote wipe of a device an admin marked as compromised.
 *
 * When: on every connect, and whenever the server sends a hint CoT
 * ("t-x-takonboard-wipe"). Both only make us ask; the decision is the
 * server plugin's REST answer over ATAK's own mTLS connection to our TAK
 * server, so a forged CoT from anyone cannot wipe a device.
 *
 * What, in order:
 *  1. confirm to the server ("ack"; it then disables the user, revokes the
 *     certificates and cuts the tunnel) and wait until it has it, so the
 *     account is shut even if the wipe is interrupted;
 *  2. forget TAK Onboard's own data: saved login, tunnel keys, port
 *     takeover (cleanup callback from TailnetManager);
 *  3. ATAK's own "Clear Content" with maps, then ATAK exits.
 *
 * No screen lock or device wipe: that would need device-admin rights,
 * which the plugin deliberately does not ask for.
 */
final class WipeManager {

    private static final String TAG = "TakOnboard";
    static final String TYPE_WIPE = "t-x-takonboard-wipe";

    /** Confirmation: resend every ACK_EVERY_MS, wipe anyway after ACK_MAX_MS. */
    private static final long ACK_EVERY_MS = 3_000;
    private static final long ACK_MAX_MS = 60_000;

    private final Executor worker;
    /** Plugin data + tunnel teardown; runs on the worker before the wipe. */
    private final Runnable cleanup;
    private final Handler main = new Handler(Looper.getMainLooper());

    private volatile AdminClient admin;
    private volatile boolean wiping;

    /** Hint from the server: check now (the answer decides, not this). */
    private final CotServiceRemote.CotEventListener hint = (event, extra) -> {
        if (event != null && TYPE_WIPE.equals(event.getType()))
            check();
    };

    WipeManager(Executor worker, Runnable cleanup) {
        this.worker = worker;
        this.cleanup = cleanup;
    }

    /** Connected to a TAK server with the plugin: check now, listen. */
    void attach(AdminClient a) {
        admin = a;
        try {
            CommsMapComponent.getInstance().addOnCotEventListener(hint);
        } catch (Exception e) {
            Log.w(TAG, "wipe hint listener: " + e);
        }
        check();
    }

    void detach() {
        admin = null;
        try {
            CommsMapComponent.getInstance().removeOnCotEventListener(hint);
        } catch (Exception ignored) {
        }
    }

    /** Ask the server; wipe if it says so. */
    void check() {
        worker.execute(() -> {
            final AdminClient a = admin;
            if (a == null || wiping)
                return;
            final String uid = MapView.getDeviceUid();
            try {
                final String st = a.wipeStatus(uid);
                if ("wipe".equals(st) || "acked".equals(st))
                    wipe(a, uid, st);
            } catch (Exception e) {
                // Server without the plugin, or not reachable yet: the
                // next connect / hint asks again.
                Log.d(TAG, "wipe status: " + e.getMessage());
            }
        });
    }

    /** Worker thread. */
    private void wipe(AdminClient a, String uid, String status) {
        wiping = true;
        Log.w(TAG, "this device was marked compromised: wiping");

        // 1. Confirm first (also when "acked": nothing more to wait for).
        // On receipt the server revokes our certificate and expires our
        // tunnel node, so after a confirmation we usually cannot ask again:
        // a failing status request right after sending it means the server
        // acted on it. Only a clear "still wipe" answer makes us resend.
        final long end = System.currentTimeMillis() + ACK_MAX_MS;
        boolean cutOff = false;
        while (!"acked".equals(status) && !cutOff
                && System.currentTimeMillis() < end) {
            a.sendWipeAck();
            try {
                Thread.sleep(ACK_EVERY_MS);
                status = a.wipeStatus(uid);
            } catch (InterruptedException e) {
                break;
            } catch (Exception e) {
                Log.d(TAG, "wipe ack wait: " + e.getMessage());
                cutOff = true;
            }
        }
        Log.w(TAG, "wipe confirmation " + ("acked".equals(status)
                ? "received by server" : cutOff
                        ? "taken: server cut this device off"
                        : "not confirmed, wiping anyway"));

        // 2. TAK Onboard's own data and tunnel.
        try {
            cleanup.run();
        } catch (Exception e) {
            Log.w(TAG, "wipe cleanup: " + e);
        }

        // 3. ATAK's Clear Content (UI thread: it shows a progress dialog).
        main.post(WipeManager::clearAtak);
    }

    /**
     * ATAK's own "Clear Content" (Tools > Clear Content), exiting ATAK when
     * done. Maps and imagery are kept (clearMaps=false): they are not
     * confidential, and re-downloading them is slow. Everything else ATAK
     * clears (markers, data packages, missions, chat, certificates,
     * attachments, settings) goes. Its constructor is not public; the broadcast
     * that ATAK's menu uses only opens a confirmation dialog, which a thief
     * would simply cancel.
     */
    private static void clearAtak() {
        final MapView mv = MapView.getMapView();
        final Context ctx = mv == null ? null : mv.getContext();
        try {
            final Class<?> c = Class.forName(
                    "com.atakmap.android.data.ClearContentTask");
            final Constructor<?> k = c.getDeclaredConstructor(Context.class,
                    boolean.class, boolean.class);
            k.setAccessible(true);
            final Object task = k.newInstance(ctx, false, true);
            c.getMethod("execute", Object[].class)
                    .invoke(task, (Object) new Void[0]);
            Log.w(TAG, "ATAK clear content started");
        } catch (Throwable t) {
            // Never leave the device usable if the wipe itself fails.
            Log.e(TAG, "clear content failed, closing ATAK", t);
            android.os.Process.killProcess(android.os.Process.myPid());
        }
    }
}
