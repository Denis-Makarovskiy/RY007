package org.ry007.agent.pairing;

import org.json.JSONObject;
import org.ry007.agent.AgentLog;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Привязка: адрес сервера, device_id, токен устройства, закреплённый публичный ключ подписи (TOFU: получен при привязке; дальше
 * меняется только по подписанной политике: ключ — на ключ-преемника, адрес — на адрес из подписанного списка, ADR-009).
 * Хранится зашифрованно (Android Keystore) в noBackupFilesDir.
 */
public final class Credentials {
    public final String serverUrl;
    public final String deviceId;
    public final String token;
    public final String keyId;
    public final String publicKeyB64u;

    public Credentials(String serverUrl, String deviceId, String token, String keyId, String publicKeyB64u) {
        this.serverUrl = serverUrl;
        this.deviceId = deviceId;
        this.token = token;
        this.keyId = keyId;
        this.publicKeyB64u = publicKeyB64u;
    }

    /** Тот же телефон на другом адресе сервера (ADR-009). */
    public Credentials withServer(String url) {
        return new Credentials(url, deviceId, token, keyId, publicKeyB64u);
    }

    /** Тот же телефон с новым закреплённым ключом подписи (ADR-009). */
    public Credentials withKey(String newKeyId, String newPublicKeyB64u) {
        return new Credentials(serverUrl, deviceId, token, newKeyId, newPublicKeyB64u);
    }

    public enum LoadState { OK, NONE, UNREADABLE }

    public static final class Loaded {
        public final LoadState state;
        public final Credentials credentials;

        Loaded(LoadState state, Credentials credentials) {
            this.state = state;
            this.credentials = credentials;
        }
    }

    public static void save(File file, SecretBox box, Credentials c) throws Exception {
        String json = new JSONObject().put("server_url", c.serverUrl).put("device_id", c.deviceId).put("token", c.token)
                .put("key_id", c.keyId).put("public_key", c.publicKeyB64u).toString();
        byte[] sealed = box.seal(json.getBytes(StandardCharsets.UTF_8));
        File tmp = new File(file.getPath() + ".tmp");
        File dir = file.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) throw new IOException("mkdirs");
        Files.write(tmp.toPath(), sealed);
        Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    /** NONE — файла нет (не привязан); UNREADABLE — файл есть, но расшифровать нельзя (ключ хранилища сброшен). */
    public static Loaded load(File file, SecretBox box) {
        if (!file.isFile()) return new Loaded(LoadState.NONE, null);
        try {
            JSONObject o = new JSONObject(new String(box.open(Files.readAllBytes(file.toPath())), StandardCharsets.UTF_8));
            return new Loaded(LoadState.OK, new Credentials(o.getString("server_url"), o.getString("device_id"), o.getString("token"),
                    o.getString("key_id"), o.getString("public_key")));
        } catch (Exception e) {
            AgentLog.e("credentials unreadable", e);
            return new Loaded(LoadState.UNREADABLE, null);
        }
    }

    public static void delete(File file) {
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }

    @Override
    public String toString() {   // токен не попадает в журналы
        return "Credentials{server=" + serverUrl + ", device=" + deviceId + ", key=" + keyId + "}";
    }

}
