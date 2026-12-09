package org.ry007.agent.sched;

import android.content.Context;

import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;

import java.util.concurrent.TimeUnit;

/** Расписание синхронизации (WorkManager): раз в 15 минут при сети и по требованию. Минутный тик и будильники — в Boot/WatchService. */
public final class SyncScheduler {
    private static final String PERIODIC = "ry007-sync";
    private static final String NOW = "ry007-sync-now";

    private SyncScheduler() {}

    private static Constraints net() {
        return new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build();
    }

    public static void schedule(Context c) {
        PeriodicWorkRequest req = new PeriodicWorkRequest.Builder(SyncWorker.class, 15, TimeUnit.MINUTES).setConstraints(net()).build();
        WorkManager.getInstance(c).enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, req);
    }

    /** Внеочередной проход через {@code minutes} минут (проверить, поднялся ли VPN после переключения). Повторные вызовы не множатся. */
    public static void runSoon(Context c, int minutes) {
        OneTimeWorkRequest req = new OneTimeWorkRequest.Builder(SyncWorker.class).setConstraints(net())
                .setInitialDelay(minutes, TimeUnit.MINUTES).build();
        WorkManager.getInstance(c).enqueueUniqueWork("ry007-vpn-recheck", ExistingWorkPolicy.APPEND_OR_REPLACE, req);
    }

    public static void runNow(Context c) {
        OneTimeWorkRequest req = new OneTimeWorkRequest.Builder(SyncWorker.class).setConstraints(net()).build();
        WorkManager.getInstance(c).enqueueUniqueWork(NOW, ExistingWorkPolicy.KEEP, req);
    }
}
