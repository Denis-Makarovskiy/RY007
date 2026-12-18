package org.ry007.agent.core;

/**
 * Число частей пазла (ADR-019). Разблокировка №1 за день — напоминание без пазла; №k (k ≥ 2), n = k − 1:
 * arithmetic: start + (n − 1)·step; geometric: round(start·ratio^(n − 1)); не больше max. Сетка: cols = ceil(sqrt(N)),
 * rows = ceil(N / cols); частей фактически rows·cols (не меньше N).
 */
public final class PuzzleProgression {
    private PuzzleProgression() {}

    /** @return желаемое N для разблокировки №k; 0 для k &lt; 2 (там пазла нет) */
    public static int pieces(DayGoal.Puzzle p, int k) {
        if (k < 2) return 0;
        int n = k - 1;
        long v;
        if (DayGoal.Puzzle.GEOMETRIC.equals(p.progression)) {
            double d = p.start;
            for (int i = 1; i < n && d < p.max; i++) d *= p.ratio;   // выходим, как только упёрлись в потолок: без переполнения
            v = Math.round(d);
        } else {
            v = (long) p.start + (long) (n - 1) * p.step;
        }
        return (int) Math.min(v, p.max);
    }

    public static int cols(int n) {
        return Math.max(1, (int) Math.ceil(Math.sqrt(Math.max(1, n))));
    }

    public static int rows(int n) {
        int c = cols(n);
        return Math.max(1, (n + c - 1) / c);
    }

    /** Фактическое число частей сетки (его пишем в событие). */
    public static int actual(int n) {
        return n <= 0 ? 0 : rows(n) * cols(n);
    }
}
