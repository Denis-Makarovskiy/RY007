package org.ry007.agent;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.os.SystemClock;
import android.provider.Settings;

import org.ry007.agent.core.AccessGuard;
import org.ry007.agent.core.Consent;
import org.ry007.agent.core.EnforcementPlan;
import org.ry007.agent.core.FileKeyValueStore;
import org.ry007.agent.core.KeyValueStore;
import org.ry007.agent.core.LaunchGate;
import org.ry007.agent.core.Measure;
import org.ry007.agent.core.MeasureEngine;
import org.ry007.agent.core.PolicyEnvelope;
import org.ry007.agent.core.SafeModeGuard;
import org.ry007.agent.core.ServerClock;
import org.ry007.agent.core.SignalEvents;
import org.ry007.agent.core.SignalQueue;
import org.ry007.agent.core.TextFile;
import org.ry007.agent.core.UnlockSession;
import org.ry007.agent.core.VendorProfile;
import org.ry007.agent.pairing.Credentials;
import org.ry007.agent.pairing.KeystoreSecretBox;
import org.ry007.agent.pairing.SecretBox;
import org.ry007.agent.policy.PolicyStore;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Общее состояние агента на устройстве (один объект на процесс). Здесь только склейка: решения живут в {@code core}
 * (чистая Java, проверяется JVM-тестами), вызовы Android — в dpc, policy, watch, signals.
 */
public final class Agent {
    private static volatile Agent instance;

    public static Agent get(Context context) {
        Agent a = instance;
        if (a == null) {
            synchronized (Agent.class) {
                a = instance;
                if (a == null) instance = a = new Agent(context.getApplicationContext());
            }
        }
        return a;
    }

    public final Context context;
    public final File dir;
    public final KeyValueStore state;
    public final SafeModeGuard guard;
    public final SignalQueue queue;
    public final MeasureEngine engine;
    public final LaunchGate gate;
    public final PolicyStore policies;
    public final VendorProfile vendor;
    /** Сеанс «открыто кодом доступа» (ADR-012): только в памяти, закрывается при погасшем экране и после 5 минут без действий. */
    public final UnlockSession unlock = new UnlockSession();
    private final SecretBox box = new KeystoreSecretBox("ry007_agent_secrets");
    private volatile Credentials.Loaded creds;

    private Agent(Context app) {
        this.context = app;
        this.dir = new File(app.getNoBackupFilesDir(), "ry007");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        this.state = new FileKeyValueStore(new File(dir, "state.json"));
        this.guard = new SafeModeGuard(state);
        this.queue = new SignalQueue(new TextFile(new File(dir, "signals.json")));
        this.engine = new MeasureEngine(app.getPackageName());
        this.gate = new LaunchGate(app.getPackageName());
        this.policies = new PolicyStore(new TextFile(new File(dir, "policy_good.json")));
        this.vendor = VendorProfile.forDevice(android.os.Build.MANUFACTURER, android.os.Build.BRAND);
    }

    // --- сборка ----------------------------------------------------------------------------------------------------
    public boolean isDebuggableBuild() {
        return (context.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
    }

    public String versionName() {
        try {
            String v = context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName;
            return v == null ? "0" : v;
        } catch (Exception e) {
            return "0";
        }
    }

    // --- привязка --------------------------------------------------------------------------------------------------
    public Credentials.LoadState credentialState() {
        return loadCreds().state;
    }

    /** Привязка или null (нет привязки или она не читается). */
    public Credentials credentials() {
        return loadCreds().credentials;
    }

    private Credentials.Loaded loadCreds() {
        Credentials.Loaded c = creds;
        if (c == null || c.state != Credentials.LoadState.OK) {   // «OK» кешируем; отсутствие перечитываем (привязка могла появиться)
            c = Credentials.load(new File(dir, "creds.bin"), box);
            creds = c;
        }
        return c;
    }

    public void saveCredentials(Credentials c) throws Exception {
        Credentials.save(new File(dir, "creds.bin"), box, c);
        creds = null;
    }

    public boolean termsAccepted() {
        return state.getLong("terms_version", 0) >= T.TERMS_VERSION;
    }

    public void acceptTerms() {
        state.putLong(Consent.KEY_VERSION, T.TERMS_VERSION);
        state.putLong(Consent.KEY_WALL_MS, System.currentTimeMillis());
    }

    public boolean revoked() {
        return "1".equals(state.get("revoked"));
    }

    /** Родитель отвязал телефон: меры снимаются (план пустой), политика забывается. Защита самого агента остаётся. */
    public void markRevoked() {
        state.put("revoked", "1");
        AccessGuard.clear(state);   // RY007-ASSUMPTION: отвязанного телефона код не запирает (родитель ушёл, взять новый код неоткуда)
        unlock.lock();
        policies.clear();
    }

    // --- время -----------------------------------------------------------------------------------------------------
    public static String bootId(Context c) {
        try {
            return String.valueOf(Settings.Global.getInt(c.getContentResolver(), Settings.Global.BOOT_COUNT));
        } catch (Settings.SettingNotFoundException e) {
            return "";
        }
    }

    public ServerClock serverClock() {
        return new ServerClock(state.getLong("clock_server_ms", 0), state.getLong("clock_elapsed_ms", 0),
                state.getLong("clock_wall_ms", 0), state.get("clock_boot"));
    }

    /** Якорь времени: серверное время из подписанной политики и монотонные часы телефона в этот же момент. */
    public void anchorClock(long serverMs) {
        state.putLong("clock_elapsed_ms", SystemClock.elapsedRealtime());
        state.putLong("clock_wall_ms", System.currentTimeMillis());
        state.put("clock_boot", bootId(context));
        state.putLong("clock_server_ms", serverMs);
    }

    /** Серверное «сейчас», мс; 0, если ещё не было ни одной проверенной политики. */
    public long serverNow() {
        return serverClock().now(SystemClock.elapsedRealtime(), System.currentTimeMillis(), bootId(context));
    }

    /** Время для событий: серверное, если оно известно, иначе часы телефона (сервер сам ставит порядок и «сейчас»). */
    public long eventTime() {
        long s = serverNow();
        return s > 0 ? s : System.currentTimeMillis();
    }

    // --- код доступа (ADR-012) --------------------------------------------------------------------------------------
    /** Монотонные часы для сеанса «открыто кодом». */
    public long monoNow() {
        return SystemClock.elapsedRealtime();
    }

    /**
     * Время для паузы после неверных вводов: серверное «сейчас» (переживает перезагрузку), пока его нет, монотонные часы.
     * RY007-ASSUMPTION: кода без проверенной политики не бывает, значит якорь есть; запасной вариант нужен только для полноты.
     */
    public long accessNow() {
        long s = serverNow();
        return s > 0 ? s : SystemClock.elapsedRealtime();
    }

    /** Нужен ли код прямо сейчас: код задан, а сеанс не открыт. */
    public boolean accessLocked() {
        return AccessGuard.required(state) && !unlock.isOpen(monoNow());
    }

    // --- план ------------------------------------------------------------------------------------------------------
    /** Что должно действовать сейчас: последняя рабочая политика + серверное время. Отвязанный телефон — пустой план. */
    public EnforcementPlan currentPlan() {
        if (revoked()) return EnforcementPlan.empty();
        PolicyEnvelope p = policies.good();
        if (p == null) return EnforcementPlan.empty();
        long now = serverNow();
        return engine.plan(p.measures, now > 0 ? now : p.serverTimeMs);
    }

    public List<Measure> activeMeasures() {
        PolicyEnvelope p = policies.good();
        if (p == null || revoked()) return Collections.emptyList();
        long now = serverNow();
        long at = now > 0 ? now : p.serverTimeMs;
        List<Measure> r = new ArrayList<>();
        for (Measure m : p.measures) if (m.activeAt(at)) r.add(m);
        return r;
    }

    // --- события -----------------------------------------------------------------------------------------------------
    public void tamper(String kind, String detail) {
        try {
            queue.enqueue(SignalEvents.tamper(eventTime(), kind, detail));
        } catch (RuntimeException e) {
            AgentLog.e("tamper enqueue failed", e);
        }
    }

    /** Событие работы агента (петля обратной связи). */
    public void event(String name, String reason, int count) {
        try {
            queue.enqueue(SignalEvents.agentEvent(eventTime(), name, reason, count));
        } catch (RuntimeException e) {
            AgentLog.e("event enqueue failed", e);
        }
    }

    /** То же, но не чаще раза в {@code everyMs} для одной пары имя+причина (чтобы вечный сбой не забил очередь). */
    public void eventThrottled(String name, String reason, long everyMs) {
        String key = "evt_" + name + "_" + reason;
        long now = System.currentTimeMillis();
        long last = state.getLong(key, 0);
        if (last > 0 && now - last < everyMs && now >= last) return;
        state.putLong(key, now);
        event(name, reason, 1);
    }

    public void bump(String counter, long by) {
        state.putLong(counter, state.getLong(counter, 0) + by);
    }

}
