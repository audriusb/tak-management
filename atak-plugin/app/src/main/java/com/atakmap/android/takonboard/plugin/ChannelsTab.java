package com.atakmap.android.takonboard.plugin;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Typeface;
import android.text.InputType;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Admin page "Channels": the managed TAK groups (server's prefix only), their
 * members, creating and deleting them. Through the TAK Onboard server
 * plugin, which changes them in Keycloak (and from there the directory).
 *
 * TAK reads a user's groups when the device connects: membership changes
 * reach a device on its next reconnect.
 */
final class ChannelsTab extends AdminPage {

    private LinearLayout list;
    /** Every directory username (from the last list answer). */
    private final List<String> users = new ArrayList<>();

    ChannelsTab(LinearLayout page) {
        super(page);
        build();
    }

    @Override
    void onAdminChanged() {
        list.removeAllViews();
        users.clear();
    }

    @Override
    void onShown() {
        refresh();
    }

    private void build() {
        final Context c = page.getContext();
        final LinearLayout bar = new LinearLayout(c);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        final Button reload = new Button(c);
        reload.setText("Refresh");
        reload.setOnClickListener(v -> refresh());
        final Button create = new Button(c);
        create.setText("New channel");
        create.setOnClickListener(v -> createDialog());
        bar.addView(reload, weight());
        bar.addView(create, weight());
        page.addView(bar);
        page.addView(status);
        final ScrollView scroll = new ScrollView(c);
        list = new LinearLayout(c);
        list.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(list);
        page.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
    }

    private void refresh() {
        call("channels.list", new JSONObject(), "Loading channels …", r -> {
            prefix = r.optString("prefix", "");
            users.clear();
            users.addAll(strings(r.optJSONArray("users")));
            list.removeAllViews();
            final JSONArray cs = r.optJSONArray("channels");
            for (int i = 0; cs != null && i < cs.length(); i++)
                list.addView(row(cs.optJSONObject(i)));
            status.setText((cs == null ? 0 : cs.length()) + " channels");
        });
    }

    private View row(JSONObject ch) {
        final Context c = page.getContext();
        final LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(4), dp(8), dp(4), dp(8));
        final JSONArray members = ch.optJSONArray("members");
        final int n = members == null ? 0 : members.length();
        final TextView a = new TextView(c);
        a.setText(ch.optString("name") + (ch.optBoolean("admin")
                ? "  ·  admin" : ""));
        a.setTypeface(null, Typeface.BOLD);
        row.addView(a);
        final TextView b = new TextView(c);
        b.setText(n == 0 ? "no members" : n + " members: "
                + joinNames(members));
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        row.addView(b);
        row.setOnClickListener(v -> actions(ch));
        return row;
    }

    private void actions(JSONObject ch) {
        final String name = ch.optString("name");
        final AlertDialog.Builder dlg = new AlertDialog.Builder(dialogContext())
                .setTitle(name)
                .setNegativeButton("Close", null)
                .setPositiveButton("Members", (d, w) -> membersDialog(ch));
        if (!ch.optBoolean("admin"))
            dlg.setNeutralButton("Delete", (d, w) -> confirm("Delete channel "
                    + name + "? All members lose it, and missions or"
                    + " profiles shared only with it become unreachable.",
                    () -> {
                        final JSONObject p = new JSONObject();
                        put(p, "name", name);
                        call("channels.delete", p, "Deleting …", r -> {
                            toast("Channel " + name + " deleted");
                            refresh();
                        });
                    }));
        dlg.show();
    }

    private void membersDialog(JSONObject ch) {
        final String name = ch.optString("name");
        chooseGroups("Members of " + name, users,
                strings(ch.optJSONArray("members")), chosen -> {
                    final JSONObject p = new JSONObject();
                    put(p, "name", name);
                    put(p, "members", chosen);
                    call("channels.setMembers", p, "Saving members …", r -> {
                        toast("Members of " + name + " saved");
                        refresh();
                    });
                });
    }

    /**
     * Channel name prefix the server adds (its groupPrefix setting), from
     * the last list; empty with servers that do not report it.
     */
    private String prefix = "";

    private void createDialog() {
        final Context c = dialogContext();
        final LinearLayout form = new LinearLayout(c);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(16), dp(8), dp(16), 0);
        final TextView hint = new TextView(c);
        hint.setText(prefix.isEmpty() ? "The server adds its channel prefix"
                : "Saved as " + prefix + "<name>");
        form.addView(hint);
        final EditText name = field(form, "Name (a-z, 0-9, _ -)",
                InputType.TYPE_CLASS_TEXT
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        new AlertDialog.Builder(c)
                .setTitle("New channel")
                .setView(form)
                .setPositiveButton("Create", (d, w) -> {
                    final JSONObject p = new JSONObject();
                    put(p, "name", name.getText().toString().trim());
                    call("channels.create", p, "Creating …", r -> {
                        toast("Channel " + r.optString("name") + " created");
                        refresh();
                    });
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** "a, b, c" (first 8, then "…"). */
    private static String joinNames(JSONArray a) {
        final StringBuilder b = new StringBuilder();
        for (int i = 0; i < a.length() && i < 8; i++)
            b.append(i == 0 ? "" : ", ").append(a.optString(i));
        if (a.length() > 8)
            b.append(", …");
        return b.toString();
    }
}
