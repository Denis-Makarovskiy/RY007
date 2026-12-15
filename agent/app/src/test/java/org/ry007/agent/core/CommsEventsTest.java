package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.regex.Pattern;

/** Все имена и номера выдуманные. */
public class CommsEventsTest {
    private static final Pattern MASK = Pattern.compile("^\\+?[0-9]{0,4}…[0-9]{2,4}$");
    private static final long T = 1_800_000_000_000L;

    private static ContactIndex book() {
        return ContactIndex.of(Arrays.asList("Мама"), Arrays.asList("+7 701 555 01 02"),
                Collections.singletonList(new String[]{"Мама", "+7 701 555 01 02"}));
    }

    @Test
    public void masks() {
        assertEquals("+7…0102", CommsEvents.maskNumber("+7 (701) 555-01-02"));
        assertEquals("+7…0102", CommsEvents.maskNumber("8 701 555 01 02"));
        assertEquals("+44…7890", CommsEvents.maskNumber("+44 20 7946 7890"));
        assertEquals("+1…0199", CommsEvents.maskNumber("+1 202 555 0199"));
        assertEquals("…4567", CommsEvents.maskNumber("1234567"));      // без кода страны
        assertEquals("…00", CommsEvents.maskNumber("900"));            // короткий номер
        assertEquals("…99", CommsEvents.maskNumber("0099"));
        assertEquals("…456", CommsEvents.maskNumber("123456"));
        assertNull(CommsEvents.maskNumber("MegaBank"));
        assertNull(CommsEvents.maskNumber("7"));
        assertNull(CommsEvents.maskNumber(null));
        for (String n : new String[]{"+7 701 555 01 02", "+380 44 123 45 67", "112", "88005553535", "+1234567", "123456"}) {
            String m = CommsEvents.maskNumber(n);
            assertTrue(n + " -> " + m, MASK.matcher(m).matches());
        }
        // номер целиком не утекает
        assertFalse(CommsEvents.maskNumber("+7 701 555 01 02").contains("555"));
    }

    @Test
    public void directions() {
        assertEquals("in", CommsEvents.callDirection(1));
        assertEquals("out", CommsEvents.callDirection(2));
        assertEquals("missed", CommsEvents.callDirection(3));
        assertEquals("rejected", CommsEvents.callDirection(5));
        assertEquals("rejected", CommsEvents.callDirection(6));
        assertNull(CommsEvents.callDirection(4));
        assertNull(CommsEvents.callDirection(99));
        assertEquals("in", CommsEvents.smsDirection(1));
        assertEquals("out", CommsEvents.smsDirection(2));
        assertNull(CommsEvents.smsDirection(3));
        assertNull(CommsEvents.smsDirection(5));
    }

    @Test
    public void knownContactHasNameAndNoNumber() throws Exception {
        JSONObject c = CommsEvents.call(T, "in", T - 60_000, 61, "87015550102", book());
        assertEquals("call", c.getString("type"));
        assertTrue(c.getBoolean("known_contact"));
        assertEquals("Мама", c.getString("untrusted_contact_name"));
        assertFalse(c.has("number_masked"));
        assertEquals(Iso.format(T), c.getString("occurred_at"));
        assertEquals(Iso.format(T - 60_000), c.getString("started_at"));
        assertEquals(61, c.getInt("seconds"));
        assertFalse(c.toString().contains("5550102"));
    }

    @Test
    public void unknownNumberIsMasked() throws Exception {
        JSONObject c = CommsEvents.call(T, "missed", T, 0, "+7 777 123 45 67", book());
        assertFalse(c.getBoolean("known_contact"));
        assertEquals("+7…4567", c.getString("number_masked"));
        assertFalse(c.has("untrusted_contact_name"));
        JSONObject noBook = CommsEvents.sms(T, "in", "+7 777 123 45 67", null);
        assertEquals("sms", noBook.getString("type"));
        assertFalse(noBook.getBoolean("known_contact"));
        assertEquals("+7…4567", noBook.getString("number_masked"));
        assertFalse(noBook.has("started_at"));
        assertFalse(noBook.has("body"));
        JSONObject alpha = CommsEvents.sms(T, "in", "MegaBank", book());
        assertFalse(alpha.getBoolean("known_contact"));
        assertFalse(alpha.has("number_masked"));
    }

    @Test
    public void clampsAndCleans() throws Exception {
        JSONObject c = CommsEvents.call(T, "out", T, 999_999, "1", ContactIndex.of(null, null,
                Collections.singletonList(new String[]{"A\u0001" + new String(new char[200]).replace('\0', 'x'), "+7 701 555 01 02"})));
        assertEquals(86400, c.getInt("seconds"));
        assertEquals(CommsEvents.call(T, "out", T, -5, null, null).getInt("seconds"), 0);
        JSONObject k = CommsEvents.call(T, "out", T, 1, "+7 701 555 01 02", ContactIndex.of(null, null,
                Collections.singletonList(new String[]{"A\u0001" + new String(new char[200]).replace('\0', 'x'), "+7 701 555 01 02"})));
        assertEquals(100, k.getString("untrusted_contact_name").length());
        assertFalse(k.getString("untrusted_contact_name").contains("\u0001"));
        assertNull(CommsEvents.call(T, null, T, 1, "1", null));
        assertNull(CommsEvents.sms(T, null, "1", null));
    }

    @Test
    public void fallbackCallHasNoNumber() throws Exception {
        JSONObject c = CommsEvents.callNoNumber(T, "out", T - 30_000, 30);
        assertFalse(c.getBoolean("known_contact"));
        assertFalse(c.has("number_masked"));
        assertFalse(c.has("untrusted_contact_name"));
    }

    @Test
    public void msgCountShape() throws Exception {
        long h = T / 3_600_000L * 3_600_000L;
        JSONObject m = CommsEvents.msgCount(h, "org.example.chat", 12, 3, 1);
        assertEquals("msg_count", m.getString("type"));
        assertEquals(Iso.format(h), m.getString("hour_start"));
        assertEquals(Iso.format(h + 3_600_000L), m.getString("occurred_at"));
        assertEquals(12, m.getInt("incoming"));
        assertEquals(3, m.getInt("conversations"));
        assertEquals(1, m.getInt("unknown_senders"));
        assertEquals(100000, CommsEvents.msgCount(h, "p.q", 10_000_000, 0, 0).getInt("incoming"));
        assertNull(CommsEvents.msgCount(h + 1, "p.q", 1, 1, 0));   // не граница часа
        assertNull(CommsEvents.msgCount(h, "", 1, 1, 0));
    }

    @Test
    public void cursor() {
        long now = T;
        assertEquals(now - CommsCursor.MAX_BACK_MS, CommsCursor.since(0, now));
        assertEquals(now - CommsCursor.MAX_BACK_MS, CommsCursor.since(now + 5, now));         // из будущего
        assertEquals(now - CommsCursor.MAX_BACK_MS, CommsCursor.since(now - 3 * 86400_000L, now));
        assertEquals(now - 1000, CommsCursor.since(now - 1000, now));
        assertEquals(now - 1000, CommsCursor.next(now - 5000, now - 1000, now));
        assertEquals(now - 5000, CommsCursor.next(now - 5000, 0, now));
        assertEquals(7, CommsCursor.next(now + 99, 7, now));
        assertTrue(CommsCursor.due(0, now));
        assertTrue(CommsCursor.due(now + 1, now));
        assertFalse(CommsCursor.due(now - 60_000, now));
        assertTrue(CommsCursor.due(now - CommsCursor.EVERY_MS, now));
    }

    @Test
    public void callStateTransitions() {
        CallStateTracker t = new CallStateTracker();
        assertNull(t.onState(CallStateTracker.RINGING, 1000));
        assertNull(t.onState(CallStateTracker.OFFHOOK, 5000));
        CallStateTracker.Call in = t.onState(CallStateTracker.IDLE, 65_000);
        assertEquals("in", in.direction);
        assertEquals(5000, in.startedAtMs);
        assertEquals(60, in.seconds);

        assertNull(t.onState(CallStateTracker.OFFHOOK, 100_000));
        CallStateTracker.Call out = t.onState(CallStateTracker.IDLE, 130_500);
        assertEquals("out", out.direction);
        assertEquals(30, out.seconds);

        assertNull(t.onState(CallStateTracker.RINGING, 200_000));
        CallStateTracker.Call missed = t.onState(CallStateTracker.IDLE, 215_000);
        assertEquals("missed", missed.direction);
        assertEquals(0, missed.seconds);
        assertEquals(200_000, missed.startedAtMs);

        assertNull(t.onState(CallStateTracker.IDLE, 300_000));   // повтор состояния
        assertNull(t.onState(7, 300_001));                        // негодное
    }

    @Test
    public void deviceStateCommsBlock() throws Exception {
        JSONObject ds = SignalEvents.deviceState(T, 50, false, "wifi", 0, null, "0.1", false);
        SignalEvents.withComms(ds, "ok", "no_permission");
        assertEquals("ok", ds.getJSONObject("comms").getString("calls"));
        assertEquals("no_permission", ds.getJSONObject("comms").getString("sms"));
        JSONObject off = SignalEvents.withComms(SignalEvents.deviceState(T, 50, false, "wifi", 0, null, "0.1", false), "off", "off");
        assertEquals("off", off.getJSONObject("comms").getString("calls"));
        JSONObject bad = SignalEvents.withComms(SignalEvents.deviceState(T, 50, false, "wifi", 0, null, "0.1", false), "yes", "ok");
        assertFalse(bad.has("comms"));
    }
}
