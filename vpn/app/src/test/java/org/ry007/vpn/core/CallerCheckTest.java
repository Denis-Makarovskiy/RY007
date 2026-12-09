package org.ry007.vpn.core;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

public class CallerCheckTest {
    static final String AGENT = "org.ry007.agent";
    static final String CERT = "ab12cd34";

    @Test public void pinnedAgentIsAllowed() {
        assertTrue(CallerCheck.allowed(AGENT, Arrays.asList("AB12CD34"), AGENT, Arrays.asList(CERT), false));
    }

    @Test public void otherPackageOrCertIsRefused() {
        assertFalse(CallerCheck.allowed("com.example.evil", Arrays.asList(CERT), AGENT, Arrays.asList(CERT), true));
        assertFalse(CallerCheck.allowed(AGENT, Arrays.asList("ffff"), AGENT, Arrays.asList(CERT), true));
        assertFalse(CallerCheck.allowed(null, Collections.<String>emptyList(), AGENT, Arrays.asList(CERT), true));
    }

    @Test public void debugBuildWithoutPinNeedsSameSignature() {
        assertTrue(CallerCheck.allowed(AGENT, Collections.<String>emptyList(), AGENT, Collections.<String>emptyList(), true));
        assertFalse(CallerCheck.allowed(AGENT, Collections.<String>emptyList(), AGENT, Collections.<String>emptyList(), false));
    }
}
