package org.ry007.agent.core;

import java.util.List;
import java.util.Locale;

/**
 * Решения установки и обновления APK (S3-RELEASE, S1F-VPN-INSTALL, ADR-008): нужно ли ставить, не рано ли повторять после сбоя,
 * подходит ли скачанный файл. Чистая логика: скачивание и PackageInstaller живут в {@code org.ry007.agent.dpc.ApkInstaller}.
 * Пакет и сертификат проверяются по скачанному файлу до установки; Android сам не даст поставить поверх пакет с другой подписью,
 * но агент не должен ни ставить чужой пакет под видом VPN, ни тратить на это канал.
 */
public final class ApkUpdate {
    public enum Verdict { NOTHING, INSTALL, WAIT }

    public static final long MAX_APK_BYTES = 150L * 1024 * 1024;
    public static final int MAX_REDIRECTS = 5;
    /** Адреса хранилища после перенаправления содержат длинную подписанную строку запроса. */
    public static final int MAX_REDIRECT_URL = 2048;
    static final long BACKOFF_FIRST_MS = 30L * 60_000;
    static final long BACKOFF_MAX_MS = 24L * 3_600_000;

    private ApkUpdate() {}

    /**
     * @param installedVersionCode версия установленного пакета; {@code -1}, если пакета нет
     * @param key                  ключ состояния цели ("vpn" или "agent")
     */
    public static Verdict decide(ApkOffer offer, long installedVersionCode, KeyValueStore st, String key, long nowMs) {
        if (offer == null) return Verdict.NOTHING;
        if (installedVersionCode >= offer.versionCode) {   // уже стоит такая или новее: понижать версию не умеем и не должны
            clearFailure(st, key);
            return Verdict.NOTHING;
        }
        if (st.getLong(k(key, "fail_code"), 0) != offer.versionCode) return Verdict.INSTALL;   // для этой версии сбоев не было
        long n = st.getLong(k(key, "fail_n"), 0);
        long at = st.getLong(k(key, "fail_at"), 0);
        if (n <= 0 || at <= 0 || nowMs < at) return Verdict.INSTALL;   // часы ушли назад: не застреваем в ожидании
        return nowMs - at >= backoffMs(n) ? Verdict.INSTALL : Verdict.WAIT;
    }

    /** Ожидание после n-го подряд сбоя той же версии: 30 минут, час, два... не больше суток. */
    public static long backoffMs(long failures) {
        long ms = BACKOFF_FIRST_MS;
        for (long i = 1; i < failures && ms < BACKOFF_MAX_MS; i++) ms *= 2;
        return Math.min(ms, BACKOFF_MAX_MS);
    }

    public static void recordFailure(KeyValueStore st, String key, long versionCode, long nowMs) {
        long same = st.getLong(k(key, "fail_code"), 0) == versionCode ? st.getLong(k(key, "fail_n"), 0) : 0;
        st.putLong(k(key, "fail_code"), versionCode);
        st.putLong(k(key, "fail_n"), same + 1);
        st.putLong(k(key, "fail_at"), nowMs);
    }

    public static void clearFailure(KeyValueStore st, String key) {
        if (st.get(k(key, "fail_code")) == null) return;
        st.remove(k(key, "fail_code"));
        st.remove(k(key, "fail_n"));
        st.remove(k(key, "fail_at"));
    }

    private static String k(String key, String what) {
        return "apk_" + key + "_" + what;
    }

    /**
     * Проверка скачанного файла. Возвращает null, если всё сходится, иначе короткий код причины [a-z0-9_].
     *
     * @param pins     закреплённые отпечатки сертификата подписи цели; пусто — отладка: тогда подпись файла должна совпасть
     *                 с подписью самого агента ({@code ownCerts})
     * @param fileCerts отпечатки всех подписантов файла (SHA-256, hex)
     */
    public static String verifyFile(String expectedPkg, ApkOffer offer, String actualSha256, String actualPkg, long actualVersionCode,
                                    List<String> fileCerts, List<String> pins, List<String> ownCerts) {
        if (actualSha256 == null || !actualSha256.toLowerCase(Locale.ROOT).equals(offer.sha256)) return "digest_mismatch";
        if (!expectedPkg.equals(actualPkg)) return "package_mismatch";
        if (actualVersionCode != offer.versionCode) return "version_mismatch";
        if (fileCerts == null || fileCerts.isEmpty()) return "no_cert";
        List<String> allowed = pins.isEmpty() ? ownCerts : pins;
        if (allowed == null || allowed.isEmpty()) return "cert_unpinned";
        for (String c : fileCerts) {   // каждый подписант файла должен быть закреплённым
            boolean ok = false;
            for (String p : allowed) if (p.equalsIgnoreCase(c)) ok = true;
            if (!ok) return "cert_mismatch";
        }
        return null;
    }

    /**
     * Адрес следующего шага при перенаправлении (адреса релизов на GitHub отдаются через перенаправление на хранилище).
     * Только https; относительный адрес разрешается от текущего; всё остальное — null (отказ).
     */
    public static String redirectTarget(String currentUrl, String location) {
        if (location == null || location.isEmpty()) return null;
        String next;
        if (location.startsWith("https://")) next = location;
        else if (location.startsWith("/") && !location.startsWith("//")) {
            int schemeEnd = currentUrl.indexOf("://") + 3;
            int slash = currentUrl.indexOf('/', schemeEnd);
            next = (slash < 0 ? currentUrl : currentUrl.substring(0, slash)) + location;
        } else return null;
        return ApkOffer.validUrl(next, MAX_REDIRECT_URL) ? next : null;
    }

    /** Код причины по статусу PackageInstaller (значения {@code PackageInstaller.STATUS_*}, зафиксированы в API). */
    public static String installReason(int status) {
        switch (status) {
            case 0: return "ok";
            case -1: return "needs_user_action";   // тихой установки не вышло: подтверждение не показываем, ставить должен владелец устройства
            case 1: return "install_failure";
            case 2: return "install_blocked";
            case 3: return "install_aborted";
            case 4: return "install_invalid";
            case 5: return "install_conflict";
            case 6: return "install_storage";
            case 7: return "install_incompatible";
            case 8: return "install_timeout";
            default: return "install_status_" + Math.max(0, Math.min(status, 99));
        }
    }

    /** Ключи состояния установки, идущей прямо сейчас (результат приходит позже, в приёмник). */
    public static String pendingCodeKey(String key) { return k(key, "pending_code"); }

    public static String pendingAtKey(String key) { return k(key, "pending_at"); }

    public static final long PENDING_TIMEOUT_MS = 10L * 60_000;

    public static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        return sb.toString();
    }
}
