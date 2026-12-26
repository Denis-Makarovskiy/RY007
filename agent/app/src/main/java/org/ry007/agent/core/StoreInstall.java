package org.ry007.agent.core;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Можно ли нажать «Установить» на странице магазина (ADR-023). Только если агент сам открыл эту страницу не дольше
 * {@link #WINDOW_MS} назад, на экране есть точный заголовок приложения и ровно одна кнопка «Установить» (реклама других приложений даёт
 * вторую). Заголовок известен только для Duolingo; для других приложений сами не нажимаем.
 */
public final class StoreInstall {
    public static final long WINDOW_MS = 120_000;
    public static final String CLICKED = "clicked", INSTALLED = "installed", NO_BUTTON = "no_button", AMBIGUOUS = "ambiguous",
            TIMEOUT = "timeout";

    /** RY007-ASSUMPTION: тексты кнопки Google Play (ru, en, sr кириллицей и латиницей) по памяти, на живом телефоне не проверены. */
    private static final List<String> INSTALL_LABELS = Arrays.asList("установить", "install", "инсталирај", "instaliraj");

    public enum Verdict { CLICK, NO_TITLE, NO_BUTTON, AMBIGUOUS }

    private StoreInstall() {}

    /** Точный заголовок приложения на странице магазина или null (тогда сами не нажимаем). */
    public static String titleFor(String pkg) {
        return "com.duolingo".equals(pkg) ? "Duolingo" : null;
    }

    public static boolean isInstallLabel(CharSequence text) {
        if (text == null || text.length() > 20) return false;
        return INSTALL_LABELS.contains(text.toString().trim().toLowerCase(Locale.ROOT));
    }

    public static boolean isTitle(CharSequence text, String title) {
        return text != null && title != null && title.equals(text.toString().trim());
    }

    /**
     * @param titleSeen точный заголовок есть на экране
     * @param buttons   сколько разных кнопок «Установить» видно
     * @param complete  экран обойдён целиком (не обойдён — вторую кнопку могли не увидеть)
     */
    public static Verdict decide(boolean titleSeen, int buttons, boolean complete) {
        if (buttons > 1 || (buttons == 1 && !complete)) return Verdict.AMBIGUOUS;
        if (!titleSeen) return Verdict.NO_TITLE;
        return buttons == 1 ? Verdict.CLICK : Verdict.NO_BUTTON;
    }
}
