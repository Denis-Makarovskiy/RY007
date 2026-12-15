package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Все имена и тексты выдуманные. */
public class MsgCounterTest {
    private static final long H = 1_800_000_000_000L / 3_600_000L * 3_600_000L;
    private static final String APP = "org.example.chat";

    static final class Mem implements KeyValueStore {
        final Map<String, String> m = new HashMap<>();
        public String get(String k) { return m.get(k); }
        public void put(String k, String v) { m.put(k, v); }
        public void remove(String k) { m.remove(k); }
    }

    @Test
    public void countsIncomingConversationsAndUnknownSenders() {
        Mem s = new Mem();
        MsgCounter c = new MsgCounter(s);
        long t = H + 60_000;
        assertTrue(c.add(APP, "Чат А", "привет", "notif", Collections.<String>emptyList(), t));
        assertTrue(c.add(APP, "Чат А", "как дела", "notif", Collections.<String>emptyList(), t + 1000));
        assertTrue(c.add(APP, "Чат Б", "привет", "notif", Arrays.asList("Незнакомец"), t + 2000));
        assertTrue(c.add(APP, "Чат В", "ещё", "notif", Arrays.asList("Незнакомец", "Другой"), t + 3000));
        assertTrue(c.takeClosed(t + 5000).isEmpty());   // час ещё идёт
        List<MsgCounter.Closed> out = c.takeClosed(H + 3_600_000L + 10);
        assertEquals(1, out.size());
        assertEquals(H, out.get(0).hourStartMs);
        assertEquals(APP, out.get(0).pkg);
        assertEquals(4, out.get(0).incoming);
        assertEquals(3, out.get(0).conversations);
        assertEquals(2, out.get(0).unknownSenders);
        assertTrue(c.takeClosed(H + 3_600_000L + 20).isEmpty());   // отдаётся один раз
    }

    @Test
    public void dedupLikeEngine() {
        MsgCounter c = new MsgCounter(new Mem());
        long t = H + 1000;
        assertTrue(c.add(APP, "Чат", "текст", "notif", null, t));
        assertFalse(c.add(APP, "Чат", "текст", "a11y_notif", null, t + 500));        // тот же текст из другого источника
        assertFalse(c.add(APP, "Чат", "текст", "notif", null, t + 9 * 60_000));       // тот же ключ в пределах 10 минут
        assertFalse(c.add(APP, "Чат", "   ", "notif", null, t + 10));                 // пустой текст
        assertTrue(c.add(APP, "Чат", "текст", "notif", null, t + 11 * 60_000));       // через 11 минут уже новое
        assertFalse(c.add(APP, "Чат Б", "текст", "a11y_notif", null, t + 11 * 60_000 + 100));   // другой источник, другая беседа
        assertEquals(2, c.takeClosed(H + 3_600_000L + 1).get(0).incoming);
    }

    @Test
    public void survivesRestartAndHoldsNoTextOrNames() {
        Mem s = new Mem();
        new MsgCounter(s).add(APP, "Секретная беседа", "секретный текст", "notif", Arrays.asList("Тайный Человек"), H + 5000);
        String raw = s.m.toString();
        assertFalse(raw.contains("Секретная"));
        assertFalse(raw.contains("секретный"));
        assertFalse(raw.contains("Тайный"));
        MsgCounter again = new MsgCounter(s);   // «перезапуск»
        assertTrue(again.add(APP, "Другая", "иной текст", "notif", null, H + 6000));
        List<MsgCounter.Closed> out = again.takeClosed(H + 3_600_000L + 1);
        assertEquals(2, out.get(0).incoming);
        assertEquals(2, out.get(0).conversations);
        assertEquals(1, out.get(0).unknownSenders);
    }

    @Test
    public void saltedHashesDifferBetweenPhones() {
        Mem a = new Mem(), b = new Mem();
        new MsgCounter(a).add(APP, "Чат", "т", "notif", null, H + 1);
        new MsgCounter(b).add(APP, "Чат", "т", "notif", null, H + 1);
        assertFalse(a.get(MsgCounter.K_SALT).equals(b.get(MsgCounter.K_SALT)));
    }

    @Test
    public void severalAppsAndGapAndClear() {
        Mem s = new Mem();
        MsgCounter c = new MsgCounter(s);
        c.add("a.b", "x", "1", "notif", null, H + 10);
        c.add("c.d", "y", "2", "notif", null, H + 20);
        c.add("a.b", "x", "3", "notif", null, H + 3 * 3_600_000L + 5);   // три часа спустя: первый час закрылся
        List<MsgCounter.Closed> out = c.takeClosed(H + 3 * 3_600_000L + 10);
        assertEquals(2, out.size());
        assertEquals(H, out.get(0).hourStartMs);
        c.clear();
        assertTrue(c.takeClosed(H + 9 * 3_600_000L).isEmpty());
        assertTrue(new MsgCounter(s).takeClosed(H + 9 * 3_600_000L).isEmpty());
    }

    @Test
    public void corruptStateStartsOver() {
        Mem s = new Mem();
        s.put(MsgCounter.K_STATE, "{not json");
        MsgCounter c = new MsgCounter(s);
        assertTrue(c.add(APP, "x", "y", "notif", null, H + 1));
    }

    @Test
    public void setIsCapped() {
        MsgCounter c = new MsgCounter(new Mem());
        for (int i = 0; i < MsgCounter.MAX_SET + 50; i++) c.add(APP, "беседа" + i, "т" + i, "notif", null, H + 1000 + i);
        MsgCounter.Closed r = c.takeClosed(H + 3_600_000L + 1).get(0);
        assertEquals(MsgCounter.MAX_SET + 50, r.incoming);
        assertEquals(MsgCounter.MAX_SET, r.conversations);
    }
}
