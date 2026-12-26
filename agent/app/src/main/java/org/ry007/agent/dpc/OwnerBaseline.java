package org.ry007.agent.dpc;

import android.Manifest;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.os.Build;
import android.os.UserManager;

import org.ry007.agent.Agent;
import org.ry007.agent.AgentLog;
import org.ry007.agent.core.CollectPolicy;
import org.ry007.agent.core.GrantDecision;
import org.ry007.agent.core.LocationPolicy;
import org.ry007.agent.core.VpnApp;
import org.ry007.agent.limit.GroupLimitRuntime;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Защита самого агента (идемпотентно, вызывается при привязке, загрузке и каждой синхронизации):
 * запрет удаления, сброса к заводским, безопасного режима, режима разработчика/отладки по USB, добавления пользователей и
 * рабочих профилей, смены даты и времени; запрет остановки и очистки данных агента пользователем; выдача себе разрешений.
 * Результат читается обратно: чего не хватает, возвращается в списке (для события enforcement_degraded).
 */
public final class OwnerBaseline {
    public static final class Report {
        public final boolean owner;
        public final List<String> missing;

        Report(boolean owner, List<String> missing) {
            this.owner = owner;
            this.missing = missing;
        }
    }

    private OwnerBaseline() {}

    public static ComponentName admin(Context c) {
        return new ComponentName(c, AgentAdminReceiver.class);
    }

    public static boolean isOwner(Context c) {
        DevicePolicyManager dpm = (DevicePolicyManager) c.getSystemService(Context.DEVICE_POLICY_SERVICE);
        return dpm != null && dpm.isDeviceOwnerApp(c.getPackageName());
    }

    public static Report apply(Agent agent) {
        Context c = agent.context;
        DevicePolicyManager dpm = (DevicePolicyManager) c.getSystemService(Context.DEVICE_POLICY_SERVICE);
        if (dpm == null || !dpm.isDeviceOwnerApp(c.getPackageName())) return new Report(false, Collections.singletonList("not_owner"));
        ComponentName admin = admin(c);
        List<String> missing = new ArrayList<>();
        try {
            dpm.setUninstallBlocked(admin, c.getPackageName(), true);
            if (!dpm.isUninstallBlocked(admin, c.getPackageName())) missing.add("uninstall_not_blocked");
        } catch (RuntimeException e) {
            AgentLog.e("setUninstallBlocked", e);
            missing.add("uninstall_not_blocked");
        }
        protectVpnApp(c, dpm, admin, missing);
        protectRedirectApp(agent, dpm, admin, missing);
        List<String> restrictions = new ArrayList<>();
        restrictions.add(UserManager.DISALLOW_FACTORY_RESET);
        restrictions.add(UserManager.DISALLOW_SAFE_BOOT);
        restrictions.add(UserManager.DISALLOW_ADD_USER);
        restrictions.add(UserManager.DISALLOW_ADD_MANAGED_PROFILE);
        restrictions.add(UserManager.DISALLOW_CONFIG_DATE_TIME);
        restrictions.add(UserManager.DISALLOW_NETWORK_RESET);   // сброс сети снёс бы VPN и настройки Wi-Fi
        if (Build.VERSION.SDK_INT >= 29) restrictions.add(UserManager.DISALLOW_CONFIG_PRIVATE_DNS);   // свой DNS обходил бы меры
        // Отладка по USB и режим разработчика: по умолчанию запрещены; для разработки отключаются (DebugAccess).
        String debug = UserManager.DISALLOW_DEBUGGING_FEATURES;
        boolean lock = DebugAccess.lockdown(agent);
        UserManager um = (UserManager) c.getSystemService(Context.USER_SERVICE);
        for (String r : restrictions) setRestriction(dpm, admin, um, r, true, missing);
        setRestriction(dpm, admin, um, debug, lock, missing);
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                dpm.setAutoTimeEnabled(admin, true);   // время сети включено и закреплено запретом смены
                // нельзя остановить или стереть данные: агент и (если установлено) приложение VPN. Метод ЗАМЕНЯЕТ весь список.
                dpm.setUserControlDisabledPackages(admin, protectedPackages(agent));
            }
        } catch (RuntimeException e) {
            AgentLog.e("auto time / user control", e);
            missing.add("user_control_missing");
        }
        applyLocation(agent, dpm, admin, um, missing);   // ADR-015: службы геолокации включены и закреплены, пока период больше нуля
        grant(agent, dpm, admin, c, Manifest.permission.ACCESS_FINE_LOCATION);
        grant(agent, dpm, admin, c, Manifest.permission.ACCESS_COARSE_LOCATION);
        grant(agent, dpm, admin, c, Manifest.permission.ACCESS_BACKGROUND_LOCATION);   // RY007-ASSUMPTION: на Android 12+ владелец может не получить датчики; проверить
        grant(agent, dpm, admin, c, Manifest.permission.READ_CONTACTS);   // ADR-013: «незнакомый контакт»; без права этих сигналов нет, а не «все незнакомые»
        if (Build.VERSION.SDK_INT >= 33) grant(agent, dpm, admin, c, Manifest.permission.POST_NOTIFICATIONS);
        grantComms(agent, dpm, admin, c);   // ADR-017 п. 5: журнал звонков, SMS, состояние звонка - только пока родитель не выключил сбор связи
        return new Report(true, missing);
    }

    /**
     * Геолокация (ADR-015). Период больше нуля: владелец устройства включает службы геолокации (Android 11+; ниже это
     * недоступно, и об этом знает событие location_off от сбора) и закрепляет запрет DISALLOW_CONFIG_LOCATION, чтобы подросток
     * не выключил их в настройках. Период 0: запрет снимается, службы не трогаем (они остаются как есть). Сбои идут причинами в
     * {@code missing} и события enforcement_degraded: location_enable_failed, restriction_config_location.
     */
    private static void applyLocation(Agent agent, DevicePolicyManager dpm, ComponentName admin, UserManager um, List<String> missing) {
        boolean on = LocationPolicy.stored(agent.state) > 0;
        try {
            if (on && Build.VERSION.SDK_INT >= 30) {
                android.location.LocationManager lm = (android.location.LocationManager) agent.context.getSystemService(Context.LOCATION_SERVICE);
                if (lm != null && !lm.isLocationEnabled()) {
                    dpm.setLocationEnabled(admin, true);
                    if (lm.isLocationEnabled()) agent.eventThrottled("location_services_enabled", null, 3_600_000L);
                    else missing.add("location_enable_failed");
                }
            }
        } catch (RuntimeException e) {
            AgentLog.e("setLocationEnabled", e);
            missing.add("location_enable_failed");
        }
        boolean has = um != null && um.hasUserRestriction(UserManager.DISALLOW_CONFIG_LOCATION);
        if (on != has) setRestriction(dpm, admin, um, UserManager.DISALLOW_CONFIG_LOCATION, on, missing);
    }

    private static final String K_REDIRECT_BLOCKED = "gl_uninstall_blocked";

    /**
     * ADR-023: пока действует общий лимит, открываемое взамен приложение нельзя удалить, остановить и очистить. Вызывается сразу при
     * смене меры (агент лимита) и при синхронизации. Снимаем только то, что ставили сами.
     */
    public static void applyGroupLimit(Agent agent) {
        Context c = agent.context;
        DevicePolicyManager dpm = (DevicePolicyManager) c.getSystemService(Context.DEVICE_POLICY_SERVICE);
        if (dpm == null || !dpm.isDeviceOwnerApp(c.getPackageName())) return;
        ComponentName admin = admin(c);
        List<String> missing = new ArrayList<>();
        protectRedirectApp(agent, dpm, admin, missing);
        try {
            if (Build.VERSION.SDK_INT >= 30) dpm.setUserControlDisabledPackages(admin, protectedPackages(agent));
        } catch (RuntimeException e) {
            AgentLog.e("user control redirect", e);
            missing.add("user_control_missing");
        }
        if (!missing.isEmpty()) agent.eventThrottled("enforcement_degraded", missing.get(0), 3_600_000);
    }

    private static void protectRedirectApp(Agent agent, DevicePolicyManager dpm, ComponentName admin, List<String> missing) {
        String want = GroupLimitRuntime.get(agent.context).protectionTarget();
        String was = agent.state.get(K_REDIRECT_BLOCKED);
        try {
            if (was != null && !was.isEmpty() && !was.equals(want)) {
                dpm.setUninstallBlocked(admin, was, false);
                agent.state.remove(K_REDIRECT_BLOCKED);
            }
            if (want != null && !dpm.isUninstallBlocked(admin, want)) {
                agent.state.put(K_REDIRECT_BLOCKED, want);   // сначала запомнить: иначе после сбоя запрет останется навсегда
                dpm.setUninstallBlocked(admin, want, true);
                if (!dpm.isUninstallBlocked(admin, want)) missing.add("redirect_uninstall_not_blocked");
            }
        } catch (RuntimeException e) {
            AgentLog.e("setUninstallBlocked redirect", e);
            missing.add("redirect_uninstall_not_blocked");
        }
    }

    /** Пакеты, которые подросток не может остановить и у которых не может стереть данные. Приложение VPN — только когда оно есть. */
    static List<String> protectedPackages(Agent agent) {
        Context c = agent.context;
        List<String> r = new ArrayList<>();
        String redirect = GroupLimitRuntime.get(c).protectionTarget();
        if (redirect != null) r.add(redirect);
        r.add(c.getPackageName());
        if (isInstalled(c, VpnApp.PACKAGE)) r.add(VpnApp.PACKAGE);
        return r;
    }

    /** Приложение VPN (ADR-008): удалить его нельзя; остановка и очистка данных запрещены в {@link #protectedPackages}. */
    private static void protectVpnApp(Context c, DevicePolicyManager dpm, ComponentName admin, List<String> missing) {
        if (!isInstalled(c, VpnApp.PACKAGE)) return;
        try {
            dpm.setUninstallBlocked(admin, VpnApp.PACKAGE, true);
            if (!dpm.isUninstallBlocked(admin, VpnApp.PACKAGE)) missing.add("vpn_uninstall_not_blocked");
        } catch (RuntimeException e) {
            AgentLog.e("setUninstallBlocked vpn", e);
            missing.add("vpn_uninstall_not_blocked");
        }
    }

    private static boolean isInstalled(Context c, String pkg) {
        try {
            c.getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (android.content.pm.PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private static void setRestriction(DevicePolicyManager dpm, ComponentName admin, UserManager um, String key, boolean on,
                                       List<String> missing) {
        try {
            if (on) dpm.addUserRestriction(admin, key);
            else dpm.clearUserRestriction(admin, key);
            if (um != null && um.hasUserRestriction(key) != on) missing.add("restriction_" + short_(key));
        } catch (RuntimeException e) {
            AgentLog.e("restriction " + key, e);
            missing.add("restriction_" + short_(key));
        }
    }

    private static String short_(String key) {
        return key.replace("no_", "").replaceAll("[^a-z0-9_]", "_");
    }

    /**
     * Выдаёт разрешение только когда оно ещё не выдано: каждый вызов setPermissionGrantState заставляет Android заново показать
     * подростку уведомление «организация разрешает доступ» (со звуком), а apply идёт каждые 15 минут. Петля обратной связи:
     * событие {@code permission_grant_applied} шлётся только при реальном вызове; если оно идёт непрерывно, выдача не держится.
     */
    /**
     * Связь (ADR-017 п. 5): {@code READ_CALL_LOG}, {@code READ_SMS}, {@code READ_PHONE_STATE}. Выдаются, только если сбор связи включён
     * (иначе агент лишнего права не держит и не просит). Права «жёстко ограниченные» (Android 10+): для приложения вне магазина
     * выдача может не пройти. Результат читается обратно; не выдано — событие {@code comms_permission} (причина: call_log | sms |
     * phone_state), а {@code device_state.comms} покажет {@code no_permission}. RY007-ASSUMPTION: на HyperOS не проверено.
     */
    private static void grantComms(Agent agent, DevicePolicyManager dpm, ComponentName admin, Context c) {
        if (!CollectPolicy.current(agent.state).comms) return;
        String[][] perms = {{Manifest.permission.READ_CALL_LOG, "call_log"}, {Manifest.permission.READ_SMS, "sms"},
                {Manifest.permission.READ_PHONE_STATE, "phone_state"}};
        for (String[] p : perms) {
            grant(agent, dpm, admin, c, p[0]);
            if (c.checkSelfPermission(p[0]) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                agent.eventThrottled("comms_permission", p[1], 24 * 3_600_000L);
            }
        }
    }

    private static void grant(Agent agent, DevicePolicyManager dpm, ComponentName admin, Context c, String permission) {
        try {
            String pkg = c.getPackageName();
            boolean held = c.checkSelfPermission(permission) == android.content.pm.PackageManager.PERMISSION_GRANTED;
            if (!GrantDecision.needed(dpm.getPermissionGrantState(admin, pkg, permission), held)) return;
            dpm.setPermissionGrantState(admin, pkg, permission, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED);
            agent.eventThrottled("permission_grant_applied", permission.substring(permission.lastIndexOf('.') + 1).toLowerCase(), 60_000);
        } catch (RuntimeException e) {
            AgentLog.w("grant refused: " + permission);
        }
    }
}
