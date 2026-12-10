package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.HashMap;
import java.util.Map;
import org.json.JSONObject;
import org.junit.Test;

/** ADR-015: раздел device.location (настоящие векторы сервера) и решение «пора ли брать точку». */
public class LocationPolicyTest {
    static final class MemStore implements KeyValueStore {
        final Map<String, String> m = new HashMap<>();
        public String get(String k) { return m.get(k); }
        public void put(String k, String v) { m.put(k, v); }
        public void remove(String k) { m.remove(k); }
    }

    private static final long MIN = 60_000L;

    @Test
    public void realServerVectors() throws Exception {
        Vectors v = new Vectors();
        PolicyVerifier.Result def = v.verify("valid");
        assertTrue(def.ok());
        assertEquals(30, def.envelope.locationIntervalMin);   // по умолчанию 30
        assertEquals(60, v.verify("with_location").envelope.locationIntervalMin);
        assertEquals(0, v.verify("location_off").envelope.locationIntervalMin);
        PolicyVerifier.Result bad = v.verify("bad_location_interval");
        assertTrue(bad.ok());   // подписано валидно, но 3 минуты недопустимо: прежнее значение остаётся
        assertEquals(LocationPolicy.INVALID, bad.envelope.locationIntervalMin);
    }

    @Test
    public void parseRejectsBadSections() throws Exception {
        assertEquals(LocationPolicy.INVALID, LocationPolicy.parse(null));
        assertEquals(LocationPolicy.INVALID, LocationPolicy.parse(new JSONObject("{}")));
        assertEquals(LocationPolicy.INVALID, LocationPolicy.parse(new JSONObject("{\"interval_min\":\"30\"}")));
        assertEquals(LocationPolicy.INVALID, LocationPolicy.parse(new JSONObject("{\"interval_min\":30.5}")));
        assertEquals(LocationPolicy.INVALID, LocationPolicy.parse(new JSONObject("{\"interval_min\":true}")));
        assertEquals(LocationPolicy.INVALID, LocationPolicy.parse(new JSONObject("{\"interval_min\":-1}")));
        assertEquals(LocationPolicy.INVALID, LocationPolicy.parse(new JSONObject("{\"interval_min\":4}")));
        assertEquals(LocationPolicy.INVALID, LocationPolicy.parse(new JSONObject("{\"interval_min\":1441}")));
        assertEquals(LocationPolicy.INVALID, LocationPolicy.parse(new JSONObject("{\"interval_min\":99999999999}")));
        assertEquals(0, LocationPolicy.parse(new JSONObject("{\"interval_min\":0}")));
        assertEquals(5, LocationPolicy.parse(new JSONObject("{\"interval_min\":5}")));
        assertEquals(1440, LocationPolicy.parse(new JSONObject("{\"interval_min\":1440}")));
    }

    @Test
    public void qrExtraIsInitialFallbackOnlyWhenValid() {
        assertEquals(30, LocationPolicy.parseExtra("30"));
        assertEquals(0, LocationPolicy.parseExtra("0"));
        assertEquals(LocationPolicy.INVALID, LocationPolicy.parseExtra("3"));
        assertEquals(LocationPolicy.INVALID, LocationPolicy.parseExtra("abc"));
        assertEquals(LocationPolicy.INVALID, LocationPolicy.parseExtra(null));
        assertEquals(LocationPolicy.INVALID, LocationPolicy.parseExtra("99999"));
    }

    @Test
    public void invalidSectionKeepsPreviousValue() {
        MemStore s = new MemStore();
        assertEquals(0, LocationPolicy.stored(s));          // нет значения — выключено
        assertTrue(LocationPolicy.apply(s, 30));            // QR или первая политика
        assertEquals(30, LocationPolicy.stored(s));
        assertFalse(LocationPolicy.apply(s, LocationPolicy.INVALID));
        assertEquals(30, LocationPolicy.stored(s));         // негодное не выключает
        assertFalse(LocationPolicy.apply(s, 30));           // то же значение: не изменение
        assertTrue(LocationPolicy.apply(s, 0));             // явное «выключено» действует
        assertEquals(0, LocationPolicy.stored(s));
        assertFalse(LocationPolicy.apply(s, 0));
        s.put(LocationPolicy.K_INTERVAL, "3");              // испорченное хранилище читается как «выключено»
        assertEquals(0, LocationPolicy.stored(s));
        s.put(LocationPolicy.K_INTERVAL, "abc");
        assertEquals(0, LocationPolicy.stored(s));
    }

    @Test
    public void firstPolicyOverridesQrAndZeroFromPolicyIsApplied() {
        MemStore s = new MemStore();
        s.putLong(LocationPolicy.K_INTERVAL, 15);           // из QR
        assertTrue(LocationPolicy.apply(s, 60));
        assertEquals(60, LocationPolicy.stored(s));
    }

    @Test
    public void dueNeverWhenOff_alwaysWhenNoPreviousPoint() {
        assertFalse(LocationPolicy.due(0, 0, 100 * MIN, 0, 0));
        assertTrue(LocationPolicy.due(30, 0, 5 * MIN, 0, 0));
    }

    @Test
    public void dueByMonotonicClock() {
        long last = 1_000 * MIN;
        assertFalse(LocationPolicy.due(30, last, last + 10 * MIN, 0, 0));
        assertFalse(LocationPolicy.due(30, last, last + 27 * MIN, 0, 0));
        assertTrue(LocationPolicy.due(30, last, last + 28 * MIN, 0, 0));    // допуск 2 минуты на проход синхронизации
        assertTrue(LocationPolicy.due(30, last, last + 45 * MIN, 0, 0));
    }

    @Test
    public void dueByServerClockAfterReboot() {
        long srvLast = 5_000_000 * MIN;
        // после перезагрузки монотонные часы обнулились (now < last): считаем по серверному времени
        assertFalse(LocationPolicy.due(30, 900 * MIN, 3 * MIN, srvLast, srvLast + 10 * MIN));
        assertTrue(LocationPolicy.due(30, 900 * MIN, 3 * MIN, srvLast, srvLast + 40 * MIN));
    }

    @Test
    public void unknownGapMeansDue_notSilence() {
        // перезагрузка и серверного якоря нет: разрыв не посчитать, точку берём
        assertTrue(LocationPolicy.due(30, 900 * MIN, 3 * MIN, 0, 0));
    }

    @Test
    public void wallClockRollbackDoesNotHoldBackPoint() {
        // серверное время из якоря не откатывается; если оно «в прошлом» относительно метки, решают монотонные часы
        long last = 1_000 * MIN;
        assertTrue(LocationPolicy.due(30, last, last + 31 * MIN, 9_000_000 * MIN, 8_000_000 * MIN));
    }

    @Test
    public void smallIntervalSlackIsHalfInterval() {
        long last = 1_000 * MIN;
        assertTrue(LocationPolicy.due(5, last, last + 3 * MIN + 1, 0, 0));   // допуск не больше половины периода
        assertFalse(LocationPolicy.due(5, last, last + 2 * MIN, 0, 0));
    }
}
