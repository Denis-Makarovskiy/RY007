package org.ry007.agent.core;

/**
 * Проверка отпечатка ключа подписи сервера, пришедшего в QR (ADR-005 R1, ADR-006). В боевой сборке отпечаток обязателен:
 * без него ключ сервера принимался бы по доверию к первому обращению (TOFU), и подмена адреса в QR обошла бы подпись политики.
 * Отладочная сборка может обходиться без отпечатка (разработка на эмуляторе).
 */
public final class KeyPin {
    public enum Verdict { OK, PIN_REQUIRED, PIN_MISMATCH }

    private KeyPin() {}

    /**
     * @param debuggable сборка отладочная
     * @param pinHex     отпечаток из QR (64 hex, нижний регистр) или null
     * @param actualHex  SHA-256 ключа, который вернул сервер (hex, нижний регистр)
     */
    public static Verdict check(boolean debuggable, String pinHex, String actualHex) {
        if (pinHex == null || pinHex.isEmpty()) return debuggable ? Verdict.OK : Verdict.PIN_REQUIRED;
        return pinHex.equalsIgnoreCase(actualHex) ? Verdict.OK : Verdict.PIN_MISMATCH;
    }
}
