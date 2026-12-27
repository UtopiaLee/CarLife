package com.bydsong.carlife.usb;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.util.Log;

import com.bydsong.carlife.net.NetworkHelper;
import com.bydsong.carlife.protocol.CarLifeProtocol;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 兼容 Android 4.2.2 (API 17) 的 USB AOA (Android Open Accessory) 管理器
 * 负责：
 *  1. 监听手机 USB 插入 -> 自动发送 Baidu CarLife AOA 握手指令，让小米 14 Pro 自动弹出 CarWith
 *  2. 手机切换为 AOA 配件模式 (VID 0x18D1) 后，建立 Bulk IN/OUT 传输
 *  3. 在本机 127.0.0.1 开启 6 个 CarLife 端口的本地透传桥，让 CarLifeClient 零改动直连 127.0.0.1
 */
public class UsbAoaManager {
    private static final String TAG = "BYDCarLifeUSB";
    private static final String ACTION_USB_PERMISSION = "com.bydsong.carlife.USB_PERMISSION";

    // Google AOA VID & PIDs
    private static final int AOA_VID = 0x18D1;
    private static final int AOA_PID_ACCESSORY = 0x2D00;
    private static final int AOA_PID_ACCESSORY_ADB = 0x2D01;
    private static final int AOA_PID_AUDIO_ACCESSORY = 0x2D04;
    private static final int AOA_PID_AUDIO_ACCESSORY_ADB = 0x2D05;

    // AOA Control Requests
    private static final int AOA_GET_PROTOCOL = 51;
    private static final int AOA_SEND_STRING = 52;
    private static final int AOA_START_ACCESSORY = 53;

    // CarLife AOA 多路复用通道 ID 映射
    private static final int CH_CMD = 1;
    private static final int CH_VIDEO = 2;
    private static final int CH_MEDIA = 3;
    private static final int CH_TTS = 4;
    private static final int CH_VR = 5;
    private static final int CH_TOUCH = 6;

    public interface Listener {
        void onUsbLog(String msg);
        void onUsbAoaReady(String localHost);
        void onUsbDisconnected();
    }

    private final Context context;
    private final UsbManager usbManager;
    private final Listener listener;
    private final UsbAdbBridge adbBridge;

    private volatile boolean running = false;
    private UsbDeviceConnection usbConnection;
    private UsbInterface usbInterface;
    private UsbEndpoint epIn;
    private UsbEndpoint epOut;
    private final Object usbWriteLock = new Object();

    private final Map<Integer, ServerSocket> bridgeServers = new ConcurrentHashMap<Integer, ServerSocket>();
    private final Map<Integer, OutputStream> channelClients = new ConcurrentHashMap<Integer, OutputStream>();

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            String action = intent.getAction();
            if (ACTION_USB_PERMISSION.equals(action)) {
                UsbDevice device = (UsbDevice) intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                if (granted && device != null) {
                    log("已获得 USB 权限: " + formatDevice(device));
                    handleAuthorizedDevice(device);
                } else {
                    log("USB 权限被拒绝");
                }
            } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
                UsbDevice device = (UsbDevice) intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (device != null) {
                    log("检测到 USB 设备插入: " + formatDevice(device));
                    probeDevice(device);
                }
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                UsbDevice device = (UsbDevice) intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (device != null && (isAoaDevice(device) || UsbAdbBridge.findAdbInterface(device) != null)) {
                    log("USB 手机已拔出");
                    stopBridge();
                    adbBridge.stop();
                    if (listener != null) {
                        listener.onUsbDisconnected();
                    }
                }
            }
        }
    };

    public UsbAoaManager(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.usbManager = (UsbManager) this.context.getSystemService(Context.USB_SERVICE);
        this.adbBridge = new UsbAdbBridge(this.context, new UsbAdbBridge.Listener() {
            @Override
            public void onAdbLog(String msg) {
                log(msg);
            }

            @Override
            public void onAdbBridgeReady(String localHost) {
                if (UsbAoaManager.this.listener != null) {
                    UsbAoaManager.this.listener.onUsbAoaReady(localHost);
                }
            }

            @Override
            public void onAdbNeedAoaWakeup(final UsbDevice device) {
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        adbBridge.stop();
                        try { Thread.sleep(200); } catch (InterruptedException ignored) {}
                        if (device != null && !isAoaDevice(device)) {
                            switchToAoaMode(device);
                        }
                    }
                }, "CarLife-AOA-Wake").start();
            }

            @Override
            public void onAdbDisconnected() {
                if (UsbAoaManager.this.listener != null) {
                    UsbAoaManager.this.listener.onUsbDisconnected();
                }
            }
        });
        this.listener = listener;
    }

    public void register() {
        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_USB_PERMISSION);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        context.registerReceiver(usbReceiver, filter);
    }

    public void unregister() {
        try {
            context.unregisterReceiver(usbReceiver);
        } catch (Throwable ignored) {
        }
        adbBridge.stop();
        stopBridge();
    }

    /**
     * 扫描当前所有已插入车机 USB 口的设备
     */
    public void scanConnectedDevices() {
        // 优先检测是否已有 USB 共享网络 (RNDIS) 网卡就绪
        final String rndisGw = NetworkHelper.getUsbTetherGatewayIp();
        if (rndisGw != null && NetworkHelper.isCarLifePortOpen(rndisGw, 350)) {
            log("检测到 USB 共享网络 (RNDIS) 已就绪: " + rndisGw + "，直接走有线 TCP 投屏！");
            if (listener != null) {
                listener.onUsbAoaReady(rndisGw);
            }
            return;
        }

        if (usbManager == null) {
            if (rndisGw != null) {
                log("USB 共享网络已连上手机 (" + rndisGw + ")，请在手机上打开 CarWith...");
                if (listener != null) listener.onUsbAoaReady(rndisGw);
            } else {
                log("当前设备不支持 USB Host");
            }
            return;
        }
        HashMap<String, UsbDevice> list = usbManager.getDeviceList();
        if (list == null || list.isEmpty()) {
            if (rndisGw != null) {
                log("检测到 USB 共享网络 (" + rndisGw + ")，发起有线 TCP 连接...");
                if (listener != null) listener.onUsbAoaReady(rndisGw);
                return;
            }
            log("未检测到 USB 手机（请确认插在车机数据口并使用数据线）");
            return;
        }
        log("扫描到 " + list.size() + " 个 USB 设备");
        // 优先查找已处于 AOA 模式的设备
        for (UsbDevice dev : list.values()) {
            if (isAoaDevice(dev)) {
                probeDevice(dev);
                return;
            }
        }
        // 其次查找普通安卓手机设备（RNDIS+ADB 复合设备 / 普通 ADB 设备）
        for (UsbDevice dev : list.values()) {
            if (!isHubOrHid(dev)) {
                probeDevice(dev);
                return;
            }
        }
        log("未找到可用的手机 USB 设备");
    }

    public void probeDevice(UsbDevice device) {
        if (usbManager == null || device == null) return;
        // 如果 RNDIS 网卡已经就绪且 7240 已通，无需再申请 USB 权限抢占设备，直接走有线 TCP
        String rndisGw = NetworkHelper.getUsbTetherGatewayIp();
        if (rndisGw != null && NetworkHelper.isCarLifePortOpen(rndisGw, 300)) {
            log("USB 共享网络 (RNDIS) 与 CarWith 均已就绪: " + rndisGw + "，免占 USB 直接投屏！");
            if (listener != null) {
                listener.onUsbAoaReady(rndisGw);
            }
            return;
        }
        if (usbManager.hasPermission(device)) {
            handleAuthorizedDevice(device);
        } else {
            log("正在请求 USB 访问权限: " + formatDevice(device));
            PendingIntent pi = PendingIntent.getBroadcast(
                    context, 0, new Intent(ACTION_USB_PERMISSION), 0);
            usbManager.requestPermission(device, pi);
        }
    }

    private void handleAuthorizedDevice(final UsbDevice device) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                // ===== 方案 1：优先检测 USB 网络共享 (RNDIS) + ADB 轻量唤醒 =====
                String rndisGw = NetworkHelper.getUsbTetherGatewayIp();
                if (rndisGw != null) {
                    if (NetworkHelper.isCarLifePortOpen(rndisGw, 350)) {
                        log("USB 共享网络 (RNDIS) 已就绪: " + rndisGw + "，直接走有线 TCP 投屏！");
                        if (listener != null) listener.onUsbAoaReady(rndisGw);
                        return;
                    }
                    // RNDIS 网口已通，但手机 CarWith 7240 尚未启动 -> 若有 ADB 接口则轻量唤醒并立刻释放 ADB
                    if (UsbAdbBridge.findAdbInterface(device) != null) {
                        stopBridge();
                        boolean woke = adbBridge.wakeCarLifeAndRelease(usbManager, device, rndisGw);
                        if (woke || NetworkHelper.isCarLifePortOpen(rndisGw, 500)) {
                            log("ADB 轻量唤醒完成并已释放 USB，切换 RNDIS 有线 TCP (" + rndisGw + ") 投屏！");
                            if (listener != null) listener.onUsbAoaReady(rndisGw);
                            return;
                        }
                        log("ADB 唤醒未检测到 7240，仍保留 RNDIS 网关 (" + rndisGw + ") 等待手机打开 CarWith...");
                        if (listener != null) listener.onUsbAoaReady(rndisGw);
                        return;
                    } else {
                        log("USB 共享网络已就绪 (" + rndisGw + ")，无 ADB 接口，直接连接 RNDIS 网关...");
                        if (listener != null) listener.onUsbAoaReady(rndisGw);
                        return;
                    }
                }

                // ===== 兜底方案：无 RNDIS 网卡时走原有 USB ADB / AOA 流程 =====
                if (isAoaDevice(device)) {
                    if (UsbAdbBridge.findAdbInterface(device) != null) {
                        log("小米手机已进入 CarLife AOA+ADB 配件模式，启动高速 USB ADB 6 通道...");
                        stopBridge();
                        adbBridge.start(usbManager, device);
                    } else {
                        openAoaSession(device);
                    }
                } else if (UsbAdbBridge.findAdbInterface(device) != null) {
                    log("检测到普通模式手机 (ADB 可用)，启动纯 USB ADB 隧道并检测 CarWith...");
                    stopBridge();
                    adbBridge.start(usbManager, device);
                } else {
                    switchToAoaMode(device);
                }
            }
        }, "CarLife-USB-Init").start();
    }

    /**
     * 向普通模式手机发送 Baidu CarLife AOA 切换指令，触发小米 CarWith 自动弹出
     */
    private boolean switchToAoaMode(UsbDevice device) {
        UsbDeviceConnection conn = usbManager.openDevice(device);
        if (conn == null) {
            log("打开 USB 设备失败: " + formatDevice(device));
            return false;
        }
        try {
            byte[] buf = new byte[2];
            int ret = conn.controlTransfer(0xC0, AOA_GET_PROTOCOL, 0, 0, buf, 2, 1000);
            if (ret < 2) {
                log("设备不支持 AOA 协议 (ret=" + ret + "): " + formatDevice(device));
                return false;
            }
            int aoaVersion = (buf[0] & 0xFF) | ((buf[1] & 0xFF) << 8);
            log("检测到手机支持 AOA v" + aoaVersion + "，正在发送 Baidu CarLife AOA 唤起指令...");

            sendAoaString(conn, 0, "Baidu");
            sendAoaString(conn, 1, "CarLife");
            sendAoaString(conn, 2, "Baidu CarLife");
            sendAoaString(conn, 3, "1.0.0");
            sendAoaString(conn, 4, "http://carlife.baidu.com/");
            sendAoaString(conn, 5, "0000000012345678");

            int startRet = conn.controlTransfer(0x40, AOA_START_ACCESSORY, 0, 0, null, 0, 1000);
            if (startRet >= 0) {
                log("已发送 AOA 唤起指令，等待小米手机重枚举进入 CarWith 配件模式...");
                return true;
            } else {
                log("发送 AOA 唤起指令失败 (ret=" + startRet + ")");
                return false;
            }
        } finally {
            conn.close();
        }
    }

    private void sendAoaString(UsbDeviceConnection conn, int index, String str) {
        byte[] raw = (str + "\0").getBytes();
        conn.controlTransfer(0x40, AOA_SEND_STRING, 0, index, raw, raw.length, 1000);
    }

    /**
     * 打开已进入 AOA 模式的手机 Bulk 通道，并启动 127.0.0.1 本地 TCP 桥接
     */
    private void openAoaSession(UsbDevice device) {
        stopBridge();
        UsbDeviceConnection conn = usbManager.openDevice(device);
        if (conn == null) {
            log("打开 AOA 设备失败");
            return;
        }
        UsbInterface intf = device.getInterface(0);
        if (intf == null || !conn.claimInterface(intf, true)) {
            log("占用 AOA USB 接口失败");
            conn.close();
            return;
        }

        UsbEndpoint inEp = null;
        UsbEndpoint outEp = null;
        for (int i = 0; i < intf.getEndpointCount(); i++) {
            UsbEndpoint ep = intf.getEndpoint(i);
            if (ep.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.getDirection() == UsbConstants.USB_DIR_IN) {
                    inEp = ep;
                } else {
                    outEp = ep;
                }
            }
        }
        if (inEp == null || outEp == null) {
            log("未找到 AOA Bulk IN/OUT 端点");
            conn.releaseInterface(intf);
            conn.close();
            return;
        }

        this.usbConnection = conn;
        this.usbInterface = intf;
        this.epIn = inEp;
        this.epOut = outEp;
        this.running = true;

        log("USB AOA 通道就绪，正在启动本地桥接服务 (127.0.0.1)...");
        startLocalBridgeServer(CarLifeProtocol.PORT_CMD, CH_CMD);
        startLocalBridgeServer(CarLifeProtocol.PORT_VIDEO, CH_VIDEO);
        startLocalBridgeServer(CarLifeProtocol.PORT_AUDIO_MEDIA, CH_MEDIA);
        startLocalBridgeServer(CarLifeProtocol.PORT_AUDIO_TTS, CH_TTS);
        startLocalBridgeServer(CarLifeProtocol.PORT_AUDIO_VR, CH_VR);
        startLocalBridgeServer(CarLifeProtocol.PORT_TOUCH, CH_TOUCH);
        startUsbReadLoop();

        if (listener != null) {
            listener.onUsbAoaReady("127.0.0.1");
        }
    }

    private void startLocalBridgeServer(final int port, final int channelId) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    ServerSocket server = new ServerSocket(port, 2, InetAddress.getByName("127.0.0.1"));
                    bridgeServers.put(channelId, server);
                    while (running && !server.isClosed()) {
                        Socket client = server.accept();
                        client.setTcpNoDelay(true);
                        channelClients.put(channelId, client.getOutputStream());
                        forwardClientToUsb(client, channelId);
                    }
                } catch (IOException ignored) {
                }
            }
        }, "USB-Bridge-" + port).start();
    }

    private void forwardClientToUsb(final Socket client, final int channelId) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                byte[] buf = new byte[16384];
                try {
                    BufferedInputStream bis = new BufferedInputStream(client.getInputStream());
                    while (running && !client.isClosed()) {
                        int n = bis.read(buf);
                        if (n < 0) break;
                        if (n > 0) {
                            sendAoaMuxFrame(channelId, buf, n);
                        }
                    }
                } catch (IOException ignored) {
                } finally {
                    channelClients.remove(channelId);
                    try {
                        client.close();
                    } catch (IOException ignored) {
                    }
                }
            }
        }, "USB-Tx-" + channelId).start();
    }

    private void sendAoaMuxFrame(int channelId, byte[] data, int len) {
        if (!running || usbConnection == null || epOut == null) return;
        byte[] packet = new byte[8 + len];
        writeIntBE(packet, 0, channelId);
        writeIntBE(packet, 4, len);
        System.arraycopy(data, 0, packet, 8, len);
        synchronized (usbWriteLock) {
            int offset = 0;
            while (offset < packet.length && running) {
                int chunk = Math.min(16384, packet.length - offset);
                byte[] slice;
                if (offset == 0 && chunk == packet.length) {
                    slice = packet;
                } else {
                    slice = new byte[chunk];
                    System.arraycopy(packet, offset, slice, 0, chunk);
                }
                int sent = usbConnection.bulkTransfer(epOut, slice, slice.length, 2000);
                if (sent <= 0) break;
                offset += sent;
            }
        }
    }

    private void startUsbReadLoop() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                byte[] rxBuf = new byte[16384];
                byte[] acc = new byte[256 * 1024];
                int accLen = 0;
                while (running && usbConnection != null && epIn != null) {
                    int n = usbConnection.bulkTransfer(epIn, rxBuf, rxBuf.length, 1000);
                    if (n < 0) {
                        continue;
                    }
                    if (n == 0) continue;

                    if (accLen + n > acc.length) {
                        accLen = 0; // 防溢出重置
                    }
                    System.arraycopy(rxBuf, 0, acc, accLen, n);
                    accLen += n;

                    int pos = 0;
                    while (accLen - pos >= 8) {
                        int ch = readIntBE(acc, pos);
                        int len = readIntBE(acc, pos + 4);
                        if (ch < 1 || ch > 6 || len < 0 || len > 512 * 1024) {
                            // 帧同步失败，丢弃当前缓存重新对齐
                            pos = accLen;
                            break;
                        }
                        if (accLen - pos < 8 + len) {
                            break; // 等待更多字节
                        }
                        OutputStream os = channelClients.get(ch);
                        if (os != null && len > 0) {
                            try {
                                os.write(acc, pos + 8, len);
                                os.flush();
                            } catch (IOException ignored) {
                            }
                        }
                        pos += 8 + len;
                    }
                    if (pos > 0) {
                        int remain = accLen - pos;
                        if (remain > 0) {
                            System.arraycopy(acc, pos, acc, 0, remain);
                        }
                        accLen = remain;
                    }
                }
            }
        }, "USB-AOA-Rx").start();
    }

    public void stopBridge() {
        running = false;
        for (ServerSocket ss : bridgeServers.values()) {
            try {
                ss.close();
            } catch (IOException ignored) {
            }
        }
        bridgeServers.clear();
        channelClients.clear();
        if (usbConnection != null) {
            try {
                if (usbInterface != null) {
                    usbConnection.releaseInterface(usbInterface);
                }
            } catch (Throwable ignored) {
            }
            try {
                usbConnection.close();
            } catch (Throwable ignored) {
            }
            usbConnection = null;
            usbInterface = null;
            epIn = null;
            epOut = null;
        }
    }

    private static boolean isAoaDevice(UsbDevice d) {
        if (d.getVendorId() != AOA_VID) return false;
        int pid = d.getProductId();
        return pid == AOA_PID_ACCESSORY
                || pid == AOA_PID_ACCESSORY_ADB
                || pid == AOA_PID_AUDIO_ACCESSORY
                || pid == AOA_PID_AUDIO_ACCESSORY_ADB;
    }

    private static boolean isHubOrHid(UsbDevice d) {
        int cls = d.getDeviceClass();
        return cls == UsbConstants.USB_CLASS_HUB
                || cls == UsbConstants.USB_CLASS_HID
                || cls == UsbConstants.USB_CLASS_MASS_STORAGE;
    }

    private static String formatDevice(UsbDevice d) {
        return String.format("VID=0x%04X PID=0x%04X", d.getVendorId(), d.getProductId());
    }

    private static void writeIntBE(byte[] b, int off, int v) {
        b[off] = (byte) ((v >>> 24) & 0xFF);
        b[off + 1] = (byte) ((v >>> 16) & 0xFF);
        b[off + 2] = (byte) ((v >>> 8) & 0xFF);
        b[off + 3] = (byte) (v & 0xFF);
    }

    private static int readIntBE(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24)
                | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
    }

    private void log(String msg) {
        Log.d(TAG, msg);
        if (listener != null) {
            listener.onUsbLog("[USB] " + msg);
        }
    }
}
