package org.ry007.agent.limit;

import android.accessibilityservice.AccessibilityService;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.telecom.TelecomManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Toast;

import org.json.JSONException;
import org.json.JSONObject;
import org.ry007.agent.Agent;
import org.ry007.agent.AgentLog;
import org.ry007.agent.T;
import org.ry007.agent.core.GroupDayState;
import org.ry007.agent.core.GroupLimit;
import org.ry007.agent.core.GroupUsage;
import org.ry007.agent.core.PolicyEnvelope;
import org.ry007.agent.core.RedirectFlow;
import org.ry007.agent.core.SignalEvents;
import org.ry007.agent.core.StoreInstall;
import org.ry007.agent.dpc.OwnerBaseline;
import org.ry007.agent.redflags.RedFlagAccessibilityService;
import org.ry007.agent.signals.SignalCollector;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Склейка общего лимита группы на телефоне (ADR-023). Решения лежат в {@code core} ({@link GroupLimit}, {@link GroupUsage},
 * {@link RedirectFlow}, {@link StoreInstall}); здесь Android: журнал использования, запуск приложений, страница магазина. Один объект
 * на процесс. Раздел политики не влияет на version, поэтому хранится в состоянии отдельно и обновляется каждой синхронизацией.
 * Отложенные проверки идут в потоке службы наблюдения; без неё подмены нет.
 */
public final class GroupLimitRuntime {
    private static final String K_SECTION = "gl_section", K_SHOW = "gl_show_reasons";
    private static final long REDIRECT_EVENT_GAP_MS = 10_000, INSTALL_LAUNCH_MS = 10 * 60_000L, SYSTEM_TTL_MS = 10 * 60_000L;
    private static final long WARN_MS = 60_000;
    private static final int MAX_NODES = 1500, MAX_DEPTH = 40;

    private static volatile GroupLimitRuntime instance;

    public static GroupLimitRuntime get(Context c) {
        GroupLimitRuntime r = instance;
        if (r == null) {
            synchronized (GroupLimitRuntime.class) {
                r = instance;
                if (r == null) instance = r = new GroupLimitRuntime(Agent.get(c));
            }
        }
        return r;
    }

    /** Строка для экрана агента: usedMinutes < 0 — неизвестно. */
    public static final class Status {
        public final String measureId, reason;
        public final int usedMinutes, limitMinutes;
        public final long expiresAtMs;

        Status(String measureId, String reason, int usedMinutes, int limitMinutes, long expiresAtMs) {
            this.measureId = measureId;
            this.reason = reason;
            this.usedMinutes = usedMinutes;
            this.limitMinutes = limitMinutes;
            this.expiresAtMs = expiresAtMs;
        }
    }

    private static final class Usage {
        long seconds;
        final Map<String, Long> apps = new HashMap<>();
        String foreground = "";
    }

    private final Agent agent;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final RedirectFlow flow = new RedirectFlow();
    private volatile Handler handler;
    private volatile boolean screenOn = true;

    private String cachedRaw;
    private GroupLimit cached;
    private Set<String> system = new HashSet<>();
    private long systemAt;
    private String protection;   // что сейчас защищено от удаления (null - ещё не применяли в этом процессе)

    // идущая подмена
    private String flowMeasure = "", flowDay = "", flowTarget = "";
    private long flowUsed;
    private final Map<String, Long> lastRedirectEvent = new HashMap<>();

    // окно установки из магазина
    private volatile long storeUntil;
    private volatile String storeTarget = "";
    private long storeOpenedAt;
    private volatile boolean storeClicked;
    private StoreInstall.Verdict storeVerdict;

    private final Runnable remainingCheck = this::recheck;
    private final Runnable flowTimeout = this::onFlowTimeout;
    private final Runnable storeExpiry = this::expireStoreWindow;

    private GroupLimitRuntime(Agent agent) {
        this.agent = agent;
    }

    // --- раздел политики -------------------------------------------------------------------------------------------------

    /** Из проверенной политики (на каждом проходе): нет раздела или он негоден — лимита нет. */
    public synchronized void storePolicy(PolicyEnvelope env) {
        if (env.groupLimitInvalid) {
            agent.bump("group_limit_invalid_count", 1);
            agent.eventThrottled("policy_apply_failed", "group_limit_section_bad", 24 * 3_600_000L);   // имя из списка сервера
        }
        if (env.groupLimitJson == null) agent.state.remove(K_SECTION);
        else agent.state.put(K_SECTION, env.groupLimitJson);
        agent.state.put(K_SHOW, env.showReasons ? "1" : "0");
    }

    /** Телефон отвязан: лимита больше нет. */
    public synchronized void clearPolicy() {
        agent.state.remove(K_SECTION);
        stopAll();
    }

    private GroupLimit section() {
        String raw = agent.state.get(K_SECTION);
        if (raw == null || raw.isEmpty()) return null;
        if (!raw.equals(cachedRaw)) {
            cachedRaw = raw;
            try {
                cached = GroupLimit.parse(new JSONObject(raw));
            } catch (JSONException e) {
                cached = null;
            }
        }
        return cached;
    }

    /** Действующий лимит или null (нет раздела, отвязан, истёк, нет отрезка на сегодня или часов сервера). */
    public synchronized GroupLimit activeLimit() {
        if (agent.revoked()) return null;
        GroupLimit g = section();
        long now = agent.serverNow();
        return g != null && now > 0 && g.activeAt(now) ? g : null;
    }

    private boolean showReasons() { return "1".equals(agent.state.get(K_SHOW)); }

    /** Какое приложение сейчас нельзя удалить и остановить; null — никакое. */
    public synchronized String protectionTarget() {
        GroupLimit g = activeLimit();
        if (g == null || agent.engine.isProtected(g.redirectPackage) || !installed(g.redirectPackage)) return null;
        return g.redirectPackage;
    }

    private void syncProtection() {
        String want = protectionTarget();
        String now = want == null ? "" : want;
        if (now.equals(protection)) return;
        try {
            OwnerBaseline.applyGroupLimit(agent);
            protection = now;
        } catch (RuntimeException e) {
            AgentLog.e("group limit protection", e);
        }
    }

    // --- что на экране ----------------------------------------------------------------------------------------------------

    public void attach(Handler h) { handler = h; }

    public synchronized void detach() {
        stopAll();
        handler = null;
    }

    public synchronized void setScreenOn(boolean on) {
        screenOn = on;
        Handler h = handler;
        if (!on) {
            flow.reset();
            if (h != null) {
                h.removeCallbacks(flowTimeout);
                h.removeCallbacks(remainingCheck);
            }
        } else if (h != null) {   // приложение могло вернуться на экран раньше, чем мы начали читать журнал
            h.postDelayed(this::recheck, 1500);
            h.postDelayed(this::recheck, 4000);
        }
    }

    /**
     * Приложение вышло на передний план. {@code blocked} — его и так закрывает блок устройства или приостановка.
     *
     * @return true, если его забрал лимит: паузу и окно цели не показываем
     */
    public synchronized boolean onForeground(String pkg, boolean blocked) {
        if (flow.pending()) execute(flow.onForeground(pkg));
        Handler h = handler;
        if (h != null) h.removeCallbacks(remainingCheck);
        if (blocked) return false;
        return consider(pkg);
    }

    /** Проверить то, что открыто сейчас: остаток вышел, включили экран, пришла политика, минутный тик. */
    private synchronized void recheck() {
        try {
            if (!screenOn) return;
            GroupLimit g = activeLimit();
            if (g == null || !SignalCollector.usageAccessGranted(agent.context)) return;
            Usage u = compute(g);
            if (u == null) return;
            day(g).recordUsed(u.seconds);
            if (u.foreground.isEmpty()) return;
            org.ry007.agent.core.EnforcementPlan plan = agent.currentPlan();
            if (plan.blockDevice != null || plan.suspend.containsKey(u.foreground)) return;
            consider(u.foreground);
        } catch (RuntimeException e) {
            AgentLog.e("group limit recheck", e);
        }
    }

    private GroupDayState day(GroupLimit g) {
        GroupLimit.Day d = g.currentDay(agent.serverNow());
        return GroupDayState.forDay(agent.state, g.id, d == null ? "" : d.day);
    }

    private boolean consider(String pkg) {
        GroupLimit g = activeLimit();
        if (g == null || !isMember(g, pkg)) return false;
        if (!SignalCollector.usageAccessGranted(agent.context)) return false;   // потраченное неизвестно: не подменяем
        Usage u = compute(g);
        if (u == null) return false;
        GroupDayState st = day(g);
        long used = st.recordUsed(u.seconds);
        long remainingMs = (g.limitSeconds() - used) * 1000;
        if (remainingMs <= 0) {
            redirect(g, st, pkg, used);
            return true;
        }
        Handler h = handler;
        if (showReasons() && remainingMs <= WARN_MS && !st.warned()) {
            st.markWarned();
            toast(T.limitWarning(g.reason));
        }
        if (h != null) {
            h.removeCallbacks(remainingCheck);
            long delay = showReasons() && remainingMs > WARN_MS && !st.warned() ? remainingMs - WARN_MS : remainingMs;
            h.postDelayed(remainingCheck, Math.max(500, delay));
        }
        return false;
    }

    // --- подсчёт -----------------------------------------------------------------------------------------------------------

    /** Потраченное за сутки по журналу системы; null — журнал недоступен. */
    private Usage compute(GroupLimit g) {
        long serverNow = agent.serverNow();
        GroupLimit.Day d = g.currentDay(serverNow);
        UsageStatsManager usm = (UsageStatsManager) agent.context.getSystemService(Context.USAGE_STATS_SERVICE);
        if (d == null || usm == null) return null;
        long wallNow = System.currentTimeMillis();
        long dayStart = d.startMs + (wallNow - serverNow);   // границы суток заданы временем сервера, события — часами телефона
        GroupUsage gu = read(usm, dayStart, dayStart - GroupUsage.LOOKBACK_MS, wallNow);
        Usage u = new Usage();
        long ms = 0;
        for (Map.Entry<String, Long> e : gu.millis().entrySet()) {
            if (!isMember(g, e.getKey())) continue;
            ms += e.getValue();
            u.apps.put(e.getKey(), e.getValue() / 1000);
        }
        u.seconds = ms / 1000;
        u.foreground = gu.foreground();
        return u;
    }

    private static GroupUsage read(UsageStatsManager usm, long countFrom, long queryFrom, long now) {
        GroupUsage gu = new GroupUsage(countFrom);
        UsageEvents ev = usm.queryEvents(queryFrom, now);
        UsageEvents.Event e = new UsageEvents.Event();
        while (ev != null && ev.hasNextEvent()) {
            ev.getNextEvent(e);
            gu.add(e.getEventType(), e.getPackageName(), e.getTimeStamp());
        }
        gu.finish(now);
        return gu;
    }

    private boolean isMember(GroupLimit g, String pkg) {
        String category = null;
        try {
            int c = agent.context.getPackageManager().getApplicationInfo(pkg, 0).category;
            if (c == ApplicationInfo.CATEGORY_GAME) category = GroupLimit.CATEGORY_GAME;
            else if (c == ApplicationInfo.CATEGORY_VIDEO) category = GroupLimit.CATEGORY_VIDEO;
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            category = null;   // удалено: остаются только поимённые
        }
        return g.isMember(pkg, category, agent.engine::isProtected, systemPackages());
    }

    /** Лаунчеры и звонилка по умолчанию. */
    private Set<String> systemPackages() {
        long now = SystemClock.elapsedRealtime();
        if (systemAt == 0 || now - systemAt > SYSTEM_TTL_MS) {
            Set<String> s = new HashSet<>();
            try {
                Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
                List<ResolveInfo> l = agent.context.getPackageManager().queryIntentActivities(home, PackageManager.MATCH_ALL);
                for (ResolveInfo ri : l) if (ri.activityInfo != null) s.add(ri.activityInfo.packageName);
                TelecomManager tm = (TelecomManager) agent.context.getSystemService(Context.TELECOM_SERVICE);
                if (tm != null && tm.getDefaultDialerPackage() != null) s.add(tm.getDefaultDialerPackage());
            } catch (RuntimeException e) {
                AgentLog.e("group limit launchers", e);
            }
            system = s;
            systemAt = now;
        }
        return system;
    }

    private boolean installed(String pkg) {
        try {
            agent.context.getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    // --- подмена -----------------------------------------------------------------------------------------------------------

    private void redirect(GroupLimit g, GroupDayState st, String member, long used) {
        if (flow.pending()) return;
        GroupLimit.Day d = g.currentDay(agent.serverNow());
        flowMeasure = g.id;
        flowDay = d == null ? "" : d.day;
        flowTarget = g.redirectPackage;
        flowUsed = used;
        st.countRedirect();
        if (showReasons()) toast(T.limitRedirect(g.reason));
        boolean launchable = agent.context.getPackageManager().getLaunchIntentForPackage(flowTarget) != null;
        execute(flow.start(member, flowTarget, launchable, agent.monoNow()));
    }

    private void execute(RedirectFlow.Step s) {
        switch (s.action) {
            case LAUNCH:
                if (launch(flowTarget)) armTimeout();
                else execute(flow.onLaunchFailed(agent.monoNow()));
                break;
            case OPEN_STORE:
                if (openStore(flowTarget)) armTimeout();
                else execute(flow.onLaunchFailed(agent.monoNow()));
                break;
            case GO_HOME:
                closeStoreWindow();
                record(s.member, start(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)) ? s.outcome : RedirectFlow.FAILED);
                break;
            default:
                if (s.outcome != null) {
                    if (handler != null) handler.removeCallbacks(flowTimeout);
                    record(s.member, s.outcome);
                }
                break;
        }
    }

    private void armTimeout() {
        Handler h = handler;
        if (h == null) return;
        h.removeCallbacks(flowTimeout);
        h.postDelayed(flowTimeout, Math.max(0, flow.deadlineMs() - agent.monoNow()) + 50);
    }

    private synchronized void onFlowTimeout() {
        try {
            if (!flow.pending()) return;
            UsageStatsManager usm = (UsageStatsManager) agent.context.getSystemService(Context.USAGE_STATS_SERVICE);
            if (usm != null) {   // подтверждение могло ещё не дойти из опроса
                long now = System.currentTimeMillis();
                RedirectFlow.Step s = flow.onForeground(read(usm, now, now - 60_000, now).foreground());
                if (s.outcome != null) {
                    execute(s);
                    return;
                }
            }
            execute(flow.onTimeout(agent.monoNow()));
        } catch (RuntimeException e) {
            AgentLog.e("group limit timeout", e);
        }
    }

    private boolean start(Intent i) {
        try {
            agent.context.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return true;
        } catch (RuntimeException e) {
            AgentLog.e("group limit start", e);
            return false;
        }
    }

    private boolean launch(String pkg) {
        Intent i = agent.context.getPackageManager().getLaunchIntentForPackage(pkg);
        return i != null && start(i.addFlags(Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED));
    }

    private void record(String member, String outcome) {
        long now = agent.monoNow();
        Long last = lastRedirectEvent.get(member);
        if (last != null && now - last < REDIRECT_EVENT_GAP_MS) return;
        lastRedirectEvent.put(member, now);
        enqueue(SignalEvents.groupLimitRedirect(agent.eventTime(), flowMeasure, flowDay, flowUsed, member, outcome));
    }

    private void toast(String text) {
        main.post(() -> Toast.makeText(agent.context, text, Toast.LENGTH_LONG).show());
    }

    // --- Google Play --------------------------------------------------------------------------------------------------------

    private boolean openStore(String pkg) {
        // окно открываем раньше страницы, чтобы служба спецвозможностей не пропустила первое событие
        storeTarget = pkg;
        storeOpenedAt = agent.monoNow();
        storeUntil = storeOpenedAt + StoreInstall.WINDOW_MS;
        storeClicked = false;
        storeVerdict = null;
        boolean auto = StoreInstall.titleFor(pkg) != null;
        if (auto) RedFlagAccessibilityService.refresh();
        Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + pkg)).setPackage(GroupLimit.PLAY_PACKAGE)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
        if (!start(i)) {
            closeStoreWindow();
            storeOpenedAt = 0;
            return false;
        }
        Handler h = handler;
        if (h != null) {
            h.removeCallbacks(storeExpiry);
            h.postDelayed(storeExpiry, StoreInstall.WINDOW_MS + 100);
        }
        if (auto) for (long delay : new long[]{1500, 3500, 7000, 12_000}) RedFlagAccessibilityService.scanStore(delay);
        return true;
    }

    private void closeStoreWindow() {
        if (storeUntil == 0) return;
        storeUntil = 0;
        if (handler != null) handler.removeCallbacks(storeExpiry);
        RedFlagAccessibilityService.refresh();   // вернуть фильтр пакетов службы
    }

    private synchronized void expireStoreWindow() {
        if (storeUntil == 0 || agent.monoNow() < storeUntil) return;
        if (StoreInstall.titleFor(storeTarget) != null) {
            String why = storeClicked ? StoreInstall.TIMEOUT
                    : storeVerdict == StoreInstall.Verdict.AMBIGUOUS ? StoreInstall.AMBIGUOUS
                    : storeVerdict == StoreInstall.Verdict.NO_BUTTON ? StoreInstall.NO_BUTTON : StoreInstall.TIMEOUT;
            agent.event("group_limit_install", why, 1);
        }
        closeStoreWindow();
    }

    /** Идёт ли окно, в котором службе нужны события Google Play. */
    public boolean storeWindowActive() {
        long until = storeUntil;
        return until > 0 && agent.monoNow() < until;
    }

    /**
     * Пакет Google Play для фильтра службы спецвозможностей или null. Без замка (как и {@link #storeWindowActive}): зовётся из
     * настройки службы, которую дёргают и под замком цели дня, — иначе взаимная блокировка.
     */
    public String storeEventPackage() {
        return storeWindowActive() && !storeClicked && StoreInstall.titleFor(storeTarget) != null ? GroupLimit.PLAY_PACKAGE : null;
    }

    /**
     * Посмотреть на страницу магазина и нажать «Установить», если можно ({@link StoreInstall}). Текст экрана только сравнивается с
     * заголовком и названиями кнопки: никуда не пишется и не уходит.
     */
    public synchronized void onStoreWindow(AccessibilityService service) {
        String title = StoreInstall.titleFor(storeTarget);
        if (!storeWindowActive() || storeClicked || title == null) return;
        if (installed(storeTarget)) return;   // стоит, но не открылось: «Установить» здесь может быть только у чужой рекламы
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        if (root == null || root.getPackageName() == null || !GroupLimit.PLAY_PACKAGE.contentEquals(root.getPackageName())) return;
        Scan scan = new Scan(title);
        scan.walk(root, 0);
        StoreInstall.Verdict v = StoreInstall.decide(scan.titleSeen, scan.buttons.size(), scan.complete);
        storeVerdict = v;
        if (v == StoreInstall.Verdict.CLICK && scan.buttons.get(0).performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            storeClicked = true;
            agent.event("group_limit_install", StoreInstall.CLICKED, 1);
            RedFlagAccessibilityService.refresh();
        }
    }

    private static final class Scan {
        final String title;
        final List<AccessibilityNodeInfo> buttons = new ArrayList<>();
        boolean titleSeen, complete = true;
        private int budget = MAX_NODES;

        Scan(String title) { this.title = title; }

        void walk(AccessibilityNodeInfo n, int depth) {
            if (depth > MAX_DEPTH || budget-- <= 0) {
                complete = false;
                return;
            }
            if (n.isVisibleToUser()) {
                CharSequence text = n.getText(), desc = n.getContentDescription();
                if (StoreInstall.isTitle(text, title) || StoreInstall.isTitle(desc, title)) titleSeen = true;
                if (StoreInstall.isInstallLabel(text) || StoreInstall.isInstallLabel(desc)) addButton(n);
            }
            for (int i = 0; i < n.getChildCount(); i++) {
                AccessibilityNodeInfo child = n.getChild(i);
                if (child != null) walk(child, depth + 1);
            }
        }

        /** Сама кнопка или нажимаемый предок; подпись и её рамка не считаются двумя кнопками. */
        private void addButton(AccessibilityNodeInfo n) {
            AccessibilityNodeInfo p = n;
            for (int up = 0; p != null && up < 6; up++, p = p.getParent()) {
                if (p.isClickable()) {
                    if (p.isEnabled() && !buttons.contains(p)) buttons.add(p);
                    return;
                }
            }
        }
    }

    /** Установлено приложение: если это то, за страницей которого мы ходили, открываем его. */
    public synchronized void onPackageAdded(String pkg) {
        syncProtection();
        if (pkg == null || !pkg.equals(storeTarget) || storeOpenedAt == 0 || agent.monoNow() - storeOpenedAt > INSTALL_LAUNCH_MS) return;
        storeOpenedAt = 0;
        closeStoreWindow();
        if (activeLimit() == null) return;
        agent.event("group_limit_install", StoreInstall.INSTALLED, 1);
        if (screenOn) launch(pkg);
    }

    // --- тик, политика, отчёты ------------------------------------------------------------------------------------------------

    private void stopAll() {
        flow.reset();
        Handler h = handler;
        if (h != null) {
            h.removeCallbacks(flowTimeout);
            h.removeCallbacks(remainingCheck);
        }
        closeStoreWindow();
        storeOpenedAt = 0;
    }

    /** Раз в минуту и после новой политики: защита Duolingo, подсчёт, проверка открытого приложения. */
    public synchronized void tick() {
        if (activeLimit() == null) stopAll();
        else expireStoreWindow();
        syncProtection();
        recheck();
    }

    public void onPolicyChanged() {
        Handler h = handler;
        if (h != null) h.post(() -> {
            try {
                tick();
            } catch (RuntimeException e) {
                AgentLog.e("group limit policy", e);
            }
        });
    }

    /** Из прохода синхронизации (SignalCollector). */
    public synchronized void reportProgress() {
        GroupLimit g = activeLimit();
        if (g == null) return;
        GroupLimit.Day d = g.currentDay(agent.serverNow());
        if (d == null) return;
        GroupDayState st = GroupDayState.forDay(agent.state, g.id, d.day);
        Usage u = SignalCollector.usageAccessGranted(agent.context) ? compute(g) : null;
        long used = u == null ? -1 : st.recordUsed(u.seconds);
        enqueue(SignalEvents.groupLimitProgress(agent.eventTime(), g.id, d.day, g.limitSeconds(), used, st.redirects(),
                u == null ? null : u.apps));
    }

    /** Для экрана агента; null — лимита нет или семья причины не показывает. */
    public synchronized Status status() {
        GroupLimit g = activeLimit();
        if (g == null || !showReasons()) return null;
        int used = -1;
        Usage u = SignalCollector.usageAccessGranted(agent.context) ? compute(g) : null;
        if (u != null) used = (int) (day(g).recordUsed(u.seconds) / 60);
        return new Status(g.id, g.reason, used, g.minutes, g.expiresAtMs);
    }

    private void enqueue(JSONObject o) {
        try {
            agent.queue.enqueue(o);
        } catch (RuntimeException e) {
            AgentLog.e("group limit event enqueue failed", e);
        }
    }
}
