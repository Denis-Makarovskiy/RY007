package org.ry007.agent.core;

import java.util.List;

/**
 * Приложение VPN RY007 (ADR-008): имя пакета, канал управления и проверка того, что на другом конце Binder именно оно.
 * Агент отдаёт приложению VPN секрет (клиентский UUID внутри подписанной конфигурации), поэтому собеседник проверяется
 * заранее: пакет и отпечаток сертификата подписи из сборки (свойство Gradle {@code ry007.agent.vpnCertSha256}, в git его нет).
 * Чистая логика: Android-слой даёт имя пакета и SHA-256 сертификатов.
 */
public final class VpnApp {
    public static final String PACKAGE = "org.ry007.vpn";
    public static final String CONTROL_SERVICE = "org.ry007.vpn.ControlService";

    /** Транзакции канала (зеркало {@code org.ry007.vpn.ControlService}). */
    public static final int TX_APPLY = 1;
    public static final int TX_STATUS = 2;
    public static final int TX_STOP = 3;
    public static final int TX_SET_COLLECT = 4;
    public static final int TX_NET_USAGE = 5;

    private VpnApp() {}

    /**
     * @param pinnedCertSha256 закреплённые отпечатки из сборки; пустой список — отладочная сборка: тогда достаточно, чтобы
     *                         подпись пакета VPN совпала с подписью агента ({@code sameSignatureAsUs}), как в {@code CallerCheck} VPN
     */
    public static boolean trusted(String pkg, List<String> certSha256, List<String> pinnedCertSha256, boolean sameSignatureAsUs) {
        if (!PACKAGE.equals(pkg)) return false;
        if (pinnedCertSha256.isEmpty()) return sameSignatureAsUs;
        for (String c : certSha256) {
            for (String p : pinnedCertSha256) if (p.equalsIgnoreCase(c)) return true;
        }
        return false;
    }

    /** Разобрать строку свойства сборки «aa..,bb..» в список отпечатков (пустые элементы отбрасываются). */
    public static List<String> parsePins(String csv) {
        java.util.List<String> r = new java.util.ArrayList<>();
        if (csv != null) for (String p : csv.split(",")) if (!p.trim().isEmpty()) r.add(p.trim());
        return r;
    }
}
