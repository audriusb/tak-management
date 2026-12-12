package com.takonboard.takx;

import gov.takx.platform.preferences.PreferenceEntry;

import java.awt.Component;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

import javax.swing.JOptionPane;

/**
 * Offers to replace TAKX's automatically generated callsign (same dialog
 * as the Android plugin's CallsignCheck).
 *
 * TAKX names a new install with a word from its list
 * resources/tak-assets/txt/callsigns.txt (the same 1298 words as ATAK),
 * picked by the computer's host name (hashCode modulo list size), e.g.
 * "BANDWAGON". It keeps no record of whether the user changed it later, so
 * a callsign that is exactly a word of that list is taken as "never set".
 * Then, once per callsign, the user is asked: use the TAK Onboard username,
 * type a new one, or keep it. Nothing changes without the user's answer.
 */
final class CallsignCheck {

    private static final String TAG = "TakOnboard";
    private static final String LIST = "resources/tak-assets/txt/callsigns.txt";

    private CallsignCheck() {
    }

    /** Swing thread. Asks if the callsign is TAKX's generated default. */
    static void maybeAsk(Component parent, Settings settings, String username) {
        if (username == null || username.isEmpty())
            return;
        final String current;
        try {
            current = PreferenceEntry.CALL_SIGN.getPreferenceManager()
                    .getStringValue(PreferenceEntry.CALL_SIGN);
        } catch (Throwable t) {
            Log.d(TAG, "callsign unreadable: " + t);
            return;
        }
        if (current == null || current.isEmpty()
                || current.equals(settings.callsignKept())
                || !generatedNames().contains(current.toUpperCase(Locale.ROOT)))
            return;
        Log.i(TAG, "callsign " + current + " looks generated; asking");
        final String use = "Use \"" + username + "\"";
        final Object[] options = { use, "Change…", "Keep" };
        final int a = JOptionPane.showOptionDialog(parent,
                "Your callsign \"" + current + "\" looks like the one TAKX"
                        + " picked automatically. Others see you under this"
                        + " name.",
                "Callsign", JOptionPane.DEFAULT_OPTION,
                JOptionPane.QUESTION_MESSAGE, null, options, options[0]);
        if (a == 0) {
            set(username);
        } else if (a == 1) {
            final String v = (String) JOptionPane.showInputDialog(parent,
                    "New callsign", "New callsign",
                    JOptionPane.PLAIN_MESSAGE, null, null, "");
            if (v != null && !v.trim().isEmpty())
                set(v.trim());
            else
                settings.setCallsignKept(current); // Cancel = keep: no nagging
        } else {
            settings.setCallsignKept(current); // Keep (or dialog closed)
        }
    }

    /** TAKX applies it live (its own marker and outgoing CoT). */
    private static void set(String v) {
        PreferenceEntry.CALL_SIGN.putAndSave(v);
        Log.i(TAG, "callsign set to " + v);
    }

    /** TAKX's generator list, upper case; empty if not found (never ask). */
    private static Set<String> generatedNames() {
        final Set<String> out = new HashSet<>();
        for (File f : candidates()) {
            if (!f.canRead())
                continue;
            try {
                for (String line : Files.readAllLines(f.toPath(),
                        StandardCharsets.UTF_8))
                    if (!line.isBlank())
                        out.add(line.trim().toUpperCase(Locale.ROOT));
                return out;
            } catch (Exception e) {
                Log.d(TAG, "callsign list: " + e);
            }
        }
        return out;
    }

    /**
     * Where TAKX reads it (relative to its working directory), and the same
     * path under its install folder (load/platform-*.jar's parent's parent).
     */
    private static File[] candidates() {
        File install = null;
        try {
            install = new File(PreferenceEntry.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI())
                    .getParentFile().getParentFile();
        } catch (Exception ignored) {
        }
        return new File[] { new File(LIST),
                install == null ? new File(LIST) : new File(install, LIST) };
    }
}
