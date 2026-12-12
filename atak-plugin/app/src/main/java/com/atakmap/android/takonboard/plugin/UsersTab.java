package com.atakmap.android.takonboard.plugin;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Color;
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
 * Admin page "Users": directory users and their managed (prefixed) groups, managed
 * through the TAK Onboard server plugin (which does the Keycloak and
 * Headscale calls; this side never holds any server credentials).
 *
 * Views are built in code: the page is a handful of rows and dialogs, and
 * this keeps plugin-resource lookups out of ATAK-themed dialogs.
 *
 * Generated passwords are shown once, in a dialog with a copy button; they
 * are never logged or stored here.
 */
final class UsersTab extends AdminPage {

    private LinearLayout list;

    /** Last users.list answer: for dialogs (groups to offer). */
    private final List<String> groups = new ArrayList<>();

    UsersTab(LinearLayout page) {
        super(page);
        build();
    }

    @Override
    void onAdminChanged() {
        list.removeAllViews();
        groups.clear();
    }

    @Override
    void onShown() {
        refresh();
    }

    // ------------------------------------------------------------------ UI

    private void build() {
        final Context c = page.getContext();
        final LinearLayout bar = new LinearLayout(c);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        final Button refresh = new Button(c);
        refresh.setText("Refresh");
        refresh.setOnClickListener(v -> refresh());
        final Button create = new Button(c);
        create.setText("New user");
        create.setOnClickListener(v -> createDialog());
        bar.addView(refresh, weight());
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
        call("users.list", new JSONObject(), "Loading users …", r -> {
            groups.clear();
            final JSONArray gs = r.optJSONArray("groups");
            for (int i = 0; gs != null && i < gs.length(); i++)
                groups.add(gs.optString(i));
            final JSONArray us = r.optJSONArray("users");
            list.removeAllViews();
            for (int i = 0; us != null && i < us.length(); i++)
                list.addView(row(us.optJSONObject(i)));
            status.setText((us == null ? 0 : us.length()) + " users");
        });
    }

    /** One user: name line + groups line; tap for actions. */
    private View row(JSONObject u) {
        final Context c = page.getContext();
        final LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(4), dp(8), dp(4), dp(8));

        final boolean enabled = u.optBoolean("enabled", true);
        final TextView name = new TextView(c);
        final String full = (u.optString("firstName") + " "
                + u.optString("lastName")).trim();
        name.setText(u.optString("username")
                + (full.isEmpty() ? "" : "  ·  " + full)
                + (enabled ? "" : "  ·  DISABLED"));
        name.setTypeface(null, Typeface.BOLD);
        if (!enabled)
            name.setTextColor(Color.parseColor("#c62828"));
        row.addView(name);

        final TextView gs = new TextView(c);
        gs.setText(join(u.optJSONArray("groups")));
        gs.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        row.addView(gs);

        row.setOnClickListener(v -> actionsDialog(u));
        return row;
    }

    private void actionsDialog(JSONObject u) {
        final String username = u.optString("username");
        final boolean enabled = u.optBoolean("enabled", true);
        final String[] actions = {
                enabled ? "Disable (cuts tailnet access now)" : "Enable",
                "Reset password",
                "Channels …" };
        new AlertDialog.Builder(dialogContext())
                .setTitle(username)
                .setItems(actions, (d, which) -> {
                    if (which == 0)
                        setEnabled(username, !enabled,
                                u.optJSONArray("wipedDevices"));
                    else if (which == 1)
                        confirm("Reset the password of " + username + "?",
                                () -> resetPassword(username));
                    else
                        groupsDialog(u);
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private void setEnabled(String username, boolean enable,
            JSONArray wiped) {
        final Runnable go = () -> {
            final JSONObject p = new JSONObject();
            put(p, "username", username);
            put(p, "enabled", enable);
            call("users.setEnabled", p, (enable ? "Enabling " : "Disabling ")
                    + username + " …", r -> {
                        toast(username + (enable ? " enabled"
                                : " disabled, " + r.optInt("nodesExpired")
                                        + " device(s) cut off the tailnet"));
                        refresh();
                    });
        };
        if (enable && wiped != null && wiped.length() > 0)
            // Re-enabling does not clear wiped devices: they keep wiping
            // themselves on every connect until removed in Devices.
            confirm(username + " has " + wiped.length() + " wiped device(s): "
                    + join(wiped) + ".\n\nThey will wipe again whenever they"
                    + " connect, until you remove them in Devices.\n\n"
                    + "Enable " + username + " anyway?", go);
        else if (enable)
            go.run();
        else
            confirm("Disable " + username + "? Their devices are cut off the"
                    + " tailnet now and they can no longer log in."
                    + " Certificates stay.", go);
    }

    private void resetPassword(String username) {
        final JSONObject p = new JSONObject();
        put(p, "username", username);
        call("users.resetPassword", p, "Resetting password …",
                r -> showPassword(username, r.optString("password")));
    }

    private void groupsDialog(JSONObject u) {
        final String username = u.optString("username");
        chooseGroups("Channels of " + username, groups,
                strings(u.optJSONArray("groups")), want -> {
                    final JSONObject p = new JSONObject();
                    put(p, "username", username);
                    put(p, "groups", want);
                    call("users.setGroups", p, "Saving channels …", r -> {
                        toast("Channels of " + username + " saved");
                        refresh();
                    });
                });
    }

    private void createDialog() {
        if (groups.isEmpty()) {
            toast("Load the user list first (Refresh)");
            return;
        }
        final Context c = dialogContext();
        final LinearLayout form = new LinearLayout(c);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(16), dp(8), dp(16), 0);
        final EditText username = field(form, "Username (a-z, 0-9, . _ -)",
                InputType.TYPE_CLASS_TEXT
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        final EditText first = field(form, "First name",
                InputType.TYPE_CLASS_TEXT
                        | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        final EditText last = field(form, "Last name",
                InputType.TYPE_CLASS_TEXT
                        | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        final EditText email = field(form, "E-mail (optional)",
                InputType.TYPE_CLASS_TEXT
                        | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        new AlertDialog.Builder(c)
                .setTitle("New user")
                .setView(form)
                // Second step: groups (several allowed), as for missions.
                .setPositiveButton("Next: channels", (d, w) -> {
                    final String name = username.getText().toString().trim()
                            .toLowerCase();
                    chooseGroups("Channels of " + name, groups,
                            new ArrayList<>(), chosen -> {
                                if (chosen.length() == 0) {
                                    toast("Choose at least one channel");
                                    return;
                                }
                                final JSONObject p = new JSONObject();
                                put(p, "username", name);
                                put(p, "firstName",
                                        first.getText().toString().trim());
                                put(p, "lastName",
                                        last.getText().toString().trim());
                                put(p, "email",
                                        email.getText().toString().trim());
                                put(p, "groups", chosen);
                                call("users.create", p, "Creating " + name
                                        + " …", r -> {
                                            showPassword(name,
                                                    r.optString("password"));
                                            refresh();
                                        });
                            });
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** The one time a generated password is visible. */
    private void showPassword(String username, String password) {
        final Context c = dialogContext();
        final TextView tv = new TextView(c);
        tv.setText(password);
        tv.setTextIsSelectable(true);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        tv.setPadding(dp(24), dp(16), dp(24), dp(8));
        new AlertDialog.Builder(c)
                .setTitle("Password of " + username)
                .setMessage("Shown only now. Give it to the user.")
                .setView(tv)
                .setPositiveButton("Copy", (d, w) -> {
                    final ClipboardManager cm = (ClipboardManager) c
                            .getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null)
                        cm.setPrimaryClip(ClipData.newPlainText("password",
                                password));
                    toast("Copied");
                })
                .setNegativeButton("Close", null)
                .setCancelable(false)
                .show();
    }
}
