package org.ry007.agent.sched;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Загрузка телефона и обновление пакета: сразу вернуть меры по сохранённой политике, запустить службу и расписание. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(final Context context, Intent intent) {
        final PendingResult pending = goAsync();
        final String action = intent == null ? "" : String.valueOf(intent.getAction());
        new Thread(() -> {
            try {
                Boot.start(context, action.contains("BOOT") ? "boot" : "package_replaced");
            } finally {
                pending.finish();
            }
        }, "ry007-boot").start();
    }
}
