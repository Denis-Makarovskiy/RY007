package org.ry007.agent.core;

/**
 * Подмена запуска (ADR-023): открыть приложение -> за {@link #CONFIRM_MS} оно должно выйти на передний план -> одна повторная попытка ->
 * страница в Google Play -> главный экран. Чистая логика: Android-часть выполняет {@link Step#action} и сообщает, что увидела.
 * Пока подмена идёт, новые запуски приложений группы ничего не начинают (без бесконечного перезапуска); после итога каждый новый
 * запуск подменяется снова.
 */
public final class RedirectFlow {
    public static final long CONFIRM_MS = 5000;

    public static final String OPENED = "opened", STORE = "store", HOME = "home", FAILED = "failed";

    public enum Action { NONE, LAUNCH, OPEN_STORE, GO_HOME }

    /** Что сделать сейчас. {@code outcome} не null — подмена кончилась с этим итогом (для GO_HOME — при удачном выходе домой). */
    public static final class Step {
        public final Action action;
        public final String outcome;
        /** Приложение группы, из-за которого началась подмена. */
        public final String member;

        private Step(Action action, String outcome, String member) {
            this.action = action;
            this.outcome = outcome;
            this.member = member;
        }
    }

    private enum Phase { IDLE, TARGET, STORE_PAGE }

    private static final Step NOTHING = new Step(Action.NONE, null, "");

    private Phase phase = Phase.IDLE;
    private String target = "", member = "";
    private int attempt;
    private long deadline;

    public boolean pending() { return phase != Phase.IDLE; }

    /** Когда вызывать {@link #onTimeout}; 0 — ничего не ждём. */
    public long deadlineMs() { return pending() ? deadline : 0; }

    /** Какое приложение ждём на переднем плане; пусто — ничего не ждём. */
    public String expected() {
        return phase == Phase.TARGET ? target : phase == Phase.STORE_PAGE ? GroupLimit.PLAY_PACKAGE : "";
    }

    /** Приложение группы на переднем плане при исчерпанном лимите. */
    public Step start(String memberPkg, String targetPkg, boolean installed, long now) {
        if (pending()) return NOTHING;
        member = memberPkg;
        target = targetPkg;
        if (!installed) return store(now);
        phase = Phase.TARGET;
        attempt = 1;
        deadline = now + CONFIRM_MS;
        return new Step(Action.LAUNCH, null, member);
    }

    /** Что-то вышло на передний план. */
    public Step onForeground(String pkg) {
        if (!pending() || !expected().equals(pkg)) return NOTHING;
        String outcome = phase == Phase.TARGET ? OPENED : STORE;
        phase = Phase.IDLE;
        return new Step(Action.NONE, outcome, member);
    }

    /** Время вышло, а ожидаемое так и не появилось. */
    public Step onTimeout(long now) {
        if (!pending() || now < deadline) return NOTHING;
        return next(now);
    }

    /** Запустить не получилось совсем (исключение, нет значка): следующий шаг сразу. */
    public Step onLaunchFailed(long now) {
        if (!pending()) return NOTHING;
        return next(now);
    }

    public void reset() {
        phase = Phase.IDLE;
    }

    private Step next(long now) {
        if (phase == Phase.STORE_PAGE) {
            phase = Phase.IDLE;
            return new Step(Action.GO_HOME, HOME, member);
        }
        if (attempt < 2) {
            attempt++;
            deadline = now + CONFIRM_MS;
            return new Step(Action.LAUNCH, null, member);
        }
        return store(now);
    }

    private Step store(long now) {
        phase = Phase.STORE_PAGE;
        deadline = now + CONFIRM_MS;
        return new Step(Action.OPEN_STORE, null, member);
    }
}
