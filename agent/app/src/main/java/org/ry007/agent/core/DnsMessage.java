package org.ry007.agent.core;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Минимальный разбор DNS-запроса: нужен только вопрос (имя, тип) и ответ «нет такого имени». Всё остальное
 * (ответы, EDNS, подписи) агент не трогает: разрешённые запросы пересылаются как есть. Имя — данные из сети.
 */
public final class DnsMessage {
    public static final int RCODE_SERVFAIL = 2;
    public static final int RCODE_NXDOMAIN = 3;

    public static final class Question {
        public final int id;
        public final String name;       // нижний регистр, без точки в конце
        public final int type;
        public final int endOffset;     // конец раздела вопроса
        public final boolean recursionDesired;

        Question(int id, String name, int type, int endOffset, boolean rd) {
            this.id = id;
            this.name = name;
            this.type = type;
            this.endOffset = endOffset;
            this.recursionDesired = rd;
        }
    }

    private DnsMessage() {}

    /** Вопрос стандартного запроса или null (не запрос, не один вопрос, сжатие в имени, обрыв, слишком длинное имя). */
    public static Question parseQuery(byte[] b, int off, int len) {
        if (len < 17) return null;
        int flags = u16(b, off + 2);
        if ((flags & 0x8000) != 0 || ((flags >> 11) & 0xF) != 0) return null;   // ответ или не стандартный запрос
        if (u16(b, off + 4) != 1) return null;
        int p = off + 12;
        int end = off + len;
        StringBuilder name = new StringBuilder();
        while (true) {
            if (p >= end) return null;
            int l = b[p++] & 0xFF;
            if (l == 0) break;
            if ((l & 0xC0) != 0 || p + l > end) return null;   // сжатие в вопросе не бывает; обрыв
            if (name.length() > 0) name.append('.');
            name.append(new String(b, p, l, StandardCharsets.ISO_8859_1).toLowerCase(Locale.ROOT));
            p += l;
            if (name.length() > 253) return null;
        }
        if (p + 4 > end) return null;
        int type = u16(b, p);
        return new Question(u16(b, off), name.toString(), type, p + 4 - off, (flags & 0x0100) != 0);
    }

    /** Ответ на запрос без записей с кодом rcode (NXDOMAIN или SERVFAIL); вопрос повторён. */
    public static byte[] errorResponse(byte[] b, int off, Question q, int rcode) {
        int qlen = q.endOffset - 12;
        byte[] r = new byte[12 + qlen];
        r[0] = b[off];
        r[1] = b[off + 1];
        int flags = 0x8000 | (q.recursionDesired ? 0x0100 : 0) | 0x0080 | (rcode & 0xF);
        r[2] = (byte) (flags >> 8);
        r[3] = (byte) flags;
        r[5] = 1;   // один вопрос
        System.arraycopy(b, off + 12, r, 12, qlen);
        return r;
    }

    private static int u16(byte[] b, int p) {
        return ((b[p] & 0xFF) << 8) | (b[p + 1] & 0xFF);
    }
}
