package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

public class PolicyVerifierTest {
    @Test
    public void validPolicyFromServerVerifiesAndParses() throws Exception {
        Vectors v = new Vectors();
        PolicyVerifier.Result r = v.verify("valid");
        assertEquals(PolicyVerifier.Status.OK, r.status);
        PolicyEnvelope e = r.envelope;
        assertEquals(v.deviceId, e.deviceId);
        assertEquals(v.serverTimeMs, e.serverTimeMs);
        assertTrue(e.showReasons);
        assertEquals(6, e.measures.size());
        assertEquals(0, e.skipped);
        Measure pause = find(e, Measure.PAUSE);
        assertEquals("com.example.social", pause.target);
        assertEquals(15, pause.waitSeconds);
        assertEquals("Соцсеть вместо уроков", pause.reason);
        assertEquals(v.serverTimeMs + 24 * 3600_000L, pause.expiresAtMs);
        assertNotNull(r.envelopeJson);
    }

    @Test
    public void reasonsAreAbsentWhenParentHidThem() throws Exception {
        PolicyVerifier.Result r = new Vectors().verify("no_reasons");
        assertTrue(r.ok());
        assertFalse(r.envelope.showReasons);
        for (Measure m : r.envelope.measures) assertNull(m.reason);
    }

    @Test
    public void tamperedEnvelopeIsRejected() throws Exception {
        assertEquals(PolicyVerifier.Status.BAD_SIGNATURE, new Vectors().verify("tampered_envelope").status);
    }

    @Test
    public void signatureWithoutDomainPrefixIsRejected() throws Exception {
        assertEquals(PolicyVerifier.Status.BAD_SIGNATURE, new Vectors().verify("signature_without_prefix").status);
    }

    @Test
    public void signatureWithOtherDomainPrefixIsRejected() throws Exception {
        assertEquals(PolicyVerifier.Status.BAD_SIGNATURE, new Vectors().verify("other_domain_prefix").status);
    }

    @Test
    public void signatureByAnotherKeyIsRejected() throws Exception {
        assertEquals(PolicyVerifier.Status.BAD_SIGNATURE, new Vectors().verify("signed_by_other_key").status);
    }

    @Test
    public void pinnedWrongPublicKeyRejectsGoodPolicy() throws Exception {
        Vectors v = new Vectors();
        PolicyVerifier.Result r = PolicyVerifier.verify(v.caseJson("valid"), v.root.getString("other_public_key"), v.keyId, v.deviceId, 0);
        assertEquals(PolicyVerifier.Status.BAD_SIGNATURE, r.status);
    }

    @Test
    public void unknownKeyIdIsRejected() throws Exception {
        Vectors v = new Vectors();
        assertEquals(PolicyVerifier.Status.KEY_MISMATCH, PolicyVerifier.verify(v.caseJson("valid"), v.publicKey, "other-id", v.deviceId, 0).status);
    }

    @Test
    public void policyForAnotherDeviceIsRejected() throws Exception {
        Vectors v = new Vectors();
        assertEquals(PolicyVerifier.Status.DEVICE_MISMATCH, PolicyVerifier.verify(v.caseJson("valid"), v.publicKey, v.keyId, "someone-else", 0).status);
    }

    @Test
    public void olderPolicyThanAcceptedIsStaleRollbackProtection() throws Exception {
        Vectors v = new Vectors();
        assertEquals(PolicyVerifier.Status.STALE,
                PolicyVerifier.verify(v.caseJson("valid"), v.publicKey, v.keyId, v.deviceId, v.serverTimeMs + 1000).status);
        assertTrue(PolicyVerifier.verify(v.caseJson("valid"), v.publicKey, v.keyId, v.deviceId, v.serverTimeMs).ok());
    }

    @Test
    public void flippedSignatureBitIsRejected() throws Exception {
        Vectors v = new Vectors();
        JSONObject o = new JSONObject(v.caseJson("valid"));
        byte[] sig = Base64Url.decode(o.getString("signature"));
        sig[10] ^= 0x01;
        o.put("signature", Base64Url.encode(sig));
        assertEquals(PolicyVerifier.Status.BAD_SIGNATURE, PolicyVerifier.verify(o.toString(), v.publicKey, v.keyId, v.deviceId, 0).status);
    }

    @Test
    public void outerUnsignedFieldsAreIgnored() throws Exception {
        Vectors v = new Vectors();
        JSONObject o = new JSONObject(v.caseJson("valid"));
        o.put("version", "forged").put("server_time", "2099-01-01T00:00:00Z");
        PolicyVerifier.Result r = PolicyVerifier.verify(o.toString(), v.publicKey, v.keyId, v.deviceId, 0);
        assertTrue(r.ok());
        assertEquals(v.serverTimeMs, r.envelope.serverTimeMs);   // время и версия берутся только из подписанного envelope
        assertFalse(r.envelope.version.equals("forged"));
    }

    @Test
    public void garbageIsBadFormatNotException() throws Exception {
        Vectors v = new Vectors();
        for (String s : new String[]{"", "not json", "{}", "{\"key_id\":\"" + v.keyId + "\"}",
                "{\"key_id\":\"" + v.keyId + "\",\"envelope\":\"!!!\",\"signature\":\"AA\"}"}) {
            assertEquals(s, PolicyVerifier.Status.BAD_FORMAT, PolicyVerifier.verify(s, v.publicKey, v.keyId, v.deviceId, 0).status);
        }
        assertEquals(PolicyVerifier.Status.BAD_SIGNATURE,
                PolicyVerifier.verify(v.caseJson("valid"), "AAAA", v.keyId, v.deviceId, 0).status);   // ключ не 32 байта
    }

    static Measure find(PolicyEnvelope e, String kind) {
        for (Measure m : e.measures) if (m.kind.equals(kind)) return m;
        throw new AssertionError(kind);
    }
}
