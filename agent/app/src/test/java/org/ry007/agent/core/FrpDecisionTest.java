package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** ADR-010: защита от сброса (FRP): разбор списка аккаунтов из подписанной политики и решение «применять или нет». Все ID выдуманные. */
public class FrpDecisionTest {
    static final class MemStore implements KeyValueStore {
        final Map<String, String> m = new HashMap<>();
        public String get(String k) { return m.get(k); }
        public void put(String k, String v) { m.put(k, v); }
        public void remove(String k) { m.remove(k); }
    }

    @Test
    public void accountsAreParsedFromSignedPolicy() throws Exception {
        PolicyEnvelope e = new Vectors().verify("with_frp").envelope;
        assertEquals(Arrays.asList("100000000000000002", "100000000000000001"), e.frpAccounts);
        assertEquals(6, e.measures.size());   // меры читаются как раньше
    }

    @Test
    public void policyWithoutDeviceSectionHasNoAccounts() throws Exception {
        assertTrue(new Vectors().verify("valid").envelope.frpAccounts.isEmpty());
    }

    private static List<String> parse(String json) throws Exception {
        return PolicyEnvelope.frpAccounts(new JSONObject(json).optJSONObject("device"));
    }

    @Test
    public void badListsAreIgnoredAsAWhole() throws Exception {
        assertEquals(Arrays.asList("12345"), parse("{\"device\":{\"frp_accounts\":[\"12345\"]}}"));
        assertTrue(parse("{}").isEmpty());
        assertTrue(parse("{\"device\":{}}").isEmpty());
        assertTrue(parse("{\"device\":{\"frp_accounts\":[\"12345\",\"not-a-number-id\"]}}").isEmpty());   // e-mail вместо ID
        assertTrue(parse("{\"device\":{\"frp_accounts\":[\"1234\"]}}").isEmpty());                         // слишком короткий
        assertTrue(parse("{\"device\":{\"frp_accounts\":[12345]}}").isEmpty());                            // не строка
        assertTrue(parse("{\"device\":{\"frp_accounts\":[\"12345\",\"12345\"]}}").isEmpty());               // повтор
        assertTrue(parse("{\"device\":{\"frp_accounts\":[\"10001\",\"10002\",\"10003\",\"10004\",\"10005\",\"10006\"]}}").isEmpty());
        assertTrue(parse("{\"device\":\"x\"}").isEmpty());
    }

    @Test
    public void appliesOnlyWhenNonEmptyAndChanged() {
        MemStore s = new MemStore();
        List<String> a = Arrays.asList("10001", "10002");
        assertFalse(FrpDecision.shouldApply(Collections.<String>emptyList(), s));
        assertFalse(FrpDecision.shouldApply(null, s));
        assertTrue(FrpDecision.shouldApply(a, s));
        FrpDecision.markApplied(s, a);
        assertFalse(FrpDecision.shouldApply(a, s));
        assertFalse(FrpDecision.shouldApply(Arrays.asList("10002", "10001"), s));   // порядок не важен
        assertTrue(FrpDecision.shouldApply(Arrays.asList("10001", "10003"), s));
        // пустой список не снимает защиту и не меняет состояние
        assertFalse(FrpDecision.shouldApply(new ArrayList<String>(), s));
        assertEquals("on", FrpDecision.report(s));
    }

    @Test
    public void failedAttemptIsRetriedAndStateStoresHashNotIds() {
        MemStore s = new MemStore();
        List<String> a = Arrays.asList("10001");
        FrpDecision.markState(s, "failed");
        assertTrue(FrpDecision.shouldApply(a, s));   // хеш не записан: повтор на следующем проходе
        assertEquals("failed", FrpDecision.report(s));
        FrpDecision.markApplied(s, a);
        for (String v : s.m.values()) assertFalse(v.contains("10001"));
        assertEquals(64, FrpDecision.hash(a).length());
        assertNotEquals(FrpDecision.hash(a), FrpDecision.hash(Arrays.asList("10002")));
    }

    @Test
    public void reportIsUnknownUntilTried() {
        MemStore s = new MemStore();
        assertEquals("unknown", FrpDecision.report(s));
        FrpDecision.markState(s, "unsupported");
        assertEquals("unsupported", FrpDecision.report(s));
        s.put(FrpDecision.K_STATE, "garbage");
        assertEquals("unknown", FrpDecision.report(s));
    }

    @Test
    public void deviceStateCarriesFrpWithoutIds() throws Exception {
        JSONObject ds = SignalEvents.deviceState(0, 50, false, "wifi", 0, null, "1", false, null);
        SignalEvents.withFrp(ds, "on");
        assertEquals("on", ds.getString("frp"));
        JSONObject bad = SignalEvents.deviceState(0, 50, false, "wifi", 0, null, "1", false, null);
        SignalEvents.withFrp(bad, "100000000000000001");
        assertFalse(bad.has("frp"));
    }
}
