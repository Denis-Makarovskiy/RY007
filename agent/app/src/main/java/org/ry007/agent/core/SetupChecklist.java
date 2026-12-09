package org.ry007.agent.core;

import java.util.ArrayList;
import java.util.List;

/** Что ещё надо включить вручную после установки. Чистая логика: Android-часть читает факты и открывает нужные экраны. */
public final class SetupChecklist {
    public static final String USAGE_ACCESS = "usage_access";
    public static final String BATTERY = "battery_unrestricted";
    public static final String AUTOSTART = "autostart";
    public static final String NOTIFICATIONS = "notifications";
    public static final String LOCATION = "location";

    public static final class Item {
        public final String id;
        public final boolean done;      // false — надо сделать; null-подобного нет: «неизвестно» = false для того, что прочитать нельзя
        public final boolean verifiable; // можно ли состояние прочитать (Автозапуск Xiaomi прочитать нельзя)
        public final boolean required;

        Item(String id, boolean done, boolean verifiable, boolean required) {
            this.id = id;
            this.done = done;
            this.verifiable = verifiable;
            this.required = required;
        }
    }

    public static final class Facts {
        public boolean usageAccess;
        public boolean batteryUnrestricted;
        public boolean notifications;
        public boolean location;
        public boolean autostartConfirmedByUser;
    }

    private SetupChecklist() {}

    public static List<Item> build(Facts f, VendorProfile vendor) {
        List<Item> r = new ArrayList<>();
        r.add(new Item(USAGE_ACCESS, f.usageAccess, true, true));       // без него нет ни app_usage, ни экранов перед запуском
        r.add(new Item(BATTERY, f.batteryUnrestricted, true, false));
        if (!vendor.autostartScreens.isEmpty()) r.add(new Item(AUTOSTART, f.autostartConfirmedByUser, false, false));
        r.add(new Item(NOTIFICATIONS, f.notifications, true, false));
        r.add(new Item(LOCATION, f.location, true, false));
        return r;
    }

    /** Все обязательные пункты выполнены. */
    public static boolean requiredDone(List<Item> items) {
        for (Item i : items) if (i.required && !i.done) return false;
        return true;
    }

    /** Коды невыполненных пунктов для события setup_incomplete: через подчёркивание, не длиннее 40 знаков. */
    public static String missingCode(List<Item> items) {
        StringBuilder sb = new StringBuilder();
        for (Item i : items) {
            if (i.done || (!i.required && !i.verifiable)) continue;
            String part = i.id.equals(USAGE_ACCESS) ? "usage" : i.id.equals(BATTERY) ? "battery" : i.id.equals(NOTIFICATIONS) ? "notif"
                    : i.id.equals(LOCATION) ? "loc" : i.id;
            if (sb.length() > 0) sb.append('_');
            sb.append(part);
        }
        String s = sb.toString();
        return s.length() > 40 ? s.substring(0, 40) : s;
    }
}
