package com.atakmap.android.takonboard.plugin;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.preference.PreferenceManager;
import android.text.InputType;
import android.util.Log;
import android.widget.EditText;
import android.widget.Toast;

import com.atakmap.android.maps.MapView;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Offers to replace ATAK's automatically generated callsign.
 *
 * On first start ATAK names the device with a random word from its own
 * list (assets/callsigns.txt, e.g. "AARDVARK"). ATAK keeps no record of
 * whether the user changed it afterwards, so a callsign that is exactly a
 * word of that list is taken as "never set". Then, once per callsign, the
 * user is asked: use the TAK Onboard username, type a new one, or keep it.
 * Nothing is changed without the user's answer.
 */
final class CallsignCheck {

    private static final String TAG = "TakOnboard";
    /** ATAK's callsign setting (changes apply live, marker included). */
    private static final String PREF_CALLSIGN = "locationCallsign";
    /** Our memory of "keep this one" (deleted on wipe like our others). */
    static final String STORE = "takonboard_callsign";
    private static final String KEY_KEPT = "kept";

    private CallsignCheck() {
    }

    /** Main thread. Shows the question if the callsign is ATAK's default. */
    static void maybeAsk(String username) {
        final MapView mv = MapView.getMapView();
        if (mv == null || username == null || username.isEmpty())
            return;
        final Context ctx = mv.getContext();
        final SharedPreferences atak = PreferenceManager
                .getDefaultSharedPreferences(ctx);
        final String current = atak.getString(PREF_CALLSIGN, "");
        final SharedPreferences ours = ctx.getSharedPreferences(STORE,
                Context.MODE_PRIVATE);
        if (current.isEmpty() || current.equals(ours.getString(KEY_KEPT, null))
                || !generatedNames(ctx).contains(current))
            return;

        Log.i(TAG, "callsign " + current + " looks generated; asking");
        new AlertDialog.Builder(ctx)
                .setTitle("Callsign")
                .setMessage("Your callsign \"" + current + "\" looks like the"
                        + " one ATAK picked automatically. Others see you"
                        + " under this name.")
                .setPositiveButton("Use \"" + username + "\"",
                        (d, w) -> set(ctx, atak, username))
                .setNeutralButton("Change…",
                        (d, w) -> changeDialog(ctx, atak, ours, current))
                .setNegativeButton("Keep",
                        (d, w) -> ours.edit().putString(KEY_KEPT, current)
                                .apply())
                .setCancelable(false)
                .show();
    }

    private static void changeDialog(Context ctx, SharedPreferences atak,
            SharedPreferences ours, String current) {
        final EditText field = new EditText(ctx);
        field.setSingleLine(true);
        field.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        field.setHint("New callsign");
        new AlertDialog.Builder(ctx)
                .setTitle("New callsign")
                .setView(field)
                .setPositiveButton("Save", (d, w) -> {
                    final String v = field.getText().toString().trim();
                    if (!v.isEmpty())
                        set(ctx, atak, v);
                })
                // Cancel = keep, so we don't nag on every connect.
                .setNegativeButton("Cancel", (d, w) -> ours.edit()
                        .putString(KEY_KEPT, current).apply())
                .show();
    }

    private static void set(Context ctx, SharedPreferences atak, String v) {
        atak.edit().putString(PREF_CALLSIGN, v).apply();
        Log.i(TAG, "callsign set to " + v);
        Toast.makeText(ctx, "Callsign: " + v, Toast.LENGTH_SHORT).show();
    }

    /** ATAK's generator list, upper case (read from ATAK's own assets). */
    private static Set<String> generatedNames(Context atakContext) {
        final Set<String> out = new HashSet<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                atakContext.getAssets().open("callsigns.txt"),
                StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (!line.isEmpty())
                    out.add(line.toUpperCase(Locale.ROOT));
            }
        } catch (Exception e) {
            // No list (other ATAK flavour): never ask.
            Log.d(TAG, "callsign list: " + e);
        }
        return out;
    }
}
