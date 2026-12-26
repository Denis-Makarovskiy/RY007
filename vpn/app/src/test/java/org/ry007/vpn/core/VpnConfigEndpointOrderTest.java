package org.ry007.vpn.core;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.nio.charset.StandardCharsets;

/** Порядок точек входа: когда при смене конфигурации индекс точки сбрасывается. Данные выдуманные. */
public class VpnConfigEndpointOrderTest {
    static JSONObject ep(String tag, String address, int port) throws Exception {
        return new JSONObject().put("tag", tag).put("address", address).put("port", port).put("sni", "example.test")
                .put("public_key", "pk").put("short_id", "ab").put("fingerprint", "chrome");
    }

    static VpnConfig cfg(String clientId, int mtu, JSONObject... eps) throws Exception {
        JSONObject o = new JSONObject().put("v", 1).put("device_id", "d1").put("content_version", "1")
                .put("server_time", "2026-01-01T00:00:00Z")
                .put("split", new JSONObject().put("mode", "off"))
                .put("controls", new JSONObject().put("block_sites", new JSONArray()).put("slowdowns", new JSONArray()));
        JSONArray a = new JSONArray();
        for (JSONObject e : eps) a.put(e);
        o.put("tunnel", new JSONObject().put("client_id", clientId).put("mtu", mtu).put("endpoints", a));
        return VpnConfig.parse(o.toString().getBytes(StandardCharsets.UTF_8));
    }

    @Test public void sameListIsSameEvenIfClientOrMtuChanged() throws Exception {
        VpnConfig a = cfg("c1", 1400, ep("a", "10.0.113.1", 443), ep("b", "10.0.113.2", 443));
        VpnConfig b = cfg("c2", 1280, ep("a", "10.0.113.1", 443), ep("b", "10.0.113.2", 443));
        assertTrue(VpnConfig.sameEndpointOrder(a, b));
    }

    @Test public void prependedEndpointIsDifferent() throws Exception {
        VpnConfig old = cfg("c1", 1400, ep("a", "10.0.113.1", 443), ep("b", "10.0.113.2", 443));
        VpnConfig now = cfg("c1", 1400, ep("new", "10.0.113.9", 443), ep("a", "10.0.113.1", 443), ep("b", "10.0.113.2", 443));
        assertFalse(VpnConfig.sameEndpointOrder(old, now));
    }

    @Test public void reorderedAddressOrPortChangeIsDifferent() throws Exception {
        VpnConfig base = cfg("c1", 1400, ep("a", "10.0.113.1", 443), ep("b", "10.0.113.2", 443));
        assertFalse(VpnConfig.sameEndpointOrder(base, cfg("c1", 1400, ep("b", "10.0.113.2", 443), ep("a", "10.0.113.1", 443))));
        assertFalse(VpnConfig.sameEndpointOrder(base, cfg("c1", 1400, ep("a", "10.0.113.7", 443), ep("b", "10.0.113.2", 443))));
        assertFalse(VpnConfig.sameEndpointOrder(base, cfg("c1", 1400, ep("a", "10.0.113.1", 8443), ep("b", "10.0.113.2", 443))));
    }

    @Test public void nullMeansDifferent() throws Exception {
        VpnConfig a = cfg("c1", 1400, ep("a", "10.0.113.1", 443));
        assertFalse(VpnConfig.sameEndpointOrder(null, a));
        assertFalse(VpnConfig.sameEndpointOrder(a, null));
    }
}
