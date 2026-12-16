package org.ry007.vpn.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ProbeErrorTest {
    private static String c(String m) {
        return ProbeError.classify(m, 0);
    }

    @Test public void timeouts() {
        assertEquals("timeout", c("Get \"https://probe.invalid/x\": context deadline exceeded"));
        assertEquals("timeout", c("dial tcp 192.0.2.1:443: i/o timeout"));
        assertEquals("timeout", c("Client.Timeout exceeded while awaiting headers"));
    }

    @Test public void connectionErrors() {
        assertEquals("refused", c("dial tcp 192.0.2.1:443: connect: connection refused"));
        assertEquals("reset", c("read tcp 10.0.0.2:1->192.0.2.1:443: read: connection reset by peer"));
        assertEquals("unreachable", c("dial tcp 192.0.2.1:443: connect: network is unreachable"));
        assertEquals("unreachable", c("connect: no route to host"));
    }

    @Test public void tlsDnsEof() {
        assertEquals("tls", c("tls: first record does not look like a TLS handshake"));
        assertEquals("tls", c("REALITY: processed invalid connection"));
        assertEquals("dns", c("dial tcp: lookup example.invalid: no such host"));
        assertEquals("eof", c("Get \"https://probe.invalid/x\": EOF"));
        assertEquals("eof", c("unexpected EOF"));
    }

    @Test public void coreStates() {
        assertEquals("not_running", c("not_running"));
        assertEquals("no_proxy", c("go.Error: no_proxy"));
    }

    @Test public void noMessage() {
        assertEquals("http_bad", ProbeError.classify(null, 0));
        assertEquals("http_bad", ProbeError.classify("", -1));
        assertEquals("other", ProbeError.classify("", 204));
        assertEquals("other", c("something strange"));
    }

    @Test public void codesAreShortAndSafe() {
        for (String m : new String[] {"timeout 10.1.2.3", "weird / text", null, "EOF"}) {
            assertTrue(ProbeError.classify(m, 0).matches("^[a-z_]{1,24}$"));
        }
    }
}
