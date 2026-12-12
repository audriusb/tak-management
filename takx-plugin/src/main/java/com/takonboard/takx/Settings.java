package com.takonboard.takx;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Properties;

/**
 * TAK Onboard's own small settings file (in the plugin data directory):
 * last server and username, our TAK connection's id, auto-connect flag.
 * No password here: TAKX keeps it in its own TAK Server entry, and the
 * tunnel reconnects with its saved node key.
 * (TAKX replaces java.util.prefs with an in-memory store, so it can't be
 * used for anything that must survive a restart.)
 */
final class Settings {

    private final File file;
    private final Properties p = new Properties();

    Settings(File dataDir) {
        this.file = new File(dataDir, "settings.properties");
        if (file.isFile())
            try (InputStream in = new FileInputStream(file)) {
                p.load(in);
            } catch (Exception e) {
                Log.w("TakOnboard", "settings unreadable: " + e);
            }
    }

    String server() {
        return p.getProperty("server", "");
    }

    String username() {
        return p.getProperty("username", "");
    }

    String connectionId() {
        return p.getProperty("connectionId");
    }

    boolean autoConnect() {
        // On unless the user turned it off.
        return Boolean.parseBoolean(p.getProperty("autoConnect", "true"));
    }

    /**
     * True while our TAK entry holds an enrolled certificate and is set to
     * certificate-only: then a reconnect needs no password.
     */
    boolean certSaved() {
        return Boolean.parseBoolean(p.getProperty("certSaved", "false"));
    }

    synchronized void setCertSaved(boolean on) {
        p.setProperty("certSaved", String.valueOf(on));
        save();
    }

    synchronized void setLogin(String server, String username) {
        p.setProperty("server", server);
        p.setProperty("username", username);
        save();
    }

    synchronized void setConnectionId(String id) {
        p.setProperty("connectionId", id);
        save();
    }

    /** Callsign the user chose to keep (the check then stays quiet). */
    String callsignKept() {
        return p.getProperty("callsignKept");
    }

    synchronized void setCallsignKept(String callsign) {
        p.setProperty("callsignKept", callsign);
        save();
    }

    /** Ids of other TAK servers we switched off while connected. */
    synchronized java.util.Set<String> takenOver() {
        final java.util.Set<String> out = new java.util.LinkedHashSet<>();
        for (String id : p.getProperty("takenOver", "").split(","))
            if (!id.isBlank())
                out.add(id.trim());
        return out;
    }

    synchronized void setTakenOver(java.util.Set<String> ids) {
        final String v = String.join(",", ids);
        if (v.equals(p.getProperty("takenOver", "")))
            return;
        p.setProperty("takenOver", v);
        save();
    }

    synchronized void setAutoConnect(boolean on) {
        p.setProperty("autoConnect", String.valueOf(on));
        save();
    }

    private void save() {
        file.getParentFile().mkdirs();
        final File tmp = new File(file.getPath() + ".tmp");
        try (OutputStream out = new FileOutputStream(tmp)) {
            p.store(out, "TAK Onboard");
        } catch (Exception e) {
            Log.w("TakOnboard", "settings not saved: " + e);
            return;
        }
        if (!tmp.renameTo(file)) {
            file.delete();
            tmp.renameTo(file);
        }
    }
}
