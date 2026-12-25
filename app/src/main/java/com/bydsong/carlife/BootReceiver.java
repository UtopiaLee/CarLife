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
            Log.d(TAG, "收到开机广播 (" + action + ")，正在自动启动 BYD CarLife");
            launchMain(context, false);
        } else if (ConnectivityManager.CONNECTIVITY_ACTION.equals(action)) {
            try {
                ConnectivityManager cm = (ConnectivityManager)
                        context.getSystemService(Context.CONNECTIVITY_SERVICE);
                NetworkInfo info = cm != null ? cm.getActiveNetworkInfo() : null;
                if (info != null && info.isConnected() && info.getType() == ConnectivityManager.TYPE_WIFI) {
                    Log.d(TAG, "车机 Wi-Fi 已连接，通知 BYD CarLife 自动重连手机热点");
                    launchMain(context, true);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private void launchMain(Context context, boolean fromWifi) {
        try {
            Intent i = new Intent(context, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            if (fromWifi) {
                i.putExtra("from_wifi_connected", true);
            }
            context.startActivity(i);
        } catch (Throwable t) {
            Log.w(TAG, "自动拉起 MainActivity 失败: " + t.getMessage());
        }
    }
}
