package org.ry007.agent.redflags;

import android.app.Notification;
import android.os.Bundle;
import android.os.Parcelable;

/**
 * Общее чтение уведомления для обоих источников (ADR-013): службы уведомлений и службы специальных возможностей
 * (событие TYPE_NOTIFICATION_STATE_CHANGED). Берутся только заголовок, текст, расширенный текст, название беседы и сообщения
 * MessagingStyle; сводки группы и «идёт звонок» пропускаются. Пакет здесь не проверяется: вызывающий уже сверил его со списком политики.
 */
final class NoticeExtract {
    private NoticeExtract() {
    }

    /** null — уведомление пропускается (нет extras, сводка группы, постоянное). */
    static RedFlagRuntime.Notice fromNotification(String pkg, Notification n, String source) {
        if (n == null || n.extras == null) return null;
        if ((n.flags & (Notification.FLAG_GROUP_SUMMARY | Notification.FLAG_ONGOING_EVENT)) != 0) return null;
        return fromExtras(pkg, n.extras, source);
    }

    @SuppressWarnings("deprecation")
    static RedFlagRuntime.Notice fromExtras(String pkg, Bundle ex, String source) {
        RedFlagRuntime.Notice notice = new RedFlagRuntime.Notice(pkg, str(ex, Notification.EXTRA_TITLE), str(ex, Notification.EXTRA_TEXT),
                str(ex, Notification.EXTRA_BIG_TEXT), str(ex, Notification.EXTRA_CONVERSATION_TITLE),
                ex.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false));
        notice.source = source;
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
        return notice;
    }

    private static String str(Bundle b, String key) {
        CharSequence cs = b.getCharSequence(key);
        return cs == null ? null : cs.toString();
    }
}
