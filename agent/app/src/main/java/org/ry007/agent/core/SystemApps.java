package org.ry007.agent.core;

/**
 * Решение «приложение системное» для app_session (ADR-017 п. 2). Системным считаем: сам агент, приложение VPN RY007, лаунчер по
 * умолчанию и приложение с FLAG_SYSTEM без значка в лаунчере (службы, контроллер разрешений, установщик). Системное приложение
 * со значком (камера, галерея, телефон, предустановленный браузер) подросток открывает сам, оно считается обычным.
 * Сервер дополнительно держит свой список пакетов, которые всегда системные.
 */
public final class SystemApps {
    private SystemApps() {}

    public static boolean isSystem(String pkg, String selfPackage, boolean flagSystem, boolean hasLauncherIcon, boolean isDefaultLauncher) {
        if (pkg == null || pkg.isEmpty()) return false;
        if (pkg.equals(selfPackage) || pkg.equals(VpnApp.PACKAGE)) return true;
        if (isDefaultLauncher) return true;
        return flagSystem && !hasLauncherIcon;
    }
}
