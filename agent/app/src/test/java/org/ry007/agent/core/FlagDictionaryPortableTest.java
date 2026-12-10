package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.regex.Pattern;

import org.junit.Test;

/** v0.1.6: на Android словарь не грузился из-за флага UNICODE_CHARACTER_CLASS. Шаблоны должны собираться без него. */
public class FlagDictionaryPortableTest {
    @Test public void bundledDictionaryHasNoBadRulesAndNoUnsupportedFlag() {
        FlagDictionary d = FlagDictionary.loadBundled();
        assertEquals(0, d.badRules);
        for (FlagDictionary.Topic t : d.topics) {
            for (FlagDictionary.Rule r : t.rules) {
                assertEquals("правило " + r.id, 0, r.pattern.flags() & Pattern.UNICODE_CHARACTER_CLASS);
            }
        }
    }

    @Test public void boundaryAndWordWorkOnCyrillicWithoutFlag() {
        Pattern p = Pattern.compile(FlagDictionary.portable("\\bфото\\w*\\b"), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        assertTrue(p.matcher("скинь ФОТО").find());
        assertTrue(p.matcher("пришли фото сейчас").find());
        Pattern b = Pattern.compile(FlagDictionary.portable("\\bдом\\b"), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        assertTrue(b.matcher("иду дом.").find());
        assertFalse(b.matcher("домой").find());
        assertFalse(b.matcher("выдомка").find());
    }

    @Test public void escapesInsideClassKept() {
        assertEquals("[\\p{L}\\p{N}_-]", FlagDictionary.portable("[\\w-]"));
        assertEquals("[\\b]", FlagDictionary.portable("[\\b]"));
        assertEquals("\\.\\s\\d", FlagDictionary.portable("\\.\\s\\d"));
    }
}
