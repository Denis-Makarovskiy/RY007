package org.ry007.agent.core;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;

/** Проверка адреса сервера: только https; http допускается лишь для localhost-адресов в отладочной сборке. Путь и запрос отбрасываются. */
public final class ServerUrl {
    private ServerUrl() {}

    /** @return адрес вида https://host[:port] без слэша в конце или null, если адрес не годится */
    public static String normalize(String input, boolean allowLocalHttp) {
        if (input == null) return null;
        String s = input.trim();
        if (s.isEmpty() || s.length() > 200) return null;
        if (!s.contains("://")) s = "https://" + s;
        try {
            URI u = new URI(s);
            String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
            String host = u.getHost();
            if (host == null || host.isEmpty() || u.getUserInfo() != null) return null;
            boolean local = host.equals("localhost") || host.equals("127.0.0.1") || host.equals("10.0.2.2");
            if (!scheme.equals("https") && !(scheme.equals("http") && allowLocalHttp && local)) return null;
            return scheme + "://" + host.toLowerCase(Locale.ROOT) + (u.getPort() > 0 ? ":" + u.getPort() : "");
        } catch (URISyntaxException e) {
            return null;
        }
    }
}
