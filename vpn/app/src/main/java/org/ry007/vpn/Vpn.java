package org.ry007.vpn;

import android.content.Context;
import android.content.pm.PackageManager;

import org.json.JSONObject;
import org.ry007.agent.pairing.KeystoreSecretBox;
import org.ry007.vpn.core.ConfigVault;

import java.io.File;

/** Общие объекты процесса VPN: ядро, хранилище, текущее состояние для агента. Один процесс, одна служба. */
final class Vpn {
    static final String AGENT_PACKAGE = "org.ry007.agent";
    static final String KEY_ALIAS = "ry007_vpn_vault";

    static volatile CoreEngine engine = newEngine();
    private static volatile String state = "stopped";
    private static volatile String reason = "";
    private static volatile long sinceServerMs;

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

    static boolean isAgentCaller(Context c, int uid) {
        PackageManager pm = c.getPackageManager();
        String[] pkgs = pm.getPackagesForUid(uid);
        if (pkgs == null) return false;
        for (String p : pkgs) {
            if (Callers.allowed(c, p)) return true;
        }
        return false;
    }

    /** Состояние: stopped | starting | up | controls_only | open (сервер недоступен, меры работают) | error. «unknown» — нет данных. */
    static synchronized void setState(String s, String r) {
        state = s;
        reason = r == null ? "" : r;
    }

    /** JSON состояния для агента: только числа и короткие коды, без имён и приложений. */
    static String statusJson(Context c) {
        try {
            JSONObject o = new JSONObject().put("state", state).put("reason", reason).put("core", engine.available())
                    .put("running", engine.running());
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
