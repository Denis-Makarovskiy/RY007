package org.ry007.agent.core;

import java.util.Base64;

/** base64url без заполнения (как на сервере: signing.b64u_encode). */
public final class Base64Url {
    private Base64Url() {}

    public static byte[] decode(String text) {
        return Base64.getUrlDecoder().decode(text);   // декодер Java принимает вход без '='
    }

    public static String encode(byte[] data) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(data);
    }
}
