package org.ry007.vpn.core;

import java.util.List;

/**
 * Кто вправе управлять приложением VPN: только агент. Чистая логика проверки вызывающего; Android-слой даёт имя пакета и
 * SHA-256 сертификатов подписи вызывающего UID. Закреплённые отпечатки приходят из сборки (свойство Gradle, не из git).
 * Пустой список закреплённых — отладочная сборка: тогда достаточно совпадения подписи с нашей ({@code checkSignatures}).
 */
public final class CallerCheck {
    private CallerCheck() {}

    public static boolean allowed(String callerPackage, List<String> callerCertSha256, String agentPackage,
                                  List<String> pinnedCertSha256, boolean sameSignatureAsUs) {
        if (callerPackage == null || !callerPackage.equals(agentPackage)) return false;
        if (pinnedCertSha256.isEmpty()) return sameSignatureAsUs;   // только отладка: боевая сборка без отпечатка не собирается
        for (String c : callerCertSha256) {
            for (String p : pinnedCertSha256) if (p.equalsIgnoreCase(c)) return true;
        }
        return false;
    }
}
