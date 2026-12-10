package org.ry007.agent.redflags;

import android.Manifest;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.provider.Settings;

/**
 * Что из нужного для красных флажков (ADR-013) выдано на телефоне. Доступ к уведомлениям и служба специальных возможностей
 * владельцем устройства молча не включаются (на большинстве версий Android): их включает человек, а мы только читаем состояние.
 */
public final class RedFlagAccess {
    private RedFlagAccess() {}

    public static ComponentName notificationService(Context c) {
        return new ComponentName(c, RedFlagNotificationService.class);
    }

    public static ComponentName accessibilityService(Context c) {
        return new ComponentName(c, RedFlagAccessibilityService.class);
    }

    public static boolean notificationAccess(Context c) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        return nm != null && nm.isNotificationListenerAccessGranted(notificationService(c));
    }

    public static boolean accessibility(Context c) {
        try {
            if (Settings.Secure.getInt(c.getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, 0) != 1) return false;
            String list = Settings.Secure.getString(c.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (list == null || list.isEmpty()) return false;
            ComponentName ours = accessibilityService(c);
            for (String part : list.split(":")) {
                ComponentName cn = ComponentName.unflattenFromString(part);
                if (ours.equals(cn)) return true;
            }
            return false;
        } catch (RuntimeException e) {
            return false;   // не смогли прочитать — не выдано (на сервер уйдёт «нет», а не «да»)
        }
    }

    public static boolean contacts(Context c) {
        return c.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED;
    }
}
