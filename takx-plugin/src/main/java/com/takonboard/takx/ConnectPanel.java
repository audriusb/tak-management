package com.takonboard.takx;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.RenderingHints;
import java.awt.event.FocusAdapter;
import java.awt.event.FocusEvent;

import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JPasswordField;
import javax.swing.JTextField;
import javax.swing.text.JTextComponent;

/**
 * "Connect" tab, laid out like the Android plugin's connect page:
 * status dot + text, Server / Username / Password with the same
 * placeholders, "Show password", auto-connect, one Connect button.
 */
final class ConnectPanel extends JPanel {

    private static final String HINT_SERVER =
            "server name, e.g. tak.example.com";
    /** Password placeholder when a saved login (certificate) exists. */
    private static final String HINT_SAVED = "••••••••  (saved)";
    /** The field's normal echo char, restored when hiding again. */
    private final char echo;

    private final Settings settings;
    private final Dot dot = new Dot();
    private final JLabel status = new JLabel("Not connected");
    private final JTextField server = new Hinted(HINT_SERVER);
    private final JTextField username = new Hinted("");
    private final HintedPassword password = new HintedPassword();
    private final JCheckBox show = new JCheckBox("Show password");
    private final JCheckBox auto = new JCheckBox(
            "Connect automatically when TAKX starts");
    private final JButton button = new JButton("Connect");
    private Connector.State state = Connector.State.DISCONNECTED;

    ConnectPanel(Settings settings, Connector connector) {
        super(new GridBagLayout());
        this.settings = settings;
        echo = password.getEchoChar();
        server.setText(settings.server());
        username.setText(settings.username());
        auto.setSelected(settings.autoConnect());

        final GridBagConstraints c = new GridBagConstraints();
        c.gridx = 0;
        c.weightx = 1;
        c.fill = GridBagConstraints.HORIZONTAL;
        c.anchor = GridBagConstraints.NORTHWEST;
        c.insets = new Insets(0, 8, 0, 8);
        int row = 0;

        // State indicator: colored dot + current status text.
        final JPanel top = new JPanel(new java.awt.BorderLayout(8, 0));
        top.add(dot, java.awt.BorderLayout.WEST);
        top.add(status, java.awt.BorderLayout.CENTER);
        c.gridy = row++;
        c.insets = new Insets(8, 8, 12, 8);
        add(top, c);

        row = labeled(c, row, "Server", server, 0);
        row = labeled(c, row, "Username", username, 8);
        row = labeled(c, row, "Password", password, 8);
        c.insets = new Insets(0, 4, 0, 8);
        c.gridy = row++;
        add(show, c);
        c.insets = new Insets(8, 4, 0, 8);
        c.gridy = row++;
        add(auto, c);
        c.insets = new Insets(12, 8, 0, 8);
        c.gridy = row++;
        add(button, c);
        // Push everything to the top.
        c.gridy = row;
        c.weighty = 1;
        add(new JLabel(), c);

        // Reveal what was typed (never anything stored).
        show.addActionListener(e -> password.setEchoChar(
                show.isSelected() ? (char) 0 : echo));
        auto.addActionListener(e -> settings.setAutoConnect(
                auto.isSelected()));
        button.addActionListener(e -> {
            if (state == Connector.State.CONNECTED
                    || state == Connector.State.CONNECTING) {
                connector.disconnect();
                return;
            }
            final String pw = new String(password.getPassword());
            final boolean useSaved = pw.isEmpty() && settings.certSaved()
                    && server.getText().trim().equalsIgnoreCase(
                            settings.server())
                    && username.getText().trim().equals(settings.username());
            if (server.getText().isBlank() || username.getText().isBlank()
                    || (pw.isEmpty() && !useSaved)) {
                onStatus(Connector.State.ERROR,
                        "Enter server, username and password");
                return;
            }
            connector.connect(server.getText(), username.getText(),
                    useSaved ? null : pw);
        });
        refreshSavedHint();
    }

    /** Label above its field, like the Android layout. */
    private int labeled(GridBagConstraints c, int row, String label,
            JComponent field, int gapAbove) {
        c.insets = new Insets(gapAbove, 8, 2, 8);
        c.gridy = row++;
        add(new JLabel(label), c);
        c.insets = new Insets(0, 8, 0, 8);
        c.gridy = row++;
        add(field, c);
        return row;
    }

    /** Swing thread. */
    void onStatus(Connector.State s, String text) {
        state = s;
        status.setText(text);
        dot.color = s == Connector.State.CONNECTED ? new Color(0x2e7d32)
                : s == Connector.State.ERROR ? new Color(0xc62828)
                        : s == Connector.State.CONNECTING
                                ? new Color(0xf9a825)
                                : new Color(0x888888);
        dot.repaint();
        button.setText(s == Connector.State.CONNECTED ? "Disconnect"
                : s == Connector.State.CONNECTING ? "Cancel" : "Connect");
        final boolean editable = s == Connector.State.DISCONNECTED
                || s == Connector.State.ERROR;
        server.setEditable(editable);
        username.setEditable(editable);
        password.setEditable(editable);
        if (s == Connector.State.CONNECTED)
            password.setText(""); // not kept longer than needed
        refreshSavedHint();
    }

    private void refreshSavedHint() {
        password.hint = settings.certSaved() ? HINT_SAVED : "";
        password.repaint();
    }

    /** The colored state dot (14 px, as on Android). */
    private static final class Dot extends JComponent {
        Color color = new Color(0x888888);

        Dot() {
            setPreferredSize(new Dimension(14, 14));
        }

        @Override
        protected void paintComponent(Graphics g) {
            final Graphics2D g2 = (Graphics2D) g;
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING,
                    RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(color);
            final int y = (getHeight() - 14) / 2;
            g2.fillOval(0, y, 14, 14);
        }
    }

    /** Grey placeholder text while empty and unfocused. */
    private static void paintHint(JTextComponent f, Graphics g, String hint) {
        if (hint == null || hint.isEmpty() || !f.getText().isEmpty()
                || f.hasFocus())
            return;
        final Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,
                RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g2.setColor(Color.GRAY);
        final Insets in = f.getInsets();
        g2.drawString(hint, in.left + 2, in.top
                + g2.getFontMetrics().getAscent());
        g2.dispose();
    }

    private static final FocusAdapter REPAINT = new FocusAdapter() {
        @Override
        public void focusGained(FocusEvent e) {
            e.getComponent().repaint();
        }

        @Override
        public void focusLost(FocusEvent e) {
            e.getComponent().repaint();
        }
    };

    private static final class Hinted extends JTextField {
        private final String hint;

        Hinted(String hint) {
            super(24);
            this.hint = hint;
            addFocusListener(REPAINT);
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            paintHint(this, g, hint);
        }
    }

    private static final class HintedPassword extends JPasswordField {
        String hint = "";

        HintedPassword() {
            super(24);
            addFocusListener(REPAINT);
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            paintHint(this, g, hint);
        }
    }
}
