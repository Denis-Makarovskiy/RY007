package org.ry007.vpn.core;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.ry007.agent.core.Iso;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Содержимое подписанного конверта конфигурации VPN (ADR-008). Разбирается только после проверки подписи
 * ({@link VpnConfigVerifier}). Здесь только форма; окончательная проверка значений мер и маршрутов — в Go ({@code ctl.ParseConfig}),
 * поэтому в ядро уходит JSON, а не разобранные объекты.
 */
public final class VpnConfig {
    public static final class Endpoint {
        public final String tag, address, sni, publicKey, shortId, fingerprint;
        /** Свой UUID клиента на этой точке (ADR-020); null — действует общий {@link VpnConfig#clientId}. */
        public final String clientId;
        public final int port;

        Endpoint(JSONObject o) throws JSONException {
            tag = o.getString("tag");
            address = o.getString("address");
            port = o.getInt("port");
            sni = o.getString("sni");
            publicKey = o.getString("public_key");
            shortId = o.getString("short_id");
            fingerprint = o.optString("fingerprint", "chrome");
            String own = o.optString("client_id", "");
            clientId = own.isEmpty() ? null : own;
        }
    }

    public final String deviceId;
    public final String contentVersion;
    public final long serverTimeMs;
    /** null — клиента или точек входа на сервере нет: режим «только меры» (неизвестно, а не «туннель работает»). */
    public final String clientId;
    public final int mtu;
    public final List<Endpoint> endpoints;
    public final List<String> dns;
    public final List<String> bypassPackages;
    private final JSONObject split;
    private final JSONObject controls;

    private VpnConfig(JSONObject o) throws JSONException {
        if (o.getInt("v") != 1) throw new JSONException("v");
        deviceId = o.getString("device_id");
        contentVersion = o.getString("content_version");
        serverTimeMs = Iso.parseMs(o.getString("server_time"));
        if (serverTimeMs == Long.MIN_VALUE) throw new JSONException("server_time");
        JSONObject t = o.isNull("tunnel") ? null : o.getJSONObject("tunnel");
        List<Endpoint> eps = new ArrayList<>();
        if (t != null) {
            clientId = t.getString("client_id");
            mtu = t.optInt("mtu", 1400);
            JSONArray a = t.getJSONArray("endpoints");
            for (int i = 0; i < a.length(); i++) eps.add(new Endpoint(a.getJSONObject(i)));
            if (eps.isEmpty()) throw new JSONException("endpoints");
        } else {
            clientId = null;
            mtu = 1400;
        }
        endpoints = Collections.unmodifiableList(eps);
        dns = strings(o.optJSONArray("dns"));
        bypassPackages = strings(o.optJSONArray("bypass_packages"));
        split = o.getJSONObject("split");
        controls = o.getJSONObject("controls");
    }

    static VpnConfig parse(byte[] envelopeUtf8) throws JSONException {
        return new VpnConfig(new JSONObject(new String(envelopeUtf8, java.nio.charset.StandardCharsets.UTF_8)));
    }

    private static List<String> strings(JSONArray a) throws JSONException {
        List<String> r = new ArrayList<>();
        if (a != null) for (int i = 0; i < a.length(); i++) r.add(a.getString(i));
        return Collections.unmodifiableList(r);
    }

    /**
     * Один и тот же упорядоченный список точек входа (тег, адрес, порт)? Нужно, чтобы при смене списка начинать с первой точки,
     * а при неизменном (поменялись только клиент, mtu, split, меры) сохранять текущую. null у любой стороны — не то же самое.
     */
    public static boolean sameEndpointOrder(VpnConfig a, VpnConfig b) {
        if (a == null || b == null || a.endpoints.size() != b.endpoints.size()) return false;
        for (int i = 0; i < a.endpoints.size(); i++) {
            Endpoint x = a.endpoints.get(i), y = b.endpoints.get(i);
            if (!x.tag.equals(y.tag) || !x.address.equals(y.address) || x.port != y.port) return false;
        }
        return true;
    }

    public boolean hasTunnel() {
        return clientId != null;
    }

    /** Параметры точки входа для {@code xraycore.Start}: пустой объект — режим «только меры». */
    public String goParamsJson(int endpointIndex) {
        try {
            JSONObject p = new JSONObject();
            if (hasTunnel()) {
                Endpoint e = endpoints.get(Math.floorMod(endpointIndex, endpoints.size()));
                p.put("address", e.address).put("port", e.port).put("user_id", e.clientId != null ? e.clientId : clientId).put("sni", e.sni)
                        .put("public_key", e.publicKey).put("short_id", e.shortId).put("fingerprint", e.fingerprint);
            }
            p.put("mtu", mtu);
            return p.toString();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    /** JSON для {@code xraycore.SetControls}: раздельная маршрутизация и меры, время в мс по серверному времени. */
    public String goControlsJson() {
        try {
            JSONObject out = new JSONObject();
            JSONObject s = new JSONObject();
            s.put("mode", split.optString("mode", "off"));
            s.put("vpn_suffixes", split.optJSONArray("vpn_suffixes") == null ? new JSONArray() : split.getJSONArray("vpn_suffixes"));
            s.put("vpn_cidrs", split.optJSONArray("vpn_cidrs") == null ? new JSONArray() : split.getJSONArray("vpn_cidrs"));
            s.put("direct_suffixes", split.optJSONArray("direct_suffixes") == null ? new JSONArray() : split.getJSONArray("direct_suffixes"));
            out.put("split", s);
            JSONArray sites = new JSONArray();
            JSONArray bs = controls.getJSONArray("block_sites");
            for (int i = 0; i < bs.length(); i++) {
                JSONObject b = bs.getJSONObject(i);
                sites.put(new JSONObject().put("id", b.getString("id")).put("suffix", b.getString("suffix"))
                        .put("expires_ms", ms(b.getString("expires_at"))));
            }
            JSONArray slow = new JSONArray();
            JSONArray sl = controls.getJSONArray("slowdowns");
            for (int i = 0; i < sl.length(); i++) {
                JSONObject m = sl.getJSONObject(i);
                JSONObject o = new JSONObject().put("id", m.getString("id")).put("package", m.getString("package"))
                        .put("mode", m.getString("mode")).put("expires_ms", ms(m.getString("expires_at")));
                if (m.has("window_seconds")) o.put("window_ms", m.getLong("window_seconds") * 1000L);
                if (m.has("period_minutes")) o.put("period_ms", m.getLong("period_minutes") * 60_000L);
                if (m.has("kbps")) o.put("kbps", m.getInt("kbps"));
                if (m.has("delay_ms")) o.put("delay_ms", m.getInt("delay_ms"));
                slow.put(o);
            }
            JSONObject ctl = new JSONObject().put("block_sites", sites).put("slowdowns", slow);
            // ADR-021: замедление всего интернета. Ключа может не быть (старый сервер или мер нет): тогда в ядро он тоже не идёт.
            JSONArray dev = controls.optJSONArray("device_slowdowns");
            if (dev != null && dev.length() > 0) {
                JSONArray devOut = new JSONArray();
                for (int i = 0; i < dev.length(); i++) {
                    JSONObject m = dev.getJSONObject(i);
                    JSONArray ivs = m.getJSONArray("intervals");
                    JSONArray ivsMs = new JSONArray();
                    for (int j = 0; j < ivs.length(); j++) {
                        JSONArray pair = ivs.getJSONArray(j);
                        ivsMs.put(new JSONArray().put(ms(pair.getString(0))).put(ms(pair.getString(1))));   // серверное время, не часы телефона
                    }
                    devOut.put(new JSONObject().put("id", m.getString("id")).put("kbps", m.getInt("kbps"))
                            .put("expires_ms", ms(m.getString("expires_at"))).put("intervals_ms", ivsMs));
                }
                ctl.put("device_slowdowns", devOut);
            }
            out.put("controls", ctl);
            return out.toString();
        } catch (JSONException e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static long ms(String iso) throws JSONException {
        long v = Iso.parseMs(iso);
        if (v == Long.MIN_VALUE) throw new JSONException("expires_at");
        return v;
    }
}
