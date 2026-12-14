package org.ry007.agent.redflags;

import android.content.Context;

import org.ry007.agent.Agent;
import org.ry007.agent.AgentLog;
import org.ry007.agent.core.ContactIndex;
import org.ry007.agent.core.FlagDictionary;
import org.ry007.agent.core.PolicyEnvelope;
import org.ry007.agent.core.RedFlagEngine;
import org.ry007.agent.core.RedFlagsPolicy;
import org.ry007.agent.core.SignalEvents;
import org.ry007.agent.ui.SupportActivity;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Склейка красных флажков (ADR-013): службы уведомлений и специальных возможностей сдают сюда тексты, здесь они проходят
 * {@link RedFlagEngine}, а найденное уходит событием {@code red_flag} в очередь сигналов. Вся работа в одном фоновом потоке.
 * Данные: тексты и имена в память попадают только из разрешённых приложений-мессенджеров и никуда, кроме короткого фрагмента найденного
 * (и имени незнакомого отправителя или группы), не уходят; в журнале агента текстов нет.
 */
public final class RedFlagRuntime {
    /** Входящее уведомление: всё, что агент вправе из него прочитать. */
    public static final class Notice {
        public final String pkg;
        public final String title;
        public final String text;
        public final String bigText;
        public final String conversationTitle;
        public final boolean group;
        public final List<String> messageTexts = new ArrayList<>();
        /** Имена отправителей сообщений MessagingStyle (null-ов нет: свои сообщения без отправителя пропущены). */
        public final List<String> messageSenders = new ArrayList<>();
        /** Откуда пришло: notif (служба уведомлений) или a11y_notif (событие службы специальных возможностей); для счётчика просмотров. */
        public String source = "notif";

        public Notice(String pkg, String title, String text, String bigText, String conversationTitle, boolean group) {
            this.pkg = pkg;
            this.title = title;
            this.text = text;
            this.bigText = bigText;
            this.conversationTitle = conversationTitle;
            this.group = group;
        }
    }

    private static volatile RedFlagRuntime instance;

    public static RedFlagRuntime get(Context c) {
        RedFlagRuntime r = instance;
        if (r == null) {
            synchronized (RedFlagRuntime.class) {
                r = instance;
                if (r == null) instance = r = new RedFlagRuntime(c.getApplicationContext());
            }
        }
        return r;
    }

    private static final long LAST_TEXT_WRITE_EVERY_MS = 60_000L;
    private static final int MAX_LINES = 200;

    private final Context c;
    private final Agent agent;
    private final ContactsReader contacts;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ry007-redflags");
        t.setDaemon(true);
        return t;
    });
    private RedFlagEngine engine;
    private boolean dictFailed;

    private RedFlagRuntime(Context c) {
        this.c = c;
        this.agent = Agent.get(c);
        this.contacts = new ContactsReader(c);
    }

    /** Политика из последней рабочей политики; отвязанный телефон и отсутствие политики — выключено. */
    public RedFlagsPolicy policy() {
        if (agent.revoked()) return RedFlagsPolicy.OFF;
        PolicyEnvelope p = agent.policies.good();
        return p == null ? RedFlagsPolicy.OFF : p.redFlags;
    }

    public boolean watches(String pkg) {
        return policy().watches(pkg);
    }

    private synchronized RedFlagEngine engine() {
        if (engine == null && !dictFailed) {
            try {
                engine = new RedFlagEngine(agent.state, FlagDictionary.loadBundled());
            } catch (RuntimeException e) {
                dictFailed = true;
                AgentLog.e("red flags dictionary", e);
                agent.eventThrottled("rf_dict_bad", "load_failed", 24 * 3_600_000L);
            }
        }
        return engine;
    }

    /** Версия словаря на телефоне; -1 — словарь не загрузился. */
    public int dictVersion() {
        RedFlagEngine e = engine();
        return e == null ? -1 : e.dictionary().version;
    }

    public long lastTextSeenMs() {
        return agent.state.getLong("rf_last_text_ms", 0);
    }

    /** Сколько текстов просмотрено с прошлого сброса, и сброс (для часового события rf_scan_stats). */
    public long takeScanCount(String source) {
        String key = "rf_scanned_" + source;
        long n = agent.state.getLong(key, 0);
        if (n > 0) agent.state.putLong(key, 0);
        return n;
    }

    private void seen(String source) {
        agent.bump("rf_scanned_" + source, 1);
        long now = System.currentTimeMillis();
        if (now - agent.state.getLong("rf_last_text_wall", 0) >= LAST_TEXT_WRITE_EVERY_MS || now < agent.state.getLong("rf_last_text_wall", 0)) {
            agent.state.putLong("rf_last_text_wall", now);
            agent.state.putLong("rf_last_text_ms", agent.eventTime());
        }
    }

    // --- вход: уведомления ------------------------------------------------------------------------------------------
    public void onNotice(final Notice n) {
        try {
            worker.execute(() -> safely(() -> processNotice(n)));
        } catch (RuntimeException e) {
            AgentLog.e("red flags queue", e);
        }
    }

    private void processNotice(Notice n) {
        RedFlagsPolicy policy = policy();
        RedFlagEngine eng = engine();
        if (eng == null || !policy.watches(n.pkg)) return;
        seen(n.source);
        long now = agent.eventTime();
        ContactIndex ix = contacts.index(System.currentTimeMillis());
        if (contacts.lastReadFailed()) agent.eventThrottled("rf_contacts_unreadable", "query_failed", 24 * 3_600_000L);
        String convKey = firstNonEmpty(n.conversationTitle, n.title);

        // 1. «вас добавили в группу или чат»
        Set<String> notices = new LinkedHashSet<>();
        add(notices, n.text);
        add(notices, n.bigText);
        add(notices, join(n.title, n.text));
        for (String t : notices) emit(eng.onGroupNotice(policy, n.pkg, t, now));

        // 2. незнакомый отправитель: по именам сообщений, а без них (и не в группе) по заголовку
        Set<String> senders = new LinkedHashSet<>();
        for (String s : n.messageSenders) add(senders, s);
        if (senders.isEmpty() && !n.group) add(senders, n.title);
        boolean anyUnknown = false;
        for (String s : senders) {
            emit(eng.onSender(policy, ix, n.pkg, s, now));
            anyUnknown |= eng.senderIsUnknown(policy, ix, n.pkg, s);
        }

        // 3. опасные темы в тексте
        Set<String> texts = new LinkedHashSet<>();
        for (String t : n.messageTexts) add(texts, t);
        add(texts, n.text);
        add(texts, n.bigText);
        for (String t : texts) emit(eng.onText(policy, n.pkg, convKey, anyUnknown, t, now, n.source));
    }

    // --- вход: экран ------------------------------------------------------------------------------------------------
    public void onScreen(final String pkg, final String windowTitle, final List<String> lines) {
        try {
            worker.execute(() -> safely(() -> processScreen(pkg, windowTitle, lines)));
        } catch (RuntimeException e) {
            AgentLog.e("red flags queue", e);
        }
    }

    private void processScreen(String pkg, String windowTitle, List<String> lines) {
        RedFlagsPolicy policy = policy();
        RedFlagEngine eng = engine();
        if (eng == null || !policy.watches(pkg)) return;
        seen("a11y");
        long now = agent.eventTime();
        String conv = windowTitle == null ? "" : windowTitle;
        int n = 0;
        for (String line : lines) {
            if (n++ >= MAX_LINES) break;
            emit(eng.onText(policy, pkg, conv, false, line, now, "screen"));
        }
    }

    // --- выход ------------------------------------------------------------------------------------------------------
    private void emit(RedFlagEngine.Result r) {
        for (RedFlagEngine.Detection d : r.detections) {
            agent.queue.enqueue(SignalEvents.redFlag(agent.eventTime(), d.topic, d.severity, d.app, d.fragment, d.conversationRef));
            // экран поддержки подростку не показываем (решение владельца 10.12.2026): сигнал о теме суицида уходит родителю в бот
            if (d.support && SHOW_SUPPORT_SCREEN) showSupport();
        }
        for (String topic : r.capped) agent.eventThrottled("rf_flag_capped", topic, 3_600_000L);
    }

    /** Решение владельца 10.12.2026: «карточка поддержки не нужна». Код экрана оставлен, включается здесь. */
    static final boolean SHOW_SUPPORT_SCREEN = false;

    private void showSupport() {
        RedFlagsPolicy p = policy();
        if (SupportActivity.show(c, p.helplineLabel, p.helplinePhone)) {
            agent.eventThrottled("rf_support_shown", "suicide", 60_000L);
        } else {
            agent.eventThrottled("rf_support_failed", "start_blocked", 3_600_000L);
        }
    }

    private void safely(Runnable r) {
        try {
            r.run();
        } catch (RuntimeException e) {
            AgentLog.e("red flags", e);
            agent.eventThrottled("rf_dict_bad", "runtime_error", 24 * 3_600_000L);
        }
    }

    private static void add(Set<String> set, String s) {
        if (s != null && s.trim().length() > 0) set.add(s.length() > 1500 ? s.substring(0, 1500) : s);
    }

    private static String join(String a, String b) {
        return (a == null ? "" : a) + ": " + (b == null ? "" : b);
    }

    private static String firstNonEmpty(String a, String b) {
        return a != null && !a.trim().isEmpty() ? a : (b == null ? "" : b);
    }
}
