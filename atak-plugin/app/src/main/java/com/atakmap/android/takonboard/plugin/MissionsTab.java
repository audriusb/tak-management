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
 * Admin page "Missions": TAK data-sync missions, managed through the TAK
 * Onboard server plugin (which calls TAK's mission API as server admin).
 *
 * Two views in one page: the mission list, and one mission (groups,
 * subscribers and their roles, contents). Built in code like UsersTab.
 */
final class MissionsTab extends AdminPage {

    /** Roles as TAK names them, and how we show them. */
    private static final String[] ROLES = { "MISSION_READONLY_SUBSCRIBER",
            "MISSION_SUBSCRIBER", "MISSION_OWNER" };
    private static final String[] ROLE_LABELS = { "Read only", "Subscriber",
            "Owner" };

    private Button back, create;
    private LinearLayout list;

    /** Groups that can be assigned (from the last list answer). */
    private final List<String> groups = new ArrayList<>();
    /** Mission shown in detail, or null for the list. */
    private String current;

    MissionsTab(LinearLayout page) {
        super(page);
        build();
    }

    @Override
    void onAdminChanged() {
        current = null;
        list.removeAllViews();
        groups.clear();
    }

    @Override
    void onShown() {
        if (current == null)
            refresh();
        else
            open(current);
    }

    // ------------------------------------------------------------------ UI

    private void build() {
        final Context c = page.getContext();
        final LinearLayout bar = new LinearLayout(c);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        back = new Button(c);
        back.setText("◀ Missions");
        back.setOnClickListener(v -> {
            current = null;
            refresh();
        });
        final Button reload = new Button(c);
        reload.setText("Refresh");
        reload.setOnClickListener(v -> onShown());
        create = new Button(c);
        create.setText("New mission");
        create.setOnClickListener(v -> createDialog());
        bar.addView(back, weight());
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
        showListMode();
    }

    private void showListMode() {
        back.setVisibility(View.GONE);
        create.setVisibility(View.VISIBLE);
    }

    private void showMissionMode() {
        back.setVisibility(View.VISIBLE);
        create.setVisibility(View.GONE);
    }

    // ---------------------------------------------------------------- list

    private void refresh() {
        showListMode();
        call("missions.list", new JSONObject(), "Loading missions …", r -> {
            groups.clear();
            groups.addAll(strings(r.optJSONArray("groups")));
            final JSONArray ms = r.optJSONArray("missions");
            list.removeAllViews();
            for (int i = 0; ms != null && i < ms.length(); i++)
                list.addView(missionRow(ms.optJSONObject(i)));
            status.setText((ms == null ? 0 : ms.length()) + " missions");
        });
    }

    private View missionRow(JSONObject m) {
        final String name = m.optString("name");
        final String desc = m.optString("description");
        return twoLines(name + (m.optBoolean("passwordProtected")
                        ? "  ·  password" : ""),
                join(m.optJSONArray("groups")) + "  ·  "
                        + m.optInt("files") + " files, "
                        + m.optInt("items") + " items"
                        + (desc.isEmpty() ? "" : "\n" + desc),
                v -> open(name));
    }

    private void createDialog() {
        if (groups.isEmpty()) {
            toast("Load the mission list first (Refresh)");
            return;
        }
        final Context c = dialogContext();
        final LinearLayout form = new LinearLayout(c);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(16), dp(8), dp(16), 0);
        final EditText name = field(form, "Name",
                InputType.TYPE_CLASS_TEXT
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        final EditText desc = field(form, "Description (optional)",
                InputType.TYPE_CLASS_TEXT
                        | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        new AlertDialog.Builder(c)
                .setTitle("New mission")
                .setView(form)
                .setPositiveButton("Next: channels", (d, w) -> {
                    final String n = name.getText().toString().trim();
                    chooseGroups("Channels of " + n, groups,
                            new ArrayList<>(), chosen -> {
                                final JSONObject p = new JSONObject();
                                put(p, "name", n);
                                put(p, "description",
                                        desc.getText().toString().trim());
                                put(p, "groups", chosen);
                                call("missions.create", p, "Creating " + n
                                        + " …", r -> {
                                            toast("Mission " + n
                                                    + " created");
                                            open(n);
                                        });
                            });
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // ------------------------------------------------------------- mission

    private void open(String name) {
        current = name;
        showMissionMode();
        final JSONObject p = new JSONObject();
        put(p, "name", name);
        call("missions.get", p, "Loading " + name + " …", r -> render(r));
    }

    private void render(JSONObject m) {
        final String name = m.optString("name");
        groups.clear();
        groups.addAll(strings(m.optJSONArray("allGroups")));
        list.removeAllViews();

        final TextView title = new TextView(page.getContext());
        title.setText(name);
        title.setTypeface(null, Typeface.BOLD);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        list.addView(title);
        if (!m.optString("description").isEmpty())
            list.addView(text(m.optString("description")));

        // Groups + delete
        final List<String> have = strings(m.optJSONArray("groups"));
        list.addView(twoLines("Channels", join(m.optJSONArray("groups"))
                + "  (tap to change)", v -> chooseGroups("Channels of " + name,
                        groups, have, chosen -> {
                            final JSONObject p = new JSONObject();
                            put(p, "name", name);
                            put(p, "groups", chosen);
                            call("missions.setGroups", p, "Saving channels …",
                                    r -> open(name));
                        })));
        final Button delete = new Button(page.getContext());
        delete.setText("Delete mission");
        delete.setOnClickListener(v -> confirm("Delete mission " + name
                + "? Its contents stay on the server, the mission is gone"
                + " for all subscribers.", () -> {
                    final JSONObject p = new JSONObject();
                    put(p, "name", name);
                    call("missions.delete", p, "Deleting …", r -> {
                        toast("Mission " + name + " deleted");
                        current = null;
                        refresh();
                    });
                }));
        list.addView(delete);

        // Subscribers
        final JSONArray subs = m.optJSONArray("subscribers");
        list.addView(header("Subscribers (" + (subs == null ? 0
                : subs.length()) + ") – tap to change role"));
        for (int i = 0; subs != null && i < subs.length(); i++) {
            final JSONObject s = subs.optJSONObject(i);
            list.addView(twoLines(s.optString("username", "?"),
                    roleLabel(s.optString("role")) + "  ·  "
                            + s.optString("clientUid"),
                    v -> roleDialog(name, s)));
        }

        // Contents
        final JSONArray cs = m.optJSONArray("contents");
        list.addView(header("Contents (" + (cs == null ? 0 : cs.length())
                + ") – tap to remove"));
        for (int i = 0; cs != null && i < cs.length(); i++) {
            final JSONObject c = cs.optJSONObject(i);
            final boolean file = "file".equals(c.optString("kind"));
            final String detail = file
                    ? "file  ·  " + size(c.optLong("size")) + "  ·  by "
                            + c.optString("by")
                    : "map item  ·  " + c.optString("type");
            list.addView(twoLines(c.optString("label"), detail,
                    v -> confirm("Remove " + c.optString("label")
                            + " from " + name + "?", () -> {
                                final JSONObject p = new JSONObject();
                                put(p, "name", name);
                                put(p, "kind", c.optString("kind"));
                                put(p, "key", c.optString("key"));
                                call("missions.removeContent", p,
                                        "Removing …", r -> open(name));
                            })));
        }
    }

    private void roleDialog(String mission, JSONObject sub) {
        final String uid = sub.optString("clientUid");
        int cur = -1;
        for (int i = 0; i < ROLES.length; i++)
            if (ROLES[i].equals(sub.optString("role")))
                cur = i;
        new AlertDialog.Builder(dialogContext())
                .setTitle("Role of " + sub.optString("username", uid))
                .setSingleChoiceItems(ROLE_LABELS, cur, (d, which) -> {
                    d.dismiss();
                    final JSONObject p = new JSONObject();
                    put(p, "name", mission);
                    put(p, "clientUid", uid);
                    put(p, "role", ROLES[which]);
                    call("missions.setRole", p, "Saving role …",
                            r -> open(mission));
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // ------------------------------------------------------------- helpers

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
        return String.format(java.util.Locale.ROOT, "%.1f MB",
                b / 1048576.0);
    }

    private TextView header(String s) {
        final TextView t = text(s);
        t.setTypeface(null, Typeface.BOLD);
        t.setPadding(0, dp(16), 0, dp(4));
        return t;
    }

    private TextView text(String s) {
        final TextView t = new TextView(page.getContext());
        t.setText(s);
        return t;
    }

    /** Bold first line, small second line, whole row clickable. */
    private View twoLines(String first, String second,
            View.OnClickListener click) {
        final Context c = page.getContext();
        final LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(4), dp(8), dp(4), dp(8));
        final TextView a = new TextView(c);
        a.setText(first);
        a.setTypeface(null, Typeface.BOLD);
        row.addView(a);
        final TextView b = new TextView(c);
        b.setText(second);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        row.addView(b);
        if (click != null)
            row.setOnClickListener(click);
        return row;
    }
}
