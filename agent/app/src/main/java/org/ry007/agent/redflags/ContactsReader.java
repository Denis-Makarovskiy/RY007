package org.ry007.agent.redflags;

import android.content.Context;
import android.database.Cursor;
import android.provider.ContactsContract;

import org.ry007.agent.AgentLog;
import org.ry007.agent.core.ContactIndex;

import java.util.ArrayList;
import java.util.List;

/**
 * Читает имена и номера из контактов телефона для {@link ContactIndex} (ADR-013). Кэш на 10 минут. Нет права или чтение
 * упало — {@code null} («контактов не знаем»): сигналов «незнакомый контакт» тогда нет, а не «все незнакомые».
 * Содержимое контактов остаётся в памяти телефона и никуда не отправляется.
 */
final class ContactsReader {
    private static final long TTL_MS = 10 * 60_000L;
    private static final int MAX_ROWS = 20000;

    private final Context c;
    private ContactIndex cached;
    private long loadedAt;
    private boolean failedLast;

    ContactsReader(Context c) {
        this.c = c;
    }

    boolean lastReadFailed() {
        return failedLast;
    }

    synchronized ContactIndex index(long nowMs) {
        if (!RedFlagAccess.contacts(c)) {
            cached = null;
            return null;
        }
        if (cached != null && nowMs >= loadedAt && nowMs - loadedAt < TTL_MS) return cached;
        try {
            List<String> names = new ArrayList<>();
            List<String> phones = new ArrayList<>();
            List<String[]> pairs = new ArrayList<>();
            query(ContactsContract.Contacts.CONTENT_URI, new String[]{ContactsContract.Contacts.DISPLAY_NAME}, names, null, null);
            query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    new String[]{ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER}, names, phones, pairs);
            cached = ContactIndex.of(names, phones, pairs);
            loadedAt = nowMs;
            failedLast = false;
        } catch (RuntimeException e) {
            AgentLog.e("contacts read", e);
            failedLast = true;
            cached = null;
        }
        return cached;
    }

    private void query(android.net.Uri uri, String[] projection, List<String> names, List<String> phones, List<String[]> pairs) {
        try (Cursor cur = c.getContentResolver().query(uri, projection, null, null, null)) {
            if (cur == null) throw new IllegalStateException("contacts cursor null");
            int rows = 0;
            while (cur.moveToNext() && rows++ < MAX_ROWS) {
                String n = cur.getString(0);
                if (n != null) names.add(n);
                if (phones != null && cur.getColumnCount() > 1) {
                    String p = cur.getString(1);
                    if (p != null) {
                        phones.add(p);
                        if (pairs != null) pairs.add(new String[]{n, p});
                    }
                }
            }
        }
    }
}
