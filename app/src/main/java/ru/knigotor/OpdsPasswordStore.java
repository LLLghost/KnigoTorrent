package ru.knigotor;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyStore;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Encrypts OPDS passwords with a non-exportable, app-specific Android Keystore key. */
final class OpdsPasswordStore implements SourceRegistry.PasswordProtection {
    private static final String PROVIDER = "AndroidKeyStore";
    private static final String ALIAS = "knigotor.opds.password.v1";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final String VERSION = "v1";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;

    @Override
    public String seal(String sourceId, String password) throws IOException {
        if (password.isEmpty()) return "";
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, key(true));
            cipher.updateAAD(aad(sourceId));
            byte[] iv = cipher.getIV();
            if (iv.length != IV_BYTES) throw new GeneralSecurityException("Unexpected IV size");
            Base64.Encoder encoding = Base64.getEncoder();
            return VERSION + ":" + encoding.encodeToString(iv) + ":"
                    + encoding.encodeToString(cipher.doFinal(password.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException | IOException | RuntimeException error) {
            throw new IOException("Не удалось защитить пароль OPDS. Проверь доступность хранилища ключей.", error);
        }
    }

    @Override
    public String open(String sourceId, String encrypted) throws IOException {
        if (encrypted.isEmpty()) return "";
        try {
            String[] fields = encrypted.split(":", -1);
            if (fields.length != 3 || !VERSION.equals(fields[0])) {
                throw new GeneralSecurityException("Invalid password envelope");
            }
            Base64.Decoder encoding = Base64.getDecoder();
            byte[] iv = encoding.decode(fields[1]);
            if (iv.length != IV_BYTES) throw new GeneralSecurityException("Invalid IV size");
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, key(false), new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(aad(sourceId));
            return new String(cipher.doFinal(encoding.decode(fields[2])), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IOException | RuntimeException error) {
            throw new IOException("Не удалось прочитать защищённый пароль OPDS. Если проблема повторяется, добавь каталог заново.", error);
        }
    }

    private static byte[] aad(String sourceId) {
        return ("knigotor:opds-password:" + VERSION + ":" + sourceId).getBytes(StandardCharsets.UTF_8);
    }

    private static synchronized SecretKey key(boolean create) throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance(PROVIDER);
        store.load(null);
        Key existing = store.getKey(ALIAS, null);
        if (existing instanceof SecretKey) return (SecretKey) existing;
        if (existing != null || !create) throw new GeneralSecurityException("Key unavailable");
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER);
        generator.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return generator.generateKey();
    }
}
