package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/** ADR-009: раздел доверия, смена ключа подписи и адреса сервера по подписанной политике. */
public class TrustTest {
    static final class MemStore implements KeyValueStore {
        final Map<String, String> m = new HashMap<>();
        public String get(String k) { return m.get(k); }
        public void put(String k, String v) { m.put(k, v); }
        public void remove(String k) { m.remove(k); }
    }

    static PolicyEnvelope trustEnv(Vectors v) throws Exception {
        PolicyVerifier.Result r = v.verify("with_trust");
        assertEquals(PolicyVerifier.Status.OK, r.status);
        return r.envelope;
    }

    // --- раздел доверия внутри подписанной политики ------------------------------------------------------------------
    @Test
    public void trustSectionIsParsedFromSignedPolicy() throws Exception {
        Vectors v = new Vectors();
        PolicyEnvelope e = trustEnv(v);
        assertEquals(Arrays.asList("https://a.test.invalid", "https://b.test.invalid:8443"), e.serverUrls);
        assertEquals(v.root.getString("successor_key_id"), e.nextKeyId);
        assertEquals(v.root.getString("successor_public_key"), e.nextPublicKey);
        assertEquals(6, e.measures.size());   // меры при этом читаются как раньше
    }

    @Test
    public void policyWithoutTrustHasNone() throws Exception {
        PolicyEnvelope e = new Vectors().verify("valid").envelope;
        assertTrue(e.serverUrls.isEmpty());
        assertNull(e.nextKeyId);
        assertNull(e.nextPublicKey);
    }

    @Test
    public void tamperedTrustSectionBreaksSignature() throws Exception {
        Vectors v = new Vectors();
        JSONObject c = new JSONObject(v.caseJson("with_trust"));
        JSONObject env = new JSONObject(new String(Base64Url.decode(c.getString("envelope")), java.nio.charset.StandardCharsets.UTF_8));
        env.getJSONObject("trust").put("server_urls", new org.json.JSONArray().put("https://evil.test.invalid"));
        c.put("envelope", Base64Url.encode(env.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertEquals(PolicyVerifier.Status.BAD_SIGNATURE, PolicyVerifier.verify(c.toString(), v.publicKey, v.keyId, v.deviceId, 0).status);
    }

    // --- ключ-преемник -------------------------------------------------------------------------------------------------
    @Test
    public void successorIsRememberedFromVerifiedPolicy() throws Exception {
        Vectors v = new Vectors();
        MemStore st = new MemStore();
        assertNull(KeyRotation.successor(st));
        assertTrue(KeyRotation.remember(st, trustEnv(v), v.keyId, v.publicKey));
        KeyRotation.Key s = KeyRotation.successor(st);
        assertEquals(v.root.getString("successor_key_id"), s.keyId);
        assertEquals(v.root.getString("successor_public_key"), s.publicKeyB64u);
        assertFalse(KeyRotation.remember(st, trustEnv(v), v.keyId, v.publicKey));   // повтор: без изменений
    }

    @Test
    public void successorEqualToPinnedKeyIsNotRemembered() throws Exception {
        Vectors v = new Vectors();
        MemStore st = new MemStore();
        // закреплён уже тот ключ, что объявлен преемником (после смены): запоминать нечего
        assertFalse(KeyRotation.remember(st, trustEnv(v), v.root.getString("successor_key_id"), v.root.getString("successor_public_key")));
        assertNull(KeyRotation.successor(st));
    }

    @Test
    public void responseSignedBySuccessorIsPromoted() throws Exception {
        Vectors v = new Vectors();
        MemStore st = new MemStore();
        KeyRotation.remember(st, trustEnv(v), v.keyId, v.publicKey);
        String body = v.caseJson("signed_by_successor");
        // до объявления закреплённый ключ такой ответ не принимает
        assertEquals(PolicyVerifier.Status.KEY_MISMATCH, PolicyVerifier.verify(body, v.publicKey, v.keyId, v.deviceId, 0).status);
        KeyRotation.Key cand = KeyRotation.candidateFor(st, body, v.keyId);
        assertNotNull(cand);
        PolicyVerifier.Result r = PolicyVerifier.verify(body, cand.publicKeyB64u, cand.keyId, v.deviceId, 0);
        assertTrue(r.ok());
        KeyRotation.Key pinned = KeyRotation.promoted(st, cand);
        assertEquals(v.root.getString("successor_key_id"), pinned.keyId);
        assertNull(KeyRotation.successor(st));   // преемник использован
        // старый ключ после смены больше не принимается новым закреплённым ключом
        assertEquals(PolicyVerifier.Status.KEY_MISMATCH, PolicyVerifier.verify(v.caseJson("valid"), pinned.publicKeyB64u, pinned.keyId, v.deviceId, 0).status);
    }

    @Test
    public void successorKeyIdWithWrongSignatureIsRejected() throws Exception {
        Vectors v = new Vectors();
        MemStore st = new MemStore();
        KeyRotation.remember(st, trustEnv(v), v.keyId, v.publicKey);
        // ответ называет key_id преемника, но подписан другим ключом
        JSONObject forged = new JSONObject(v.caseJson("signed_by_other_key")).put("key_id", v.root.getString("successor_key_id"));
        KeyRotation.Key cand = KeyRotation.candidateFor(st, forged.toString(), v.keyId);
        assertNotNull(cand);
        assertEquals(PolicyVerifier.Status.BAD_SIGNATURE,
                PolicyVerifier.verify(forged.toString(), cand.publicKeyB64u, cand.keyId, v.deviceId, 0).status);
    }

    @Test
    public void unknownKeyIdIsNotACandidate() throws Exception {
        Vectors v = new Vectors();
        MemStore st = new MemStore();
        // преемник не объявлен: ответ от «преемника» остаётся отвергнутым, как раньше
        assertNull(KeyRotation.candidateFor(st, v.caseJson("signed_by_successor"), v.keyId));
        KeyRotation.remember(st, trustEnv(v), v.keyId, v.publicKey);
        JSONObject other = new JSONObject(v.caseJson("signed_by_successor")).put("key_id", "some-other");
        assertNull(KeyRotation.candidateFor(st, other.toString(), v.keyId));
        assertNull(KeyRotation.candidateFor(st, "not json", v.keyId));
        assertNull(KeyRotation.candidateFor(st, v.caseJson("valid"), v.keyId));   // свой key_id: обычная проверка
    }

    @Test
    public void malformedNextKeyIsIgnored() throws Exception {
        assertFalse(KeyRotation.validPublicKey("AAAA"));
        assertFalse(KeyRotation.validPublicKey(null));
        assertFalse(KeyRotation.validKeyId("bad key id"));
        assertFalse(KeyRotation.validKeyId(""));
        assertTrue(KeyRotation.validKeyId("ry007-next-test"));
    }

    // --- адреса сервера --------------------------------------------------------------------------------------------------
    @Test
    public void urlsAreNormalizedDedupedAndLimited() {
        assertEquals(Arrays.asList("https://a.test.invalid", "https://b.test.invalid:8443"),
                ServerFailover.normalizeList(Arrays.asList("https://A.test.invalid/", "http://x.test.invalid", "https://a.test.invalid",
                        "https://b.test.invalid:8443/path", "javascript:alert(1)", null, "ftp://f.test.invalid"), false));
        assertEquals(4, ServerFailover.normalizeList(Arrays.asList("https://1.t", "https://2.t", "https://3.t", "https://4.t", "https://5.t"), false).size());
        assertEquals(Arrays.asList("http://localhost:8000"), ServerFailover.normalizeList(Arrays.asList("http://localhost:8000"), true));
    }

    @Test
    public void signedUrlListIsStored() throws Exception {
        MemStore st = new MemStore();
        assertTrue(ServerFailover.remember(st, trustEnv(new Vectors()), false));
        assertEquals(Arrays.asList("https://a.test.invalid", "https://b.test.invalid:8443"), ServerFailover.stored(st));
        assertFalse(ServerFailover.remember(st, trustEnv(new Vectors()), false));
        assertFalse(ServerFailover.remember(st, new Vectors().verify("valid").envelope, false));   // раздела нет: прежний список остаётся
        assertEquals(2, ServerFailover.stored(st).size());
    }

    @Test
    public void currentUrlIsKeptWhileItWorks() throws Exception {
        MemStore st = new MemStore();
        ServerFailover.remember(st, trustEnv(new Vectors()), false);
        // текущий — основной, отказов нет: переезда нет
        assertNull(ServerFailover.next(st, "https://a.test.invalid", 1_000_000));
        // текущий — не основной, но в списке: плановый переезд на основной
        ServerFailover.Plan p = ServerFailover.next(st, "https://b.test.invalid:8443", 1_000_000);
        assertEquals("https://a.test.invalid", p.url);
        assertEquals("planned_0", p.eventReason());
    }

    @Test
    public void failoverNeedsThreeFailuresOverThirtyMinutes() throws Exception {
        MemStore st = new MemStore();
        ServerFailover.remember(st, trustEnv(new Vectors()), false);
        String cur = "https://a.test.invalid";
        long t = 10_000_000;
        ServerFailover.recordFailure(st, t);
        ServerFailover.recordFailure(st, t + 60_000);
        assertNull(ServerFailover.next(st, cur, t + 120_000));                        // два отказа
        ServerFailover.recordFailure(st, t + 120_000);
        assertNull(ServerFailover.next(st, cur, t + 10 * 60_000));                    // три, но меньше 30 минут
        ServerFailover.Plan p = ServerFailover.next(st, cur, t + 31 * 60_000);
        assertEquals("https://b.test.invalid:8443", p.url);
        assertEquals("failover_1", p.eventReason());
    }

    @Test
    public void successInBetweenResetsFailures() throws Exception {
        MemStore st = new MemStore();
        ServerFailover.remember(st, trustEnv(new Vectors()), false);
        for (int i = 0; i < 3; i++) ServerFailover.recordFailure(st, 10_000_000 + i);
        ServerFailover.recordSuccess(st);
        assertNull(ServerFailover.next(st, "https://a.test.invalid", 10_000_000 + 3_600_000));
    }

    @Test
    public void unauthorizedAndOtherClientErrorsAreNotOutage() {
        assertTrue(ServerFailover.isOutage(-1));
        assertTrue(ServerFailover.isOutage(500));
        assertTrue(ServerFailover.isOutage(503));
        assertTrue(ServerFailover.isOutage(404));
        assertFalse(ServerFailover.isOutage(401));
        assertFalse(ServerFailover.isOutage(403));
        assertFalse(ServerFailover.isOutage(429));
        assertFalse(ServerFailover.isOutage(422));
    }

    @Test
    public void probesAreRateLimitedAndRotateCandidates() {
        MemStore st = new MemStore();
        st.put("srv_urls", "https://a.t\nhttps://b.t\nhttps://c.t\n");
        long t = 50_000_000;
        for (int i = 0; i < 3; i++) ServerFailover.recordFailure(st, t - 3_600_000 + i);
        ServerFailover.Plan p1 = ServerFailover.next(st, "https://a.t", t);
        assertEquals("https://b.t", p1.url);
        ServerFailover.markProbe(st, t);
        assertNull(ServerFailover.next(st, "https://a.t", t + 60_000));               // слишком рано
        ServerFailover.Plan p2 = ServerFailover.next(st, "https://a.t", t + ServerFailover.PROBE_EVERY_MS);
        assertEquals("https://c.t", p2.url);                                           // следующий кандидат
    }

    @Test
    public void candidateMustPresentPinnedOrSuccessorKey() throws Exception {
        Vectors v = new Vectors();
        String succ = v.root.getString("successor_public_key");
        assertTrue(ServerFailover.keyMatches(v.publicKey, v.publicKey, null));
        assertTrue(ServerFailover.keyMatches(succ, v.publicKey, succ));
        assertFalse(ServerFailover.keyMatches(succ, v.publicKey, null));
        assertFalse(ServerFailover.keyMatches(v.root.getString("other_public_key"), v.publicKey, succ));
        assertFalse(ServerFailover.keyMatches("AAAA", "AAAA", "AAAA"));               // не 32 байта
        assertFalse(ServerFailover.keyMatches(null, v.publicKey, succ));
    }

    @Test
    public void switchedKeepsOldUrlInListAndStopsPlannedLoop() {
        MemStore st = new MemStore();
        st.put("srv_urls", "https://a.t\nhttps://b.t\n");
        for (int i = 0; i < 3; i++) ServerFailover.recordFailure(st, i + 1);
        ServerFailover.switched(st, "https://a.t", "https://b.t");
        assertEquals(Arrays.asList("https://b.t", "https://a.t"), ServerFailover.stored(st));
        assertNull(ServerFailover.next(st, "https://b.t", 90_000_000));               // новый адрес первый, отказов нет
    }

    @Test
    public void switchedKeepsListWithinLimit() {
        MemStore st = new MemStore();
        st.put("srv_urls", "https://1.t\nhttps://2.t\nhttps://3.t\nhttps://4.t\n");
        ServerFailover.switched(st, "https://1.t", "https://4.t");
        assertEquals(Arrays.asList("https://4.t", "https://2.t", "https://3.t", "https://1.t"), ServerFailover.stored(st));
    }

    // --- обратная связь ----------------------------------------------------------------------------------------------------
    @Test
    public void deviceStateCarriesTrustFields() throws Exception {
        JSONObject ds = SignalEvents.deviceState(1_800_000_000_000L, 50, false, "wifi", 0, null, "1", false);
        SignalEvents.withTrust(ds, "key-1", "key-2", "https://a.test.invalid");
        assertEquals("key-1", ds.getString("pinned_key_id"));
        assertEquals("key-2", ds.getString("successor_key_id"));
        assertEquals("https://a.test.invalid", ds.getString("server_url"));
        JSONObject unknown = SignalEvents.withTrust(SignalEvents.deviceState(1_800_000_000_000L, 50, false, "wifi", 0, null, "1", false),
                null, null, "not a url");
        assertFalse(unknown.has("pinned_key_id") || unknown.has("successor_key_id") || unknown.has("server_url"));
    }
}
