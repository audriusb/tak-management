package com.atakmap.android.takonboard.plugin;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Admin page "Devices": connected devices, and marking a lost or stolen
 * one as compromised.
 *
 * Marking takes the user's groups away at once and wipes the device as soon
 * as it talks to the server (now, or when ATAK next starts and the plugin
 * auto-connects). After the device confirms the wipe, the server disables
 * the user, revokes their certificates and cuts their tunnel. Before the
 * wipe happened a mark can be undone (groups come back); after it, the
 * account stays disabled and without groups.
 */
final class DevicesTab extends AdminPage {

    private LinearLayout list;
    /** Filter by username (client side, over the last loaded list). */
    private android.widget.EditText filter;
    /** Last devices.list answer, re-shown when the filter changes. */
    private JSONArray devices = new JSONArray();

    DevicesTab(LinearLayout page) {
        super(page);
        build();
    }

    @Override
    void onAdminChanged() {
        devices = new JSONArray();
        list.removeAllViews();
    }

    @Override
    void onShown() {
        refresh();
    }

    private void build() {
        final Context c = page.getContext();
        final Button reload = new Button(c);
        reload.setText("Refresh");
        reload.setOnClickListener(v -> refresh());
        page.addView(reload);
        filter = new android.widget.EditText(c);
        filter.setHint("Filter by username");
        filter.setSingleLine(true);
        filter.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        filter.addTextChangedListener(new android.text.TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence t, int a, int b,
                    int n) {
            }

            @Override
            public void onTextChanged(CharSequence t, int a, int b, int n) {
            }

            @Override
            public void afterTextChanged(android.text.Editable e) {
                render();
            }
        });
        page.addView(filter);
        page.addView(status);
        final ScrollView scroll = new ScrollView(c);
        list = new LinearLayout(c);
        list.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(list);
        page.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
    }

    private void refresh() {
        call("devices.list", new JSONObject(), "Loading devices …", r -> {
            final JSONArray ds = r.optJSONArray("devices");
            devices = ds == null ? new JSONArray() : ds;
            render();
        });
    }

    /** Show the loaded devices whose username contains the filter text. */
    private void render() {
        final String f = filter.getText().toString().trim()
                .toLowerCase(java.util.Locale.ROOT);
        list.removeAllViews();
        int shown = 0;
        for (int i = 0; i < devices.length(); i++) {
            final JSONObject d = devices.optJSONObject(i);
            if (d == null || !d.optString("username")
                    .toLowerCase(java.util.Locale.ROOT).contains(f))
                continue;
            list.addView(row(d));
            shown++;
        }
        status.setText(f.isEmpty() ? devices.length() + " devices"
                : shown + " of " + devices.length() + " devices");
    }

    private View row(JSONObject d) {
        final Context c = page.getContext();
        final LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(4), dp(8), dp(4), dp(8));

        final String state = d.optString("state");
        final TextView a = new TextView(c);
        final String callsign = d.optString("callsign");
        a.setText((callsign.isEmpty() ? d.optString("uid") : callsign)
                + "  ·  " + d.optString("username"));
        a.setTypeface(null, Typeface.BOLD);
        if (!state.isEmpty())
            a.setTextColor(Color.rgb(0xE5, 0x39, 0x35));
        row.addView(a);

        final TextView b = new TextView(c);
        final String seen = d.optString("lastSeen");
        String line = (d.optBoolean("online") ? "online"
                : "offline" + (seen.length() >= 10
                        ? ", last seen " + seen.substring(0, 10) : ""))
                + "  ·  " + d.optString("uid");
        if ("flagged".equals(state))
            line += "\nCOMPROMISED – waiting to wipe (marked by "
                    + d.optString("flaggedBy") + ")";
        else if ("wiped".equals(state))
            line += "\nWIPED " + d.optString("wipedAt") + "\n"
                    + d.optString("outcome");
        b.setText(line);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        row.addView(b);

        row.setOnClickListener(v -> actions(d));
        return row;
    }

    private void actions(JSONObject d) {
        final String uid = d.optString("uid");
        final String who = d.optString("callsign", uid) + " ("
                + d.optString("username") + ")";
        final String state = d.optString("state");
        final AlertDialog.Builder dlg = new AlertDialog.Builder(dialogContext())
                .setTitle(who)
                .setNegativeButton("Close", null);
        if (state.isEmpty()) {
            dlg.setMessage("Mark this device as lost or stolen?");
            dlg.setPositiveButton("Mark compromised", (x, w) -> confirm(
                    "Mark " + who + " as COMPROMISED?\n\n"
                            + "• " + d.optString("username")
                            + " loses all channels now\n"
                            + "• the device wipes ATAK (maps included) as"
                            + " soon as it is online\n"
                            + "• then the user is disabled and their"
                            + " certificates revoked – on all their"
                            + " devices",
                    () -> flag(d)));
        } else if ("flagged".equals(state)) {
            dlg.setMessage("Waiting for the device to wipe. Undo the mark?"
                    + " The user gets their channels back.");
            dlg.setPositiveButton("Unmark", (x, w) -> confirm(
                    "Unmark " + who + "? No wipe will happen.",
                    () -> simple("devices.unflag", uid, "Unmarked")));
        } else {
            dlg.setMessage("Wiped. " + d.optString("outcome")
                    + "\n\nThe user stays disabled without channels.");
            dlg.setPositiveButton("Remove from list",
                    (x, w) -> simple("devices.forget", uid, "Removed"));
        }
        dlg.show();
    }

    private void flag(JSONObject d) {
        final JSONObject p = new JSONObject();
        put(p, "uid", d.optString("uid"));
        put(p, "callsign", d.optString("callsign"));
        call("devices.flag", p, "Marking …", r -> {
            toast("Marked compromised");
            refresh();
        });
    }

    private void simple(String op, String uid, String done) {
        final JSONObject p = new JSONObject();
        put(p, "uid", uid);
        call(op, p, "Working …", r -> {
            toast(done);
            refresh();
        });
    }
}
