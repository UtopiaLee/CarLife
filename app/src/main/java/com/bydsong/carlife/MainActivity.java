package com.bydsong.carlife;

import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.content.Intent;
import android.content.SharedPreferences;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Bundle;
import android.os.Handler;
import android.util.DisplayMetrics;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.bydsong.carlife.net.CarLifeClient;
import com.bydsong.carlife.net.NetworkHelper;
import com.bydsong.carlife.protocol.CarLifeProtocol;
import com.bydsong.carlife.usb.UsbAoaManager;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 比亚迪宋 2016（Android 4.2.2）极简 CarLife 车机端主界面
 * 优化版：全屏无遮挡投屏 + 右上角迷你悬浮设置钮 + 屏幕自适应分辨率 + 自动重连 + 多点触控/滑动节流
 */
public class MainActivity extends Activity implements SurfaceHolder.Callback, CarLifeClient.Listener, UsbAoaManager.Listener {

    private static final String PREF_NAME = "byd_carlife_prefs";
    private static final String KEY_LAST_IP = "last_ip";
    private static final String KEY_RES_INDEX = "res_index";
    private static final String KEY_FPS_INDEX = "fps_index";
    private static final String KEY_AUTO_RECONNECT = "auto_reconnect";
    private static final String KEY_BT_AUDIO = "bt_audio";

    // resIndex == 0 表示自动适配当前车机屏幕分辨率（对齐到 16 像素，防止老款硬件编码器花屏）
    private static final int[][] RESOLUTIONS = new int[][] {
            { 0, 0 },
            { 800, 480 },
            { 1024, 600 },
            { 1280, 720 }
    };
    private static final int[] FPS_OPTIONS = new int[] { 20, 25, 30 };

    private SurfaceView surfaceView;
    private LinearLayout controlOverlay;
    private EditText ipInput;
    private TextView statusText;
    private TextView logText;
    private ScrollView logScroll;
    private Button connectBtn;
    private Button resBtn;
    private Button fpsBtn;
    private Button audioModeBtn;
    private Button autoReconnectBtn;
    private Button floatMenuBtn;

    private CarLifeClient client;
    private UsbAoaManager usbAoaManager;
    private final Handler uiHandler = new Handler();
    private int resIndex = 0; // 默认自适应屏幕分辨率
    private int fpsIndex = 1; // 默认 25fps（兼顾 4.2.2 老车机流畅度与发热）
    private boolean useBluetoothAudio = false; // 默认车机直出（9240/9241 PCM 音频流）
    private boolean autoReconnect = true;
    private boolean userManualDisconnect = false;
    private boolean surfaceReady = false;
    private boolean discovering = false;
    private long lastMoveSendMs = 0L;

    private final StringBuilder logBuffer = new StringBuilder();
    private final SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm:ss", Locale.US);

    private final Runnable reconnectTask = new Runnable() {
        @Override
        public void run() {
            if (autoReconnect && !userManualDisconnect && !client.isRunning() && !isFinishing()) {
                appendLog("自动发现局域网/热点手机并重连...");
                discoverAndConnect(true);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setFlags(
                WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN
        );
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        setContentView(R.layout.activity_main);

        surfaceView = (SurfaceView) findViewById(R.id.video_surface);
        controlOverlay = (LinearLayout) findViewById(R.id.control_overlay);
        ipInput = (EditText) findViewById(R.id.input_ip);
        statusText = (TextView) findViewById(R.id.txt_status);
        logText = (TextView) findViewById(R.id.txt_log);
        logScroll = (ScrollView) findViewById(R.id.log_scroll);
        connectBtn = (Button) findViewById(R.id.btn_connect);
        resBtn = (Button) findViewById(R.id.btn_resolution);
        fpsBtn = (Button) findViewById(R.id.btn_fps);
        audioModeBtn = (Button) findViewById(R.id.btn_audio_mode);
        autoReconnectBtn = (Button) findViewById(R.id.btn_auto_reconnect);
        floatMenuBtn = (Button) findViewById(R.id.btn_float_menu);

        SharedPreferences sp = getSharedPreferences(PREF_NAME, MODE_PRIVATE);
        resIndex = sp.getInt(KEY_RES_INDEX, 2) % RESOLUTIONS.length; // 默认 1024x600 / 标准比例，避免 800x544 导致部分手机编码器异常
        fpsIndex = sp.getInt(KEY_FPS_INDEX, 1) % FPS_OPTIONS.length;
        useBluetoothAudio = sp.getBoolean(KEY_BT_AUDIO, false);
        autoReconnect = sp.getBoolean(KEY_AUTO_RECONNECT, true);

        String defaultIp = NetworkHelper.getHotspotGatewayIp(this);
        String savedIp = sp.getString(KEY_LAST_IP, defaultIp);
        if ("127.0.0.1".equals(savedIp) || savedIp == null || savedIp.trim().length() == 0) {
            savedIp = defaultIp;
        }
        ipInput.setText(savedIp);
        updateOptionButtons();

        client = new CarLifeClient(this);
        usbAoaManager = new UsbAoaManager(this, this);
        usbAoaManager.register();
        surfaceView.getHolder().addCallback(this);
        setupTouchForwarding();
        setupButtons();

        int[] autoRes = getAutoScreenResolution();
        appendLog("BYD CarLife 已启动 (Android " + android.os.Build.VERSION.RELEASE
                + ", 屏幕 " + autoRes[0] + "x" + autoRes[1] + ")");

        // 确保后台自动发现守护服务常驻运行
        CarLifeWatchdogService.ensureStarted(this);

        boolean handledIntent = handleStartupIntent(getIntent());

        // 如果不是由服务指定 IP/USB 拉起，且开启自动重连，启动后 1 秒自动发现并直连
        if (!handledIntent && autoReconnect && savedIp != null && savedIp.trim().length() > 0) {
            uiHandler.postDelayed(reconnectTask, 1000);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (!handleStartupIntent(intent)
                && intent != null && intent.getBooleanExtra("from_wifi_connected", false)) {
            onWifiConnectedRefreshAndConnect();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 从车机桌面切回前台时，若仍在投屏连接中，确保 Surface 重新绑定并请求手机重发关键帧
        if (client != null && client.isRunning() && surfaceReady && surfaceView != null) {
            client.setSurface(surfaceView.getHolder().getSurface());
        }
    }

    private void onWifiConnectedRefreshAndConnect() {
        String gw = NetworkHelper.getHotspotGatewayIp(this);
        if (gw != null && gw.length() > 0 && !"0.0.0.0".equals(gw)) {
            String cur = ipInput.getText().toString().trim();
            if (cur.length() == 0 || "127.0.0.1".equals(cur) || cur.startsWith("192.168.")) {
                ipInput.setText(gw);
            }
        }
        if (autoReconnect && !userManualDisconnect && client != null && !client.isRunning()) {
            appendLog("检测到车机连上 Wi-Fi (" + gw + ")，开始自动发现手机 CarWith...");
            uiHandler.removeCallbacks(reconnectTask);
            uiHandler.postDelayed(reconnectTask, 600);
        }
    }

    /**
     * 局域网/热点自动发现 CarLife 手机 IP（适配任意手机随机热点网段或同一路由器局域网）
     */
    private void discoverAndConnect(final boolean autoConnect) {
        if (discovering) return;
        discovering = true;
        final String curIp = ipInput.getText().toString().trim();
        statusText.setText("正在扫描局域网/热点中的手机...");
        appendLog("正在自动发现 CarWith 手机 (当前热点网关: " + NetworkHelper.getHotspotGatewayIp(this) + ")...");

        NetworkHelper.discoverCarLifeHost(this, curIp, new NetworkHelper.DiscoverListener() {
            @Override
            public void onFound(final String ip, final String source) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        discovering = false;
                        ipInput.setText(ip);
                        appendLog("已自动发现手机 IP: " + ip + " (" + source + ")");
                        if (autoConnect && !userManualDisconnect && !isFinishing() && !client.isRunning()) {
                            startConnect();
                        }
                    }
                });
            }

            @Override
            public void onNotFound() {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        discovering = false;
                        // 若已存在 USB 共享网络 (RNDIS) 网卡但手机 7240 未启动，自动触发一次 ADB 轻量唤醒
                        String usbGw = NetworkHelper.getUsbTetherGatewayIp();
                        if (usbGw != null) {
                            ipInput.setText(usbGw);
                            appendLog("检测到 USB 共享网络 (" + usbGw + ") 但 7240 未就绪，尝试 ADB 轻量唤醒 CarWith...");
                            statusText.setText("USB 网络已通，正在唤醒 CarWith...");
                            if (usbAoaManager != null && !userManualDisconnect && !isFinishing() && !client.isRunning()) {
                                usbAoaManager.scanConnectedDevices();
                                return;
                            }
                        }
                        String gw = NetworkHelper.getHotspotGatewayIp(MainActivity.this);
                        if (gw != null && gw.length() > 0 && !"0.0.0.0".equals(gw)) {
                            ipInput.setText(gw);
                        }
                        appendLog("暂未发现 CarWith 手机（请确认手机已开启热点/USB共享网络并打开 CarWith）");
                        statusText.setText("未发现手机，等待重试...");
                        if (autoReconnect && !userManualDisconnect && !isFinishing() && !client.isRunning()) {
                            uiHandler.removeCallbacks(reconnectTask);
                            uiHandler.postDelayed(reconnectTask, 3000);
                        }
                    }
                });
            }
        });
    }

    private boolean handleStartupIntent(Intent intent) {
        if (intent == null) return false;
        String autoIp = intent.getStringExtra(CarLifeWatchdogService.EXTRA_AUTO_CONNECT_IP);
        if (autoIp != null && autoIp.trim().length() > 0) {
            String src = intent.getStringExtra(CarLifeWatchdogService.EXTRA_AUTO_CONNECT_SOURCE);
            appendLog("后台服务发现手机 IP: " + autoIp + (src != null ? " (" + src + ")" : "") + "，立即自动连接...");
            ipInput.setText(autoIp.trim());
            userManualDisconnect = false;
            if (client != null && !client.isRunning()) {
                uiHandler.removeCallbacks(reconnectTask);
                uiHandler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if (client != null && !client.isRunning()) {
                            startConnect();
                        }
                    }
                }, 300);
            }
            return true;
        }
        if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(intent.getAction())
                || intent.getBooleanExtra(CarLifeWatchdogService.EXTRA_AUTO_USB_TRIGGER, false)) {
            UsbDevice dev = (UsbDevice) intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            userManualDisconnect = false;
            if (dev != null && usbAoaManager != null) {
                appendLog("USB 插入自动触发连接...");
                usbAoaManager.probeDevice(dev);
            } else if (usbAoaManager != null) {
                appendLog("后台服务触发 USB 自动扫描连接...");
                usbAoaManager.scanConnectedDevices();
            }
            return true;
        }
        return false;
    }

    private void setupButtons() {
        connectBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                uiHandler.removeCallbacks(reconnectTask);
                if (client.isRunning()) {
                    userManualDisconnect = true;
                    client.disconnect();
                } else {
                    userManualDisconnect = false;
                    startConnect();
                }
            }
        });

        findViewById(R.id.btn_usb_connect).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                uiHandler.removeCallbacks(reconnectTask);
                userManualDisconnect = false;
                if (usbAoaManager != null) {
                    usbAoaManager.scanConnectedDevices();
                }
            }
        });

        findViewById(R.id.btn_auto_ip).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                uiHandler.removeCallbacks(reconnectTask);
                userManualDisconnect = false;
                discoverAndConnect(true);
            }
        });

        resBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                resIndex = (resIndex + 1) % RESOLUTIONS.length;
                getSharedPreferences(PREF_NAME, MODE_PRIVATE)
                        .edit().putInt(KEY_RES_INDEX, resIndex).commit();
                updateOptionButtons();
            }
        });

        fpsBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                fpsIndex = (fpsIndex + 1) % FPS_OPTIONS.length;
                getSharedPreferences(PREF_NAME, MODE_PRIVATE)
                        .edit().putInt(KEY_FPS_INDEX, fpsIndex).commit();
                updateOptionButtons();
            }
        });

        audioModeBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                useBluetoothAudio = !useBluetoothAudio;
                getSharedPreferences(PREF_NAME, MODE_PRIVATE)
                        .edit().putBoolean(KEY_BT_AUDIO, useBluetoothAudio).commit();
                client.setUseBluetoothAudio(useBluetoothAudio);
                updateOptionButtons();
                appendLog("声音输出切换为: " + (useBluetoothAudio ? "蓝牙音频，正在自动重连..." : "车机直出，正在自动重连..."));
                if (client.isRunning()) {
                    userManualDisconnect = false;
                    startConnect();
                }
            }
        });

        autoReconnectBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                autoReconnect = !autoReconnect;
                getSharedPreferences(PREF_NAME, MODE_PRIVATE)
                        .edit().putBoolean(KEY_AUTO_RECONNECT, autoReconnect).commit();
                if (!autoReconnect) {
                    uiHandler.removeCallbacks(reconnectTask);
                }
                updateOptionButtons();
            }
        });

        findViewById(R.id.btn_hide_panel).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                controlOverlay.setVisibility(View.GONE);
                floatMenuBtn.setVisibility(View.VISIBLE);
            }
        });

        floatMenuBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                controlOverlay.setVisibility(View.VISIBLE);
                floatMenuBtn.setVisibility(View.GONE);
            }
        });

        findViewById(R.id.btn_key_home).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                client.sendHardKey(CarLifeProtocol.KEYCODE_HOME);
            }
        });

        findViewById(R.id.btn_key_voice).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                client.sendHardKey(CarLifeProtocol.KEYCODE_VR_START);
            }
        });

        findViewById(R.id.btn_key_refresh).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (client.isRunning()) {
                    client.requestKeyFrameReset();
                } else {
                    userManualDisconnect = false;
                    startConnect();
                }
            }
        });
    }

    private void setupTouchForwarding() {
        surfaceView.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                if (!client.isRunning()) return false;
                int vw = v.getWidth();
                int vh = v.getHeight();
                if (vw <= 0 || vh <= 0) return false;

                int targetW = client.getNegotiatedWidth();
                int targetH = client.getNegotiatedHeight();
                int x = Math.round(event.getX() * targetW / vw);
                int y = Math.round(event.getY() * targetH / vh);
                x = Math.max(0, Math.min(targetW, x));
                y = Math.max(0, Math.min(targetH, y));

                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        lastMoveSendMs = 0L;
                        client.sendTouch(CarLifeProtocol.TOUCH_ACTION_DOWN, x, y);
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        // 16ms 节流（~60Hz），防止老车机高频 MOVE 事件塞满 TCP 发送队列
                        long now = System.currentTimeMillis();
                        if (now - lastMoveSendMs >= 16) {
                            lastMoveSendMs = now;
                            client.sendTouch(CarLifeProtocol.TOUCH_ACTION_MOVE, x, y);
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        client.sendTouch(CarLifeProtocol.TOUCH_ACTION_UP, x, y);
                        return true;
                    default:
                        return false;
                }
            }
        });
    }

    private int[] getAutoScreenResolution() {
        DisplayMetrics dm = new DisplayMetrics();
        getWindowManager().getDefaultDisplay().getMetrics(dm);
        int w = Math.max(dm.widthPixels, dm.heightPixels);
        int h = Math.min(dm.widthPixels, dm.heightPixels);
        // 限制最大 1280x720，避免老款车机 4.2.2 硬件解码超规格卡顿，并 16 像素对齐
        if (w > 1280) {
            h = h * 1280 / w;
            w = 1280;
        }
        w = (w / 16) * 16;
        h = (h / 16) * 16;
        if (w < 640) w = 800;
        if (h < 360) h = 480;
        return new int[] { w, h };
    }

    private void startConnect() {
        uiHandler.removeCallbacks(reconnectTask);
        String ip = ipInput.getText().toString().trim();
        if (ip.length() == 0) {
            ip = NetworkHelper.getHotspotGatewayIp(this);
            ipInput.setText(ip);
        }
        getSharedPreferences(PREF_NAME, MODE_PRIVATE)
                .edit().putString(KEY_LAST_IP, ip).commit();

        int[] res = (resIndex == 0) ? getAutoScreenResolution() : RESOLUTIONS[resIndex];
        int fps = FPS_OPTIONS[fpsIndex];
        client.setVideoConfig(res[0], res[1], fps);
        client.setUseBluetoothAudio(useBluetoothAudio);
        if (surfaceReady) {
            client.setSurface(surfaceView.getHolder().getSurface());
        }
        client.connect(ip, getBluetoothAddressSafe());
    }

    private String getBluetoothAddressSafe() {
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter != null && adapter.getAddress() != null) {
                return adapter.getAddress();
            }
        } catch (Throwable ignored) {
        }
        return "00:00:00:00:00:00";
    }

    private void updateOptionButtons() {
        if (resIndex == 0) {
            int[] auto = getAutoScreenResolution();
            resBtn.setText("自适应(" + auto[0] + "x" + auto[1] + ")");
        } else {
            int[] res = RESOLUTIONS[resIndex];
            resBtn.setText(res[0] + "x" + res[1]);
        }
        fpsBtn.setText(FPS_OPTIONS[fpsIndex] + "fps");
        audioModeBtn.setText(useBluetoothAudio ? "声音: 蓝牙" : "声音: 车机直出");
        audioModeBtn.setBackgroundColor(useBluetoothAudio ? 0xFF30363D : 0xFF1F6FEB);
        autoReconnectBtn.setText(autoReconnect ? "自动重连: 开" : "自动重连: 关");
        autoReconnectBtn.setBackgroundColor(autoReconnect ? 0xFF1F6FEB : 0xFF30363D);
    }

    private void appendLog(final String msg) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                String line = "[" + timeFmt.format(new Date()) + "] " + msg + "\n";
                logBuffer.append(line);
                if (logBuffer.length() > 6000) {
                    logBuffer.delete(0, logBuffer.length() - 4000);
                }
                logText.setText(logBuffer.toString());
                logScroll.post(new Runnable() {
                    @Override
                    public void run() {
                        logScroll.fullScroll(View.FOCUS_DOWN);
                    }
                });
            }
        });
    }

    @Override
    public void onStateChanged(final boolean connected, final String status) {
        CarLifeWatchdogService.setProjectionActive(connected);
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                statusText.setText(status);
                connectBtn.setText(connected ? "断开连接" : "连接 CarWith");
                connectBtn.setBackgroundColor(connected ? 0xFFDA3633 : 0xFF238636);
                if (connected && status.startsWith("投屏中")) {
                    controlOverlay.setVisibility(View.GONE);
                    floatMenuBtn.setVisibility(View.VISIBLE);
                } else if (!connected) {
                    controlOverlay.setVisibility(View.VISIBLE);
                    floatMenuBtn.setVisibility(View.GONE);
                    if (autoReconnect && !userManualDisconnect && !isFinishing()) {
                        uiHandler.removeCallbacks(reconnectTask);
                        uiHandler.postDelayed(reconnectTask, 3000);
                    }
                }
            }
        });
    }

    @Override
    public void onLog(String message) {
        appendLog(message);
    }

    @Override
    public void onVideoSizeChanged(int width, int height) {
        appendLog("手机协商分辨率: " + width + "x" + height);
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        surfaceReady = true;
        client.setSurface(holder.getSurface());
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        surfaceReady = true;
        client.setSurface(holder.getSurface());
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        client.setSurface(null);
    }

    @Override
    public void onUsbLog(String msg) {
        appendLog(msg);
    }

    @Override
    public void onUsbAoaReady(final String localHost) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                uiHandler.removeCallbacks(reconnectTask);
                ipInput.setText(localHost);
                userManualDisconnect = false;
                if (client != null && client.isRunning()) {
                    return;
                }
                uiHandler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if (client != null && !client.isRunning()) {
                            startConnect();
                        }
                    }
                }, 400);
            }
        });
    }

    @Override
    public void onUsbDisconnected() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (client != null && client.isRunning()) {
                    client.disconnect();
                }
            }
        });
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        CarLifeWatchdogService.setProjectionActive(false);
        uiHandler.removeCallbacks(reconnectTask);
        if (usbAoaManager != null) {
            usbAoaManager.unregister();
        }
        if (client != null) {
            client.disconnect();
        }
    }
}
