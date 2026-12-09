package org.ry007.agent.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** Решает, какие меры действуют в серверный момент {@code serverNowMs} и что из них применимо без сети. Время телефона не читает. */
public final class MeasureEngine {
    /**
     * Пакеты, которые не приостанавливаем и не прикрываем экранами, чтобы не отрезать подростка от звонков и экстренной
     * помощи и не сломать систему. Свой пакет агента добавляется вызывающим. RY007-ASSUMPTION: список по памяти об
     * AOSP/Xiaomi, сверить на живом Redmi 17 (имена звонилок и системного интерфейса).
     */
    public static final Set<String> ALWAYS_PROTECTED = Collections.unmodifiableSet(new HashSet<>(java.util.Arrays.asList(
            "android", "com.android.systemui", "com.android.phone", "com.android.server.telecom", "com.android.dialer",
            "com.google.android.dialer", "com.android.emergency", "com.android.providers.telephony",
            "com.android.settings", "com.android.packageinstaller", "com.google.android.packageinstaller",
            "com.miui.home", "com.mi.android.globalLauncher", "com.android.launcher3", "com.miui.securitycenter",
            "com.xiaomi.misettings", "com.google.android.gms", "com.google.android.gsf")));

    private final Set<String> protectedPackages;

    public MeasureEngine(String ownPackage) {
        Set<String> p = new HashSet<>(ALWAYS_PROTECTED);
        p.add(ownPackage);
        this.protectedPackages = p;
    }

    public boolean isProtected(String pkg) {
        return protectedPackages.contains(pkg);
    }

    public EnforcementPlan plan(List<Measure> measures, long serverNowMs) {
        Map<String, Measure> suspend = new TreeMap<>();
        Set<String> refused = new TreeSet<>();
        Map<String, EnforcementPlan.Gate> gates = new TreeMap<>();
        List<Measure> deferred = new ArrayList<>();
        Measure blockDevice = null;
        long next = -1;
        for (Measure m : measures) {
            if (!m.activeAt(serverNowMs)) continue;
            next = next < 0 ? m.expiresAtMs : Math.min(next, m.expiresAtMs);
            switch (m.kind) {
                case Measure.BLOCK_DEVICE:
                    if (blockDevice == null || m.expiresAtMs > blockDevice.expiresAtMs) blockDevice = m;   // дольше действующая — главная
                    break;
                case Measure.BLOCK_APP:
                    if (protectedPackages.contains(m.target)) refused.add(m.target);
                    else suspend.merge(m.target, m, (a, b) -> b.expiresAtMs > a.expiresAtMs ? b : a);
                    break;
                case Measure.PAUSE:
                case Measure.WARN:
                    if (protectedPackages.contains(m.target)) {
                        refused.add(m.target);
                        break;
                    }
                    boolean pause = Measure.PAUSE.equals(m.kind);
                    EnforcementPlan.Gate g = new EnforcementPlan.Gate(m.id, pause, pause ? m.waitSeconds : 0, m.reason);
                    EnforcementPlan.Gate old = gates.get(m.target);
                    if (old == null || g.waitSeconds > old.waitSeconds || (g.pause && !old.pause)) gates.put(m.target, g);   // строже — главнее
                    break;
                default:   // block_site, app_slowdown
                    deferred.add(m);
            }
        }
        for (String pkg : suspend.keySet()) gates.remove(pkg);   // приостановленному приложению экран не нужен
        return new EnforcementPlan(suspend, refused, blockDevice, gates, deferred, next, 0);
    }
}
