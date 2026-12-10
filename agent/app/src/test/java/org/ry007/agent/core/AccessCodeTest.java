package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

/** ADR-012: код доступа к приложению: разбор из подписанной политики, проверка хеша сервера, пауза после неверных вводов, сеанс. Код выдуманный. */
public class AccessCodeTest {
    static final String CODE = "482913";   // тот же выдуманный код, что в agent/tools/gen_policy_vectors.py

    static final class Mem implements KeyValueStore {
        final Map<String, String> m = new HashMap<>();
        public String get(String k) { return m.get(k); }
        public void put(String k, String v) { m.put(k, v); }
        public void remove(String k) { m.remove(k); }
    }

    private static AccessCode serverCode() throws Exception {
        PolicyEnvelope e = new Vectors().verify("with_access_code").envelope;
        assertTrue(e.accessCodePresent);
        assertNotNull(e.accessCode);
        return e.accessCode;
    }

    private static Mem withCode() throws Exception {
        Mem s = new Mem();
        assertEquals(AccessGuard.Change.SET, AccessGuard.applyPolicy(s, true, serverCode()));
        return s;
    }

    // --- разбор и проверка -----------------------------------------------------------------------------------------
    @Test
    public void serverHashVerifiesOnlyTheRealCode() throws Exception {
        AccessCode c = serverCode();
        assertTrue(c.iterations >= AccessCode.MIN_ITER);
        assertEquals(32, c.hash.length);
        assertTrue(c.verify(CODE));
        assertFalse(c.verify("000000"));
        assertFalse(c.verify("48291"));
        assertFalse(c.verify(CODE + "0"));
    }

    @Test
    public void badFormatIsNeverAccepted() throws Exception {
        AccessCode c = serverCode();
        for (String bad : new String[]{null, "", "123", "123456789", "12ab56", " 482913", "482913 ", "٤٨٢٩١٣"}) assertFalse(String.valueOf(bad), c.verify(bad));
    }

    @Test
    public void policyWithoutSectionOrWithFrpOnlyHasNoCode() throws Exception {
        PolicyEnvelope v = new Vectors().verify("valid").envelope;
        assertFalse(v.accessCodePresent);
        assertNull(v.accessCode);
        PolicyEnvelope f = new Vectors().verify("with_frp").envelope;
        assertFalse(f.accessCodePresent);
        PolicyEnvelope both = new Vectors().verify("with_access_code_and_frp").envelope;
        assertTrue(both.accessCodePresent);
        assertNotNull(both.accessCode);
        assertEquals(2, both.frpAccounts.size());   // FRP рядом с кодом читается как раньше
        assertEquals(6, both.measures.size());
    }

    @Test
    public void signedButInvalidParamsAreRejectedNotTreatedAsRemoval() throws Exception {
        PolicyEnvelope bad = new Vectors().verify("bad_access_code_params").envelope;   // итераций 10 < 100000
        assertTrue(bad.accessCodePresent);
        assertNull(bad.accessCode);
        Mem s = withCode();
        assertEquals(AccessGuard.Change.INVALID, AccessGuard.applyPolicy(s, bad.accessCodePresent, bad.accessCode));
        assertTrue(AccessGuard.required(s));   // сбой сервера не открывает приложение
    }

    private static JSONObject rec(String alg, Object iter, String salt, String hash) throws Exception {
        return new JSONObject().put("alg", alg).put("iter", iter).put("salt", salt).put("hash", hash);
    }

    @Test
    public void parseRejectsMalformedSections() throws Exception {
        JSONObject ok = new JSONObject(serverCode().toJson());
        assertNotNull(AccessCode.parse(ok));
        String salt = ok.getString("salt"), hash = ok.getString("hash");
        assertNull(AccessCode.parse(null));
        assertNull(AccessCode.parse(rec("md5", 150000, salt, hash)));
        assertNull(AccessCode.parse(rec("pbkdf2-sha256", 99999, salt, hash)));
        assertNull(AccessCode.parse(rec("pbkdf2-sha256", 5_000_000, salt, hash)));
        assertNull(AccessCode.parse(rec("pbkdf2-sha256", "150000", salt, hash)));
        assertNull(AccessCode.parse(rec("pbkdf2-sha256", 150000, "AA", hash)));              // соль короче 8 байт
        assertNull(AccessCode.parse(rec("pbkdf2-sha256", 150000, salt, "AAAA")));            // хеш не 32 байта
        assertNull(AccessCode.parse(rec("pbkdf2-sha256", 150000, "!!!", hash)));             // не base64url
        assertNull(AccessCode.fromStored("not json"));
        assertNull(AccessCode.fromStored(null));
    }

    @Test
    public void storedFormRoundTripsAndRefIsSaltPrefix() throws Exception {
        AccessCode c = serverCode();
        AccessCode back = AccessCode.fromStored(c.toJson());
        assertTrue(c.sameAs(back));
        assertEquals(8, c.ref().length());
        assertTrue(new JSONObject(c.toJson()).getString("salt").startsWith(c.ref()));
        assertFalse(c.toJson().contains(CODE));
    }

    // --- применение политики ---------------------------------------------------------------------------------------
    @Test
    public void policyLifecycleSetChangedRemoved() throws Exception {
        Mem s = new Mem();
        assertEquals("unknown", AccessGuard.report(s));   // политики ещё не было: неизвестно, не «нет»
        assertEquals(AccessGuard.Change.UNCHANGED, AccessGuard.applyPolicy(s, false, null));
        assertEquals("none", AccessGuard.report(s));
        assertFalse(AccessGuard.required(s));
        AccessCode c = serverCode();
        assertEquals(AccessGuard.Change.SET, AccessGuard.applyPolicy(s, true, c));
        assertEquals("set", AccessGuard.report(s));
        assertTrue(AccessGuard.required(s));
        assertEquals(AccessGuard.Change.UNCHANGED, AccessGuard.applyPolicy(s, true, c));
        // другой код: счётчик неудач обнуляется
        s.putLong(AccessGuard.K_FAILS, 4);
        AccessCode other = AccessCode.parse(new JSONObject(c.toJson()).put("salt", "AAAAAAAAAAAAAAAAAAAAAA"));
        assertEquals(AccessGuard.Change.CHANGED, AccessGuard.applyPolicy(s, true, other));
        assertNull(s.get(AccessGuard.K_FAILS));
        assertEquals(AccessGuard.Change.REMOVED, AccessGuard.applyPolicy(s, false, null));
        assertFalse(AccessGuard.required(s));
        assertEquals("none", AccessGuard.report(s));
    }

    // --- пауза после неверных вводов -------------------------------------------------------------------------------
    @Test
    public void fiveWrongThenThirtySecondsThenDoublingUpToFifteenMinutes() throws Exception {
        Mem s = withCode();
        long t = 1_000_000L;
        for (int i = 1; i <= 4; i++) {
            AccessGuard.Attempt a = AccessGuard.attempt(s, "111111", t);
            assertEquals(AccessGuard.Result.WRONG, a.result);
            assertEquals(0, a.waitMs);
            assertFalse(a.lockoutEvent);
        }
        AccessGuard.Attempt fifth = AccessGuard.attempt(s, "111111", t);
        assertEquals(30_000L, fifth.waitMs);
        assertTrue(fifth.lockoutEvent);
        assertEquals(5, fifth.fails);
        // во время паузы даже верный код не проверяется, и ввод не считается
        AccessGuard.Attempt locked = AccessGuard.attempt(s, CODE, t + 10_000);
        assertEquals(AccessGuard.Result.LOCKED, locked.result);
        assertEquals(20_000L, locked.waitMs);
        assertEquals(5, (int) s.getLong(AccessGuard.K_FAILS, 0));
        // после паузы следующий неверный ввод ждёт вдвое дольше
        long[] expected = {60_000L, 120_000L, 240_000L, 480_000L, 900_000L, 900_000L};
        long now = t + 30_000;
        for (int i = 0; i < expected.length; i++) {
            AccessGuard.Attempt a = AccessGuard.attempt(s, "111111", now);
            assertEquals(AccessGuard.Result.WRONG, a.result);
            assertEquals(expected[i], a.waitMs);
            now += a.waitMs;
        }
    }

    @Test
    public void lockoutEventOnFifthAndEveryFifthAfter() throws Exception {
        Mem s = withCode();
        long now = 0;
        int events = 0;
        for (int i = 1; i <= 15; i++) {
            AccessGuard.Attempt a = AccessGuard.attempt(s, "111111", now);
            if (a.lockoutEvent) { events++; assertEquals(0, i % 5); assertEquals(i, a.fails); }
            now += a.waitMs;
        }
        assertEquals(3, events);
    }

    @Test
    public void successResetsCounterAndPause() throws Exception {
        Mem s = withCode();
        for (int i = 0; i < 3; i++) AccessGuard.attempt(s, "111111", 0);
        AccessGuard.Attempt ok = AccessGuard.attempt(s, CODE, 0);
        assertEquals(AccessGuard.Result.OK, ok.result);
        assertNull(s.get(AccessGuard.K_FAILS));
        for (int i = 0; i < 4; i++) assertEquals(0, AccessGuard.attempt(s, "111111", 0).waitMs);   // снова четыре свободные попытки
    }

    @Test
    public void pauseSurvivesRestartBecauseItLivesInStore() throws Exception {
        Mem s = withCode();
        for (int i = 0; i < 5; i++) AccessGuard.attempt(s, "111111", 5_000);
        // «новый процесс»: то же хранилище
        assertEquals(30_000L - 1_000, AccessGuard.waitMs(s, 5_000 + 1_000));
        assertEquals(0, AccessGuard.waitMs(s, 5_000 + 30_000));
    }

    @Test
    public void clockGoingBackCannotExtendPauseBeyondMaximum() throws Exception {
        Mem s = withCode();
        s.putLong(AccessGuard.K_UNTIL, 10_000_000_000L);   // «пауза» из далёкого будущего (смена источника времени)
        assertEquals(AccessGuard.MAX_LOCK_MS, AccessGuard.waitMs(s, 1_000));
    }

    @Test
    public void badFormatIsNotAnAttempt() throws Exception {
        Mem s = withCode();
        for (int i = 0; i < 10; i++) assertEquals(AccessGuard.Result.BAD_FORMAT, AccessGuard.attempt(s, "12", 0).result);
        assertNull(s.get(AccessGuard.K_FAILS));
    }

    @Test
    public void noCodeMeansNoCheck() {
        assertEquals(AccessGuard.Result.NO_CODE, AccessGuard.attempt(new Mem(), "123456", 0).result);
    }

    @Test
    public void clearForgetsCodeAndCounters() throws Exception {
        Mem s = withCode();
        AccessGuard.attempt(s, "111111", 0);
        AccessGuard.clear(s);
        assertFalse(AccessGuard.required(s));
        assertNull(s.get(AccessGuard.K_FAILS));
    }

    // --- сеанс -----------------------------------------------------------------------------------------------------
    @Test
    public void sessionEndsAfterFiveIdleMinutesAndTouchExtendsIt() {
        UnlockSession u = new UnlockSession();
        assertFalse(u.isOpen(0));
        u.unlock(1_000);
        assertTrue(u.isOpen(1_000 + 4 * 60_000));
        u.touch(1_000 + 4 * 60_000);
        assertTrue(u.isOpen(1_000 + 8 * 60_000));    // отодвинули
        assertFalse(u.isOpen(1_000 + 4 * 60_000 + UnlockSession.IDLE_MS + 1));
        u.touch(1_000 + 9 * 60_000);                 // закрытый сеанс касанием не открывается
        assertFalse(u.isOpen(1_000 + 9 * 60_000));
    }

    @Test
    public void screenOffClosesSessionAndClockGoingBackClosesIt() {
        UnlockSession u = new UnlockSession();
        u.unlock(10_000);
        u.lock();
        assertFalse(u.isOpen(10_001));
        u.unlock(10_000);
        assertFalse(u.isOpen(5_000));   // монотонные часы назад: не доверяем
    }

    // --- событие device_state --------------------------------------------------------------------------------------
    @Test
    public void deviceStateCarriesStateAndRefButNeverCodeOrHash() throws Exception {
        AccessCode c = serverCode();
        JSONObject ds = new JSONObject();
        SignalEvents.withAccessCode(ds, "set", c.ref());
        assertEquals("set", ds.getString("access_code"));
        assertEquals(c.ref(), ds.getString("access_code_ref"));
        assertFalse(ds.toString().contains(new JSONObject(c.toJson()).getString("hash")));
        JSONObject none = SignalEvents.withAccessCode(new JSONObject(), "none", c.ref());
        assertFalse(none.has("access_code_ref"));
        assertFalse(SignalEvents.withAccessCode(new JSONObject(), "bogus", null).has("access_code"));
        JSONObject ev = SignalEvents.agentEvent(1_000_000L, "access_code_lockout", null, 5);
        assertEquals(5, ev.getInt("count"));
        assertFalse(ev.toString().contains(CODE));
    }
}
