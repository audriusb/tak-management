package com.takonboard.takx;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

import javax.swing.JOptionPane;

/**
 * Admin tab "Channels": the managed TAK groups (server's prefix), members,
 * create and delete (same as the Android ChannelsTab).
 */
final class ChannelsPanel extends AdminPanel {

    private final List<String> users = new ArrayList<>();

    ChannelsPanel() {
        button("Refresh", this::refresh);
        button("New channel", this::create);
    }

    @Override
    void onAdminChanged() {
        users.clear();
        clearRows();
    }

    @Override
    void onShown() {
        refresh();
    }

    private void refresh() {
        call("channels.list", new JSONObject(), "Loading channels …", r -> {
            prefix = r.optString("prefix", "");
            users.clear();
            users.addAll(strings(r.optJSONArray("users")));
            clearRows();
            final JSONArray cs = r.optJSONArray("channels");
            for (int i = 0; cs != null && i < cs.length(); i++) {
                final JSONObject ch = cs.optJSONObject(i);
                final JSONArray m = ch.optJSONArray("members");
                final int n = m == null ? 0 : m.length();
                row(ch.optString("name") + (ch.optBoolean("admin")
                        ? "  ·  admin" : ""),
                        n == 0 ? "no members" : n + " members: " + names(m),
                        null, () -> actions(ch));
            }
            doneRows();
            info((cs == null ? 0 : cs.length()) + " channels");
        });
    }

    private void actions(JSONObject ch) {
        final String name = ch.optString("name");
        final boolean admin = ch.optBoolean("admin");
        final int a = admin
                ? choose(name, "Admin channel " + name, "Members", "Close")
                : choose(name, "Channel " + name, "Members", "Delete",
                        "Close");
        if (a == 0)
            members(ch);
        else if (a == 1 && !admin && confirm("Delete channel " + name
                + "? All members lose it, and missions or profiles shared"
                + " only with it become unreachable.")) {
            final JSONObject p = new JSONObject();
            p.put("name", name);
            call("channels.delete", p, "Deleting …", r -> {
                info("Channel " + name + " deleted");
                refresh();
            });
        }
    }

    private void members(JSONObject ch) {
        final String name = ch.optString("name");
        final JSONArray chosen = chooseMany("Members of " + name, users,
                strings(ch.optJSONArray("members")));
        if (chosen == null)
            return;
        final JSONObject p = new JSONObject();
        p.put("name", name);
        p.put("members", chosen);
        call("channels.setMembers", p, "Saving members …", r -> {
            info("Members of " + name + " saved");
            refresh();
        });
    }

    /**
     * Channel name prefix the server adds (its groupPrefix setting), from
     * the last list; empty with servers that do not report it.
     */
    private String prefix = "";

    private void create() {
        final String name = JOptionPane.showInputDialog(this,
                "Name (a-z, 0-9, _ -), " + (prefix.isEmpty()
                        ? "the server adds its channel prefix"
                        : "saved as " + prefix + "<name>"), "New channel",
                JOptionPane.PLAIN_MESSAGE);
        if (name == null || name.isBlank())
            return;
        final JSONObject p = new JSONObject();
        p.put("name", name.trim());
        call("channels.create", p, "Creating …", r -> {
            info("Channel " + r.optString("name") + " created");
            refresh();
        });
    }

    /** "a, b, c" (first 8, then "…"). */
    private static String names(JSONArray a) {
        final StringBuilder b = new StringBuilder();
        for (int i = 0; i < a.length() && i < 8; i++)
            b.append(i == 0 ? "" : ", ").append(a.optString(i));
        if (a.length() > 8)
            b.append(", …");
        return b.toString();
    }
}
