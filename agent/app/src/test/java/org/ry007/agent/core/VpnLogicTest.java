package org.ry007.agent.core;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.TreeSet;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Чистая логика VPN-модуля (ADR-006): домены, окна, DNS, пакеты, ограничитель скорости, очередь задержки, предохранитель. */
public class VpnLogicTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private static final long H = 3_600_000L;

    // --- домены ----------------------------------------------------------------------------------------------------
    @Test
    public void domainAndSubdomainsMatchButNotLookalikes() {
        DomainBlocklist b = new DomainBlocklist(Arrays.asList("Example.COM.", "bad.example.org"));
        assertTrue(b.matches("example.com"));
        assertTrue(b.matches("www.example.com"));
        assertTrue(b.matches("A.B.Example.Com."));
        assertTrue(b.matches("bad.example.org"));
        assertTrue(b.matches("cdn.bad.example.org"));
        assertFalse(b.matches("badexample.com"));
        assertFalse(b.matches("example.com.evil.net"));
        assertFalse(b.matches("example.org"));       // родитель закрытого поддомена не закрыт
        assertFalse(b.matches("com"));
        assertFalse(b.matches(""));
        assertFalse(b.matches(null));
    }

    @Test
    public void normalizeRejectsBadTargets() {
        assertEquals("example.com", DomainBlocklist.normalize("EXAMPLE.com."));
        assertNull(DomainBlocklist.normalize("localhost"));
        assertNull(DomainBlocklist.normalize("192.168.0.1"));
        assertNull(DomainBlocklist.normalize("exa mple.com"));
        assertNull(DomainBlocklist.normalize("-a.com"));
        assertNull(DomainBlocklist.normalize("a..com"));
        assertNull(DomainBlocklist.normalize(null));
        assertTrue(new DomainBlocklist(Arrays.asList("bad target", "localhost")).isEmpty());
    }

    // --- окна ------------------------------------------------------------------------------------------------------
    @Test
    public void windowOpensAtStartOfEachPeriodByServerTime() {
        WindowSchedule w = new WindowSchedule(30_000, 5 * 60_000L);
        long base = 1_800_000_000_000L - (1_800_000_000_000L % (5 * 60_000L));   // начало периода
        assertTrue(w.isOpen(base));
        assertTrue(w.isOpen(base + 29_999));
        assertFalse(w.isOpen(base + 30_000));
        assertFalse(w.isOpen(base + 299_999));
        assertTrue(w.isOpen(base + 300_000));
        assertEquals(base + 30_000, w.nextEdge(base + 5));
        assertEquals(base + 300_000, w.nextEdge(base + 30_000));
        assertEquals(base + 300_000, w.nextEdge(base + 120_000));
        assertEquals(base + 330_000, w.nextEdge(base + 300_000));
    }

    @Test(expected = IllegalArgumentException.class)
    public void windowMustBeShorterThanPeriod() {
        new WindowSchedule(120_000, 120_000);
    }

    // --- DNS -------------------------------------------------------------------------------------------------------
    static byte[] dnsQuery(int id, String name, int type) {
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
        o.write(id >> 8); o.write(id);
        o.write(0x01); o.write(0x00);   // RD
        o.write(0); o.write(1); o.write(0); o.write(0); o.write(0); o.write(0); o.write(0); o.write(0);
        for (String l : name.split("\\.")) {
            o.write(l.length());
            byte[] b = l.getBytes(StandardCharsets.ISO_8859_1);
            o.write(b, 0, b.length);
        }
        o.write(0);
        o.write(type >> 8); o.write(type);
        o.write(0); o.write(1);
        return o.toByteArray();
    }

    @Test
    public void dnsQuestionParsedAndNxdomainBuilt() {
        byte[] q = dnsQuery(0xBEEF, "WWW.Example.com", 28);
        DnsMessage.Question p = DnsMessage.parseQuery(q, 0, q.length);
        assertNotNull(p);
        assertEquals(0xBEEF, p.id);
        assertEquals("www.example.com", p.name);
        assertEquals(28, p.type);
        assertEquals(q.length, p.endOffset);
        byte[] r = DnsMessage.errorResponse(q, 0, p, DnsMessage.RCODE_NXDOMAIN);
        assertEquals(q.length, r.length);
        assertEquals(0xBE, r[0] & 0xFF);
        assertEquals(0xEF, r[1] & 0xFF);
        assertEquals(0x81, r[2] & 0xFF);   // QR + RD
        assertEquals(0x83, r[3] & 0xFF);   // RA + NXDOMAIN
        assertEquals(1, r[5]);
        assertEquals(0, r[7]);             // ответов нет
        assertArrayEquals(Arrays.copyOfRange(q, 12, q.length), Arrays.copyOfRange(r, 12, r.length));
    }

    @Test
    public void malformedDnsIsRejected() {
        byte[] q = dnsQuery(1, "example.com", 1);
        assertNull(DnsMessage.parseQuery(q, 0, 10));
        assertNull(DnsMessage.parseQuery(q, 0, q.length - 3));         // обрыв в конце вопроса
        byte[] resp = q.clone();
        resp[2] |= (byte) 0x80;                                        // это ответ, а не запрос
        assertNull(DnsMessage.parseQuery(resp, 0, resp.length));
        byte[] two = q.clone();
        two[5] = 2;                                                    // два вопроса
        assertNull(DnsMessage.parseQuery(two, 0, two.length));
        byte[] ptr = q.clone();
        ptr[12] = (byte) 0xC0;                                         // сжатие в имени вопроса
        assertNull(DnsMessage.parseQuery(ptr, 0, ptr.length));
        byte[] longLabel = dnsQuery(1, "a.com", 1);
        longLabel[12] = 100;                                           // метка длиннее данных
        assertNull(DnsMessage.parseQuery(longLabel, 0, longLabel.length));
    }

    // --- пакеты ----------------------------------------------------------------------------------------------------
    @Test
    public void ipv4HeaderChecksumMatchesTextbookVector() {
        // классический пример: 4500 0073 0000 4000 4011 b861 c0a8 0001 c0a8 00c7
        byte[] h = new byte[20];
        int[] v = {0x45, 0x00, 0x00, 0x73, 0x00, 0x00, 0x40, 0x00, 0x40, 0x11, 0xb8, 0x61, 0xc0, 0xa8, 0x00, 0x01, 0xc0, 0xa8, 0x00, 0xc7};
        for (int i = 0; i < 20; i++) h[i] = (byte) v[i];
        assertEquals(0, PacketCodec.ipHeaderChecksum(h, 20));
        h[11] = 0;
        h[10] = 0;
        assertEquals(0xb861, PacketCodec.ipHeaderChecksum(h, 20));
    }

    @Test
    public void udpRoundTripAndChecksumsAreValid() {
        int src = PacketCodec.addr("10.255.7.2"), dst = PacketCodec.addr("10.255.7.1");
        byte[] payload = "ответ-тест".getBytes(StandardCharsets.UTF_8);   // нечётная и чётная длины проверяются размером
        byte[] p = PacketCodec.buildUdp(src, 53, dst, 40000, payload, 0, payload.length);
        PacketCodec.Ip4 ip = PacketCodec.parse(p, p.length);
        assertNotNull(ip);
        assertEquals(PacketCodec.PROTO_UDP, ip.proto);
        assertEquals(src, ip.src);
        assertEquals(dst, ip.dst);
        assertEquals(53, ip.srcPort);
        assertEquals(40000, ip.dstPort);
        assertEquals(payload.length, ip.payloadLen);
        assertArrayEquals(payload, Arrays.copyOfRange(p, ip.payloadOff, ip.payloadOff + ip.payloadLen));
        assertEquals(0, PacketCodec.ipHeaderChecksum(p, 20));
        assertEquals(0, PacketCodec.l4Checksum(p, 20, p.length - 20, PacketCodec.PROTO_UDP, src, dst));
        byte[] odd = PacketCodec.buildUdp(src, 53, dst, 40000, new byte[]{1, 2, 3}, 0, 3);
        assertEquals(0, PacketCodec.l4Checksum(odd, 20, odd.length - 20, PacketCodec.PROTO_UDP, src, dst));
    }

    @Test
    public void tcpSynToDnsAddressGetsValidReset() {
        int client = PacketCodec.addr("10.255.7.1"), dns = PacketCodec.addr("10.255.7.2");
        byte[] syn = new byte[40];
        syn[0] = 0x45; syn[3] = 40; syn[8] = 64; syn[9] = 6;
        put32(syn, 12, client); put32(syn, 16, dns);
        syn[20] = (byte) 0xC3; syn[21] = 0x50;      // порт клиента 50000
        syn[22] = 0x03; syn[23] = (byte) 0xE1;      // порт 993... здесь 0x03E1 = 993 (проверяем лишь пересчёт полей)
        put32(syn, 24, 1000);                       // seq
        syn[32] = 0x50;
        syn[33] = PacketCodec.TCP_SYN;
        PacketCodec.Ip4 ip = PacketCodec.parse(syn, syn.length);
        assertNotNull(ip);
        assertEquals(1000L, ip.seq);
        byte[] rst = PacketCodec.buildTcpReset(ip);
        PacketCodec.Ip4 r = PacketCodec.parse(rst, rst.length);
        assertNotNull(r);
        assertEquals(dns, r.src);
        assertEquals(client, r.dst);
        assertEquals(993, r.srcPort);
        assertEquals(50000, r.dstPort);
        assertEquals(PacketCodec.TCP_RST | PacketCodec.TCP_ACK, r.tcpFlags);
        assertEquals(1001L, r.ack);                 // SYN занимает один номер
        assertEquals(0, PacketCodec.ipHeaderChecksum(rst, 20));
        assertEquals(0, PacketCodec.l4Checksum(rst, 20, 20, PacketCodec.PROTO_TCP, dns, client));
    }

    @Test
    public void unparsablePacketsAreNull() {
        assertNull(PacketCodec.parse(new byte[10], 10));
        byte[] v6 = new byte[40];
        v6[0] = 0x60;
        assertNull(PacketCodec.parse(v6, 40));
        byte[] frag = PacketCodec.buildUdp(1, 1, 2, 2, new byte[]{1}, 0, 1);
        frag[6] = 0x20;   // MF
        assertNull(PacketCodec.parse(frag, frag.length));
        byte[] shortTotal = PacketCodec.buildUdp(1, 1, 2, 2, new byte[]{1}, 0, 1);
        assertNull(PacketCodec.parse(shortTotal, shortTotal.length - 1));   // длина в заголовке больше данных
    }

    private static void put32(byte[] b, int p, long v) {
        b[p] = (byte) (v >> 24); b[p + 1] = (byte) (v >> 16); b[p + 2] = (byte) (v >> 8); b[p + 3] = (byte) v;
    }

    // --- ограничитель скорости и задержка --------------------------------------------------------------------------
    @Test
    public void tokenBucketThrottlesToConfiguredRate() {
        TokenBucket tb = new TokenBucket(1000, 1000);   // 1000 байт/с, запас 1000
        assertEquals(0, tb.reserve(0, 1000));            // запас
        assertEquals(1000, tb.reserve(0, 1000));         // следующая тысяча — через секунду
        assertEquals(2000, tb.reserve(0, 1000));
        long wait = tb.reserve(10_000, 500);             // долго молчали: жетоны вернулись, но не больше запаса
        assertEquals(0, wait);
        assertEquals(0, tb.reserve(10_000, 500));
        assertEquals(500, tb.reserve(10_000, 500));
        assertEquals(0, TokenBucket.ofKbps(64).reserve(5, 1500));
    }

    @Test
    public void tokenBucketSurvivesClockGoingBack() {
        TokenBucket tb = new TokenBucket(1000, 1000);
        tb.reserve(5000, 1000);
        assertEquals(1000, tb.reserve(1000, 1000));      // время «вернулось»: жетонов не прибавилось
    }

    @Test
    public void delayLineReleasesInOrderAndIsBounded() {
        DelayLine<String> q = new DelayLine<>(3);
        assertTrue(q.add("b", 0, 300));
        assertTrue(q.add("a", 0, 100));
        assertTrue(q.add("a2", 0, 100));
        assertFalse(q.add("full", 0, 0));
        assertEquals(100, q.nextDueMs());
        assertTrue(q.pollDue(99).isEmpty());
        assertEquals(Arrays.asList("a", "a2"), q.pollDue(100));
        assertEquals(Collections.singletonList("b"), q.pollDue(1000));
        assertEquals(-1, q.nextDueMs());
    }

    // --- план VPN --------------------------------------------------------------------------------------------------
    private static Measure site(String id, String domain, long exp) {
        return new Measure(id, Measure.BLOCK_SITE, "site", domain, 0, null, "parent", exp);
    }

    private static Measure windows(String id, String pkg, int win, int period, long exp) {
        return new Measure(id, Measure.SLOWDOWN, "app", pkg, 0, null, "parent", exp, Measure.MODE_WINDOWS, win, period, 0, 0);
    }

    private static Measure bandwidth(String id, String pkg, long exp) {
        return new Measure(id, Measure.SLOWDOWN, "app", pkg, 0, null, "parent", exp, Measure.MODE_BANDWIDTH, 0, 0, 64, 0);
    }

    private final MeasureEngine engine = new MeasureEngine("org.ry007.agent");

    private VpnPlan vpn(long now, Measure... ms) {
        return VpnPlan.of(engine.plan(Arrays.asList(ms), now));
    }

    @Test
    public void noVpnMeasuresMeansNoVpn() {
        VpnPlan p = vpn(1000, new Measure("1", Measure.BLOCK_APP, "app", "com.example.a", 0, null, "parent", 1000 + H));
        assertFalse(p.needed());
        assertEquals(VpnPlan.Mode.NONE, p.stateAt(1000).mode);
    }

    @Test
    public void siteBlockGivesDnsModeAndSubdomainsAreBlocked() {
        VpnPlan p = vpn(1000, site("1", "example.com", 1000 + H));
        assertTrue(p.needed());
        VpnPlan.State s = p.stateAt(1000);
        assertEquals(VpnPlan.Mode.DNS, s.mode);
        assertEquals("DNS", s.key());
        assertEquals(-1, s.nextEdgeMs);
        assertTrue(p.blocklist.matches("m.example.com"));
    }

    @Test
    public void expiredSiteBlockDisappearsFromPlan() {
        VpnPlan p = vpn(2 * H, site("1", "example.com", H));
        assertFalse(p.needed());
    }

    @Test
    public void windowsCutAppOnlyWhileWindowIsClosed() {
        long period = 5 * 60_000L;
        long t0 = 1_800_000_000_000L - (1_800_000_000_000L % period);
        VpnPlan p = vpn(t0, windows("1", "com.example.chat", 30, 5, t0 + H));
        assertTrue(p.needed());
        VpnPlan.State open = p.stateAt(t0 + 1000);
        assertEquals(VpnPlan.Mode.NONE, open.mode);                 // окно открыто: приложение вне туннеля
        assertEquals(t0 + 30_000, open.nextEdgeMs);
        VpnPlan.State closed = p.stateAt(t0 + 31_000);
        assertEquals(VpnPlan.Mode.CUT, closed.mode);
        assertEquals(new TreeSet<>(Collections.singleton("com.example.chat")), closed.cutApps);
        assertEquals("CUT:com.example.chat", closed.key());
        assertEquals(t0 + period, closed.nextEdgeMs);
    }

    @Test
    public void severalWindowAppsAreCutIndependently() {
        long period = 5 * 60_000L;
        long t0 = 1_800_000_000_000L - (1_800_000_000_000L % period);
        // у первого окно 30 с из 5 минут, у второго 4 минуты из 5 (период тот же)
        VpnPlan p = vpn(t0, windows("1", "com.example.a", 30, 5, t0 + H), windows("2", "com.example.b", 120, 5, t0 + H));
        VpnPlan.State s = p.stateAt(t0 + 60_000);
        assertEquals(new TreeSet<>(Collections.singleton("com.example.a")), s.cutApps);   // b ещё открыт
        assertEquals(t0 + 120_000, s.nextEdgeMs);
        assertEquals(VpnPlan.Mode.CUT, p.stateAt(t0 + 200_000).mode);
        assertEquals(2, p.stateAt(t0 + 200_000).cutApps.size());
    }

    @Test
    public void unknownServerTimeDoesNotCutApps() {
        VpnPlan p = vpn(1000, windows("1", "com.example.chat", 30, 5, 1000 + H));
        assertEquals(VpnPlan.Mode.NONE, p.stateAt(0).mode);
    }

    @Test
    public void siteBlockWinsOverWindowsAndSaysSo() {
        VpnPlan p = vpn(1000, site("1", "example.com", 1000 + H), windows("2", "com.example.chat", 30, 5, 1000 + H));
        assertEquals(VpnPlan.Mode.DNS, p.stateAt(1000).mode);
        assertEquals(1, p.deferred.size());
        assertEquals("slowdown_waits_for_site_block", p.deferred.get(0).reason);
        assertEquals("2", p.deferred.get(0).measure.id);
    }

    @Test
    public void bandwidthAndLatencyAreDeferredHonestly() {
        Measure lat = new Measure("3", Measure.SLOWDOWN, "app", "com.example.v", 0, null, "parent", 1000 + H, Measure.MODE_LATENCY, 0, 0, 0, 3000);
        VpnPlan p = vpn(1000, bandwidth("1", "com.example.a", 1000 + H), lat);
        assertFalse(p.needed());
        List<VpnPlan.Deferred> d = p.deferred;
        assertEquals(2, d.size());
        assertEquals("slowdown_bandwidth_no_forwarder", d.get(0).reason);
        assertEquals("slowdown_latency_no_forwarder", d.get(1).reason);
    }

    @Test
    public void strictestSlowdownPerAppWinsAndProtectedAreRefused() {
        long now = 1000;
        EnforcementPlan p = engine.plan(Arrays.asList(
                windows("1", "com.example.a", 60, 5, now + H),
                windows("2", "com.example.a", 10, 5, now + H),
                bandwidth("3", "com.example.a", now + 2 * H),
                windows("4", "com.android.dialer", 10, 5, now + H),
                windows("5", "org.ry007.agent", 10, 5, now + H)), now);
        assertEquals("2", p.slowdowns.get("com.example.a").id);   // окна строже, у них меньше доля открытого времени
        assertEquals(1, p.slowdowns.size());
        assertTrue(p.refusedProtected.contains("com.android.dialer"));
        assertTrue(p.refusedProtected.contains("org.ry007.agent"));
    }

    @Test
    public void policyEnvelopeParsesSlowdownParamsAndSkipsBadOnes() throws Exception {
        String head = "{\"device_id\":\"d\",\"version\":\"v\",\"server_time\":\"2026-12-09T10:00:00Z\",\"show_reasons\":true,\"measures\":[";
        String tail = "]}";
        String ok = "{\"id\":\"1\",\"kind\":\"app_slowdown\",\"target_kind\":\"app\",\"target\":\"com.example.a\",\"params\":{\"mode\":\"windows\",\"window_seconds\":30,\"period_minutes\":3},\"created_by\":\"parent\",\"expires_at\":\"2026-12-10T10:00:00Z\"}";
        String bad = "{\"id\":\"2\",\"kind\":\"app_slowdown\",\"target_kind\":\"app\",\"target\":\"com.example.b\",\"params\":{\"mode\":\"windows\",\"window_seconds\":999,\"period_minutes\":3},\"created_by\":\"parent\",\"expires_at\":\"2026-12-10T10:00:00Z\"}";
        String noParams = "{\"id\":\"3\",\"kind\":\"app_slowdown\",\"target_kind\":\"app\",\"target\":\"com.example.c\",\"created_by\":\"parent\",\"expires_at\":\"2026-12-10T10:00:00Z\"}";
        String badSite = "{\"id\":\"4\",\"kind\":\"block_site\",\"target_kind\":\"site\",\"target\":\"not a domain\",\"params\":{},\"created_by\":\"parent\",\"expires_at\":\"2026-12-10T10:00:00Z\"}";
        PolicyEnvelope e = PolicyEnvelope.parse((head + ok + "," + bad + "," + noParams + "," + badSite + tail).getBytes(StandardCharsets.UTF_8));
        assertEquals(1, e.measures.size());
        assertEquals(3, e.skipped);
        Measure m = e.measures.get(0);
        assertEquals(30, m.windowSeconds);
        assertEquals(3, m.periodMinutes);
        assertEquals(180_000L, m.windowSchedule().periodMs);
    }

    // --- предохранитель --------------------------------------------------------------------------------------------
    @Test
    public void failGuardGivesUpAfterThreeAndSurvivesRestart() {
        File f = new File(tmp.getRoot(), "state.json");
        VpnFailGuard g = new VpnFailGuard(new FileKeyValueStore(f));
        g.recordFailure();
        g.recordFailure();
        assertFalse(g.giveUp());
        VpnFailGuard reopened = new VpnFailGuard(new FileKeyValueStore(f));
        reopened.recordFailure();
        assertTrue(reopened.giveUp());
        reopened.recordSuccess();
        assertFalse(reopened.giveUp());
        reopened.recordFailure();
        reopened.reset();
        assertFalse(reopened.giveUp());
    }
}
