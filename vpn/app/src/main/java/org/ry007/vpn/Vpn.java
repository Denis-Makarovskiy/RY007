package org.ry007.vpn;

import android.content.Context;
import android.content.pm.PackageManager;

import org.json.JSONObject;
import org.ry007.agent.pairing.KeystoreSecretBox;
import org.ry007.vpn.core.ConfigVault;
import org.ry007.vpn.core.VpnConfigVerifier;

import java.io.File;

/** Общие объекты процесса VPN: ядро, хранилище, текущее состояние для агента. Один процесс, одна служба. */
final class Vpn {
    static final String AGENT_PACKAGE = "org.ry007.agent";
    static final String KEY_ALIAS = "ry007_vpn_vault";

    static volatile CoreEngine engine = newEngine();
    private static volatile String state = "stopped";
    private static volatile String reason = "";
    private static volatile long sinceServerMs;
    // Диагностика пробы сервера (ADR-008): код последней неудачи, текущая точка входа, перезапуски ядра в open
    private static volatile String probeError;
    private static volatile String endpoint;
    private static volatile long openSinceElapsed;   // elapsedRealtime перехода в open; 0 — не в open
    private static volatile int openRestarts;
    private static volatile int restartsTotal;

    private Vpn() {}

    private static CoreEngine newEngine() {
        try {   // GoCoreEngine есть только в сборке с libs/xraycore.aar
            return (CoreEngine) Class.forName("org.ry007.vpn.GoCoreEngine").getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException | LinkageError e) {
            return new UnavailableCoreEngine();
        }
    }

    static ConfigVault vault(Context c) {
        return new ConfigVault(new File(c.getNoBackupFilesDir(), "vault.bin"), new KeystoreSecretBox(KEY_ALIAS));
    }

    /**
     * Флаг сбора сети по приложениям (ADR-017 п. 3). Его передаёт только агент (проверенный вызывающий) из подписанной политики
     * {@code device.collect.domains}; хранится в файле без резервного копирования. Нет файла — выключено.
     */
    static synchronized boolean collectDomains(Context c) {
        File f = new File(c.getNoBackupFilesDir(), "collect_domains");
        try {
            return f.isFile() && new String(java.nio.file.Files.readAllBytes(f.toPath()), java.nio.charset.StandardCharsets.UTF_8).trim().equals("1");
        } catch (java.io.IOException | RuntimeException e) {
            return false;
        }
    }

    /** Сохранить флаг и сразу применить к ядру. false — сохранить не удалось (тогда ядру говорим «выключено»). */
    static synchronized boolean setCollectDomains(Context c, boolean on) {
        File f = new File(c.getNoBackupFilesDir(), "collect_domains");
        boolean saved = true;
        try {
            java.nio.file.Files.write(f.toPath(), (on ? "1" : "0").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (java.io.IOException | RuntimeException e) {
            saved = false;
        }
        try {
            engine.setCollectDomains(on && saved);
        } catch (RuntimeException ignore) { /* ядра нет: применится при запуске службы */ }
        return saved;
    }

    /** Привести ядро в соответствие с сохранённым флагом (запуск службы, замена конфигурации). */
    static void applyCollectDomains(Context c) {
        try {
            engine.setCollectDomains(collectDomains(c));
        } catch (RuntimeException ignore) { /* заглушка */ }
    }

    /**
     * Итоги сети за закрытые часы для агента: JSON-массив или код сбоя без «[» в начале ({@code core_unavailable},
     * {@code stats_failed}). Забирает и стирает: агент сразу ставит их в очередь сигналов.
     */
    static String takeNetUsage() {
        if (!engine.available()) return "core_unavailable";
        try {
            String s = engine.takeNetUsage();
            return s != null && s.startsWith("[") ? s : "stats_failed";
        } catch (RuntimeException e) {
            return "stats_failed";
        }
    }

    static boolean isAgentCaller(Context c, int uid) {
        PackageManager pm = c.getPackageManager();
        String[] pkgs = pm.getPackagesForUid(uid);
        if (pkgs == null) return false;
        for (String p : pkgs) {
            if (Callers.allowed(c, p)) return true;
        }
        return false;
    }

    static void setProbeError(String code) {
        probeError = code;
    }

    static void setEndpoint(String id) {
        endpoint = id;
    }

    /** @param sinceElapsed elapsedRealtime начала open (0 — не open) */
    static void setOpenDiag(long sinceElapsed, int restarts, int total) {
        openSinceElapsed = sinceElapsed;
        openRestarts = restarts;
        restartsTotal = total;
    }

    /** Состояние: stopped | starting | up | controls_only | open (сервер недоступен, меры работают) | error. «unknown» — нет данных. */
    static synchronized void setState(String s, String r) {
        state = s;
        reason = r == null ? "" : r;
    }

    /**
     * JSON состояния для агента: только числа и короткие коды, без имён и приложений. {@code engine}: xray — ядро собрано,
     * none — заглушка. {@code tunnel} и {@code config_version} — из последней принятой и заново проверенной конфигурации
     * (нет конфигурации или она не проходит проверку — полей нет, это «неизвестно»).
     */
    static String statusJson(Context c) {
        try {
            JSONObject o = new JSONObject().put("state", state).put("reason", reason).put("core", engine.available())
                    .put("running", engine.running()).put("collect_domains", collectDomains(c)).put("engine", engine.available() ? "xray" : "none");
            try {
                ConfigVault.Stored st = vault(c).load();
                if (st != null) {
                    VpnConfigVerifier.Result r = VpnConfigVerifier.verify(st.responseJson, st.publicKey, st.keyId, st.deviceId, 0);
                    if (r.ok()) o.put("config_version", r.config.contentVersion).put("tunnel", r.config.hasTunnel());
                }
            } catch (Exception ignore) { /* без конфигурации в ответе */ }
            String pe = probeError, ep = endpoint;
            if (pe != null) o.put("probe_error", pe);   // нет поля — последняя проба удалась или ещё не было
            if (ep != null) o.put("endpoint", ep);
            long since = openSinceElapsed;
            if (since > 0 && "open".equals(state)) {
                o.put("open_restarts", openRestarts).put("restarts_total", restartsTotal)
                        .put("open_seconds", Math.max(0L, (android.os.SystemClock.elapsedRealtime() - since) / 1000L));
            }
            try {
                o.put("stats", new JSONObject(engine.controlStats()));
            } catch (Exception ignore) {
                o.put("stats", new JSONObject());
            }
            return o.toString();
        } catch (Exception e) {
            return "{\"state\":\"unknown\"}";
        }
    }
}
