package org.ry007.agent.setup;

import android.Manifest;
import android.app.NotificationManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.PowerManager;

import org.ry007.agent.Agent;
import org.ry007.agent.core.SetupChecklist;
import org.ry007.agent.signals.SignalCollector;

/** Читает с телефона факты для {@link SetupChecklist}. */
public final class SetupFacts {
    private SetupFacts() {}

    public static SetupChecklist.Facts read(Agent agent) {
        Context c = agent.context;
        SetupChecklist.Facts f = new SetupChecklist.Facts();
        f.usageAccess = SignalCollector.usageAccessGranted(c);
        PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
        f.batteryUnrestricted = pm != null && pm.isIgnoringBatteryOptimizations(c.getPackageName());
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        f.notifications = nm != null && nm.areNotificationsEnabled();
        f.location = c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        f.autostartConfirmedByUser = "1".equals(agent.state.get("autostart_confirmed"));   // прочитать нельзя: отмечает пользователь
        return f;
    }
}
