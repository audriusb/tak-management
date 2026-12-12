package com.atakmap.android.takonboard.plugin;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Stores the three things the user types in (server, username, password).
 *
 * The password is encrypted with an AES-GCM key that lives in the Android
 * Keystore, so the key material never leaves the secure hardware/keystore
 * daemon and the stored preference value is useless if copied off the device.
 * Server and username are not secret and are stored as plain preferences.
 *
 * We deliberately avoid androidx.security (EncryptedSharedPreferences): it is
 * deprecated and would add a dependency to the plugin APK for ~40 lines of
 * Keystore code.
 */
final class CredentialStore {

    private static final String PREFS = "takonboard";
    private static final String KEY_SERVER = "server";
    private static final String KEY_USER = "username";
    private static final String KEY_PASS = "password_enc";
    private static final String KEY_AUTO = "autoconnect";

    // Alias of the Keystore key. The plugin runs inside ATAK's process, so the
    // key belongs to ATAK's UID; the alias is namespaced to avoid clashes with
    // anything ATAK or other plugins create.
    private static final String KEY_ALIAS = "com.atakmap.android.takonboard.credentials";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int GCM_TAG_BITS = 128;

    private final SharedPreferences prefs;

    CredentialStore(Context context) {
        this.prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    String getServer() {
        return prefs.getString(KEY_SERVER, "");
    }

    String getUsername() {
        return prefs.getString(KEY_USER, "");
    }

    /** @return the decrypted password, or "" if none stored or it can't be decrypted */
    String getPassword() {
        final String enc = prefs.getString(KEY_PASS, null);
        if (enc == null)
            return "";
        try {
            // Stored format: base64(iv) ":" base64(ciphertext+tag)
            final String[] parts = enc.split(":", 2);
            final byte[] iv = Base64.decode(parts[0], Base64.NO_WRAP);
            final byte[] ct = Base64.decode(parts[1], Base64.NO_WRAP);
            final Cipher c = Cipher.getInstance(TRANSFORMATION);
            c.init(Cipher.DECRYPT_MODE, getOrCreateKey(),
                    new GCMParameterSpec(GCM_TAG_BITS, iv));
            return new String(c.doFinal(ct), StandardCharsets.UTF_8);
        } catch (Exception e) {
            // Key lost (e.g. device restored to new hardware) or data corrupt:
            // behave as if no password was saved so the user is asked again.
            return "";
        }
    }

    void save(String server, String username, String password) throws Exception {
        final Cipher c = Cipher.getInstance(TRANSFORMATION);
        // Keystore generates a fresh random IV for every encryption.
        c.init(Cipher.ENCRYPT_MODE, getOrCreateKey());
        final byte[] ct = c.doFinal(password.getBytes(StandardCharsets.UTF_8));
        final String enc = Base64.encodeToString(c.getIV(), Base64.NO_WRAP)
                + ":" + Base64.encodeToString(ct, Base64.NO_WRAP);
        prefs.edit()
                .putString(KEY_SERVER, server)
                .putString(KEY_USER, username)
                .putString(KEY_PASS, enc)
                .apply();
    }

    /** Connect automatically when ATAK starts the plugin (default: on). */
    boolean isAutoConnect() {
        return prefs.getBoolean(KEY_AUTO, true);
    }

    void setAutoConnect(boolean auto) {
        prefs.edit().putBoolean(KEY_AUTO, auto).apply();
    }

    /** Forget everything, e.g. when the user logs out. */
    void clear() {
        prefs.edit().clear().apply();
    }

    private static SecretKey getOrCreateKey() throws Exception {
        final KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        final KeyStore.Entry entry = ks.getEntry(KEY_ALIAS, null);
        if (entry instanceof KeyStore.SecretKeyEntry)
            return ((KeyStore.SecretKeyEntry) entry).getSecretKey();

        final KeyGenerator kg = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        kg.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return kg.generateKey();
    }
}
