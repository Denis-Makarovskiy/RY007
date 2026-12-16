package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import org.json.JSONObject;
import org.junit.Test;

/** Связь агента с приложением VPN org.ry007.vpn (ADR-008): проверка пакета, разбор состояния, выбор пути, наблюдение за здоровьем. */
public class VpnAppLinkTest {
    private static final long MIN = 60_000L;
    private static final String PIN = "aa11bb22cc33dd44ee55ff66aa11bb22cc33dd44ee55ff66aa11bb22cc33dd44";   // выдуманный отпечаток

    private static KeyValueStore store() {
        final Map<String, String> m = new HashMap<>();
        return new KeyValueStore() {
            @Override public String get(String k) { return m.get(k); }
            @Override public void put(String k, String v) { m.put(k, v); }
            @Override public void remove(String k) { m.remove(k); }
        };
    }

    private static VpnStatus status(String state, String reason, boolean core, boolean running, String extra) {
        return VpnStatus.parse("{\"state\":\"" + state + "\",\"reason\":\"" + reason + "\",\"core\":" + core + ",\"running\":" + running + extra + "}");
    }

    private static VpnStatus up() { return status("up", "", true, true, ",\"tunnel\":true,\"config_version\":\"v1abc\",\"engine\":\"xray\""); }

    private static VpnRoute.Input in(VpnStatus st) {
        VpnRoute.Input i = new VpnRoute.Input();
        i.needAny = true;
        i.needLocal = true;
        i.installed = true;
        i.trusted = true;
        i.configApplied = true;
        i.status = st;
        return i;
    }

    // --- проверка пакета ---------------------------------------------------------------------------------------------
    @Test
    public void peerMustBeVpnPackageWithPinnedCertificate() {
        assertTrue(VpnApp.trusted("org.ry007.vpn", Arrays.asList(PIN.toUpperCase()), Arrays.asList(PIN), false));
        assertFalse("чужой пакет", VpnApp.trusted("org.evil.vpn", Arrays.asList(PIN), Arrays.asList(PIN), true));
        assertFalse("тот же пакет, чужая подпись", VpnApp.trusted("org.ry007.vpn", Arrays.asList("00" + PIN.substring(2)), Arrays.asList(PIN), true));
        assertFalse("нет сертификатов", VpnApp.trusted("org.ry007.vpn", Collections.<String>emptyList(), Arrays.asList(PIN), true));
        assertFalse("null-пакет", VpnApp.trusted(null, Arrays.asList(PIN), Arrays.asList(PIN), true));
    }

    @Test
    public void withoutPinOnlySameSignatureIsTrusted() {
        assertTrue(VpnApp.trusted("org.ry007.vpn", Collections.<String>emptyList(), Collections.<String>emptyList(), true));
        assertFalse(VpnApp.trusted("org.ry007.vpn", Arrays.asList(PIN), Collections.<String>emptyList(), false));
        assertEquals(2, VpnApp.parsePins(" aa , ,bb").size());
        assertTrue(VpnApp.parsePins("").isEmpty());
        assertTrue(VpnApp.parsePins(null).isEmpty());
    }

    @Test
    public void vpnPackageIsNeverSuspendedOrGated() {
        assertTrue(new MeasureEngine("org.ry007.agent").isProtected(VpnApp.PACKAGE));
        assertTrue(VendorProfile.XIAOMI_HYPEROS.companionPackages.contains(VpnApp.PACKAGE));
    }

    // --- разбор состояния ---------------------------------------------------------------------------------------------
    @Test
    public void statusParsesKnownFieldsAndRejectsGarbage() {
        VpnStatus s = status("up", "", true, true, ",\"tunnel\":true,\"config_version\":\"abc-123\",\"engine\":\"xray\",\"stats\":{\"closed_site\":5,\"Bad Key\":1}");
        assertTrue(s.healthy());
        assertEquals("abc-123", s.configVersion);
        assertEquals("xray", s.engine);
        assertEquals(Boolean.TRUE, s.tunnel);
        assertEquals(Long.valueOf(5), s.stats.get("closed_site"));
        assertFalse("ключ с пробелом отброшен", s.stats.containsKey("Bad Key"));
        assertEquals("unknown", VpnStatus.parse("не json").state);
        assertEquals("unknown", VpnStatus.parse(null).state);
        assertEquals("неизвестное состояние -> unknown", "unknown", VpnStatus.parse("{\"state\":\"all_good\"}").state);
        assertFalse(VpnStatus.unknown().healthy());
        assertEquals("версия с мусором отбрасывается", "", status("up", "", true, true, ",\"config_version\":\"a b;c\"").configVersion);
    }

    @Test
    public void healthyNeedsRunningAndAWorkingState() {
        assertTrue(status("open", "server_unreachable", true, true, "").healthy());   // сервер лёг, меры работают
        assertTrue(status("controls_only", "", true, true, "").healthy());
        assertFalse("состояние up, но ядро не запущено", status("up", "", true, false, "").healthy());
        assertFalse(status("starting", "", true, true, "").healthy());
        assertFalse(status("error", "establish_null", true, false, "").healthy());
        assertFalse(status("stopped", "no_config", true, false, "").healthy());
    }

    @Test
    public void brokenMeansNoCoreOrRejectedConfig() {
        assertTrue(status("error", "core_unavailable", false, false, "").broken());
        assertTrue(status("error", "config_bad_signature", true, false, "").broken());
        assertFalse(status("error", "establish_null", true, false, "").broken());
        assertFalse(status("stopped", "", true, false, "").broken());
        assertTrue("нет данных — не пробуем", VpnStatus.unknown().broken());
    }

    @Test
    public void eventReasonIsShortAndValid() {
        assertEquals("error_config_bad_signature", status("error", "config_bad_signature", true, false, "").eventReason());
        assertEquals("up", up().eventReason());
        assertTrue(status("error", "config_" + "x".repeat(60), true, false, "").eventReason().length() <= 40);
    }

    // --- выбор пути -------------------------------------------------------------------------------------------------
    @Test
    public void noNeedMeansNoVpn() {
        KeyValueStore s = store();
        VpnRoute.Input i = in(up());
        i.needAny = false;
        assertEquals(VpnRoute.Route.NONE, VpnRoute.update(s, i, 0));
        assertEquals(VpnRoute.Route.NONE, VpnRoute.effective(s, false, false, true));
    }

    @Test
    public void withoutVpnAppFallsBackToLocalOrNothing() {
        KeyValueStore s = store();
        VpnRoute.Input i = in(up());
        i.installed = false;
        assertEquals(VpnRoute.Route.LOCAL, VpnRoute.update(s, i, 0));
        i.trusted = false;
        i.installed = true;
        assertEquals("чужая подпись — как будто нет", VpnRoute.Route.LOCAL, VpnRoute.update(s, i, 0));
        i.needLocal = false;
        assertEquals("локальный VPN ничего не умеет (только bandwidth) — не поднимаем", VpnRoute.Route.NONE, VpnRoute.update(s, i, 0));
        assertEquals("до первого решения — прежнее поведение", VpnRoute.Route.LOCAL, VpnRoute.stored(store()));
    }

    @Test
    public void healthyAppIsChosenAndKept() {
        KeyValueStore s = store();
        assertEquals(VpnRoute.Route.APP, VpnRoute.update(s, in(up()), 0));
        assertEquals(VpnRoute.Route.APP, VpnRoute.update(s, in(up()), MIN));
        assertEquals(VpnRoute.Route.APP, VpnRoute.effective(s, true, true, true));
    }

    @Test
    public void appIsTriedBeforeItIsHealthyBecauseAlwaysOnStartsIt() {
        KeyValueStore s = store();
        VpnStatus stopped = status("stopped", "", true, false, ",\"config_version\":\"v1\"");
        assertEquals("служба поднимется always-on, который включим на этом пути", VpnRoute.Route.APP, VpnRoute.update(s, in(stopped), 0));
    }

    @Test
    public void appWithoutCoreOrConfigIsNotTried() {
        KeyValueStore s = store();
        assertEquals(VpnRoute.Route.LOCAL, VpnRoute.update(s, in(status("error", "core_unavailable", false, false, "")), 0));
        VpnRoute.Input i = in(up());
        i.configApplied = false;
        assertEquals(VpnRoute.Route.LOCAL, VpnRoute.update(s, i, 0));
    }

    @Test
    public void fallbackOnlyAfterTwoBadObservationsThenWaitsBeforeRetry() {
        KeyValueStore s = store();
        VpnStatus bad = status("error", "establish_null", true, false, ",\"config_version\":\"v1\"");
        assertEquals(VpnRoute.Route.APP, VpnRoute.update(s, in(up()), 0));
        assertEquals("одно плохое наблюдение — терпим", VpnRoute.Route.APP, VpnRoute.update(s, in(bad), MIN));
        assertEquals("второе — запасной путь", VpnRoute.Route.LOCAL, VpnRoute.update(s, in(bad), 2 * MIN));
        assertEquals("пока рано повторять, остаёмся на локальном", VpnRoute.Route.LOCAL, VpnRoute.update(s, in(up()), 10 * MIN));
        assertEquals("после паузы — снова пробуем приложение", VpnRoute.Route.APP, VpnRoute.update(s, in(up()), 2 * MIN + VpnRoute.RETRY_MS + 1));
    }

    @Test
    public void healthyObservationResetsBadStreak() {
        KeyValueStore s = store();
        VpnStatus bad = status("starting", "", true, true, ",\"config_version\":\"v1\"");
        VpnRoute.update(s, in(up()), 0);
        VpnRoute.update(s, in(bad), MIN);
        VpnRoute.update(s, in(up()), 2 * MIN);
        assertEquals("счётчик сброшен: одно плохое снова терпимо", VpnRoute.Route.APP, VpnRoute.update(s, in(bad), 3 * MIN));
    }

    @Test
    public void removedAppFallsBackImmediatelyBetweenSyncs() {
        KeyValueStore s = store();
        VpnRoute.update(s, in(up()), 0);
        assertEquals(VpnRoute.Route.LOCAL, VpnRoute.effective(s, true, true, false));
        assertEquals(VpnRoute.Route.NONE, VpnRoute.effective(s, true, false, false));
    }

    @Test
    public void phoneClockMovingBackDoesNotBlockRetryForever() {
        KeyValueStore s = store();
        VpnStatus bad = status("error", "establish_null", true, false, ",\"config_version\":\"v1\"");
        VpnRoute.update(s, in(up()), 100 * MIN);
        VpnRoute.update(s, in(bad), 101 * MIN);
        VpnRoute.update(s, in(bad), 102 * MIN);
        assertEquals(VpnRoute.Route.APP, VpnRoute.update(s, in(up()), 0));   // часы ушли на годы назад
    }

    // --- здоровье и счётчики ----------------------------------------------------------------------------------------
    @Test
    public void downSecondsCountFromServerTimeAndUnknownIsNotZero() {
        KeyValueStore s = store();
        VpnHealthTracker t = new VpnHealthTracker(s);
        assertEquals(0, t.downSeconds(1000));
        t.observe(true, 1_000_000L);
        assertEquals(0, t.downSeconds(1_000_000L));
        t.observe(true, 1_500_000L);   // начало не сдвигается
        assertEquals(900, t.downSeconds(1_900_000L));
        t.observe(false, 2_000_000L);
        assertEquals(0, t.downSeconds(2_100_000L));
        t.observe(true, 0);   // серверного времени нет: неисправно, сколько — неизвестно
        assertEquals(-1, t.downSeconds(5_000_000L));
        t.observe(true, 6_000_000L);   // время появилось
        assertEquals(10, t.downSeconds(6_010_000L));
    }

    @Test
    public void statsDeltasSurviveKernelRestart() {
        KeyValueStore s = store();
        assertEquals(Long.valueOf(5), VpnStatsDelta.take(s, status("up", "", true, true, ",\"stats\":{\"closed_site\":5,\"direct\":900}")).get("closed_site"));
        assertTrue(VpnStatsDelta.take(s, status("up", "", true, true, ",\"stats\":{\"closed_site\":5}")).isEmpty());
        assertEquals(Long.valueOf(3), VpnStatsDelta.take(s, status("up", "", true, true, ",\"stats\":{\"closed_site\":8}")).get("closed_site"));
        assertEquals("ядро перезапущено: берём текущее", Long.valueOf(2), VpnStatsDelta.take(s, status("up", "", true, true, ",\"stats\":{\"closed_site\":2}")).get("closed_site"));
        assertFalse("direct в события не идёт", VpnStatsDelta.take(s, status("up", "", true, true, ",\"stats\":{\"direct\":7}")).containsKey("direct"));
    }

    @Test
    public void deviceStateCarriesVpnBlockOnlyWhenKnown() throws Exception {
        JSONObject b = SignalEvents.vpnBlock("app", true, up(), 42);
        JSONObject ds = SignalEvents.deviceState(1_700_000_000_000L, 50, false, "wifi", 0, null, "0.1.0", false, b);
        assertEquals("up", ds.getJSONObject("vpn").getString("state"));
        assertEquals("v1abc", ds.getJSONObject("vpn").getString("config_version"));
        assertEquals("xray", ds.getJSONObject("vpn").getString("engine"));
        assertEquals(42, ds.getJSONObject("vpn").getInt("down_seconds"));
        assertFalse(SignalEvents.deviceState(1_700_000_000_000L, 50, false, "wifi", 0, null, "0.1.0", false).has("vpn"));
        JSONObject unknown = SignalEvents.vpnBlock("local", false, null, -1);
        assertEquals("unknown", unknown.getString("state"));
        assertFalse("неизвестное время простоя не посылается", unknown.has("down_seconds"));
        assertNotNull(unknown.getString("engine"));
    }

    @Test
    public void openDiagnosticsAreParsedStrictlyAndForwarded() throws Exception {
        VpnStatus st = status("open", "server_unreachable", true, true,
                ",\"probe_error\":\"timeout\",\"endpoint\":\"ep-a\",\"open_restarts\":2,\"open_seconds\":700");
        assertEquals(VpnStatus.OPEN_UNREACHABLE, st.eventReason());
        JSONObject b = SignalEvents.vpnBlock("app", true, st, 0);
        assertEquals("timeout", b.getString("probe_error"));
        assertEquals("ep-a", b.getString("endpoint"));
        assertEquals(2, b.getInt("open_restarts"));
        assertEquals(700, b.getInt("open_seconds"));
        VpnStatus bad = status("open", "server_unreachable", true, true,
                ",\"probe_error\":\"Bad Text!\",\"endpoint\":\"a b\",\"open_restarts\":-5,\"open_seconds\":-1");
        JSONObject bb = SignalEvents.vpnBlock("app", true, bad, 0);
        assertFalse(bb.has("probe_error") || bb.has("endpoint") || bb.has("open_restarts") || bb.has("open_seconds"));
        assertFalse("старое приложение VPN: полей нет", SignalEvents.vpnBlock("app", true, up(), 0).has("open_seconds"));
    }
}
