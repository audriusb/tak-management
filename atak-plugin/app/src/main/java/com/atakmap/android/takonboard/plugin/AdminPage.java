package com.atakmap.android.takonboard.plugin;

import android.app.AlertDialog;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.atakmap.android.maps.MapView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Shared plumbing of the admin pages (Users, Missions): a busy/status line,
 * one background thread for server requests, dialogs on ATAK's activity.
 *
 * Subclasses build their views in code into the page they are given.
 */
abstract class AdminPage {

    static final String TAG = "TakOnboard";

    final LinearLayout page;
    final Handler main = new Handler(Looper.getMainLooper());
    /** Server requests block (CoT out, REST poll): one at a time, here. */
    final ExecutorService io = Executors.newSingleThreadExecutor();

    AdminClient admin;
    /** Status line; subclasses add it to their layout. */
    TextView status;

    AdminPage(LinearLayout page) {
        this.page = page;
        status = new TextView(page.getContext());
        status.setPadding(0, dp(4), 0, dp(4));
    }

    /** New connection (or none): forget what was shown. */
    void setAdmin(AdminClient admin) {
        this.admin = admin;
        status.setText(admin == null ? "Not connected as admin" : "");
        onAdminChanged();
    }

    /** Clear page content after a connection change. */
    abstract void onAdminChanged();

    /** Page became visible: load (again). */
    abstract void onShown();

    interface Ok {
        void on(JSONObject result);
    }

    /**
     * Run one admin request off the main thread; on success hand the
     * answer to ok (main thread), on failure show the server's message.
     */
    void call(String op, JSONObject params, String busy, Ok ok) {
        final AdminClient a = admin;
        if (a == null) {
            status.setText("Not connected as admin");
            return;
        }
        status.setText(busy);
        io.execute(() -> {
            JSONObject r;
            try {
                r = a.request(op, params);
            } catch (Exception e) {
                Log.w(TAG, op + " failed: " + e);
                r = new JSONObject();
                put(r, "ok", false);
                put(r, "error", e.getMessage());
            }
            final JSONObject result = r;
            main.post(() -> {
                if (a != admin)
                    return; // connection changed meanwhile
                if (result.optBoolean("ok", false)) {
                    if (busy.equals(status.getText().toString()))
                        status.setText("");
                    ok.on(result);
                } else {
                    status.setText("Error: " + result.optString("error"));
                }
            });
        });
    }

    void confirm(String question, Runnable yes) {
        new AlertDialog.Builder(dialogContext())
                .setMessage(question)
                .setPositiveButton("Yes", (d, w) -> yes.run())
                .setNegativeButton("No", null)
                .show();
    }

    EditText field(LinearLayout form, String hint, int type) {
        final EditText e = new EditText(form.getContext());
        e.setHint(hint);
        e.setInputType(type);
        e.setSingleLine(true);
        form.addView(e);
        return e;
    }

    /** ATAK's activity: dialogs need a window token and ATAK's theme. */
    static Context dialogContext() {
        return MapView.getMapView().getContext();
    }

    void toast(String s) {
        Toast.makeText(dialogContext(), s, Toast.LENGTH_SHORT).show();
    }

    static String join(JSONArray a) {
        if (a == null || a.length() == 0)
            return "(no channels)";
        final StringBuilder b = new StringBuilder();
        for (int i = 0; i < a.length(); i++)
            b.append(i == 0 ? "" : ", ").append(a.optString(i));
        return b.toString();
    }

    static List<String> strings(JSONArray a) {
        final List<String> out = new ArrayList<>();
        for (int i = 0; a != null && i < a.length(); i++)
            out.add(a.optString(i));
        return out;
    }

    /** JSONObject.put without the checked exception (keys are ours). */
    static void put(JSONObject o, String k, Object v) {
        try {
            o.put(k, v);
        } catch (Exception ignored) {
        }
    }

    static LinearLayout.LayoutParams weight() {
        return new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    }

    int dp(int v) {
        return Math.round(v * page.getResources().getDisplayMetrics().density);
    }

    /** Multi-choice dialog over names; result = chosen names. */
    interface Chosen {
        void on(JSONArray chosen);
    }

    void chooseGroups(String title, List<String> all, List<String> have,
            Chosen done) {
        final String[] names = all.toArray(new String[0]);
        final boolean[] checked = new boolean[names.length];
        for (int i = 0; i < names.length; i++)
            checked[i] = have.contains(names[i]);
        new AlertDialog.Builder(dialogContext())
                .setTitle(title)
                .setMultiChoiceItems(names, checked,
                        (d, i, on) -> checked[i] = on)
                .setPositiveButton("Save", (d, w) -> {
                    final JSONArray want = new JSONArray();
                    for (int i = 0; i < names.length; i++)
                        if (checked[i])
                            want.put(names[i]);
                    done.on(want);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }
}
