package org.ry007.agent.core;

import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters;
import org.bouncycastle.crypto.signers.Ed25519Signer;

/** Проверка подписи Ed25519 (RFC 8032) библиотекой BouncyCastle; платформенный Ed25519 есть только с Android 13. */
public final class Ed25519 {
    private Ed25519() {}

    /** true только если подпись верна. Любая ошибка формата — false, исключений наружу нет. */
    public static boolean verify(byte[] publicKey32, byte[] message, byte[] signature64) {
        try {
            if (publicKey32 == null || publicKey32.length != 32 || signature64 == null || signature64.length != 64) return false;
            Ed25519Signer s = new Ed25519Signer();
            s.init(false, new Ed25519PublicKeyParameters(publicKey32, 0));
            s.update(message, 0, message.length);
            return s.verifySignature(signature64);
        } catch (RuntimeException e) {
            return false;
        }
    }
}
