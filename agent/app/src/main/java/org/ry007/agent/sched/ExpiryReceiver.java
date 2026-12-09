package org.ry007.agent.sched;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Будильник на момент истечения ближайшей меры (по серверному времени): пересчитать и снять истёкшее без сети. */
public class ExpiryReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(final Context context, Intent intent) {
        final PendingResult pending = goAsync();
        new Thread(() -> {
            try {
                Boot.tick(context);
            } finally {
                pending.finish();
            }
        }, "ry007-expiry").start();
    }
}
