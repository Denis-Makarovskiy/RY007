package org.ry007.agent.core;

/**
 * Состояние кода доступа на телефоне и защита от подбора (ADR-012). Чистая логика над {@link KeyValueStore}, время передаёт
 * вызывающий (серверное «сейчас» агента; пока его нет, монотонные часы: RY007-ASSUMPTION, кода без политики и так не бывает).
 *
 * Подбор: после {@value #FREE_TRIES} неверных вводов подряд ввод закрывается на 30 с, каждый следующий неверный ввод удваивает
 * ожидание, не больше 15 минут. Верный ввод сбрасывает счётчик. Счётчик и срок лежат в долговечном хранилище, поэтому
 * перезапуск приложения паузу не сбрасывает. Во время паузы вводы не проверяются и не считаются. Неверный формат (не 4-8 цифр)
 * не считается попыткой.
 */
public final class AccessGuard {
    public static final int FREE_TRIES = 5;
    public static final long BASE_LOCK_MS = 30_000L;
    public static final long MAX_LOCK_MS = 15 * 60_000L;
    public static final String K_CODE = "access_code_params";   // JSON параметров из подписанной политики (не код)
    public static final String K_KNOWN = "access_code_known";   // "1": хотя бы одна проверенная политика разобрана, «нет кода» достоверно
    public static final String K_FAILS = "access_code_fails";
    public static final String K_UNTIL = "access_code_until_ms";

    private AccessGuard() {}

    public enum Result { OK, WRONG, LOCKED, BAD_FORMAT, NO_CODE }

    /** Итог одного ввода. {@code lockoutEvent}: пора сообщить серверу (5-й неверный ввод и каждый пятый после). */
    public static final class Attempt {
        public final Result result;
        public final long waitMs;       // сколько ждать до следующей попытки (LOCKED и WRONG, если пауза началась), иначе 0
        public final int fails;         // неверных подряд сейчас
        public final boolean lockoutEvent;

        Attempt(Result result, long waitMs, int fails, boolean lockoutEvent) {
            this.result = result;
            this.waitMs = waitMs;
            this.fails = fails;
            this.lockoutEvent = lockoutEvent;
        }
    }

    /** Что сделала политика с кодом. */
    public enum Change { SET, CHANGED, REMOVED, UNCHANGED, INVALID }

    public static AccessCode current(KeyValueStore s) {
        return AccessCode.fromStored(s.get(K_CODE));
    }

    /**
     * Принять раздел из проверенной политики. {@code present}: раздел {@code device.access_code} есть в envelope;
     * {@code parsed}: он разобран (null при негодном). Раздела нет: код снят родителем (в отличие от FRP, снятие понятно:
     * это и есть просьба родителя «убрать код»). Раздел есть, но негоден: прежний код остаётся, чтобы сбой сервера не открыл приложение.
     */
    public static Change applyPolicy(KeyValueStore s, boolean present, AccessCode parsed) {
        AccessCode old = current(s);
        s.put(K_KNOWN, "1");
        if (!present) {
            if (old == null) return Change.UNCHANGED;
            clear(s);
            return Change.REMOVED;
        }
        if (parsed == null) return Change.INVALID;
        if (old != null && old.sameAs(parsed)) return Change.UNCHANGED;
        s.put(K_CODE, parsed.toJson());
        s.remove(K_FAILS);
        s.remove(K_UNTIL);   // новый код: старые неудачи к нему не относятся
        return old == null ? Change.SET : Change.CHANGED;
    }

    /** Отвязка или снятие кода: забыть код и счётчики. */
    public static void clear(KeyValueStore s) {
        s.remove(K_CODE);
        s.remove(K_FAILS);
        s.remove(K_UNTIL);
    }

    /** Значение для device_state.access_code: set | none | unknown (политика ещё ни разу не разобрана: неизвестно, а не «нет»). */
    public static String report(KeyValueStore s) {
        if (current(s) != null) return "set";
        return "1".equals(s.get(K_KNOWN)) ? "none" : "unknown";
    }

    public static boolean required(KeyValueStore s) {
        return current(s) != null;
    }

    /** Сколько ещё ждать до следующей попытки, мс (0 — можно вводить). */
    public static long waitMs(KeyValueStore s, long nowMs) {
        long until = s.getLong(K_UNTIL, 0);
        if (until <= 0) return 0;
        if (until - nowMs > MAX_LOCK_MS) {   // часы ушли назад или смена источника времени: пауза не может быть длиннее максимума
            until = nowMs + MAX_LOCK_MS;
            s.putLong(K_UNTIL, until);
        }
        return Math.max(0, until - nowMs);
    }

    public static long lockFor(int fails) {
        if (fails < FREE_TRIES) return 0;
        int doublings = Math.min(fails - FREE_TRIES, 10);
        return Math.min(BASE_LOCK_MS << doublings, MAX_LOCK_MS);
    }

    public static Attempt attempt(KeyValueStore s, String input, long nowMs) {
        AccessCode code = current(s);
        int fails = (int) s.getLong(K_FAILS, 0);
        if (code == null) return new Attempt(Result.NO_CODE, 0, 0, false);
        long wait = waitMs(s, nowMs);
        if (wait > 0) return new Attempt(Result.LOCKED, wait, fails, false);
        if (!AccessCode.validFormat(input)) return new Attempt(Result.BAD_FORMAT, 0, fails, false);
        if (code.verify(input)) {
            s.remove(K_FAILS);
            s.remove(K_UNTIL);
            return new Attempt(Result.OK, 0, 0, false);
        }
        fails++;
        s.putLong(K_FAILS, fails);
        long lock = lockFor(fails);
        if (lock > 0) s.putLong(K_UNTIL, nowMs + lock);
        boolean event = fails >= FREE_TRIES && fails % FREE_TRIES == 0;
        return new Attempt(Result.WRONG, lock, fails, event);
    }
}
