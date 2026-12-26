package org.ry007.agent.signals;

import android.app.AppOpsManager;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationManager;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Process;
import android.os.SystemClock;

import org.json.JSONObject;

import org.ry007.agent.Agent;
import org.ry007.agent.AgentLog;
import org.ry007.agent.core.AccessGuard;
import org.ry007.agent.core.CollectPolicy;
import org.ry007.agent.core.CommsCursor;
import org.ry007.agent.core.CommsEvents;
import org.ry007.agent.core.ContactIndex;
import org.ry007.agent.core.MsgCounter;
import org.ry007.agent.core.DeviceExtras;
import org.ry007.agent.core.SessionsFromEvents;
import org.ry007.agent.core.SystemApps;
import org.ry007.agent.core.FrpDecision;
import org.ry007.agent.core.InstallDiff;
import org.ry007.agent.core.KeyRotation;
import org.ry007.agent.core.LocationFallback;
import org.ry007.agent.core.LocationPolicy;
import org.ry007.agent.core.SignalEvents;
import org.ry007.agent.core.TextFile;
import org.ry007.agent.core.UsageAggregator;
import org.ry007.agent.core.UsageFromEvents;
import org.ry007.agent.core.VpnHealthTracker;
import org.ry007.agent.core.VpnRoute;
import org.ry007.agent.core.VpnStatsDelta;
import org.ry007.agent.core.VpnStatus;
import org.ry007.agent.redflags.RedFlagAccess;
import org.ry007.agent.redflags.RedFlagRuntime;
import org.ry007.agent.vpn.VpnSync;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Сбор сигналов в очередь: app_usage, app_installed, location, device_state и счётчики работы агента (петля обратной связи). */
public final class SignalCollector {
    private static final long USAGE_EVERY_MS = 60 * 60_000L;
    private static final long STATE_EVERY_MS = 15 * 60_000L;
    private static final long STATS_EVERY_MS = 60 * 60_000L;
    private static final long SESSIONS_EVERY_MS = 15 * 60_000L;
    private static final long MAX_BACK_MS = 24 * 3600_000L;

    private final Agent agent;
    private final Context c;

    public SignalCollector(Agent agent) {
        this.agent = agent;
        this.c = agent.context;
    }

    public static boolean usageAccessGranted(Context c) {
        AppOpsManager ops = (AppOpsManager) c.getSystemService(Context.APP_OPS_SERVICE);
        if (ops == null) return false;
        return ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), c.getPackageName())
                == AppOpsManager.MODE_ALLOWED;
    }

    /**
     * Один проход по всем видам сигналов; каждый вид сам решает, пора ли. Исключения вида не мешают остальным.
     * Весь проход под одной блокировкой на процесс (ADR-017): два одновременных прохода (периодический и немедленный запуск
     * SyncWorker) раньше оба успевали пройти проверку курсора и ставили одни и те же события дважды. Курсоры сдвигаются в этой
     * же критической секции до постановки событий.
     */
    public void collectAll() {
        synchronized (SignalCollector.class) {
            long now = System.currentTimeMillis();
            LifecycleRecorder.markAlive(agent, true);   // «жив»: по нему сервер понимает, когда агент точно работал
            safely("device_state", () -> collectDeviceState(now));
            safely("installs", this::collectInstallsLocked);
            safely("usage", () -> collectUsage(now));
            safely("sessions", () -> collectSessions(now));
            safely("location", () -> collectLocation(now));
            safely("comms", () -> collectComms(now));
            safely("goal", () -> org.ry007.agent.goal.GoalRuntime.get(agent.context).reportProgress());   // ADR-019: прогресс цели дня
            safely("group_limit", () -> org.ry007.agent.limit.GroupLimitRuntime.get(agent.context).reportProgress());   // ADR-023
            safely("stats", () -> flushStats(now));
        }
    }

    private void safely(String what, Runnable r) {
        try {
            r.run();
        } catch (RuntimeException e) {
            AgentLog.e("collect " + what, e);
        }
    }

    // --- состояние устройства --------------------------------------------------------------------------------------
    void collectDeviceState(long now) {
        if (now - agent.state.getLong("state_sent_ms", 0) < STATE_EVERY_MS && now >= agent.state.getLong("state_sent_ms", 0)) return;
        agent.state.putLong("state_sent_ms", now);
        Intent bat = c.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        int level = 0;
        boolean charging = false;
        int plugged = -1;
        if (bat != null) {
            plugged = bat.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1);
            int l = bat.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int s = bat.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            level = l < 0 || s <= 0 ? 0 : l * 100 / s;
            int st = bat.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            charging = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL;
        }
        LifecycleRecorder.checkBatteryLow(agent, bat == null ? -1 : level, charging);
        JSONObject ds = SignalEvents.deviceState(agent.eventTime(), level, charging, network(), agent.state.getLong("last_policy_at_ms", 0),
                agent.state.get("last_policy_version"), agent.versionName(), agent.guard.isSafe(), vpnBlock());
        SignalEvents.withDeviceOwner(ds, deviceOwner());   // null — проверка не удалась: «неизвестно», а не «нет»
        // ADR-017: часовой пояс, источник зарядки, наушники, что применено из выключателей сбора. comms (права на звонки и SMS) здесь не заполняется.
        SignalEvents.withDeviceExtras(ds, java.util.TimeZone.getDefault().getID(), DeviceExtras.chargingSource(plugged), headphones(),
                agent.revoked() ? CollectPolicy.OFF : CollectPolicy.current(agent.state));
        SignalEvents.withComms(ds, commsState(android.Manifest.permission.READ_CALL_LOG), commsState(android.Manifest.permission.READ_SMS));
        withLocationBlock(ds);   // ADR-015: период, права и службы (без координат)
        SignalEvents.withFrp(ds, FrpDecision.report(agent.state));   // ADR-010: защита от сброса, без ID
        org.ry007.agent.core.AccessCode ac = AccessGuard.current(agent.state);   // ADR-012: только состояние и метка, без кода и хеша
        SignalEvents.withAccessCode(ds, AccessGuard.report(agent.state), ac == null ? null : ac.ref());
        RedFlagRuntime rf = RedFlagRuntime.get(c);   // ADR-013: состояние распознавания, только флаги и числа
        SignalEvents.withRedFlags(ds, rf.policy().enabled, RedFlagAccess.notificationAccess(c), RedFlagAccess.accessibility(c),
                RedFlagAccess.contacts(c), rf.dictVersion(), rf.lastTextSeenMs());
        org.ry007.agent.pairing.Credentials cr = agent.credentials();
        if (cr != null) {   // ADR-009: какой ключ и адрес закреплены; оператор по этому видит, когда безопасно менять
            KeyRotation.Key succ = KeyRotation.successor(agent.state);
            SignalEvents.withTrust(ds, cr.keyId, succ == null ? null : succ.keyId, cr.serverUrl);
        }
        agent.queue.enqueue(ds);
    }

    /**
     * Блок «vpn» для device_state: путь, установлено ли приложение VPN, его состояние, версия конфигурации, ядро, сколько секунд
     * неисправно. Берётся из наблюдения последнего прохода {@code VpnSync}; прохода ещё не было — блока нет (сервер: «неизвестно»).
     */
    private JSONObject vpnBlock() {
        String inst = agent.state.get(VpnSync.K_INSTALLED);
        if (inst == null) return null;
        boolean installed = "1".equals(inst);
        String raw = agent.state.get(VpnSync.K_STATUS_JSON);
        VpnStatus st = installed && raw != null ? VpnStatus.parse(raw) : VpnStatus.unknown();
        String route = agent.state.get("vpn_applied_route");
        route = route == null ? VpnRoute.stored(agent.state).name() : route;
        long down = installed ? new VpnHealthTracker(agent.state).downSeconds(agent.serverNow()) : 0;
        return SignalEvents.vpnBlock(route.toLowerCase(java.util.Locale.ROOT), installed, st, down, installed ? vpnAppVersion() : null);
    }

    /** Версия установленного приложения VPN; не установлено или ошибка — null (поле не посылается). */
    private String vpnAppVersion() {
        try {
            return c.getPackageManager().getPackageInfo(org.ry007.agent.core.VpnApp.PACKAGE, 0).versionName;
        } catch (Exception e) {
            return null;
        }
    }

    /** Владелец ли устройства наш агент; нет менеджера политик или ошибка — null («неизвестно»). */
    private Boolean deviceOwner() {
        try {
            android.app.admin.DevicePolicyManager dpm = (android.app.admin.DevicePolicyManager) c.getSystemService(Context.DEVICE_POLICY_SERVICE);
            return dpm == null ? null : Boolean.valueOf(dpm.isDeviceOwnerApp(c.getPackageName()));
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** wired | bluetooth | none | unknown по выходным аудиоустройствам. */
    private String headphones() {
        try {
            AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return "unknown";
            AudioDeviceInfo[] devs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
            int[] types = new int[devs.length];
            for (int i = 0; i < devs.length; i++) types[i] = devs[i].getType();
            return DeviceExtras.headphones(types);
        } catch (RuntimeException e) {
            return "unknown";
        }
    }

    private String network() {
        ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return "unknown";
        Network n = cm.getActiveNetwork();
        if (n == null) return "none";
        NetworkCapabilities caps = cm.getNetworkCapabilities(n);
        if (caps == null) return "unknown";
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return "wifi";
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return "mobile";
        return "unknown";
    }

    // --- установленные приложения ----------------------------------------------------------------------------------
    /** Вызывается и при PACKAGE_ADDED (сразу), и в общем проходе. */
    public void collectInstalls() {
        synchronized (SignalCollector.class) {   // тот же замок, что у collectAll (замок повторно входимый)
            collectInstallsLocked();
        }
    }

    private void collectInstallsLocked() {
        PackageManager pm = c.getPackageManager();
        Set<String> now = new TreeSet<>();
        for (ApplicationInfo ai : pm.getInstalledApplications(0)) now.add(ai.packageName);
        TextFile known = new TextFile(new File(agent.dir, "known_pkgs.txt"));
        String prev = known.read();
        Set<String> before = new TreeSet<>();
        if (prev != null && !prev.isEmpty()) Collections.addAll(before, prev.split("\n"));
        for (String pkg : InstallDiff.added(before, now, prev == null)) {
            agent.queue.enqueue(SignalEvents.appInstalled(agent.eventTime(), pkg, label(pm, pkg)));
        }
        try {
            known.write(String.join("\n", now));
        } catch (IOException e) {
            AgentLog.e("known pkgs write", e);
        }
    }

    private static String label(PackageManager pm, String pkg) {
        try {
            return String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)));
        } catch (PackageManager.NameNotFoundException e) {
            return "";
        }
    }

    // --- использование приложений ----------------------------------------------------------------------------------
    void collectUsage(long now) {
        if (!usageAccessGranted(c)) return;
        long begin = agent.state.getLong("usage_cursor_ms", 0);
        if (begin == 0 || now - begin > MAX_BACK_MS || begin > now) begin = now - USAGE_EVERY_MS;
        if (now - begin < USAGE_EVERY_MS && agent.state.getLong("usage_cursor_ms", 0) != 0) return;
        UsageStatsManager usm = (UsageStatsManager) c.getSystemService(Context.USAGE_STATS_SERVICE);
        if (usm == null) return;
        UsageEvents ev = usm.queryEvents(begin, now);
        UsageFromEvents calc = new UsageFromEvents(agent.state.get("usage_open_pkg"), agent.state.getLong("usage_open_since", begin));
        UsageEvents.Event e = new UsageEvents.Event();
        while (ev.hasNextEvent()) {
            ev.getNextEvent(e);
            calc.add(e.getEventType(), e.getPackageName(), e.getTimeStamp());
        }
        UsageFromEvents.Result r = calc.finish(now);
        List<UsageAggregator.Entry> raw = new ArrayList<>();
        for (Map.Entry<String, Long> en : r.foregroundMs.entrySet()) raw.add(new UsageAggregator.Entry(en.getKey(), en.getValue()));
        // Курсор и открытый отрезок сдвигаются ДО постановки событий (ADR-017): сбой посередине теряет часовой итог, но не дублирует его.
        agent.state.putLong("usage_cursor_ms", now);
        if (r.openPkg != null) {
            agent.state.put("usage_open_pkg", r.openPkg);
            agent.state.putLong("usage_open_since", r.openSinceMs);
        } else {
            agent.state.remove("usage_open_pkg");
        }
        PackageManager pm = c.getPackageManager();
        long at = agent.eventTime();
        for (UsageAggregator.Entry en : UsageAggregator.select(raw, c.getPackageName())) {
            agent.queue.enqueue(SignalEvents.appUsage(at, en.pkg, label(pm, en.pkg), (int) (en.foregroundMs / 1000)));
        }
    }

    // --- сеансы приложений и экран (ADR-017) -----------------------------------------------------------------------
    /**
     * Раз в 15 минут: сеансы (app_session) и события экрана (screen) из UsageEvents. Открытый сеанс хранится между проходами и уходит,
     * когда закончится; сеансы короче 3 с не шлются. Состояние и курсор пишутся до постановки событий.
     */
    void collectSessions(long now) {
        long last = agent.state.getLong("sess_cursor_ms", 0);
        if (last != 0 && now >= last && now - last < SESSIONS_EVERY_MS) return;
        if (!usageAccessGranted(c)) {
            agent.eventThrottled("collect_failed", "no_usage_access", 6 * 3_600_000L);
            return;
        }
        UsageStatsManager usm = (UsageStatsManager) c.getSystemService(Context.USAGE_STATS_SERVICE);
        UsageEvents ev = null;
        boolean fresh = last == 0 || now < last || now - last > MAX_BACK_MS;   // курсор негоден: открытый сеанс прошлого не продолжаем
        long begin = fresh ? now - SESSIONS_EVERY_MS : last;
        try {
            if (usm != null) ev = usm.queryEvents(begin, now);
        } catch (RuntimeException e) {
            AgentLog.e("sessions query", e);
        }
        if (ev == null) {
            agent.eventThrottled("collect_failed", "query_failed", 6 * 3_600_000L);
            return;
        }
        SessionsFromEvents calc = fresh ? new SessionsFromEvents() : SessionsFromEvents.restore(agent.state.get("sess_state"));
        UsageEvents.Event e = new UsageEvents.Event();
        while (ev.hasNextEvent()) {
            ev.getNextEvent(e);
            calc.add(e.getEventType(), e.getPackageName(), e.getTimeStamp());
        }
        calc.finish(now);
        agent.state.put("sess_state", calc.save());
        agent.state.putLong("sess_cursor_ms", now);
        List<SessionsFromEvents.Session> sessions = calc.takeSessions();
        List<SessionsFromEvents.Screen> screens = calc.takeScreens();
        if (sessions.isEmpty() && screens.isEmpty()) return;
        // Время событий телефона приводим к серверному сдвигом «сервер минус стенные часы»: часам телефона не доверяем.
        long server = agent.serverNow();
        long shift = server > 0 ? server - now : 0;
        PackageManager pm = c.getPackageManager();
        Set<String> launcherIcons = launcherPackages(pm);
        String home = defaultLauncher(pm);
        for (SessionsFromEvents.Session s : sessions) {
            boolean system = SystemApps.isSystem(s.pkg, c.getPackageName(), isFlagSystem(pm, s.pkg), launcherIcons.contains(s.pkg), s.pkg.equals(home));
            agent.queue.enqueue(SignalEvents.appSession(s.pkg, label(pm, s.pkg), s.startMs + shift, s.endMs + shift, system));
        }
        for (SessionsFromEvents.Screen sc : screens) agent.queue.enqueue(SignalEvents.screen(sc.atMs + shift, sc.kind));
    }

    private static boolean isFlagSystem(PackageManager pm, String pkg) {
        try {
            return (pm.getApplicationInfo(pkg, 0).flags & ApplicationInfo.FLAG_SYSTEM) != 0;
        } catch (PackageManager.NameNotFoundException e) {
            return false;   // удалено после сеанса: обычное
        }
    }

    /** Пакеты, у которых есть значок в лаунчере. */
    private static Set<String> launcherPackages(PackageManager pm) {
        Set<String> out = new TreeSet<>();
        try {
            Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            for (android.content.pm.ResolveInfo ri : pm.queryIntentActivities(i, 0)) out.add(ri.activityInfo.packageName);
        } catch (RuntimeException e) {
            AgentLog.e("launcher packages", e);
        }
        return out;
    }

    /** Лаунчер по умолчанию или null. */
    private static String defaultLauncher(PackageManager pm) {
        try {
            android.content.pm.ResolveInfo ri = pm.resolveActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
                    PackageManager.MATCH_DEFAULT_ONLY);
            return ri == null || ri.activityInfo == null ? null : ri.activityInfo.packageName;
        } catch (RuntimeException e) {
            return null;
        }
    }

    // --- связь без текста (ADR-017 п. 5) -----------------------------------------------------------------------------
    private static final int COMMS_MAX_ROWS = 500;

    /** ok | no_permission | off для device_state.comms: off — родитель выключил сбор; no_permission — право не выдано (в том числе отказ системы). */
    private String commsState(String permission) {
        if (agent.revoked() || !CollectPolicy.current(agent.state).comms) return "off";
        return c.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED ? "ok" : "no_permission";
    }

    /**
     * Раз в 15 минут: звонки (CallLog.Calls: дата, тип, длительность, номер) и SMS (Telephony.Sms: дата, тип, адрес; BODY в запрос не
     * входит) с курсором по времени, затем закрытые часы счётчиков уведомлений мессенджеров. Только при {@code collect_comms}.
     * Выключено родителем: накопленные счётчики стираются. Курсор сдвигается до постановки событий.
     */
    void collectComms(long now) {
        if (agent.revoked() || !CollectPolicy.current(agent.state).comms) {
            RedFlagRuntime.get(c).msgCounter().clear();
            return;
        }
        long last = agent.state.getLong("comms_pass_ms", 0);
        if (!CommsCursor.due(last, now)) return;
        agent.state.putLong("comms_pass_ms", now);
        ContactIndex contacts = RedFlagRuntime.get(c).contactIndex();
        long server = agent.serverNow();
        long shift = server > 0 ? server - now : 0;   // времени телефона не доверяем: приводим к серверному сдвигом
        collectCalls(now, shift, contacts);
        collectSms(now, shift, contacts);
        for (MsgCounter.Closed h : RedFlagRuntime.get(c).msgCounter().takeClosed(agent.eventTime())) {
            JSONObject ev = CommsEvents.msgCount(h.hourStartMs, h.pkg, h.incoming, h.conversations, h.unknownSenders);
            if (ev != null) agent.queue.enqueue(ev);
        }
    }

    private void collectCalls(long now, long shift, ContactIndex contacts) {
        if (c.checkSelfPermission(android.Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
            agent.eventThrottled("comms_permission", "call_log", 24 * 3_600_000L);
            return;
        }
        long cursor = agent.state.getLong("comms_call_cursor", 0);
        long since = CommsCursor.since(cursor, now);
        List<JSONObject> out = new ArrayList<>();
        long max = 0;
        try (android.database.Cursor cur = c.getContentResolver().query(android.provider.CallLog.Calls.CONTENT_URI,
                new String[]{android.provider.CallLog.Calls.DATE, android.provider.CallLog.Calls.TYPE,
                        android.provider.CallLog.Calls.DURATION, android.provider.CallLog.Calls.NUMBER},
                android.provider.CallLog.Calls.DATE + " > ? AND " + android.provider.CallLog.Calls.DATE + " <= ?",
                new String[]{Long.toString(since), Long.toString(now)}, android.provider.CallLog.Calls.DATE + " ASC")) {
            if (cur == null) throw new IllegalStateException("call log cursor null");
            while (cur.moveToNext() && out.size() < COMMS_MAX_ROWS) {
                long date = cur.getLong(0);
                max = Math.max(max, date);
                long seconds = Math.max(0, cur.getLong(2));
                JSONObject ev = CommsEvents.call(date + seconds * 1000 + shift, CommsEvents.callDirection(cur.getInt(1)), date + shift,
                        seconds, cur.getString(3), contacts);
                if (ev != null) out.add(ev);
            }
        } catch (RuntimeException e) {
            AgentLog.e("call log query", e);
            agent.eventThrottled("comms_query_failed", "call_log", 6 * 3_600_000L);
            return;
        }
        agent.state.putLong("comms_call_cursor", CommsCursor.next(cursor, max, now));
        for (JSONObject ev : out) agent.queue.enqueue(ev);
    }

    private void collectSms(long now, long shift, ContactIndex contacts) {
        if (c.checkSelfPermission(android.Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) {
            agent.eventThrottled("comms_permission", "sms", 24 * 3_600_000L);
            return;
        }
        long cursor = agent.state.getLong("comms_sms_cursor", 0);
        long since = CommsCursor.since(cursor, now);
        List<JSONObject> out = new ArrayList<>();
        long max = 0;
        // Только дата, тип и адрес: колонка BODY в запрос не входит, текст SMS агент не читает.
        try (android.database.Cursor cur = c.getContentResolver().query(android.provider.Telephony.Sms.CONTENT_URI,
                new String[]{android.provider.Telephony.Sms.DATE, android.provider.Telephony.Sms.TYPE, android.provider.Telephony.Sms.ADDRESS},
                android.provider.Telephony.Sms.DATE + " > ? AND " + android.provider.Telephony.Sms.DATE + " <= ?",
                new String[]{Long.toString(since), Long.toString(now)}, android.provider.Telephony.Sms.DATE + " ASC")) {
            if (cur == null) throw new IllegalStateException("sms cursor null");
            while (cur.moveToNext() && out.size() < COMMS_MAX_ROWS) {
                long date = cur.getLong(0);
                max = Math.max(max, date);
                JSONObject ev = CommsEvents.sms(date + shift, CommsEvents.smsDirection(cur.getInt(1)), cur.getString(2), contacts);
                if (ev != null) out.add(ev);
            }
        } catch (RuntimeException e) {
            AgentLog.e("sms query", e);
            agent.eventThrottled("comms_query_failed", "sms", 6 * 3_600_000L);
            return;
        }
        agent.state.putLong("comms_sms_cursor", CommsCursor.next(cursor, max, now));
        for (JSONObject ev : out) agent.queue.enqueue(ev);
    }

    // --- геолокация -------------------------------------------------------------------------------------------------
    /**
     * Раз в location_interval_min минут (0 или нет значения — выключено). Период приходит из подписанной политики (ADR-015),
     * до первой политики — из QR. Вызывается из SyncWorker: он идёт и при выключенном экране. Срок считается монотонными
     * часами и серверным временем ({@link LocationPolicy#due}), не стенными часами телефона.
     */
    void collectLocation(long now) {
        int interval = LocationPolicy.stored(agent.state);
        if (interval <= 0) return;
        if (!LocationPolicy.due(interval, agent.state.getLong(LocationPolicy.K_SENT_ELAPSED, 0), SystemClock.elapsedRealtime(),
                agent.state.getLong(LocationPolicy.K_SENT_SERVER, 0), agent.serverNow())) return;
        locateOnce();
    }

    /** Блок «location» для device_state: период, права, службы. Не требует координат. */
    private void withLocationBlock(JSONObject ds) {
        boolean perm = c.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        LocationManager lm = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
        boolean on = lm != null && (Build.VERSION.SDK_INT >= 28 ? lm.isLocationEnabled()
                : lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER));
        SignalEvents.withLocation(ds, LocationPolicy.stored(agent.state), perm, on);
    }

    /** Одна точка немедленно (по запросу родителя, когда он появится в политике). Метка «последняя точка» ставится только при успехе. */
    public void locateOnce() {
        if (c.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            agent.eventThrottled("enforcement_degraded", "location_permission_missing", 24 * 3_600_000L);
            return;
        }
        LocationManager lm = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return;
        boolean fused = Build.VERSION.SDK_INT >= 31 && lm.hasProvider(LocationManager.FUSED_PROVIDER)
                && lm.isProviderEnabled(LocationManager.FUSED_PROVIDER);
        List<LocationFallback.Attempt> plan = LocationFallback.plan(fused, lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER),
                lm.isProviderEnabled(LocationManager.GPS_PROVIDER));
        if (plan.isEmpty()) {
            agent.eventThrottled("enforcement_degraded", "location_off", 24 * 3_600_000L);
            return;
        }
        Location l = null;
        String source = null;
        try {
            if (Build.VERSION.SDK_INT >= 30) {   // по очереди: fused, сеть, GPS; первая же точка останавливает перебор
                for (LocationFallback.Attempt a : plan) {
                    final Location[] got = new Location[1];
                    final CountDownLatch done = new CountDownLatch(1);
                    lm.getCurrentLocation(providerName(a.provider), null, Runnable::run, loc -> {
                        got[0] = loc;
                        done.countDown();
                    });
                    //noinspection ResultOfMethodCallIgnored
                    done.await(a.timeoutSeconds, TimeUnit.SECONDS);
                    if (got[0] != null) {
                        l = got[0];
                        source = a.provider;
                        break;
                    }
                }
            }
            if (l == null) {   // свежей точки нет: последняя известная, если она не старше max(период, 15) минут
                l = lastKnown(lm, plan, LocationPolicy.stored(agent.state));
                if (l != null) source = LocationFallback.LAST;
            }
        } catch (SecurityException e) {
            agent.eventThrottled("enforcement_degraded", "location_permission_missing", 24 * 3_600_000L);
            return;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        if (l == null) {   // сигнал не поймали: метку не ставим, следующий проход попробует снова
            agent.eventThrottled("enforcement_degraded", "location_no_fix", 6 * 3_600_000L);
            return;
        }
        agent.eventThrottled("location_fix", source, 6 * 3_600_000L);   // петля обратной связи: какой источник работает
        agent.queue.enqueue(SignalEvents.location(agent.eventTime(), l.getLatitude(), l.getLongitude(), l.hasAccuracy() ? l.getAccuracy() : -1));
        agent.state.putLong(LocationPolicy.K_SENT_ELAPSED, SystemClock.elapsedRealtime());
        agent.state.putLong(LocationPolicy.K_SENT_SERVER, agent.serverNow());
    }

    /** Имя провайдера Android по метке из {@link LocationFallback}. FUSED_PROVIDER есть с API 31; план его без API 31 не содержит. */
    private static String providerName(String label) {
        if (LocationFallback.FUSED.equals(label)) return LocationManager.FUSED_PROVIDER;
        if (LocationFallback.NETWORK.equals(label)) return LocationManager.NETWORK_PROVIDER;
        return LocationManager.GPS_PROVIDER;
    }

    /** Самая свежая из последних известных точек по источникам плана; годится, только если не старше предела ({@link LocationFallback#acceptLast}). */
    private static Location lastKnown(LocationManager lm, List<LocationFallback.Attempt> plan, int intervalMin) {
        Location best = null;
        for (LocationFallback.Attempt a : plan) {
            Location x = lm.getLastKnownLocation(providerName(a.provider));
            if (x != null && (best == null || x.getElapsedRealtimeNanos() > best.getElapsedRealtimeNanos())) best = x;
        }
        if (best == null) return null;
        return LocationFallback.acceptLast(SystemClock.elapsedRealtimeNanos(), best.getElapsedRealtimeNanos(), intervalMin) ? best : null;
    }

    // --- счётчики работы (петля обратной связи) ---------------------------------------------------------------------
    /** Раз в час превращает накопленные счётчики отправки в события; сами события отправку не считают, цикла нет. */
    void flushStats(long now) {
        long last = agent.state.getLong("stats_flushed_ms", 0);
        if (last != 0 && now - last < STATS_EVERY_MS && now >= last) return;
        agent.state.putLong("stats_flushed_ms", now);
        long sent = agent.state.getLong("stat_sent", 0);
        long failed = agent.state.getLong("stat_failed", 0);
        if (sent > 0) agent.event("signals_sent", null, (int) Math.min(sent, 100000));
        if (failed > 0) {
            String reason = agent.state.get("stat_failed_reason");
            agent.event("signals_send_failed", reason == null ? "unknown" : reason, (int) Math.min(failed, 100000));
        }
        long dropped = agent.queue.dropped();
        long reported = agent.state.getLong("stat_dropped_reported", 0);
        if (dropped > reported) {
            agent.event("signals_send_failed", "queue_overflow", (int) Math.min(dropped - reported, 100000));
            agent.state.putLong("stat_dropped_reported", dropped);
        }
        flushVpnStats();
        for (String src : new String[]{"notif", "a11y", "a11y_notif"}) {   // ADR-013: сколько текстов просмотрено за час (признак использования)
            long scanned = RedFlagRuntime.get(c).takeScanCount(src);
            if (scanned > 0) agent.event("rf_scan_stats", src, (int) Math.min(scanned, 100000));
        }
        agent.state.putLong("stat_sent", 0);
        agent.state.putLong("stat_failed", 0);
        agent.state.remove("stat_failed_reason");
    }

    /** Приращения счётчиков приложения VPN с прошлого часа — событиями (признак использования мер; только числа). */
    private void flushVpnStats() {
        String raw = agent.state.get(VpnSync.K_STATUS_JSON);
        if (raw == null || !"1".equals(agent.state.get(VpnSync.K_INSTALLED))) return;
        for (Map.Entry<String, Long> d : VpnStatsDelta.take(agent.state, VpnStatus.parse(raw)).entrySet()) {
            agent.event(VpnStatsDelta.EVENTS.get(d.getKey()), null, (int) Math.min(d.getValue(), 100000));
        }
    }
}
