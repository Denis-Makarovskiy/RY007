package org.ry007.agent.redflags;

import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import org.ry007.agent.Agent;
import org.ry007.agent.AgentLog;

/**
 * Читает текст входящих уведомлений мессенджеров (ADR-013). Берутся только заголовок, текст, расширенный текст, название беседы и
 * сообщения MessagingStyle, и только от приложений из списка политики: остальные уведомления даже не открываются.
 * Доступ к уведомлениям включает человек в настройках; владелец устройства молча включить его не может.
 */
public class RedFlagNotificationService extends NotificationListenerService {
    static volatile boolean connected;

    public static boolean isConnected() {
        return connected;
    }

    @Override
    public void onListenerConnected() {
        connected = true;
    }

    @Override
    public void onListenerDisconnected() {
        connected = false;
        Agent.get(this).eventThrottled("rf_listener_down", "disconnected", 3_600_000L);
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        try {
            handle(sbn);
        } catch (RuntimeException e) {
            AgentLog.e("notification handle", e);
        }
    }

    private void handle(StatusBarNotification sbn) {
        if (sbn == null) return;
        String pkg = sbn.getPackageName();
        RedFlagRuntime rt = RedFlagRuntime.get(this);
        if (!rt.watches(pkg)) return;   // чужие уведомления не читаем вовсе
        RedFlagRuntime.Notice notice = NoticeExtract.fromNotification(pkg, sbn.getNotification(), "notif");
        if (notice == null) return;
        rt.onNotice(notice);
    }
}
