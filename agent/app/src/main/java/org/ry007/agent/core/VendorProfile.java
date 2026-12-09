package org.ry007.agent.core;

import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Особенности производителя в одном месте (по мотивам ADR-053/ADR-055 Pipidaster). Без Android API: выбирается по
 * Build.MANUFACTURER, затем Build.BRAND. Всё, что про Xiaomi/HyperOS ниже, помечено RY007-ASSUMPTION: это публичные сведения
 * по памяти, не проверенные на живом Redmi 17.
 */
public final class VendorProfile {
    public final String id;
    /** Держать постоянную foreground-службу типа systemExempted: оболочка щадит такой процесс (ADR-055 К1). */
    public final boolean keepAliveService;
    /** Интервал опроса запусков приложений при включённом экране, мс (на HyperOS чаще не нужно: служба живёт). */
    public final long watchPollMs;
    /** Экран «Автозапуск»: компоненты «пакет/класс» по очереди, первый открывшийся годится. Пусто — шага нет. */
    public final List<String> autostartScreens;
    /** Экран режима экономии для приложения (HyperOS «Контроль активности»): компоненты «пакет/класс». */
    public final List<String> batteryScreens;
    /** Подсказка подростку/родителю при настройке, по-русски. */
    public final String setupHint;
    /**
     * Пакеты-спутники, на которые распространяются те же поправки производителя, что и на агента: «Автозапуск» и
     * «Нет ограничений» в батарее (приложение VPN без значка: открыть его экран нельзя, находим в списке приложений).
     */
    public final List<String> companionPackages = Collections.singletonList(VpnApp.PACKAGE);

    private VendorProfile(String id, boolean keepAliveService, long watchPollMs, List<String> autostart, List<String> battery,
                          String setupHint) {
        this.id = id;
        this.keepAliveService = keepAliveService;
        this.watchPollMs = watchPollMs;
        this.autostartScreens = Collections.unmodifiableList(autostart);
        this.batteryScreens = Collections.unmodifiableList(battery);
        this.setupHint = setupHint;
    }

    public static final VendorProfile DEFAULT = new VendorProfile("default", true, 1000,
            Collections.<String>emptyList(), Collections.<String>emptyList(), "");

    // RY007-ASSUMPTION: имена экранов MIUI/HyperOS взяты из опыта Pipidaster (ADR-055); на HyperOS 2/3 и Android 15+ могут
    // отличаться. Нет ни одного открывшегося экрана — агент открывает общие настройки приложения.
    public static final VendorProfile XIAOMI_HYPEROS = new VendorProfile("xiaomi_hyperos", true, 1000,
            java.util.Arrays.asList(
                    "com.miui.securitycenter/com.miui.permcenter.autostart.AutoStartManagementActivity"),
            java.util.Arrays.asList(
                    "com.miui.powerkeeper/com.miui.powerkeeper.ui.HiddenAppsConfigActivity"),
            "Xiaomi: включите «Автозапуск» для агента и поставьте «Нет ограничений» в настройках батареи приложения, "
                    + "иначе система может усыпить агента при погашенном экране. То же для приложения «RY007 VPN» (в списке приложений, значка нет).");

    public static VendorProfile forDevice(String manufacturer, String brand) {
        String m = norm(manufacturer);
        String b = norm(brand);
        if (isXiaomi(m) || isXiaomi(b)) return XIAOMI_HYPEROS;
        return DEFAULT;
    }

    private static boolean isXiaomi(String s) {
        return s.equals("xiaomi") || s.equals("redmi") || s.equals("poco");
    }

    private static String norm(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.ROOT);
    }
}
