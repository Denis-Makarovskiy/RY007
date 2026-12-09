package org.ry007.vpn;

import android.content.Context;
import android.net.ConnectivityManager;
import android.system.OsConstants;

import java.net.InetAddress;
import java.net.InetSocketAddress;

/**
 * Владелец соединения для ядра. {@code ConnectivityManager.getConnectionOwnerUid} (API 29) разрешён активному VPN-приложению;
 * адреса — как их видит tun (источник: адрес приложения в tun, получатель: выбранный приложением). Любая ошибка — -1
 * («неизвестно»): меры приложения тогда не применяются, а в счётчиках растёт uid_unknown.
 * RY007-ASSUMPTION: на HyperOS возвращает UID для TCP и UDP; проверить на живом телефоне (карточка S1E-VPN-DEVICE).
 */
final class UidLookupImpl implements CoreEngine.UidLookup {
    private final ConnectivityManager cm;
    private final Context ctx;

    UidLookupImpl(Context c) {
        ctx = c.getApplicationContext();
        cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
    }

    @Override public int ownerUid(String proto, String srcIp, int srcPort, String dstIp, int dstPort) {
        try {
            int p = "udp".equals(proto) ? OsConstants.IPPROTO_UDP : OsConstants.IPPROTO_TCP;
            int uid = cm.getConnectionOwnerUid(p, new InetSocketAddress(InetAddress.getByName(srcIp), srcPort),
                    new InetSocketAddress(InetAddress.getByName(dstIp), dstPort));
            return uid < 0 ? -1 : uid;
        } catch (Exception e) {   // включая SecurityException (мы не активный VPN)
            return -1;
        }
    }

    @Override public String packagesOf(int uid) {
        String[] pkgs = ctx.getPackageManager().getPackagesForUid(uid);
        return pkgs == null ? "" : String.join(",", pkgs);
    }
}
