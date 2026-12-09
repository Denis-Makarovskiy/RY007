package org.ry007.vpn.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.ry007.agent.pairing.SecretBox;

import java.io.File;
import java.nio.file.Files;

public class ConfigVaultTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** Подделка шифрования: переворот байтов; важно, что на диске не лежит открытый текст. */
    static final SecretBox BOX = new SecretBox() {
        @Override public byte[] seal(byte[] p) { return rev(p); }
        @Override public byte[] open(byte[] s) { return rev(s); }
        private byte[] rev(byte[] in) { byte[] o = new byte[in.length]; for (int i = 0; i < in.length; i++) o[i] = (byte) (in[in.length - 1 - i] ^ 0x5a); return o; }
    };

    @Test public void roundTripAndNoPlaintextOnDisk() throws Exception {
        File f = new File(tmp.getRoot(), "vault.bin");
        ConfigVault v = new ConfigVault(f, BOX);
        assertNull(v.load());
        v.save("key-1", "pub", "dev-1", "{\"secret\":\"00000000-0000-4000-8000-000000000001\"}");
        ConfigVault.Stored s = v.load();
        assertEquals("key-1", s.keyId);
        assertEquals("dev-1", s.deviceId);
        assertEquals("{\"secret\":\"00000000-0000-4000-8000-000000000001\"}", s.responseJson);
        String raw = new String(Files.readAllBytes(f.toPath()), "ISO-8859-1");
        assertEquals(false, raw.contains("00000000-0000-4000"));
    }

    @Test public void unreadableFileMeansNoConfig() throws Exception {
        File f = new File(tmp.getRoot(), "vault.bin");
        Files.write(f.toPath(), new byte[]{1, 2, 3});
        assertNull(new ConfigVault(f, BOX).load());
    }

    @Test public void clearRemoves() throws Exception {
        File f = new File(tmp.getRoot(), "vault.bin");
        ConfigVault v = new ConfigVault(f, BOX);
        v.save("k", "p", "d", "{}");
        v.clear();
        assertNull(v.load());
    }
}
