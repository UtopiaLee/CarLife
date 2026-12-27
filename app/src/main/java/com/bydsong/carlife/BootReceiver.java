package com.bydsong.carlife;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.util.Log;

/**
 * 车机开机自启 + Wi-Fi 热点连上后自动拉起 BYD CarLife
 * 兼容比亚迪宋 2016 (Android 4.2.2) 通电冷启动、ACC 唤醒及连上手机热点场景
 */
public class BootReceiver extends BroadcastReceiver {
    private static final String TAG = "BYDCarLifeBoot";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                || "android.intent.action.QUICKBOOT_POWERON".equals(action)
                || "com.htc.intent.action.QUICKBOOT_POWERON".equals(action)) {
            Log.d(TAG, "收到开机广播 (" + action + ")，启动 BYD CarLife 后台自动发现服务");
            startWatchdog(context, true);
        } else if (ConnectivityManager.CONNECTIVITY_ACTION.equals(action)) {
            try {
                ConnectivityManager cm = (ConnectivityManager)
                        context.getSystemService(Context.CONNECTIVITY_SERVICE);
                NetworkInfo info = cm != null ? cm.getActiveNetworkInfo() : null;
                if (info != null && info.isConnected()) {
                    Log.d(TAG, "车机网络已连接 (type=" + info.getType() + ")，通知后台服务立即自动发现手机");
                    startWatchdog(context, true);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private void startWatchdog(Context context, boolean checkNow) {
        try {
            Intent svc = new Intent(context, CarLifeWatchdogService.class);
            svc.putExtra("check_now", checkNow);
            context.startService(svc);
        } catch (Throwable t) {
            Log.w(TAG, "启动后台服务失败: " + t.getMessage());
        }
    }
}
