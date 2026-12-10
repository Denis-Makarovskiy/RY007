package org.ry007.agent.setup;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Intent;
import android.net.Uri;
import android.provider.Settings;

import org.ry007.agent.Agent;
import org.ry007.agent.core.SetupChecklist;

/** Открывает нужный экран настроек для пункта списка. Экраны производителя могут не открыться: тогда общие настройки приложения. */
public final class SetupIntents {
    private SetupIntents() {}

    public static void open(Activity a, Agent agent, String itemId) {
        String pkg = a.getPackageName();
        Uri self = Uri.fromParts("package", pkg, null);
        switch (itemId) {
            case SetupChecklist.USAGE_ACCESS:
                if (!tryStart(a, new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, self))) tryStart(a, new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS));
                break;
            case SetupChecklist.BATTERY:
                if (!tryStart(a, new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, self))) {
                    tryStart(a, new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                }
                break;
            case SetupChecklist.AUTOSTART:
                boolean opened = false;
                for (String comp : agent.vendor.autostartScreens) {
                    ComponentName cn = ComponentName.unflattenFromString(comp);
                    if (cn != null && tryStart(a, new Intent().setComponent(cn))) {
                        opened = true;
                        break;
                    }
                }
                if (!opened) tryStart(a, new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, self));
                break;
            case SetupChecklist.NOTIFICATION_ACCESS:   // ADR-013
                // сразу переключатель RY007 (Android 11+), а не общий список: владелец не находил RY007 в списке (10.12.2026)
                boolean direct = android.os.Build.VERSION.SDK_INT >= 30 && tryStart(a,
                        new Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                                new ComponentName(a, org.ry007.agent.redflags.RedFlagNotificationService.class).flattenToString()));
                if (!direct && !tryStart(a, new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))) tryStart(a, new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, self));
                break;
            case SetupChecklist.ACCESSIBILITY:
                if (!tryStart(a, new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))) tryStart(a, new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, self));
                break;
            case SetupChecklist.CONTACTS:   // владелец устройства выдаёт сам; если не вышло, человек даёт право в сведениях о приложении
                tryStart(a, new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, self));
                break;
            case SetupChecklist.NOTIFICATIONS:
                tryStart(a, new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, pkg));
                break;
            default:
                tryStart(a, new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, self));
        }
    }

    private static boolean tryStart(Activity a, Intent i) {
        try {
            a.startActivity(i);
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            return false;
        }
    }
}
