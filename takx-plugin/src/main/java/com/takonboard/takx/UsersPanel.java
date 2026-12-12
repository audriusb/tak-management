package com.takonboard.takx;

import org.json.JSONArray;
import org.json.JSONObject;

import java.awt.Color;
import java.awt.GridLayout;
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JTextField;

/** Admin tab "Users" (same operations as the Android UsersTab). */
final class UsersPanel extends AdminPanel {

    private static final Color RED = new Color(0xc62828);
    /** Channels that can be assigned (from the last list answer). */
    private final List<String> groups = new ArrayList<>();

    UsersPanel() {
        button("Refresh", this::refresh);
        button("New user", this::createDialog);
    }

    @Override
    void onAdminChanged() {
        groups.clear();
        clearRows();
    }

    @Override
    void onShown() {
        refresh();
    }

    private void refresh() {
        call("users.list", new JSONObject(), "Loading users …", r -> {
            groups.clear();
            groups.addAll(strings(r.optJSONArray("groups")));
            final JSONArray us = r.optJSONArray("users");
            clearRows();
            for (int i = 0; us != null && i < us.length(); i++) {
                final JSONObject u = us.optJSONObject(i);
                final boolean enabled = u.optBoolean("enabled", true);
                final String full = (u.optString("firstName") + " "
                        + u.optString("lastName")).trim();
                row(u.optString("username")
                        + (full.isEmpty() ? "" : "  ·  " + full)
                        + (enabled ? "" : "  ·  DISABLED"),
                        join(u.optJSONArray("groups")),
                        enabled ? null : RED, () -> actions(u));
            }
            doneRows();
            info((us == null ? 0 : us.length()) + " users");
        });
    }

    private void actions(JSONObject u) {
        final String username = u.optString("username");
        final boolean enabled = u.optBoolean("enabled", true);
        final int a = choose(username, "Choose an action for " + username,
                enabled ? "Disable" : "Enable", "Reset password",
                "Channels …", "Close");
        if (a == 0)
            setEnabled(username, !enabled, u.optJSONArray("wipedDevices"));
        else if (a == 1) {
            if (confirm("Reset the password of " + username + "?"))
                resetPassword(username);
        } else if (a == 2)
            channels(u);
    }

    private void setEnabled(String username, boolean enable, JSONArray wiped) {
        final String q;
        if (enable && wiped != null && wiped.length() > 0)
            // Re-enabling does not clear wiped devices: they keep wiping
            // themselves on every connect until removed in Devices.
            q = username + " has " + wiped.length() + " wiped device(s): "
                    + join(wiped) + ".\n\nThey will wipe again whenever they"
                    + " connect, until you remove them in Devices.\n\n"
                    + "Enable " + username + " anyway?";
        else if (!enable)
            q = "Disable " + username + "? Their devices are cut off the"
                    + " tailnet now and they can no longer log in."
                    + " Certificates stay.";
        else
            q = null;
        if (q != null && !confirm(q))
            return;
        final JSONObject p = new JSONObject();
        p.put("username", username);
        p.put("enabled", enable);
        call("users.setEnabled", p, (enable ? "Enabling " : "Disabling ")
                + username + " …", r -> {
                    info(username + (enable ? " enabled"
                            : " disabled, " + r.optInt("nodesExpired")
                                    + " device(s) cut off the tailnet"));
                    refresh();
                });
    }

    private void resetPassword(String username) {
        final JSONObject p = new JSONObject();
        p.put("username", username);
        call("users.resetPassword", p, "Resetting password …",
                r -> showPassword(username, r.optString("password")));
    }

    private void channels(JSONObject u) {
        final String username = u.optString("username");
        final JSONArray want = chooseMany("Channels of " + username, groups,
                strings(u.optJSONArray("groups")));
        if (want == null)
            return;
        final JSONObject p = new JSONObject();
        p.put("username", username);
        p.put("groups", want);
        call("users.setGroups", p, "Saving channels …", r -> {
            info("Channels of " + username + " saved");
            refresh();
        });
    }

    private void createDialog() {
        if (groups.isEmpty()) {
            info("Load the user list first (Refresh)");
            return;
        }
        final JTextField username = new JTextField(18);
        final JTextField first = new JTextField(18);
        final JTextField last = new JTextField(18);
        final JTextField email = new JTextField(18);
        final JPanel form = new JPanel(new GridLayout(0, 2, 6, 4));
        form.add(new JLabel("Username (a-z, 0-9, . _ -)"));
        form.add(username);
        form.add(new JLabel("First name"));
        form.add(first);
        form.add(new JLabel("Last name"));
        form.add(last);
        form.add(new JLabel("E-mail (optional)"));
        form.add(email);
        if (JOptionPane.showConfirmDialog(this, form, "New user",
                JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION)
            return;
        final String name = username.getText().trim()
                .toLowerCase(Locale.ROOT);
        final JSONArray chosen = chooseMany("Channels of " + name, groups,
                new ArrayList<>());
        if (chosen == null)
            return;
        if (chosen.length() == 0) {
            info("Choose at least one channel");
            return;
        }
        final JSONObject p = new JSONObject();
        p.put("username", name);
        p.put("firstName", first.getText().trim());
        p.put("lastName", last.getText().trim());
        p.put("email", email.getText().trim());
        p.put("groups", chosen);
        call("users.create", p, "Creating " + name + " …", r -> {
            showPassword(name, r.optString("password"));
            refresh();
        });
    }

    /** The one time a generated password is visible. */
    private void showPassword(String username, String password) {
        final JTextField f = new JTextField(password, 24);
        f.setEditable(false);
        f.setFont(new java.awt.Font(java.awt.Font.MONOSPACED,
                java.awt.Font.BOLD, 18));
        final Object[] msg = { "Shown only now. Give it to the user.", f };
        final int a = JOptionPane.showOptionDialog(this, msg,
                "Password of " + username, JOptionPane.DEFAULT_OPTION,
                JOptionPane.PLAIN_MESSAGE, null,
                new String[] { "Copy", "Close" }, "Copy");
        if (a == 0) {
            Toolkit.getDefaultToolkit().getSystemClipboard()
                    .setContents(new StringSelection(password), null);
            info("Password copied");
        }
    }
}
