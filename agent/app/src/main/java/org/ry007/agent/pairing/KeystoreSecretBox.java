package org.ry007.agent.pairing;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import java.security.KeyStore;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * AES-256/GCM с неизвлекаемым ключом Android Keystore. Формат: IV(12 байт) || шифртекст+тег. Ключ создаётся при первом
 * использовании. Сброс ключа делает данные нечитаемыми: тогда нужна новая привязка (подход Pipidaster, KeystoreSecretBox).
 */
public final class KeystoreSecretBox implements SecretBox {
    private static final String PROVIDER = "AndroidKeyStore";
    private static final int IV_LEN = 12;
    private static final int TAG_BITS = 128;

    private final String alias;

    public KeystoreSecretBox(String alias) {
        this.alias = alias;
    }

    private synchronized SecretKey key() throws Exception {
        KeyStore ks = KeyStore.getInstance(PROVIDER);
        ks.load(null);
        if (ks.containsAlias(alias)) {
            KeyStore.Entry e = ks.getEntry(alias, null);
            if (e instanceof KeyStore.SecretKeyEntry) return ((KeyStore.SecretKeyEntry) e).getSecretKey();
        }
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER);
        kg.init(new KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return kg.generateKey();
    }

    @Override
    public byte[] seal(byte[] plain) throws Exception {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, key());
        byte[] iv = c.getIV();
        byte[] ct = c.doFinal(plain);
        byte[] out = new byte[iv.length + ct.length];
        System.arraycopy(iv, 0, out, 0, iv.length);
        System.arraycopy(ct, 0, out, iv.length, ct.length);
        return out;
    }

    @Override
    public byte[] open(byte[] sealed) throws Exception {
        if (sealed.length <= IV_LEN) throw new IllegalArgumentException("sealed data too short");
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(TAG_BITS, Arrays.copyOfRange(sealed, 0, IV_LEN)));
        return c.doFinal(sealed, IV_LEN, sealed.length - IV_LEN);
    }
}
