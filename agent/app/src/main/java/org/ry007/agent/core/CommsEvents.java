package org.ry007.agent.core;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * События связи без текста (ADR-017 п. 5): {@code call}, {@code sms}, {@code msg_count}. Формат строго по server/ry007/schemas.py
 * (CallEvent, SmsEvent, MsgCountEvent). Известный контакт идёт именем и без номера; неизвестный — маской номера
 * {@code ^\+?[0-9]{0,4}…[0-9]{2,4}$}: код страны (до 4 цифр), «…», последние 4 цифры (у коротких номеров 2-3). Номер целиком и текст
 * никогда не попадают в событие. Чистая логика, без android.*. Всё, что пришло из журналов телефона, — данные: чистится от
 * управляющих знаков и обрезается.
 */
public final class CommsEvents {
    public static final int MAX_NAME = 100;
    public static final int MAX_PACKAGE = 255;
    public static final long MAX_SECONDS = 86400;
    public static final long MAX_COUNT = 100000;
    public static final long HOUR_MS = 3_600_000L;

    private CommsEvents() {}

    /** CallLog.Calls.TYPE -> direction; null — не событие (голосовая почта, ответ на другом устройстве, неизвестный тип). */
    public static String callDirection(int type) {
        switch (type) {
            case 1: return "in";          // INCOMING_TYPE
            case 2: return "out";         // OUTGOING_TYPE
            case 3: return "missed";      // MISSED_TYPE
            case 5:                       // REJECTED_TYPE
            case 6: return "rejected";    // BLOCKED_TYPE
            default: return null;
        }
    }

    /** Telephony.Sms.TYPE -> direction; null — черновик, исходящее в очереди или с ошибкой: в журнал связи не идёт. */
    public static String smsDirection(int type) {
        if (type == 1) return "in";       // MESSAGE_TYPE_INBOX
        if (type == 2) return "out";      // MESSAGE_TYPE_SENT
        return null;
    }

    /**
     * Маска номера или null (нет цифр: буквенный отправитель вроде названия банка; одна цифра). Код страны: после «+» одна цифра
     * для 1 и 7, иначе две; без «+» код определяется только для российской записи из 11 цифр на 8 или 7. Короткие номера (до 6
     * цифр) — только последние 2-3 цифры, без кода.
     */
    public static String maskNumber(String number) {
        if (number == null) return null;
        String t = number.trim();
        StringBuilder d = new StringBuilder();
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c >= '0' && c <= '9') d.append(c);
        }
        int n = d.length();
        if (n < 2) return null;
        if (n <= 6) return "…" + d.substring(n - (n <= 4 ? 2 : 3));
        String cc = "";
        if (t.startsWith("+")) {
            cc = d.substring(0, d.charAt(0) == '1' || d.charAt(0) == '7' ? 1 : 2);
        } else if (n == 11 && (d.charAt(0) == '8' || d.charAt(0) == '7')) {
            cc = "7";
        }
        if (n - cc.length() < 6) cc = "";   // не оставлять для кода почти весь номер
        return (cc.isEmpty() ? "" : "+" + cc) + "…" + d.substring(n - 4);
    }

    /**
     * Событие звонка. {@code contacts} может быть null (контакты не читаются): тогда номер маскируется, {@code known_contact=false}.
     * @return null, если направление не определено
     */
    public static JSONObject call(long occurredAtMs, String direction, long startedAtMs, long seconds, String number, ContactIndex contacts) {
        if (direction == null) return null;
        try {
            JSONObject o = new JSONObject().put("type", "call").put("occurred_at", Iso.format(occurredAtMs)).put("direction", direction)
                    .put("started_at", Iso.format(startedAtMs)).put("seconds", Math.max(0, Math.min(MAX_SECONDS, seconds)));
            who(o, number, contacts);
            return o;
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    /** Звонок запасным путём (только состояние): ни номера, ни имени, {@code known_contact=false}. */
    public static JSONObject callNoNumber(long occurredAtMs, String direction, long startedAtMs, long seconds) {
        return call(occurredAtMs, direction, startedAtMs, seconds, null, null);
    }

    /** Метаданные SMS: направление и кто. @return null, если направление не определено */
    public static JSONObject sms(long occurredAtMs, String direction, String address, ContactIndex contacts) {
        if (direction == null) return null;
        try {
            JSONObject o = new JSONObject().put("type", "sms").put("occurred_at", Iso.format(occurredAtMs)).put("direction", direction);
            who(o, address, contacts);
            return o;
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    private static void who(JSONObject o, String number, ContactIndex contacts) throws JSONException {
        String name = contacts == null ? null : clean(contacts.nameForNumber(number), MAX_NAME);
        if (name != null && !name.isEmpty()) {
            o.put("known_contact", true).put("untrusted_contact_name", name);
            return;
        }
        o.put("known_contact", false);
        String m = maskNumber(number);
        if (m != null) o.put("number_masked", m);
    }

    /** Счётчики мессенджера за закрытый час. {@code occurred_at} — конец часа. */
    public static JSONObject msgCount(long hourStartMs, String pkg, long incoming, long conversations, long unknownSenders) {
        String p = clean(pkg, MAX_PACKAGE);
        if (p == null || p.isEmpty() || hourStartMs <= 0 || hourStartMs % HOUR_MS != 0) return null;
        try {
            return new JSONObject().put("type", "msg_count").put("occurred_at", Iso.format(hourStartMs + HOUR_MS))
                    .put("hour_start", Iso.format(hourStartMs)).put("untrusted_package", p).put("incoming", clamp(incoming))
                    .put("conversations", clamp(conversations)).put("unknown_senders", clamp(unknownSenders));
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    private static long clamp(long v) {
        return v < 0 ? 0 : Math.min(v, MAX_COUNT);
    }

    private static String clean(String s, int max) {
        if (s == null) return null;
        String t = s.replaceAll("[\\x00-\\x08\\x0b\\x0c\\x0e-\\x1f\\x7f]", " ").trim();
        return t.length() > max ? t.substring(0, max).trim() : t;
    }
}
