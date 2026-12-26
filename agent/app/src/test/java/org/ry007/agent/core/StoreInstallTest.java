package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class StoreInstallTest {
    @Test
    public void onlyExactTitleAndSingleButton() {
        assertEquals("Duolingo", StoreInstall.titleFor("com.duolingo"));
        assertNull(StoreInstall.titleFor("org.example.other"));
        assertTrue(StoreInstall.isTitle("Duolingo", "Duolingo"));
        assertFalse(StoreInstall.isTitle("Duolingo ABC", "Duolingo"));
        for (String s : new String[]{"Установить", "Install", "Инсталирај", "Instaliraj"}) assertTrue(s, StoreInstall.isInstallLabel(s));
        assertFalse(StoreInstall.isInstallLabel("Установить на других устройствах"));
        assertFalse(StoreInstall.isInstallLabel("Open"));
        assertEquals(StoreInstall.Verdict.CLICK, StoreInstall.decide(true, 1, true));
        assertEquals(StoreInstall.Verdict.AMBIGUOUS, StoreInstall.decide(true, 2, true));
        assertEquals(StoreInstall.Verdict.AMBIGUOUS, StoreInstall.decide(true, 1, false));
        assertEquals(StoreInstall.Verdict.NO_TITLE, StoreInstall.decide(false, 1, true));
        assertEquals(StoreInstall.Verdict.NO_BUTTON, StoreInstall.decide(true, 0, true));
    }
}
