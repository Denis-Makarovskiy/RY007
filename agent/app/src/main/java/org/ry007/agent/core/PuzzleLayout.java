package org.ry007.agent.core;

import java.util.Random;

/**
 * Раскладка пазла (ADR-019): формы краёв частей, места на доске, разброс, прилипание и проверка «собрано». Чистая логика без
 * android.*: рисует {@code PuzzleView}. Всё детерминировано от seed (одна и та же попытка выглядит одинаково).
 * Край: {@link #TAB} — выступ наружу, {@link #BLANK} — впадина, {@link #FLAT} — ровный (край картинки). У соседей края
 * дополняют друг друга, внешняя граница ровная. Стороны части: 0 верх, 1 право, 2 низ, 3 лево. Часть задаётся левым верхним углом
 * своей клетки (без выступов).
 */
public final class PuzzleLayout {
    public static final int FLAT = 0, TAB = 1, BLANK = -1;
    public static final int TOP = 0, RIGHT = 1, BOTTOM = 2, LEFT = 3;

    public final int rows, cols, count;
    public final float cellW, cellH, boardX, boardY;
    private final int[][] top, left;   // внутренние края, случайные: верх и лево каждой клетки
    private final float[] x, y;
    private final boolean[] placed;

    /**
     * @param area прямоугольник для разброса (x, y, ширина, высота), вне доски; выступы учитываются полями по краям
     */
    public PuzzleLayout(long seed, int rows, int cols, float cellW, float cellH, float boardX, float boardY,
                        float areaX, float areaY, float areaW, float areaH) {
        if (rows < 1 || cols < 1) throw new IllegalArgumentException("grid");
        this.rows = rows;
        this.cols = cols;
        this.count = rows * cols;
        this.cellW = cellW;
        this.cellH = cellH;
        this.boardX = boardX;
        this.boardY = boardY;
        Random rnd = new Random(seed);
        top = new int[rows][cols];
        left = new int[rows][cols];
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < cols; c++) {
                top[r][c] = r == 0 ? FLAT : (rnd.nextBoolean() ? TAB : BLANK);
                left[r][c] = c == 0 ? FLAT : (rnd.nextBoolean() ? TAB : BLANK);
            }
        }
        x = new float[count];
        y = new float[count];
        placed = new boolean[count];
        float mx = cellW * 0.25f, my = cellH * 0.25f;   // выступ не должен вылезать за область
        float minX = areaX + mx, maxX = Math.max(minX, areaX + areaW - cellW - mx);
        float minY = areaY + my, maxY = Math.max(minY, areaY + areaH - cellH - my);
        for (int i = 0; i < count; i++) {
            x[i] = minX + rnd.nextFloat() * (maxX - minX);
            y[i] = minY + rnd.nextFloat() * (maxY - minY);
        }
    }

    public int index(int r, int c) { return r * cols + c; }

    /** Тип края части i на стороне side. */
    public int edge(int i, int side) {
        int r = i / cols, c = i % cols;
        switch (side) {
            case TOP: return top[r][c];
            case LEFT: return left[r][c];
            case BOTTOM: return r == rows - 1 ? FLAT : -top[r + 1][c];
            case RIGHT: return c == cols - 1 ? FLAT : -left[r][c + 1];
            default: throw new IllegalArgumentException("side");
        }
    }

    public float slotX(int i) { return boardX + (i % cols) * cellW; }
    public float slotY(int i) { return boardY + (i / cols) * cellH; }
    public float x(int i) { return x[i]; }
    public float y(int i) { return y[i]; }
    public boolean placed(int i) { return placed[i]; }

    /** Порог прилипания: треть меньшей стороны клетки. */
    public float snapThreshold() { return Math.min(cellW, cellH) * 0.35f; }

    /** Часть двигается (на месте уже стоящую двигать нельзя). */
    public void moveTo(int i, float nx, float ny) {
        if (placed[i]) return;
        x[i] = nx;
        y[i] = ny;
    }

    /** Часть отпущена в (nx, ny): ближе порога к своему месту — встаёт на него. @return true, если прилипла */
    public boolean drop(int i, float nx, float ny) {
        if (placed[i]) return false;
        x[i] = nx;
        y[i] = ny;
        if (withinSnap(i, nx, ny)) {
            x[i] = slotX(i);
            y[i] = slotY(i);
            placed[i] = true;
            return true;
        }
        return false;
    }

    public boolean withinSnap(int i, float px, float py) {
        float dx = px - slotX(i), dy = py - slotY(i);
        return Math.sqrt((double) dx * dx + (double) dy * dy) <= snapThreshold();
    }

    public int placedCount() {
        int n = 0;
        for (boolean b : placed) if (b) n++;
        return n;
    }

    public boolean solved() { return placedCount() == count; }
}
