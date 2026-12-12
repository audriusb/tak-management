package com.takonboard.takx;


import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Keeps the TAK password between TAKX runs (desktop counterpart of the
 * Android CredentialStore, which uses the phone's hardware key store).
 *
 * Never given to TAKX (its TAK entry is certificate-only). Only this
 * plugin uses it, when the tunnel login or the client certificate has
 * expired: to log in to the tailnet again and to enroll a new certificate.
 *
 * Where it goes, first that works:
 *  1. the operating system's key store (via the Go library, see below):
 *       Linux: Secret Service (GNOME Keyring / KWallet), Windows: Credential
 *       Manager, macOS: login Keychain
 *  2. fallback: AES-GCM file in our folder, its key in a separate file in
 *     the user's home folder (owner-only permissions where supported).
 *
 * {@link #clear} (logout, wipe) removes it from every place, keys included.
 */
final class CredentialStore {

    private static final String TAG = "TakOnboard";
    /** Label / service name in the OS key stores. */
    private static final String SERVICE = "TAK Onboard";

    private final File dataDir;

    CredentialStore(File dataDir) {
        this.dataDir = dataDir;
    }

    /** Save (replacing any earlier one). */
    void save(String server, String username, String password) {
        clear(); // one place only
        try {
            if (osSave(server, username, password)) {
                Log.i(TAG, "password saved in the system key store");
                return;
            }
        } catch (Throwable t) {
            Log.w(TAG, "system key store unavailable: " + t);
        }
        try {
            fileSave(password);
            Log.i(TAG, "password saved in an encrypted file (no system"
                    + " key store)");
        } catch (Exception e) {
            Log.w(TAG, "password not saved: " + e);
        }
    }

    /** The saved password, or null. */
    String load(String server, String username) {
        try {
            final String p = osLoad(server, username);
            if (p != null)
                return p;
        } catch (Throwable t) {
            Log.w(TAG, "system key store read failed: " + t);
        }
        try {
            return fileLoad();
        } catch (Exception e) {
            Log.w(TAG, "saved password unreadable: " + e);
            return null;
        }
    }

    /** Remove it everywhere (OS store entry, blobs, fallback key + file). */
    void clear() {
        try {
            osClear();
        } catch (Throwable t) {
            Log.w(TAG, "system key store clear failed: " + t);
        }
        for (File f : new File[] { fallbackFile(), keyFile() })
            if (f.exists() && !f.delete())
                Log.w(TAG, "could not delete " + f);
    }

    // ------------------------------------------------------------- OS stores

    /*
     * Through our Go library (go-keyring): Secret Service over D-Bus on
     * Linux, Credential Manager on Windows, Keychain on macOS. Never a C
     * key-store library inside TAKX: libsecret via JNA crashed the JVM.
     */

    private boolean osSave(String server, String user, String pw)
            throws Exception {
        Tailnet.secretSet(dataDir, SERVICE, account(server, user), pw);
        return true;
    }

    private String osLoad(String server, String user) throws Exception {
        return Tailnet.secretGet(dataDir, SERVICE, account(server, user));
    }

    private void osClear() throws Exception {
        Tailnet.secretClear(dataDir, SERVICE);
    }

    private static String account(String server, String user) {
        return user + "@" + server;
    }

    // ----------------------------------------------------- encrypted file

    private File fallbackFile() {
        return new File(dataDir, "password.enc");
    }

    /** Key of the fallback file: in the user's home, apart from the data. */
    private static File keyFile() {
        return new File(System.getProperty("user.home"),
                ".takonboard/password.key");
    }

    private void fileSave(String pw) throws Exception {
        final SecureRandom r = new SecureRandom();
        final byte[] key = new byte[32];
        r.nextBytes(key);
        final byte[] iv = new byte[12];
        r.nextBytes(iv);
        final Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"),
                new GCMParameterSpec(128, iv));
        final byte[] ct = c.doFinal(pw.getBytes(StandardCharsets.UTF_8));
        final byte[] out = Arrays.copyOf(iv, iv.length + ct.length);
        System.arraycopy(ct, 0, out, iv.length, ct.length);
        write(keyFile(), key);
        write(fallbackFile(), out);
    }

    private String fileLoad() throws Exception {
        final File f = fallbackFile();
        final File k = keyFile();
        if (!f.isFile() || !k.isFile())
            return null;
        final byte[] in = Files.readAllBytes(f.toPath());
        final Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(
                Files.readAllBytes(k.toPath()), "AES"),
                new GCMParameterSpec(128, in, 0, 12));
        return new String(c.doFinal(in, 12, in.length - 12),
                StandardCharsets.UTF_8);
    }

    /** Write a file readable by its owner only (where the OS supports it). */
    private static void write(File f, byte[] data) throws Exception {
        f.getParentFile().mkdirs();
        final File tmp = new File(f.getPath() + ".tmp");
        Files.write(tmp.toPath(), data);
        try {
            Files.setPosixFilePermissions(tmp.toPath(),
                    PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException e) {
            // Windows: no POSIX permissions (the file sits in the user's
            // own profile folders).
        }
        if (!tmp.renameTo(f)) {
            f.delete();
            if (!tmp.renameTo(f))
                throw new IllegalStateException("cannot write " + f);
        }
    }
}
