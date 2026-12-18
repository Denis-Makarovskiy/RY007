package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class PuzzleLayoutTest {
    private PuzzleLayout make(long seed, int r, int c) {
        return new PuzzleLayout(seed, r, c, 50f, 50f, 20f, 20f, 0f, 400f, 400f, 300f);
    }

    @Test
    public void edgesAreComplementaryAndBordersFlat() {
        PuzzleLayout l = make(42, 4, 5);
        for (int r = 0; r < 4; r++) {
            for (int c = 0; c < 5; c++) {
                int i = l.index(r, c);
                if (r == 0) assertEquals(PuzzleLayout.FLAT, l.edge(i, PuzzleLayout.TOP));
                if (r == 3) assertEquals(PuzzleLayout.FLAT, l.edge(i, PuzzleLayout.BOTTOM));
                if (c == 0) assertEquals(PuzzleLayout.FLAT, l.edge(i, PuzzleLayout.LEFT));
                if (c == 4) assertEquals(PuzzleLayout.FLAT, l.edge(i, PuzzleLayout.RIGHT));
                if (c < 4) {
                    int right = l.edge(i, PuzzleLayout.RIGHT);
                    assertTrue(right != PuzzleLayout.FLAT);
                    assertEquals(-right, l.edge(l.index(r, c + 1), PuzzleLayout.LEFT));
                }
                if (r < 3) {
                    int bottom = l.edge(i, PuzzleLayout.BOTTOM);
                    assertTrue(bottom != PuzzleLayout.FLAT);
                    assertEquals(-bottom, l.edge(l.index(r + 1, c), PuzzleLayout.TOP));
                }
            }
        }
    }

    @Test
    public void deterministicBySeed() {
        PuzzleLayout a = make(7, 3, 3), b = make(7, 3, 3), c = make(8, 3, 3);
        boolean differs = false;
        for (int i = 0; i < 9; i++) {
            assertEquals(a.x(i), b.x(i), 0f);
            assertEquals(a.y(i), b.y(i), 0f);
            for (int s = 0; s < 4; s++) assertEquals(a.edge(i, s), b.edge(i, s));
            if (a.x(i) != c.x(i) || a.edge(i, 1) != c.edge(i, 1)) differs = true;
        }
        assertTrue(differs);
    }

    @Test
    public void scatterIsInsideAreaBelowBoard() {
        PuzzleLayout l = make(3, 5, 5);
        for (int i = 0; i < l.count; i++) {
            assertTrue(l.x(i) >= 0 && l.x(i) + 50f <= 400f);
            assertTrue(l.y(i) >= 400f && l.y(i) + 50f <= 700f);
            assertFalse(l.placed(i));
        }
        assertFalse(l.solved());
    }

    @Test
    public void snapWithinThresholdOnly() {
        PuzzleLayout l = make(1, 2, 2);
        float sx = l.slotX(3), sy = l.slotY(3);
        assertEquals(70f, sx, 0f);
        assertEquals(70f, sy, 0f);
        assertFalse(l.drop(3, sx + 40f, sy));   // дальше порога 17,5
        assertFalse(l.placed(3));
        assertTrue(l.drop(3, sx + 10f, sy - 10f));
        assertTrue(l.placed(3));
        assertEquals(sx, l.x(3), 0f);
        assertEquals(sy, l.y(3), 0f);
        l.moveTo(3, 0f, 0f);   // стоящую на месте не двигаем
        assertEquals(sx, l.x(3), 0f);
    }

    @Test
    public void solvedWhenAllPlaced() {
        PuzzleLayout l = make(1, 2, 3);
        for (int i = 0; i < 5; i++) assertTrue(l.drop(i, l.slotX(i), l.slotY(i)));
        assertFalse(l.solved());
        assertEquals(5, l.placedCount());
        assertTrue(l.drop(5, l.slotX(5) + 1, l.slotY(5)));
        assertTrue(l.solved());
    }
}
