package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

/** ADR-017: раздел device.collect подписанной политики (векторы настоящего кода сервера). */
public class CollectPolicyTest {
    private static class Mem implements KeyValueStore {
        final java.util.Map<String, String> m = new java.util.HashMap<>();
        public String get(String k) { return m.get(k); }
        public void put(String k, String v) { m.put(k, v); }
        public void remove(String k) { m.remove(k); }
    }

    @Test
    public void serverVectors() throws Exception {
        Vectors v = new Vectors();
        for (String name : new String[]{"valid", "with_red_flags", "with_location", "with_trust"}) {
            PolicyVerifier.Result r = v.verify(name);
            assertTrue(name, r.ok());
            assertTrue(name, r.envelope.collect.domains && r.envelope.collect.comms);
        }
        PolicyVerifier.Result off = v.verify("collect_off");
        assertTrue(off.ok());
        assertFalse(off.envelope.collect.domains);
        assertFalse(off.envelope.collect.comms);
        // «1» и «yes» вместо true: раздел негоден, оба выключены, но политика в целом принимается
        PolicyVerifier.Result bad = v.verify("bad_collect_section");
        assertTrue(bad.ok());
        assertFalse(bad.envelope.collect.domains);
        assertFalse(bad.envelope.collect.comms);
    }

    @Test
    public void parseFromDeviceSection() throws Exception {
        assertFalse(CollectPolicy.parse(null).domains);
        assertFalse(CollectPolicy.parse(new JSONObject("{}")).comms);                                 // нет раздела (старый сервер)
        assertFalse(CollectPolicy.parse(new JSONObject("{\"collect\":\"yes\"}")).domains);              // не объект
        assertFalse(CollectPolicy.parse(new JSONObject("{\"collect\":null}")).domains);
        CollectPolicy p = CollectPolicy.parse(new JSONObject("{\"collect\":{\"domains\":true,\"comms\":false}}"));
        assertTrue(p.domains);
        assertFalse(p.comms);
        CollectPolicy q = CollectPolicy.parse(new JSONObject("{\"collect\":{\"domains\":1,\"comms\":true}}"));   // поля проверяются по отдельности
        assertFalse(q.domains);
        assertTrue(q.comms);
        // сам раздел collect тоже принимается
        assertTrue(CollectPolicy.parse(new JSONObject("{\"domains\":true,\"comms\":true}")).comms);
        assertEquals("d1c0", p.label());
    }

    @Test
    public void currentIsLastAppliedAndDefaultsOff() throws Exception {
        Mem s = new Mem();
        assertFalse(CollectPolicy.current(s).domains);
        assertFalse(CollectPolicy.current(null).comms);
        assertTrue(CollectPolicy.apply(s, CollectPolicy.of(true, true)));      // впервые: изменилось
        assertTrue(CollectPolicy.current(s).domains && CollectPolicy.current(s).comms);
        assertFalse(CollectPolicy.apply(s, CollectPolicy.of(true, true)));     // то же: не изменилось
        assertTrue(CollectPolicy.apply(s, CollectPolicy.OFF));                 // политика без раздела выключает
        assertFalse(CollectPolicy.current(s).domains || CollectPolicy.current(s).comms);
        s.put(CollectPolicy.K_DOMAINS, "garbage");
        assertFalse(CollectPolicy.current(s).domains);
    }
}
