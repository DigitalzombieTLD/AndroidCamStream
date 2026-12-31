package com.digitalzombie.camstream;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Encrypts small secrets (the KAS password) with an AES-GCM key that lives in the Android Keystore. The key cannot
 * be exported (on most phones it sits in secure hardware), so the stored text is useless on its own: it cannot be
 * read from a backup, a copied preferences file or an adb pull.
 */
final class SecretStore {
    private static final String PROVIDER = "AndroidKeyStore";
    private static final String ALIAS = "camstream_secrets_v1";
    private static final String PREFIX = "v1:";

    private SecretStore() {}

    private static SecretKey key() throws Exception {
        KeyStore ks = KeyStore.getInstance(PROVIDER);
        ks.load(null);
        if (!ks.containsAlias(ALIAS)) {
            KeyGenerator g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER);
            g.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build());
            return g.generateKey();
        }
        return (SecretKey) ks.getKey(ALIAS, null);
    }

    /** @return "v1:&lt;iv&gt;:&lt;ciphertext&gt;" (Base64) */
    static String encrypt(String plain) throws Exception {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, key());
        byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
        Base64.Encoder b64 = Base64.getEncoder();
        return PREFIX + b64.encodeToString(c.getIV()) + ":" + b64.encodeToString(ct);
    }

    /** @return the secret, or null if it cannot be decrypted (key gone, storage not available yet after a reboot) */
    static String decrypt(String stored) {
        try {
            if (stored == null || !stored.startsWith(PREFIX)) return null;
            String[] parts = stored.substring(PREFIX.length()).split(":");
            if (parts.length != 2) return null;
            Base64.Decoder b64 = Base64.getDecoder();
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, b64.decode(parts[0])));
            return new String(c.doFinal(b64.decode(parts[1])), StandardCharsets.UTF_8);
        } catch (Exception e) {
            Log.w("SecretStore", "cannot decrypt stored secret", e);
            return null;
        }
    }
}
