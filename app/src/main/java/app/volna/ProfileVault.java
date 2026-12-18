package app.volna;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

final class ProfileVault {
    private static final String ALIAS = "volna.imports.v1";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    static final String PREFIX = "gcm1.";

    private static synchronized SecretKey key(boolean create) throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        SecretKey key = (SecretKey)store.getKey(ALIAS,null);
        if (key != null || !create) return key;
        KeyGenerator gen = KeyGenerator.getInstance("AES","AndroidKeyStore");
        gen.init(new KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return gen.generateKey();
    }

    static String seal(String profiles) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key(true));
        return encrypt(profiles, cipher);
    }

    static String encrypt(String profiles, Cipher cipher) throws Exception {
        byte[] iv = cipher.getIV();
        if (iv == null || iv.length != IV_BYTES) throw new IllegalStateException("Unexpected profile vault IV length");
        byte[] bytes = profiles.getBytes(StandardCharsets.UTF_8);
        try {
            byte[] blob = new byte[IV_BYTES + cipher.getOutputSize(bytes.length)];
            System.arraycopy(iv, 0, blob, 0, IV_BYTES);
            int size = cipher.doFinal(bytes, 0, bytes.length, blob, IV_BYTES);
            return PREFIX + Base64.encodeToString(blob, 0, IV_BYTES + size, Base64.NO_WRAP);
        } finally { Arrays.fill(bytes,(byte)0); }
    }

    static String open(String value) throws Exception {
        if (value == null || !value.startsWith(PREFIX)) throw new IllegalArgumentException("Invalid profile vault format");
        byte[] blob = Base64.decode(value.substring(PREFIX.length()), Base64.NO_WRAP);
        if (blob.length < IV_BYTES + TAG_BITS / Byte.SIZE) throw new IllegalArgumentException("Truncated profile vault");
        SecretKey key = key(false);
        if (key == null) throw new IllegalStateException("Profile vault key unavailable");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, blob, 0, IV_BYTES));
        byte[] bytes = cipher.doFinal(blob, IV_BYTES, blob.length - IV_BYTES);
        try { return new String(bytes,StandardCharsets.UTF_8); }
        finally { Arrays.fill(bytes,(byte)0); }
    }
}
