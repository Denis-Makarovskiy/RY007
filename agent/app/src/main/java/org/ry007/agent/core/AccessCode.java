package org.ry007.agent.core;

import org.json.JSONException;
import org.json.JSONObject;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.spec.InvalidKeySpecException;
import java.util.regex.Pattern;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * Код доступа к приложению RY007 (ADR-012): параметры солёного PBKDF2-HMAC-SHA256 из подписанной политики
 * ({@code device.access_code}: alg, iter, salt, hash) и проверка введённого кода. Чистая Java без android.*.
 * Самого кода агент не хранит и не логирует: только эти параметры. Код 4-8 цифр.
 * RY007-ASSUMPTION: это защита от любопытства, а не от целенаправленного взлома: хеш лежит на телефоне, 4-8 цифр
 * перебираются офлайн; приложение само меры не меняет, поэтому сильнее защита не нужна.
 */
public final class AccessCode {
    public static final String ALG = "pbkdf2-sha256";
    public static final int MIN_ITER = 100_000;
    public static final int MAX_ITER = 1_000_000;   // потолок против подсунутой огромной стоимости (политика подписана, но проверяем форму)
    private static final Pattern CODE = Pattern.compile("^[0-9]{4,8}$");

    public final int iterations;
    public final byte[] salt;
    public final byte[] hash;
    private final String saltB64;
    private final String hashB64;

    private AccessCode(int iterations, byte[] salt, byte[] hash, String saltB64, String hashB64) {
        this.iterations = iterations;
        this.salt = salt;
        this.hash = hash;
        this.saltB64 = saltB64;
        this.hashB64 = hashB64;
    }

    /** Разбор раздела {@code device.access_code}. null — раздела нет или он негоден (форма, алгоритм, число итераций, длины). */
    public static AccessCode parse(JSONObject o) {
        if (o == null) return null;
        try {
            if (!(o.opt("alg") instanceof String) || !ALG.equals(o.getString("alg"))) return null;
            if (!(o.opt("iter") instanceof Integer)) return null;
            int iter = o.getInt("iter");
            if (iter < MIN_ITER || iter > MAX_ITER) return null;
            if (!(o.opt("salt") instanceof String) || !(o.opt("hash") instanceof String)) return null;
            String s = o.getString("salt");
            String h = o.getString("hash");
            byte[] salt = Base64Url.decode(s);
            byte[] hash = Base64Url.decode(h);
            if (salt.length < 8 || salt.length > 64 || hash.length != 32) return null;
            return new AccessCode(iter, salt, hash, s, h);
        } catch (JSONException | IllegalArgumentException e) {
            return null;
        }
    }

    /** Из сохранённой строки (то, что вернул {@link #toJson()}); негодное — null. */
    public static AccessCode fromStored(String json) {
        if (json == null) return null;
        try {
            return parse(new JSONObject(json));
        } catch (JSONException e) {
            return null;
        }
    }

    public String toJson() {
        try {
            return new JSONObject().put("alg", ALG).put("iter", iterations).put("salt", saltB64).put("hash", hashB64).toString();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Метка кода для device_state: начало соли (не секрет). Сервер сверяет её с текущим кодом семьи. */
    public String ref() {
        return saltB64.length() > 8 ? saltB64.substring(0, 8) : saltB64;
    }

    public boolean sameAs(AccessCode other) {
        return other != null && iterations == other.iterations && MessageDigest.isEqual(salt, other.salt)
                && MessageDigest.isEqual(hash, other.hash);
    }

    public static boolean validFormat(String code) {
        return code != null && CODE.matcher(code).matches();
    }

    /** Верен ли код. Сравнение за постоянное время. Неверный формат — false (проверять формат раньше, чтобы не считать это попыткой). */
    public boolean verify(String code) {
        if (!validFormat(code)) return false;
        try {
            SecretKeyFactory f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            byte[] got = f.generateSecret(new PBEKeySpec(code.toCharArray(), salt, iterations, hash.length * 8)).getEncoded();
            return MessageDigest.isEqual(got, hash);
        } catch (NoSuchAlgorithmException | InvalidKeySpecException e) {
            return false;   // PBKDF2 нет в платформе: код не принимаем (фактически на Android 26+ он есть)
        }
    }

    // для тестов: тот же расчёт, что у сервера
    static byte[] derive(String code, byte[] salt, int iterations) throws Exception {
        SecretKeyFactory f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
        return f.generateSecret(new PBEKeySpec(code.toCharArray(), salt, iterations, 256)).getEncoded();
    }

}
