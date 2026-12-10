package org.ry007.agent.pairing;

import android.app.admin.DevicePolicyManager;
import android.content.Intent;
import android.os.Build;
import android.os.PersistableBundle;

import org.ry007.agent.Agent;
import org.ry007.agent.core.ServerUrl;

/**
 * Параметры из QR (EXTRA_PROVISIONING_ADMIN_EXTRAS_BUNDLE). Приходят только при физической настройке нового телефона.
 * Ключи: SERVER_URL (https), PUBLIC_KEY_SHA256 (отпечаток ключа подписи: в боевой сборке обязателен, без него привязка отказывает; отладочной можно без него), LOCATION_INTERVAL_MINUTES,
 * DEV_ALLOW_DEBUGGING ("1" оставляет отладку по USB включаемой; боевой QR этот ключ не содержит).
 */
public final class ProvisioningExtras {
    public static final String SERVER_URL = "org.ry007.agent.SERVER_URL";
    public static final String PUBLIC_KEY_SHA256 = "org.ry007.agent.PUBLIC_KEY_SHA256";
    public static final String LOCATION_INTERVAL_MINUTES = "org.ry007.agent.LOCATION_INTERVAL_MINUTES";
    public static final String DEV_ALLOW_DEBUGGING = "org.ry007.agent.DEV_ALLOW_DEBUGGING";

    private ProvisioningExtras() {}

    @SuppressWarnings("deprecation")
    public static PersistableBundle fromIntent(Intent intent) {
        if (intent == null) return null;
        if (Build.VERSION.SDK_INT >= 33) {
            return intent.getParcelableExtra(DevicePolicyManager.EXTRA_PROVISIONING_ADMIN_EXTRAS_BUNDLE, PersistableBundle.class);
        }
        return intent.getParcelableExtra(DevicePolicyManager.EXTRA_PROVISIONING_ADMIN_EXTRAS_BUNDLE);
    }

    public static void store(Agent agent, PersistableBundle b) {
        if (b == null) return;
        String url = ServerUrl.normalize(b.getString(SERVER_URL), agent.isDebuggableBuild());
        if (url != null) agent.state.put("server_url", url);
        String pin = b.getString(PUBLIC_KEY_SHA256);
        if (pin != null && pin.matches("^[0-9a-fA-F]{64}$")) agent.state.put("key_pin_sha256", pin.toLowerCase(java.util.Locale.ROOT));
        // Начальное значение до первой проверенной политики; дальше период задаёт сервер (device.location, ADR-015)
        int loc = org.ry007.agent.core.LocationPolicy.parseExtra(b.getString(LOCATION_INTERVAL_MINUTES));
        if (loc != org.ry007.agent.core.LocationPolicy.INVALID) agent.state.putLong(org.ry007.agent.core.LocationPolicy.K_INTERVAL, loc);
        if ("1".equals(b.getString(DEV_ALLOW_DEBUGGING))) agent.state.put("dev_allow_debugging", "1");
    }
}
