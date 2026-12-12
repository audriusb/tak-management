package com.takonboard.takx;

import org.json.JSONArray;
import org.json.JSONObject;

import java.awt.GridLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JTextField;

/**
 * Admin tab "Missions": list, create, and per mission: channels, delete,
 * subscriber roles, contents (same as the Android MissionsTab).
 */
final class MissionsPanel extends AdminPanel {

    private static final String[] ROLES = { "MISSION_READONLY_SUBSCRIBER",
            "MISSION_SUBSCRIBER", "MISSION_OWNER" };
    private static final String[] ROLE_LABELS = { "Read only", "Subscriber",
            "Owner" };

    private final List<String> groups = new ArrayList<>();
    /** Mission shown in detail, or null for the list. */
    private String current;
    private final JButton back;
    private final JButton create;

    MissionsPanel() {
        back = button("◀ Missions", () -> {
            current = null;
            refresh();
        });
        button("Refresh", this::onShown);
        create = button("New mission", this::createDialog);
        back.setVisible(false);
    }

    @Override
    void onAdminChanged() {
        current = null;
        groups.clear();
        clearRows();
    }

    @Override
    void onShown() {
        if (current == null)
            refresh();
        else
            open(current);
    }

    private void listMode(boolean list) {
        back.setVisible(!list);
        create.setVisible(list);
    }

    private void refresh() {
        listMode(true);
        call("missions.list", new JSONObject(), "Loading missions …", r -> {
            groups.clear();
            groups.addAll(strings(r.optJSONArray("groups")));
            final JSONArray ms = r.optJSONArray("missions");
            clearRows();
            for (int i = 0; ms != null && i < ms.length(); i++) {
                final JSONObject m = ms.optJSONObject(i);
                final String name = m.optString("name");
                final String desc = m.optString("description");
                row(name + (m.optBoolean("passwordProtected")
                        ? "  ·  password" : ""),
                        join(m.optJSONArray("groups")) + "  ·  "
                                + m.optInt("files") + " files, "
                                + m.optInt("items") + " items"
                                + (desc.isEmpty() ? "" : "\n" + desc),
                        null, () -> open(name));
            }
            doneRows();
            info((ms == null ? 0 : ms.length()) + " missions");
        });
    }

    private void createDialog() {
        if (groups.isEmpty()) {
            info("Load the mission list first (Refresh)");
            return;
        }
        final JTextField name = new JTextField(20);
        final JTextField desc = new JTextField(20);
        final JPanel form = new JPanel(new GridLayout(0, 2, 6, 4));
        form.add(new JLabel("Name"));
        form.add(name);
        form.add(new JLabel("Description (optional)"));
        form.add(desc);
        if (JOptionPane.showConfirmDialog(this, form, "New mission",
                JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION)
            return;
        final String n = name.getText().trim();
        final JSONArray chosen = chooseMany("Channels of " + n, groups,
                new ArrayList<>());
        if (chosen == null)
            return;
        final JSONObject p = new JSONObject();
        p.put("name", n);
        p.put("description", desc.getText().trim());
        p.put("groups", chosen);
        call("missions.create", p, "Creating " + n + " …", r -> {
            info("Mission " + n + " created");
            open(n);
        });
    }

    private void open(String name) {
        current = name;
        listMode(false);
        final JSONObject p = new JSONObject();
        p.put("name", name);
        call("missions.get", p, "Loading " + name + " …", this::render);
    }

    private void render(JSONObject m) {
        final String name = m.optString("name");
        groups.clear();
        groups.addAll(strings(m.optJSONArray("allGroups")));
        clearRows();
        header(name + (m.optString("description").isEmpty() ? ""
                : " – " + m.optString("description")));

        final List<String> have = strings(m.optJSONArray("groups"));
        row("Channels", join(m.optJSONArray("groups"))
                + "  (click to change)", null, () -> {
                    final JSONArray chosen = chooseMany("Channels of " + name,
                            groups, have);
                    if (chosen == null)
                        return;
                    final JSONObject p = new JSONObject();
                    p.put("name", name);
                    p.put("groups", chosen);
                    call("missions.setGroups", p, "Saving channels …",
                            r -> open(name));
                });
        row("Delete mission", "Removes the mission for all subscribers",
                new java.awt.Color(0xc62828), () -> {
                    if (!confirm("Delete mission " + name + "? Its contents"
                            + " stay on the server, the mission is gone for"
                            + " all subscribers."))
                        return;
                    final JSONObject p = new JSONObject();
                    p.put("name", name);
                    call("missions.delete", p, "Deleting …", r -> {
                        info("Mission " + name + " deleted");
                        current = null;
                        refresh();
                    });
                });

        final JSONArray subs = m.optJSONArray("subscribers");
        header("Subscribers (" + (subs == null ? 0 : subs.length())
                + ") – click to change role");
        for (int i = 0; subs != null && i < subs.length(); i++) {
            final JSONObject s = subs.optJSONObject(i);
            row(s.optString("username", "?"), roleLabel(s.optString("role"))
                    + "  ·  " + s.optString("clientUid"), null,
                    () -> roleDialog(name, s));
        }

        final JSONArray cs = m.optJSONArray("contents");
        header("Contents (" + (cs == null ? 0 : cs.length())
                + ") – click to remove");
        for (int i = 0; cs != null && i < cs.length(); i++) {
            final JSONObject c = cs.optJSONObject(i);
            final boolean file = "file".equals(c.optString("kind"));
            row(c.optString("label"), file
                    ? "file  ·  " + size(c.optLong("size")) + "  ·  by "
                            + c.optString("by")
                    : "map item  ·  " + c.optString("type"), null, () -> {
                        if (!confirm("Remove " + c.optString("label")
                                + " from " + name + "?"))
                            return;
                        final JSONObject p = new JSONObject();
                        p.put("name", name);
                        p.put("kind", c.optString("kind"));
                        p.put("key", c.optString("key"));
                        call("missions.removeContent", p, "Removing …",
                                r -> open(name));
                    });
        }
        doneRows();
    }

    private void roleDialog(String mission, JSONObject sub) {
        final String uid = sub.optString("clientUid");
        final Object cur = roleLabel(sub.optString("role"));
        final Object pick = JOptionPane.showInputDialog(this,
                "Role of " + sub.optString("username", uid), "Role",
                JOptionPane.PLAIN_MESSAGE, null, ROLE_LABELS, cur);
        if (pick == null)
            return;
        for (int i = 0; i < ROLE_LABELS.length; i++)
            if (ROLE_LABELS[i].equals(pick)) {
                final JSONObject p = new JSONObject();
                p.put("name", mission);
                p.put("clientUid", uid);
                p.put("role", ROLES[i]);
                call("missions.setRole", p, "Saving role …",
                        r -> open(mission));
            }
    }

    private static String roleLabel(String role) {
        for (int i = 0; i < ROLES.length; i++)
            if (ROLES[i].equals(role))
                return ROLE_LABELS[i];
        return role;
    }

    private static String size(long b) {
        if (b < 1024)
            return b + " B";
        if (b < 1024 * 1024)
            return (b / 1024) + " kB";
        return String.format(Locale.ROOT, "%.1f MB", b / 1048576.0);
    }
}
