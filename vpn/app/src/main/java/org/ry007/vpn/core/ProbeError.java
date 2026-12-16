package org.ry007.vpn.core;

import java.util.Locale;

/**
 * Короткий код причины неудачной пробы сервера (ADR-008). Ядро (gomobile) отдаёт текст ошибки Go как сообщение исключения;
 * здесь он сводится к закрытому списку кодов [a-z_]{1,24}: ни адресов, ни имён в код не попадает. Чистая логика, без android.*.
 */
public final class ProbeError {
    private ProbeError() {}

    /**
     * @param message    сообщение исключения из {@code core.probe} (может быть null)
     * @param httpStatus код ответа, если исключения не было; &lt;= 0 вместе с пустым сообщением — ответа нет
     * @return timeout | refused | reset | tls | dns | eof | unreachable | not_running | no_proxy | http_bad | other
     */
    public static String classify(String message, int httpStatus) {
        String m = message == null ? "" : message.toLowerCase(Locale.ROOT);
        if (m.isEmpty()) return httpStatus > 0 ? "other" : "http_bad";   // ошибки нет, а проба не засчитана: ответа нет или он негодный
        if (m.contains("not_running")) return "not_running";
        if (m.contains("no_proxy")) return "no_proxy";
        if (m.contains("no such host") || m.contains("server misbehaving") || m.contains("lookup ")) return "dns";
        if (m.contains("tls:") || m.contains("reality") || m.contains("x509") || m.contains("certificate") || m.contains("handshake")) return "tls";
        if (m.contains("i/o timeout") || m.contains("deadline exceeded") || m.contains("timed out") || m.contains("timeout")) return "timeout";
        if (m.contains("connection refused")) return "refused";
        if (m.contains("connection reset") || m.contains("broken pipe")) return "reset";
        if (m.contains("network is unreachable") || m.contains("no route to host") || m.contains("host is unreachable")) return "unreachable";
        if (m.equals("eof") || m.contains("unexpected eof") || m.endsWith(": eof") || m.contains(" eof")) return "eof";
        return "other";
    }
}
