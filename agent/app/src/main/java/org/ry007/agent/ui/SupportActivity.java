package org.ry007.agent.ui;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.LinearLayout;

import org.ry007.agent.AgentLog;
import org.ry007.agent.T;

/**
 * Экран поддержки при суициде и самоповреждении (ТЗ «Красные флажки», ADR-013): тёплый текст, кнопка звонка на телефон доверия
 * из политики и экстренная служба. Это окно помощи, а не мера: оно показывается без кода доступа (ADR-012 п. 6), как окна
 * принуждения. Номер даёт сервер в подписанной политике; нет номера, остаётся только экстренная служба.
 * RY007-ASSUMPTION: запуск из фоновой службы Android 10+ может быть заблокирован системой; поэтому всегда ещё и уведомление,
 * по нажатию на которое открывается этот же экран. На живом телефоне не проверено.
 */
public class SupportActivity extends Activity {
    static final String EXTRA_LABEL = "label";
    static final String EXTRA_PHONE = "phone";
    private static final String CHANNEL = "ry007_support";
    private static final int NOTIF_ID = 7008;
    public static final String EMERGENCY_NUMBER = "112";

    /** @return true, если экран запущен напрямую (уведомление-запасной путь ставится в любом случае) */
    public static boolean show(Context c, String label, String phone) {
        Intent i = new Intent(c, SupportActivity.class).putExtra(EXTRA_LABEL, label).putExtra(EXTRA_PHONE, phone)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        boolean started = false;
        try {
            c.startActivity(i);
            started = true;
        } catch (RuntimeException e) {
            AgentLog.e("support start", e);
        }
        try {
            notifyFallback(c, i);
        } catch (RuntimeException e) {
            AgentLog.e("support notify", e);
        }
        return started;
    }

    private static void notifyFallback(Context c, Intent open) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "RY007: поддержка", NotificationManager.IMPORTANCE_HIGH));
        PendingIntent pi = PendingIntent.getActivity(c, 0, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(c, CHANNEL).setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(T.SUPPORT_NOTIF_TITLE).setContentText(T.SUPPORT_NOTIF_TEXT).setContentIntent(pi).setAutoCancel(true).build();
        nm.notify(NOTIF_ID, n);
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setShowWhenLocked(true);
        render(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        render(intent);
    }

    private void render(Intent in) {
        String label = in.getStringExtra(EXTRA_LABEL);
        String phone = in.getStringExtra(EXTRA_PHONE);
        LinearLayout col = UiKit.column(this);
        col.addView(UiKit.title(this, T.SUPPORT_TITLE));
        col.addView(UiKit.text(this, T.SUPPORT_BODY, 18, false));
        col.addView(UiKit.spacer(this, 16));
        if (phone != null && !phone.isEmpty()) {
            col.addView(UiKit.button(this, T.supportCall(label, phone), v -> dial(phone)));
        } else {
            col.addView(UiKit.text(this, T.SUPPORT_NO_LINE, 16, false));
        }
        col.addView(UiKit.button(this, T.SUPPORT_CALL_EMERGENCY, v -> dial(EMERGENCY_NUMBER)));
        col.addView(UiKit.button(this, T.SUPPORT_CLOSE, v -> finish()));
        setContentView(UiKit.scroll(this, col));
    }

    /** Открывает набор номера, не звонит сам: решение позвонить остаётся за человеком. */
    private void dial(String number) {
        try {
            startActivity(new Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number, null)));
        } catch (RuntimeException e) {
            AgentLog.e("support dial", e);
        }
    }
}
