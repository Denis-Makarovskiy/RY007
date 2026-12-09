package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.Test;

public class ConsentTest {
    private static KeyValueStore store(Map<String, String> m) {
        return new KeyValueStore() {
            public String get(String k) { return m.get(k); }
            public void put(String k, String v) { m.put(k, v); }
            public void remove(String k) { m.remove(k); }
        };
    }

    @Test
    public void notAcceptedGivesNull() {
        assertNull(Consent.read(store(new LinkedHashMap<>())));
    }

    @Test
    public void halfWrittenOrGarbageGivesNull() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put(Consent.KEY_VERSION, "1");   // времени нет
        assertNull(Consent.read(store(m)));
        m.put(Consent.KEY_WALL_MS, "abc");
        assertNull(Consent.read(store(m)));
        m.put(Consent.KEY_WALL_MS, "1000");
        m.put(Consent.KEY_VERSION, "0");
        assertNull(Consent.read(store(m)));
    }

    @Test
    public void acceptedGivesVersionAndUtcSeconds() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put(Consent.KEY_VERSION, "2");
        m.put(Consent.KEY_WALL_MS, "1796810400123");   // 2026-12-09T10:00:00Z и 123 мс
        Consent c = Consent.read(store(m));
        assertNotNull(c);
        assertEquals(2, c.version);
        assertEquals("2026-12-09T10:00:00Z", c.acceptedAtIso);
    }

    @Test
    public void bodyGetsBothFieldsOrNone() {
        Map<String, Object> body = new LinkedHashMap<>();
        Consent.addTo(body::put, null);
        assertEquals(0, body.size());
        Map<String, String> m = new LinkedHashMap<>();
        m.put(Consent.KEY_VERSION, "1");
        m.put(Consent.KEY_WALL_MS, "1796810400000");
        Consent.addTo(body::put, Consent.read(store(m)));
        assertEquals(1L, body.get("terms_version"));
        assertEquals("2026-12-09T10:00:00Z", body.get("terms_accepted_at"));
    }
}
