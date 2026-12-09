package org.ry007.vpn.core;

import org.json.JSONObject;
import org.ry007.agent.pairing.SecretBox;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/**
 * Хранилище на телефоне: закреплённый ключ сервера (TOFU через агента), device_id и последний проверенный ответ с
 * конфигурацией (в нём клиентский UUID). Всё в одном файле под ключом AndroidKeyStore ({@link SecretBox}); запись
 * атомарная. Нечитаемое хранилище — «нет конфигурации» (не молчаливый «всё хорошо»): служба работает без туннеля и без мер.
 */
public final class ConfigVault {
    public static final class Stored {
        public final String keyId, publicKey, deviceId, responseJson;

        Stored(String keyId, String publicKey, String deviceId, String responseJson) {
            this.keyId = keyId;
            this.publicKey = publicKey;
            this.deviceId = deviceId;
            this.responseJson = responseJson;
        }
    }

    private final File file;
    private final SecretBox box;

    public ConfigVault(File file, SecretBox box) {
        this.file = file;
        this.box = box;
    }

    public synchronized void save(String keyId, String publicKey, String deviceId, String responseJson) throws Exception {
        JSONObject o = new JSONObject().put("key_id", keyId).put("public_key", publicKey).put("device_id", deviceId)
                .put("response", responseJson);
        File tmp = new File(file.getPath() + ".tmp");
        Files.write(tmp.toPath(), box.seal(o.toString().getBytes(StandardCharsets.UTF_8)));
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /** @return null, если файла нет или он нечитаем (повреждён, ключ Keystore сброшен) */
    public synchronized Stored load() {
        if (!file.exists()) return null;
        try {
            JSONObject o = new JSONObject(new String(box.open(Files.readAllBytes(file.toPath())), StandardCharsets.UTF_8));
            return new Stored(o.getString("key_id"), o.getString("public_key"), o.getString("device_id"), o.getString("response"));
        } catch (Exception e) {   // повреждён, ключ Keystore сброшен, не тот формат
            return null;
        }
    }

    public synchronized void clear() {
        file.delete();
    }
}
