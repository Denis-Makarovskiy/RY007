package org.ry007.agent.core;

import java.util.regex.Pattern;

/** Поля device_state версии 2 (ADR-017 п. 6): часовой пояс, источник зарядки, наушники. Чистая логика: числа Android приходят снаружи. */
public final class DeviceExtras {
    private DeviceExtras() {}

    /** Шаблон сервера (schemas.py, DeviceStateEvent.timezone). */
    private static final Pattern TZ = Pattern.compile("^[A-Za-z_]+(/[A-Za-z0-9_+-]+){0,2}$");

    /** IANA-идентификатор или null (пустой, длиннее 64 или не по шаблону, например «GMT+03:00»: поле не посылаем). */
    public static String timezone(String id) {
        if (id == null || id.length() > 64 || !TZ.matcher(id).matches()) return null;
        return id;
    }

    // BatteryManager.BATTERY_PLUGGED_*
    private static final int PLUGGED_AC = 1, PLUGGED_USB = 2, PLUGGED_WIRELESS = 4, PLUGGED_DOCK = 8;

    /** @param plugged EXTRA_PLUGGED; отрицательное — неизвестно (null, поле не посылается). Док считаем сетью (ac). */
    public static String chargingSource(int plugged) {
        if (plugged < 0) return null;
        if ((plugged & PLUGGED_AC) != 0 || (plugged & PLUGGED_DOCK) != 0) return "ac";
        if ((plugged & PLUGGED_WIRELESS) != 0) return "wireless";
        if ((plugged & PLUGGED_USB) != 0) return "usb";
        return "none";
    }

    // AudioDeviceInfo.TYPE_*
    private static final int WIRED_HEADSET = 3, WIRED_HEADPHONES = 4, BLUETOOTH_SCO = 7, BLUETOOTH_A2DP = 8, USB_HEADSET = 22,
            BLE_HEADSET = 26;

    /**
     * @param outputTypes типы выходных устройств AudioManager.getDevices(GET_DEVICES_OUTPUTS); null — не удалось узнать.
     * @return wired | bluetooth | none | unknown. Проводные важнее беспроводных (звук идёт на них).
     */
    public static String headphones(int[] outputTypes) {
        if (outputTypes == null) return "unknown";
        boolean bt = false;
        for (int t : outputTypes) {
            if (t == WIRED_HEADSET || t == WIRED_HEADPHONES || t == USB_HEADSET) return "wired";
            if (t == BLUETOOTH_A2DP || t == BLUETOOTH_SCO || t == BLE_HEADSET) bt = true;
        }
        return bt ? "bluetooth" : "none";
    }
}
