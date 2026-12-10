package org.ry007.agent.redflags;

import android.app.Notification;
import android.os.Bundle;
import android.os.Parcelable;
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

    @SuppressWarnings("deprecation")
    private void handle(StatusBarNotification sbn) {
        if (sbn == null) return;
        String pkg = sbn.getPackageName();
        RedFlagRuntime rt = RedFlagRuntime.get(this);
        if (!rt.watches(pkg)) return;   // чужие уведомления не читаем вовсе
        Notification n = sbn.getNotification();
        if (n == null || n.extras == null) return;
        if ((n.flags & (Notification.FLAG_GROUP_SUMMARY | Notification.FLAG_ONGOING_EVENT)) != 0) return;   // сводки и «идёт звонок»
        Bundle ex = n.extras;
        RedFlagRuntime.Notice notice = new RedFlagRuntime.Notice(pkg, str(ex, Notification.EXTRA_TITLE), str(ex, Notification.EXTRA_TEXT),
                str(ex, Notification.EXTRA_BIG_TEXT), str(ex, Notification.EXTRA_CONVERSATION_TITLE),
                ex.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false));
        Parcelable[] msgs = ex.getParcelableArray(Notification.EXTRA_MESSAGES);
        if (msgs != null) {
            for (Parcelable p : msgs) {
                if (!(p instanceof Bundle)) continue;
                Bundle m = (Bundle) p;
                CharSequence text = m.getCharSequence("text");
                if (text != null) notice.messageTexts.add(text.toString());
                String sender = null;
                Parcelable person = m.getParcelable("sender_person");
                if (person instanceof android.app.Person && ((android.app.Person) person).getName() != null) {
                    sender = ((android.app.Person) person).getName().toString();
                } else if (m.getCharSequence("sender") != null) {
                    sender = m.getCharSequence("sender").toString();
                }
                if (sender != null && !sender.trim().isEmpty()) notice.messageSenders.add(sender);
            }
        }
        rt.onNotice(notice);
    }

    private static String str(Bundle b, String key) {
        CharSequence cs = b.getCharSequence(key);
        return cs == null ? null : cs.toString();
    }
}
