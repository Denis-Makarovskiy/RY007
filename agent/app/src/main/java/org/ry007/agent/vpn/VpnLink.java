package org.ry007.agent.vpn;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.content.pm.Signature;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;

import org.ry007.agent.AgentLog;
import org.ry007.agent.BuildConfig;
import org.ry007.agent.core.VpnApp;
import org.ry007.agent.core.VpnStatus;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Клиент канала управления приложения VPN {@code org.ry007.vpn} (ADR-008 п. 5): Binder, три транзакции
 * ({@link VpnApp#TX_APPLY}, {@link VpnApp#TX_STATUS}, {@link VpnApp#TX_STOP}). Перед каждой связью проверяется, что пакет
 * действительно наш: имя, отпечаток сертификата подписи из сборки (свойство Gradle {@code ry007.agent.vpnCertSha256}) и что
 * компонент принадлежит этому пакету. Конфигурация содержит секрет клиента, поэтому недоверенному пакету она не передаётся.
 * Вызовы блокирующие: из главного потока они отказывают сразу (причина {@code main_thread}).
 */
public final class VpnLink {
    private static final long BIND_TIMEOUT_S = 8;

    private VpnLink() {}

    /** Что известно о пакете VPN на телефоне. */
    public static final class Peer {
        public final boolean installed;
        public final boolean trusted;

        Peer(boolean installed, boolean trusted) {
            this.installed = installed;
            this.trusted = trusted;
        }
    }

    /** Результат вызова: значение или короткий код сбоя [a-z0-9_]. */
    public static final class Result {
        public final String value;
        public final String failure;

        Result(String value, String failure) {
            this.value = value;
            this.failure = failure;
        }

        public boolean ok() { return failure == null; }
    }

    /** Установлен ли пакет VPN и наш ли он. Дёшево, из любого потока. */
    public static Peer inspect(Context c) {
        PackageManager pm = c.getPackageManager();
        try {
            PackageInfo pi = pm.getPackageInfo(VpnApp.PACKAGE, PackageManager.GET_SIGNING_CERTIFICATES);
            List<String> certs = new ArrayList<>();
            if (pi.signingInfo != null) {
                for (Signature s : pi.signingInfo.getApkContentsSigners()) certs.add(sha256(s.toByteArray()));
            }
            boolean same = pm.checkSignatures(VpnApp.PACKAGE, c.getPackageName()) == PackageManager.SIGNATURE_MATCH;
            boolean trusted = VpnApp.trusted(VpnApp.PACKAGE, certs, VpnApp.parsePins(BuildConfig.VPN_CERT_SHA256), same);
            if (trusted) {   // компонент канала принадлежит этому же пакету и открыт для привязки
                ServiceInfo si = pm.getServiceInfo(new ComponentName(VpnApp.PACKAGE, VpnApp.CONTROL_SERVICE), 0);
                trusted = si.exported && VpnApp.PACKAGE.equals(si.packageName);
            }
            return new Peer(true, trusted);
        } catch (PackageManager.NameNotFoundException e) {
            return new Peer(false, false);
        } catch (Exception e) {
            AgentLog.e("inspect vpn app", e);
            return new Peer(true, false);
        }
    }

    /** applyConfig(ответ сервера, key_id, публичный ключ, device_id) -> код результата приложения VPN ("ok" и др.). Ответ не разбирается. */
    public static Result applyConfig(Context c, String responseJson, String keyId, String publicKey, String deviceId) {
        return transact(c, VpnApp.TX_APPLY, responseJson, keyId, publicKey, deviceId);
    }

    public static VpnStatus status(Context c, String[] rawOut) {
        Result r = transact(c, VpnApp.TX_STATUS);
        if (!r.ok()) return VpnStatus.unknown();
        if (rawOut != null && rawOut.length > 0) rawOut[0] = r.value;
        return VpnStatus.parse(r.value);
    }

    /** Остановить службу VPN (когда VPN больше не нужен). */
    public static Result stop(Context c) {
        return transact(c, VpnApp.TX_STOP);
    }

    /** Передать приложению VPN флаг сбора сети по приложениям (политика device.collect.domains); "ok" в value. */
    public static Result setCollectDomains(Context c, boolean on) {
        return transact(c, VpnApp.TX_SET_COLLECT, on ? "1" : "0");
    }

    /** Забрать итоги сети за закрытые часы (JSON-массив) или код сбоя в value ({@code core_unavailable}, {@code stats_failed}). Итоги стираются у приложения. */
    public static Result takeNetUsage(Context c) {
        return transact(c, VpnApp.TX_NET_USAGE);
    }

    private static Result transact(Context c, int code, String... args) {
        if (Looper.myLooper() == Looper.getMainLooper()) return new Result(null, "main_thread");
        Peer peer = inspect(c);
        if (!peer.installed) return new Result(null, "not_installed");
        if (!peer.trusted) return new Result(null, "untrusted");
        final IBinder[] box = new IBinder[1];
        final CountDownLatch up = new CountDownLatch(1);
        ServiceConnection conn = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder service) {
                if (VpnApp.PACKAGE.equals(name.getPackageName())) {
                    box[0] = service;
                    up.countDown();
                }
            }

            @Override public void onServiceDisconnected(ComponentName name) {}
        };
        Intent i = new Intent().setComponent(new ComponentName(VpnApp.PACKAGE, VpnApp.CONTROL_SERVICE));
        boolean bound = false;
        try {
            bound = c.bindService(i, conn, Context.BIND_AUTO_CREATE);
            if (!bound) return new Result(null, "bind_failed");
            if (!up.await(BIND_TIMEOUT_S, TimeUnit.SECONDS) || box[0] == null) return new Result(null, "bind_timeout");
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                for (String a : args) data.writeString(a);
                if (!box[0].transact(code, data, reply, 0)) return new Result(null, "transact_refused");
                String v = reply.readString();
                return v == null ? new Result(null, "empty_reply") : new Result(v, null);
            } finally {
                data.recycle();
                reply.recycle();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result(null, "interrupted");
        } catch (Exception e) {   // RemoteException, SecurityException, DeadObjectException
            AgentLog.e("vpn link", e);
            return new Result(null, "transact_failed");
        } finally {
            if (bound) {
                try {
                    c.unbindService(conn);
                } catch (RuntimeException ignore) { /* уже отвязан */ }
            }
        }
    }

    private static String sha256(byte[] b) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (byte x : MessageDigest.getInstance("SHA-256").digest(b)) sb.append(String.format("%02x", x));
        return sb.toString();
    }
}
