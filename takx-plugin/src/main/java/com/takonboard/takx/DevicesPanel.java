package com.takonboard.takx;

import org.json.JSONArray;
import org.json.JSONObject;

import java.awt.BorderLayout;
import java.awt.Color;
import java.util.Locale;

import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JTextField;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;

/**
 * Admin tab "Devices": online and recently seen devices, mark one as
 * compromised (remote wipe), unmark, remove a wiped one from the list.
 * Same as the Android DevicesTab, incl. the client-side username filter.
 */
final class DevicesPanel extends AdminPanel {

    private static final Color RED = new Color(0xe53935);
    private final JTextField filter = new JTextField(14);
    private JSONArray devices = new JSONArray();

    DevicesPanel() {
        button("Refresh", this::refresh);
        final JPanel f = new JPanel(new BorderLayout(4, 0));
        f.add(new JLabel("Filter by username"), BorderLayout.WEST);
        f.add(filter, BorderLayout.CENTER);
        bar.add(f);
        filter.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent e) {
                render();
            }

            @Override
            public void removeUpdate(DocumentEvent e) {
                render();
            }

            @Override
            public void changedUpdate(DocumentEvent e) {
                render();
            }
        });
    }

    @Override
    void onAdminChanged() {
        devices = new JSONArray();
        clearRows();
    }

    @Override
    void onShown() {
        refresh();
    }

    private void refresh() {
        call("devices.list", new JSONObject(), "Loading devices …", r -> {
            final JSONArray ds = r.optJSONArray("devices");
            devices = ds == null ? new JSONArray() : ds;
            render();
        });
    }

    private void render() {
        final String f = filter.getText().trim().toLowerCase(Locale.ROOT);
        clearRows();
        int shown = 0;
        for (int i = 0; i < devices.length(); i++) {
            final JSONObject d = devices.optJSONObject(i);
            if (d == null || !d.optString("username")
                    .toLowerCase(Locale.ROOT).contains(f))
                continue;
            final String state = d.optString("state");
            final String callsign = d.optString("callsign");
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
            row((callsign.isEmpty() ? d.optString("uid") : callsign)
                    + "  ·  " + d.optString("username"), line,
                    state.isEmpty() ? null : RED, () -> actions(d));
            shown++;
        }
        doneRows();
        info(f.isEmpty() ? devices.length() + " devices"
                : shown + " of " + devices.length() + " devices");
    }

    private void actions(JSONObject d) {
        final String uid = d.optString("uid");
        final String who = d.optString("callsign", uid) + " ("
                + d.optString("username") + ")";
        final String state = d.optString("state");
        if (state.isEmpty()) {
            if (choose(who, "Mark this device as lost or stolen?",
                    "Mark compromised", "Close") != 0)
                return;
            if (!confirm("Mark " + who + " as COMPROMISED?\n\n"
                    + "• " + d.optString("username")
                    + " loses all channels now\n"
                    + "• the device wipes its TAK data (maps stay) as soon"
                    + " as it is online\n"
                    + "• then the user is disabled and their certificates"
                    + " revoked – on all their devices"))
                return;
            final JSONObject p = new JSONObject();
            p.put("uid", uid);
            p.put("callsign", d.optString("callsign"));
            call("devices.flag", p, "Marking …", r -> {
                info("Marked compromised");
                refresh();
            });
        } else if ("flagged".equals(state)) {
            if (choose(who, "Waiting for the device to wipe. Undo the mark?"
                    + " The user gets their channels back.", "Unmark",
                    "Close") == 0 && confirm("Unmark " + who
                            + "? No wipe will happen."))
                simple("devices.unflag", uid, "Unmarked");
        } else if (choose(who, "Wiped. " + d.optString("outcome")
                + "\n\nThe user stays disabled without channels.",
                "Remove from list", "Close") == 0) {
            simple("devices.forget", uid, "Removed");
        }
    }

    private void simple(String op, String uid, String done) {
        final JSONObject p = new JSONObject();
        p.put("uid", uid);
        call(op, p, "Working …", r -> {
            info(done);
            refresh();
        });
    }
}
