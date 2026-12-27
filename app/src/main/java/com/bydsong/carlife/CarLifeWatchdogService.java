package com.bydsong.carlife;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import com.bydsong.carlife.net.NetworkHelper;

/**
 * 车机常驻守护服务（兼容 Android 4.2.2 API 17）：
 * 1. 开机自启静默驻留后台（前台通知保活，不主动抢占车机屏幕）
 * 2. 监听 Wi-Fi 热点连接 / RNDIS USB 共享网络，每 3 秒静默探测手机 CarWith (TCP 7240)
 *    —— 一旦发现手机 CarWith 就绪，自动拉起 MainActivity 并将目标 IP 传入立即投屏！
 * 3. 监听 USB_DEVICE_ATTACHED，一插上手机数据线立即自动拉起 MainActivity 触发有线连接！
 */
public class CarLifeWatchdogService extends Service {
    private static final String TAG = "BYDCarLifeSvc";
    private static final int NOTIF_ID = 1001;
    private static final long POLL_INTERVAL_MS = 3000L;
    private static final long LAUNCH_COOLDOWN_MS = 8000L;

    public static final String EXTRA_AUTO_CONNECT_IP = "auto_connect_ip";
    public static final String EXTRA_AUTO_CONNECT_SOURCE = "auto_connect_source";
    public static final String EXTRA_AUTO_USB_TRIGGER = "auto_usb_trigger";

    private static volatile boolean projectionActive = false;

    public static void setProjectionActive(boolean active) {
        projectionActive = active;
    }

    public static void ensureStarted(Context context) {
        try {
            Intent svc = new Intent(context.getApplicationContext(), CarLifeWatchdogService.class);
            context.getApplicationContext().startService(svc);
        } catch (Throwable t) {
            Log.w(TAG, "启动 CarLifeWatchdogService 失败: " + t.getMessage());
        }
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private volatile boolean scanning = false;
    private long lastLaunchMs = 0L;

    private final BroadcastReceiver systemReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String action = intent.getAction();
            if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
                UsbDevice dev = (UsbDevice) intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                Log.d(TAG, "守护服务检测到 USB 手机插入，立即拉起 CarLife 自动连接");
                launchMainForUsb(dev);
            } else if (ConnectivityManager.CONNECTIVITY_ACTION.equals(action)) {
                Log.d(TAG, "守护服务检测到网络变化，立即触发一次热点/RNDIS 发现");
                handler.removeCallbacks(pollTask);
                handler.postDelayed(pollTask, 500L);
            }
        }
    };

    private final Runnable pollTask = new Runnable() {
        @Override
        public void run() {
            scheduleNextPoll();
            if (projectionActive || scanning) return;
            if (!isAutoReconnectEnabled()) return;

            // 仅在存在 Wi-Fi / 局域网连接或 USB 共享网卡 (usb0/rndis0) 时执行静默探测，零无效耗电
            final String usbGw = NetworkHelper.getUsbTetherGatewayIp();
            final boolean lanConnected = isWifiOrLanConnected();
            if (usbGw == null && !lanConnected) {
                return;
            }

            scanning = true;
            String lastIp = getSharedPreferences("byd_carlife_prefs", MODE_PRIVATE)
                    .getString("last_ip", "");
            NetworkHelper.discoverCarLifeHost(CarLifeWatchdogService.this, lastIp,
                    new NetworkHelper.DiscoverListener() {
                        @Override
                        public void onFound(String ip, String source) {
                            scanning = false;
                            if (projectionActive) return;
                            Log.d(TAG, "后台自动发现手机 CarWith: " + ip + " (" + source + ")，拉起投屏！");
                            launchMainForIp(ip, source);
                        }

                        @Override
                        public void onNotFound() {
                            scanning = false;
                            // 若检测到 RNDIS 网卡已就绪但手机尚未启动 CarWith，触发 USB 轻量唤醒
                            if (!projectionActive && usbGw != null) {
                                long now = System.currentTimeMillis();
                                if (now - lastLaunchMs >= LAUNCH_COOLDOWN_MS) {
                                    Log.d(TAG, "后台检测到 RNDIS 网卡 (" + usbGw + ")，拉起触发 ADB 轻量唤醒");
                                    launchMainForUsb(null);
                                }
                            }
                        }
                    });
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        startForegroundCompat();

        IntentFilter filter = new IntentFilter();
        filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        filter.addAction(ConnectivityManager.CONNECTIVITY_ACTION);
        registerReceiver(systemReceiver, filter);

        handler.postDelayed(pollTask, 1500L);
        Log.d(TAG, "BYD CarLife 后台自动发现服务已启动");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getBooleanExtra("check_now", false)) {
            handler.removeCallbacks(pollTask);
            handler.postDelayed(pollTask, 400L);
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(pollTask);
        try {
            unregisterReceiver(systemReceiver);
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void scheduleNextPoll() {
        handler.removeCallbacks(pollTask);
        handler.postDelayed(pollTask, POLL_INTERVAL_MS);
    }

    private boolean isAutoReconnectEnabled() {
        SharedPreferences sp = getSharedPreferences("byd_carlife_prefs", MODE_PRIVATE);
        return sp.getBoolean("auto_reconnect", true);
    }

    private boolean isWifiOrLanConnected() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            NetworkInfo info = cm != null ? cm.getActiveNetworkInfo() : null;
            if (info == null || !info.isConnected()) return false;
            int type = info.getType();
            return type == ConnectivityManager.TYPE_WIFI || type == ConnectivityManager.TYPE_ETHERNET;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void launchMainForIp(String ip, String source) {
        long now = System.currentTimeMillis();
        if (now - lastLaunchMs < LAUNCH_COOLDOWN_MS) return;
        lastLaunchMs = now;
        try {
            Intent i = new Intent(this, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            i.putExtra(EXTRA_AUTO_CONNECT_IP, ip);
            i.putExtra(EXTRA_AUTO_CONNECT_SOURCE, source);
            startActivity(i);
        } catch (Throwable t) {
            Log.w(TAG, "自动拉起投屏失败: " + t.getMessage());
        }
    }

    private void launchMainForUsb(UsbDevice dev) {
        long now = System.currentTimeMillis();
        if (now - lastLaunchMs < 3000L) return;
        lastLaunchMs = now;
        try {
            Intent i = new Intent(this, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            i.putExtra(EXTRA_AUTO_USB_TRIGGER, true);
            if (dev != null) {
                i.putExtra(UsbManager.EXTRA_DEVICE, dev);
            }
            startActivity(i);
        } catch (Throwable t) {
            Log.w(TAG, "USB 自动拉起失败: " + t.getMessage());
        }
    }

    @SuppressWarnings("deprecation")
    private void startForegroundCompat() {
        try {
            Intent openIntent = new Intent(this, MainActivity.class);
            openIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent pi = PendingIntent.getActivity(this, 0, openIntent, 0);
            Notification notif = new Notification.Builder(this)
                    .setSmallIcon(R.drawable.ic_launcher)
                    .setContentTitle("BYD CarLife 后台守护中")
                    .setContentText("已开启热点/USB 自动发现与连接")
                    .setContentIntent(pi)
                    .setOngoing(true)
                    .getNotification();
            startForeground(NOTIF_ID, notif);
        } catch (Throwable t) {
            Log.w(TAG, "前台服务通知创建失败: " + t.getMessage());
        }
    }
}
