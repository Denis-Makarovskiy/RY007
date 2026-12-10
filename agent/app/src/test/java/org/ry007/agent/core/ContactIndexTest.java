package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import org.junit.Test;

public class ContactIndexTest {
    @Test
    public void normalisationOfNames() {
        assertEquals("елена петрова", ContactIndex.normName("  Ёлена   ПЕТРОВА 🌸 "));
        assertEquals("o brien", ContactIndex.normName("O'Brien"));
        assertEquals("", ContactIndex.normName(null));
        assertEquals("", ContactIndex.normName("😀😀"));
    }

    @Test
    public void phoneKeys() {
        assertEquals("7015550102", ContactIndex.phoneKey("+7 (701) 555-01-02"));
        assertEquals("7015550102", ContactIndex.phoneKey("8 701 555 01 02"));
        assertEquals("123456", ContactIndex.phoneKey("12-34-56"));
        assertNull(ContactIndex.phoneKey("12345"));
        assertNull(ContactIndex.phoneKey(null));
        assertTrue(ContactIndex.looksLikePhone("+7 701 555 01 02"));
        assertTrue(ContactIndex.looksLikePhone("+7 701 555 01 02"));
        assertFalse(ContactIndex.looksLikePhone("Катя 2"));
        assertFalse(ContactIndex.looksLikePhone("1414a"));
    }

    @Test
    public void matchingRules() {
        ContactIndex ix = ContactIndex.of(Arrays.asList("Анна Каренина", "Bob", "Ли"), Arrays.asList("+77015550102"));
        assertTrue(ix.isKnown("Каренина, Анна"));
        assertTrue(ix.isKnown("Анна К"));
        assertTrue(ix.isKnown("BOB 🎮"));
        assertTrue(ix.isKnown("Ли Мин"));          // контакт «Ли» целиком есть среди слов
        assertTrue(ix.isKnown("+7 701 555-01-02"));
        assertFalse(ix.isKnown("Анатолий Каренин"));
        assertFalse(ix.isKnown("Bobby"));
        assertFalse(ix.isKnown("+7 701 555-01-03"));
        assertTrue(ix.isKnown("😀"));               // пустое имя: без основания не сигналим
        assertTrue(ix.isKnown(null));
    }

    @Test
    public void emptyIndexKnowsNobodyButSizeIsZero() {
        ContactIndex ix = ContactIndex.of(null, null);
        assertEquals(0, ix.size());
        assertFalse(ix.isKnown("Кто-то Чужой"));
    }
}
