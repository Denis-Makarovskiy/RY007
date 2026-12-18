package org.ry007.agent.core;

import java.util.Set;

/**
 * Решение «окно цели» (ADR-019). Чистая логика: время приходит параметрами. Разблокировка открывает ВСЕ прикрытые приложения на
 * grace минут по монотонным часам (elapsedRealtime), хранится только в памяти: после перезагрузки окно появится снова, а число
 * разблокировок за день (в {@link GoalDayState}) и потому сложность пазла остаются.
 * Не прикрываются: приложения пунктов цели, {@code allowed}, {@link MeasureEngine#ALWAYS_PROTECTED}, свой пакет, лаунчеры, приложения без
 * значка запуска. Цель действует, пока серверное «сейчас» в сутках цели и она не выполнена ({@code server_done} или локально).
 */
public final class GoalGate {
    public enum Kind { NONE, REMINDER, PUZZLE }

    public static final class Decision {
        public final Kind kind;
        /** Номер разблокировки, которую получит подросток (1 — напоминание). 0 при NONE. */
        public final int unlockNumber;
        /** Желаемое число частей по прогрессии и фактическое по сетке (rows·cols). */
        public final int pieces, actualPieces;

        Decision(Kind kind, int unlockNumber, int pieces, int actualPieces) {
            this.kind = kind;
            this.unlockNumber = unlockNumber;
            this.pieces = pieces;
            this.actualPieces = actualPieces;
        }

        public boolean gated() { return kind != Kind.NONE; }
    }

    public static final Decision NONE = new Decision(Kind.NONE, 0, 0, 0);

    private final String ownPackage;
    private boolean granted;
    private long grantUntilMono;

    public GoalGate(String ownPackage) {
        this.ownPackage = ownPackage;
    }

    /** Приложение вообще может быть прикрыто целью (без учёта выполнения и разблокировки). */
    public boolean covered(DayGoal goal, String pkg, boolean hasLauncherIcon, Set<String> protectedPkgs, Set<String> launcherPkgs) {
        if (goal == null || pkg == null || pkg.isEmpty() || !hasLauncherIcon) return false;
        if (pkg.equals(ownPackage) || MeasureEngine.ALWAYS_PROTECTED.contains(pkg)) return false;
        if (protectedPkgs != null && protectedPkgs.contains(pkg)) return false;
        if (launcherPkgs != null && launcherPkgs.contains(pkg)) return false;
        if (goal.allowed.contains(pkg) || goal.goalPackages().contains(pkg)) return false;
        return true;
    }

    public synchronized Decision decide(long serverNowMs, DayGoal goal, GoalDayState day, String fgPkg, boolean hasLauncherIcon,
                                        Set<String> protectedPkgs, Set<String> launcherPkgs, long monoNow) {
        if (goal == null || day == null) return NONE;
        if (goal.serverDone || day.completed() || !goal.activeAt(serverNowMs)) return NONE;
        if (!covered(goal, fgPkg, hasLauncherIcon, protectedPkgs, launcherPkgs)) return NONE;
        if (grantActive(monoNow)) return NONE;
        int k = day.nextUnlockNumber();
        if (k < 2) return new Decision(Kind.REMINDER, k, 0, 0);
        int n = PuzzleProgression.pieces(goal.puzzle, k);
        return new Decision(Kind.PUZZLE, k, n, PuzzleProgression.actual(n));
    }

    /** Открыть все прикрытые приложения на grace минут (от monoNow). */
    public synchronized void grant(long monoNow, int graceMinutes) {
        granted = true;
        grantUntilMono = monoNow + graceMinutes * 60_000L;
    }

    public synchronized boolean grantActive(long monoNow) {
        return granted && monoNow < grantUntilMono;
    }

    /** Сколько мс осталось (0, если разблокировки нет или она вышла). */
    public synchronized long grantRemainingMs(long monoNow) {
        return granted && monoNow < grantUntilMono ? grantUntilMono - monoNow : 0;
    }

    public synchronized void clearGrant() {
        granted = false;
    }
}
