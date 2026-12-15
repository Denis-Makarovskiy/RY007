package org.ry007.vpn;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;

import org.ry007.vpn.core.ApplyResult;
import org.ry007.vpn.core.ConfigVault;
import org.ry007.vpn.core.VpnConfigVerifier;

/**
 * Канал управления для агента (единственный собеседник приложения VPN; к серверу управления приложение не обращается).
 * Транзакции (Parcel: строки):
 * 1 applyConfig(responseJson, keyId, publicKey, deviceId) -> код {@link ApplyResult}; сообщения проверяются здесь же
 *   ({@link VpnConfigVerifier}): агенту доверяем только как почтальону, подпись сервера проверяется заново.
 * 2 status() -> JSON состояния (state, reason, core, running, engine, tunnel, config_version, stats).
 * 3 stop() -> "ok": остановить службу (VPN больше не нужен, always-on снят агентом).
 * 4 setCollectDomains("1" | "0") -> "ok" | "bad_args": флаг сбора сети по приложениям (ADR-017 п. 3), его знает агент (политика
 *   {@code device.collect}); хранится здесь, выключение стирает накопленное. Нет вызова — выключено.
 * 5 takeNetUsage() -> JSON-массив итогов закрытых часов (ctl.HourStat) или код сбоя (core_unavailable | stats_failed);
 *   итоги отдаются один раз и стираются. Открытый час не отдаётся.
 * Вызывающий проверяется по UID на каждой транзакции (пакет агента + закреплённый сертификат).
 */
public final class ControlService extends Service {
    static final int TX_APPLY = 1;
    static final int TX_STATUS = 2;
    static final int TX_STOP = 3;
    static final int TX_SET_COLLECT = 4;
    static final int TX_NET_USAGE = 5;

    private final Binder binder = new Binder() {
        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            if (!Vpn.isAgentCaller(ControlService.this, Binder.getCallingUid())) {
                if (reply != null) reply.writeString(ApplyResult.CALLER_REFUSED);
                return true;
            }
            switch (code) {
                case TX_APPLY:
                    reply.writeString(apply(data.readString(), data.readString(), data.readString(), data.readString()));
                    return true;
                case TX_STATUS:
                    reply.writeString(Vpn.statusJson(ControlService.this));
                    return true;
                case TX_STOP:
                    Ry007VpnService.requestStop(ControlService.this);
                    reply.writeString(ApplyResult.OK);
                    return true;
                case TX_SET_COLLECT: {
                    String v = data.readString();
                    if (!"1".equals(v) && !"0".equals(v)) {
                        reply.writeString("bad_args");
                    } else {
                        reply.writeString(Vpn.setCollectDomains(ControlService.this, "1".equals(v)) ? ApplyResult.OK : ApplyResult.STORE_FAILED);
                    }
                    return true;
                }
                case TX_NET_USAGE:
                    reply.writeString(Vpn.takeNetUsage());
                    return true;
                default:
                    return false;
            }
        }
    };

    @Override public IBinder onBind(Intent intent) { return binder; }

    private String apply(String responseJson, String keyId, String publicKey, String deviceId) {
        if (responseJson == null || keyId == null || publicKey == null || deviceId == null) return "bad_args";
        ConfigVault vault = Vpn.vault(this);
        ConfigVault.Stored old = vault.load();
        long lastMs = 0;
        if (old != null) {
            // устройство закрепляется один раз. Ключ подписи агент может сменить по подписанной политике (ADR-009): тогда конфигурация
            // должна проверяться новым ключом ниже; прежний ключ нужен только чтобы прочесть прежнюю конфигурацию (серверное время).
            // RY007-ASSUMPTION: смену ключа несёт агент (проверенный по UID и сертификату), а не сама конфигурация.
            if (!old.deviceId.equals(deviceId)) return ApplyResult.PIN_MISMATCH;
            VpnConfigVerifier.Result prev = VpnConfigVerifier.verify(old.responseJson, old.publicKey, old.keyId, old.deviceId, 0);
            if (prev.ok()) lastMs = prev.config.serverTimeMs;
        }
        VpnConfigVerifier.Result r = VpnConfigVerifier.verify(responseJson, publicKey, keyId, deviceId, lastMs);
        if (!r.ok()) return r.reason();
        try {
            vault.save(keyId, publicKey, deviceId, responseJson);
        } catch (Exception e) {
            return ApplyResult.STORE_FAILED;
        }
        Ry007VpnService.refresh(this);
        return ApplyResult.OK;
    }
}
