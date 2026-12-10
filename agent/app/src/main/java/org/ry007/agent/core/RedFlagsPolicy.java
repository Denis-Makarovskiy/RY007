package org.ry007.agent.core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Раздел подписанной политики {@code device.red_flags} (ADR-013): включено ли распознавание, список мессенджеров, суточный потолок
 * сигналов «незнакомый контакт», телефон доверия для экрана поддержки. Нет раздела (старый сервер) или он негоден —
 * распознавание выключено: без явного указания сервера телефон тексты не читает.
 */
public final class RedFlagsPolicy {
    private static final Pattern PACKAGE = Pattern.compile("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$");
    private static final Pattern PHONE = Pattern.compile("^[0-9+() -]{2,20}$");
    public static final int MAX_PACKAGES = 64;
    public static final int DEFAULT_UNKNOWN_CAP = 5;
    /** RY007-ASSUMPTION: Telegram-варианты, WhatsApp, VK, Instagram, Discord, Snapchat, Viber, Signal, SMS. Совпадает с серверным redflags.DEFAULT_PACKAGES. */
    public static final List<String> DEFAULT_PACKAGES = Collections.unmodifiableList(java.util.Arrays.asList(
            "org.telegram.messenger", "org.telegram.messenger.web", "org.thunderdog.challegram", "org.telegram.plus",
            "com.whatsapp", "com.whatsapp.w4b", "com.vkontakte.android", "com.instagram.android", "com.discord",
            "com.snapchat.android", "com.viber.voip", "org.thoughtcrime.securesms",
            "com.google.android.apps.messaging", "com.samsung.android.messaging", "com.android.mms", "com.miui.mms",
            "com.facebook.orca", "com.zhiliaoapp.musically"));
    /** Пакеты SMS-приложений: отправители-службы (буквенные имена вроде банка) там не считаются «незнакомым контактом». */
    public static final Set<String> SMS_PACKAGES = Collections.unmodifiableSet(new HashSet<>(java.util.Arrays.asList(
            "com.google.android.apps.messaging", "com.samsung.android.messaging", "com.android.mms", "com.miui.mms")));

    public final boolean enabled;
    public final Set<String> packages;
    public final int unknownDailyCap;
    /** Телефон доверия: подпись и номер; null — не задан (экран поддержки говорит про экстренную службу). */
    public final String helplineLabel;
    public final String helplinePhone;

    private RedFlagsPolicy(boolean enabled, Set<String> packages, int unknownDailyCap, String label, String phone) {
        this.enabled = enabled;
        this.packages = Collections.unmodifiableSet(packages);
        this.unknownDailyCap = unknownDailyCap;
        this.helplineLabel = label;
        this.helplinePhone = phone;
    }

    public static final RedFlagsPolicy OFF = new RedFlagsPolicy(false, new HashSet<String>(), DEFAULT_UNKNOWN_CAP, null, null);

    public boolean watches(String pkg) {
        return enabled && pkg != null && packages.contains(pkg);
    }

    /** @param section значение {@code device.red_flags} или null, если раздела нет */
    public static RedFlagsPolicy parse(JSONObject section) {
        if (section == null) return OFF;
        if (!(section.opt("enabled") instanceof Boolean) || !section.optBoolean("enabled")) return OFF;
        Set<String> pk = new java.util.LinkedHashSet<>();
        JSONArray a = section.optJSONArray("packages");
        if (a != null) {
            for (int i = 0; i < a.length() && pk.size() < MAX_PACKAGES; i++) {
                Object v = a.opt(i);
                if (v instanceof String && ((String) v).length() <= 255 && PACKAGE.matcher((String) v).matches()) pk.add((String) v);
            }
        }
        if (pk.isEmpty()) pk.addAll(DEFAULT_PACKAGES);   // пустой или негодный список не значит «не следить»: выключает только enabled=false
        int cap = section.optInt("unknown_daily_cap", DEFAULT_UNKNOWN_CAP);
        if (cap < 1 || cap > 50) cap = DEFAULT_UNKNOWN_CAP;
        String label = null, phone = null;
        JSONObject h = section.optJSONObject("helpline");
        if (h != null && h.opt("phone") instanceof String && PHONE.matcher(h.optString("phone")).matches()) {
            phone = h.optString("phone");
            String l = RedFlagText.clean(h.optString("label", ""));
            label = l.isEmpty() ? null : (l.length() > 80 ? l.substring(0, 80) : l);
        }
        return new RedFlagsPolicy(true, pk, cap, label, phone);
    }

    public List<String> packageList() {
        return new ArrayList<>(packages);
    }
}
