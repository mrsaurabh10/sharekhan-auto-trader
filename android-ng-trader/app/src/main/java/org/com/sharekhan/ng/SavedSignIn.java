package org.com.sharekhan.ng;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

final class SavedSignIn {
    private static final String ALIAS = "sharekhan-app-ng-sign-in-v1";
    private static final String TOKEN = "remember_token";
    private final SharedPreferences preferences;

    SavedSignIn(Context context) {
        preferences = context.getSharedPreferences("saved_sign_in", Context.MODE_PRIVATE);
    }

    String load() {
        String stored = preferences.getString(TOKEN, null);
        if (stored == null) return null;
        try {
            var bytes = ByteBuffer.wrap(Base64.decode(stored, Base64.NO_WRAP));
            int ivSize = Byte.toUnsignedInt(bytes.get());
            if (ivSize != 12 || bytes.remaining() <= ivSize) throw new GeneralSecurityException();
            var iv = new byte[ivSize];
            bytes.get(iv);
            var encrypted = new byte[bytes.remaining()];
            bytes.get(encrypted);
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, iv));
            return new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8);
        } catch (Exception invalid) {
            clear();
            return null;
        }
    }

    boolean save(String token) {
        if (token == null || token.isEmpty()) return false;
        try {
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key());
            var iv = cipher.getIV();
            var encrypted = cipher.doFinal(token.getBytes(StandardCharsets.UTF_8));
            var bytes = ByteBuffer.allocate(1 + iv.length + encrypted.length);
            bytes.put((byte) iv.length).put(iv).put(encrypted);
            return preferences.edit().putString(TOKEN, Base64.encodeToString(bytes.array(), Base64.NO_WRAP)).commit();
        } catch (Exception unavailable) {
            clear();
            return false;
        }
    }

    void clear() {
        preferences.edit().remove(TOKEN).apply();
    }

    private SecretKey key() throws Exception {
        var store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.getKey(ALIAS, null) instanceof SecretKey saved) return saved;
        var generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build());
        return generator.generateKey();
    }
}
