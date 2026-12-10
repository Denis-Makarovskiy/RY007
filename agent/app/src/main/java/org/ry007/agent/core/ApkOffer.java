package org.ry007.agent.core;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Locale;

/**
 * Предложение сервера: какой APK должен стоять на телефоне (S3-RELEASE, ADR-008). Берётся только из подписанной
 * конфигурации ({@link ApkOffers}). Формат разбирается строго: в Android-реализации {@code org.json} {@code getString}
 * превращает {@code null} в строку "null", а {@code getInt} молча приводит строку и дробное число, поэтому типы проверяются
 * через {@code instanceof}, а не через {@code getX}/{@code optX}.
 */
public final class ApkOffer {
    public static final int MAX_URL = 300;
    public static final int MAX_NAME = 32;

    public final long versionCode;
    public final String versionName;   // "" если не задано
    public final String url;
    public final String sha256;        // 64 hex, нижний регистр

    private ApkOffer(long versionCode, String versionName, String url, String sha256) {
        this.versionCode = versionCode;
        this.versionName = versionName;
        this.url = url;
        this.sha256 = sha256;
    }

    /** Разбор объекта предложения; null, если чего-то не хватает, тип не тот или значение недопустимо. */
    public static ApkOffer parse(Object node) {
        if (!(node instanceof JSONObject)) return null;
        JSONObject o = (JSONObject) node;
        try {
            Object code = o.has("version_code") ? o.get("version_code") : null;
            if (!(code instanceof Integer || code instanceof Long)) return null;
            long vc = ((Number) code).longValue();
            if (vc < 1 || vc > 2_100_000_000L) return null;
            Object u = o.has("url") ? o.get("url") : null;
            Object h = o.has("sha256") ? o.get("sha256") : null;
            if (!(u instanceof String) || !(h instanceof String)) return null;
            String url = (String) u;
            String sha = ((String) h).toLowerCase(Locale.ROOT);
            if (!validUrl(url) || !sha.matches("[0-9a-f]{64}")) return null;
            String name = "";
            if (o.has("version_name")) {
                Object n = o.get("version_name");
                if (!(n instanceof String) || !((String) n).matches("[A-Za-z0-9._+-]{1,32}")) return null;
                name = (String) n;
            }
            return new ApkOffer(vc, name, url, sha);
        } catch (JSONException e) {
            return null;
        }
    }

    /** Только https, без пробелов и управляющих знаков, разумной длины. */
    public static boolean validUrl(String url) {
        return validUrl(url, MAX_URL);
    }

    public static boolean validUrl(String url, int maxLength) {
        if (url == null || url.length() > maxLength || !url.startsWith("https://") || url.length() < 12) return false;
        for (int i = 0; i < url.length(); i++) {
            char ch = url.charAt(i);
            if (ch <= ' ' || ch >= 0x7f) return false;
        }
        return true;
    }
}
