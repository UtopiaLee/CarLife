package com.bydsong.carlife.net;

import android.content.Context;
import android.net.DhcpInfo;
import android.net.wifi.WifiManager;

/**
 * 网络辅助工具：车机连上小米 14 Pro 热点后，自动读取网关 IP（即小米手机 IP）
 */
public final class NetworkHelper {
    private NetworkHelper() {}

    public static String getHotspotGatewayIp(Context context) {
        try {
            WifiManager wm = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm == null) return "192.168.43.1";
            DhcpInfo dhcp = wm.getDhcpInfo();
            if (dhcp != null && dhcp.gateway != 0) {
                return intToIp(dhcp.gateway);
            }
        } catch (Throwable ignored) {
        }
        // 小米/安卓热点常见默认网关
        return "192.168.43.1";
    }

    private static String intToIp(int ip) {
        return (ip & 0xFF) + "."
                + ((ip >> 8) & 0xFF) + "."
                + ((ip >> 16) & 0xFF) + "."
                + ((ip >> 24) & 0xFF);
    }
}
