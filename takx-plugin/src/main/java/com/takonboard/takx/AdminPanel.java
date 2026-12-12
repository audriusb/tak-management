package com.takonboard.takx;

import org.json.JSONArray;
import org.json.JSONObject;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.FlowLayout;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.SwingUtilities;

/**
 * Shared plumbing of the admin tabs (Swing counterpart of the Android
 * AdminPage): a toolbar, a status line, a scrolling list of clickable
 * rows, one background thread for server requests, and dialogs.
 */
abstract class AdminPanel extends JPanel {

    static final String TAG = "TakOnboard";

    /** Requests block (CoT out, REST poll): one at a time, here. */
    final ExecutorService io = Executors.newSingleThreadExecutor(
            r -> new Thread(r, "takonboard-admin"));

    final JPanel bar = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
    final JLabel status = new JLabel(" ");
    /** Rows (vertical); subclasses fill it. */
    final Box list = Box.createVerticalBox();

    AdminClient admin;

    AdminPanel() {
        super(new BorderLayout());
        final JPanel top = new JPanel(new BorderLayout());
        top.add(bar, BorderLayout.NORTH);
        status.setBorder(BorderFactory.createEmptyBorder(2, 6, 2, 6));
        top.add(status, BorderLayout.SOUTH);
        add(top, BorderLayout.NORTH);
        final JPanel holder = new JPanel(new BorderLayout());
        holder.add(list, BorderLayout.NORTH); // rows stay at the top
        final JScrollPane scroll = new JScrollPane(holder);
        scroll.getVerticalScrollBar().setUnitIncrement(16);
        add(scroll, BorderLayout.CENTER);
    }

    /** New connection (or none): forget what was shown. Swing thread. */
    void setAdmin(AdminClient admin) {
        this.admin = admin;
        status.setText(admin == null ? "Not connected as admin" : " ");
        onAdminChanged();
    }

    abstract void onAdminChanged();

    /** Tab selected: load (again). */
    abstract void onShown();

    JButton button(String text, Runnable r) {
        final JButton b = new JButton(text);
        b.addActionListener(e -> r.run());
        bar.add(b);
        return b;
    }

    interface Ok {
        void on(JSONObject result);
    }

    /** One admin request off the Swing thread; ok() back on it. */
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
                r.put("ok", false);
                r.put("error", e.getMessage());
            }
            final JSONObject result = r;
            SwingUtilities.invokeLater(() -> {
                if (a != admin)
                    return; // connection changed meanwhile
                if (result.optBoolean("ok", false)) {
                    if (busy.equals(status.getText()))
                        status.setText(" ");
                    ok.on(result);
                } else {
                    status.setText("Error: " + result.optString("error"));
                }
            });
        });
    }

    /** Clear the list (Swing thread). */
    void clearRows() {
        list.removeAll();
        list.revalidate();
        list.repaint();
    }

    void doneRows() {
        list.revalidate();
        list.repaint();
    }

    /**
     * Bold first line, smaller second line (may contain \n); clickable if
     * click != null. Optional color for the first line.
     */
    JComponent row(String first, String second, Color color, Runnable click) {
        final JLabel l = new JLabel("<html><b>" + html(first) + "</b>"
                + (second == null || second.isEmpty() ? ""
                        : "<br><small>" + html(second).replace("\n", "<br>")
                                + "</small>")
                + "</html>");
        if (color != null)
            l.setForeground(color);
        l.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0,
                        new Color(0, 0, 0, 40)),
                BorderFactory.createEmptyBorder(6, 6, 6, 6)));
        l.setAlignmentX(Component.LEFT_ALIGNMENT);
        if (click != null) {
            l.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            l.addMouseListener(new MouseAdapter() {
                @Override
                public void mouseClicked(MouseEvent e) {
                    click.run();
                }
            });
        }
        list.add(l);
        return l;
    }

    JLabel header(String s) {
        final JLabel l = new JLabel("<html><b>" + html(s) + "</b></html>");
        l.setBorder(BorderFactory.createEmptyBorder(14, 6, 4, 6));
        l.setAlignmentX(Component.LEFT_ALIGNMENT);
        list.add(l);
        return l;
    }

    static String html(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;")
                .replace(">", "&gt;");
    }

    boolean confirm(String question) {
        return JOptionPane.showConfirmDialog(this, question, "TAK Onboard",
                JOptionPane.YES_NO_OPTION,
                JOptionPane.QUESTION_MESSAGE) == JOptionPane.YES_OPTION;
    }

    void info(String s) {
        status.setText(s);
    }

    /**
     * Choose one of several actions. Returns the index, or -1 if closed.
     */
    int choose(String title, String message, String... actions) {
        return JOptionPane.showOptionDialog(this, message, title,
                JOptionPane.DEFAULT_OPTION, JOptionPane.PLAIN_MESSAGE, null,
                actions, null);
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

    /**
     * Multi-select over names (checkboxes). Returns the chosen names, or
     * null if cancelled.
     */
    JSONArray chooseMany(String title, List<String> all, List<String> have) {
        final JPanel p = new JPanel();
        p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
        final List<JCheckBox> boxes = new ArrayList<>();
        for (String n : all) {
            final JCheckBox b = new JCheckBox(n, have.contains(n));
            boxes.add(b);
            p.add(b);
        }
        final JScrollPane sp = new JScrollPane(p);
        sp.setPreferredSize(new java.awt.Dimension(320,
                Math.min(400, 28 * all.size() + 10)));
        if (JOptionPane.showConfirmDialog(this, sp, title,
                JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION)
            return null;
        final JSONArray want = new JSONArray();
        for (JCheckBox b : boxes)
            if (b.isSelected())
                want.put(b.getText());
        return want;
    }
}
