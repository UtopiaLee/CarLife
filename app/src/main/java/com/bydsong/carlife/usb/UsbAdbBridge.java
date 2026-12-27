package com.bydsong.carlife.usb;

import android.content.Context;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.util.Base64;
import android.util.Log;

import com.bydsong.carlife.protocol.CarLifeProtocol;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import javax.crypto.Cipher;

/**
 * 纯 Java 实现的 USB ADB Host 隧道管理器（兼容 Android 4.2.2 API 17）
 * 专门用于小米 CarWith / 百度 CarLife 的 USB 有线模式：
 *   1. 检测手机的 ADB USB 接口 (Class=0xFF, SubClass=0x42, Protocol=0x01)
 *   2. 完成 ADB CNXN + RSA AUTH 握手（首次连接时小米手机会弹出「允许 USB 调试」授权框，勾选一律允许即可）
 *   3. 自动在手机端拉起小米 CarWith CarLife 服务，打开 7240/8240/9240/9241/9242/9340 端口
 *   4. 在车机本机 127.0.0.1 开启 6 个本地 TCP 端口，直接通过 ADB `tcp:<port>` 流透传到手机 CarWith
 */
public class UsbAdbBridge {
    private static final String TAG = "BYDCarLifeADB";

    private static final int A_CNXN = 0x4e584e43; // CNXN
    private static final int A_AUTH = 0x48545541; // AUTH
    private static final int A_OPEN = 0x4e45504f; // OPEN
    private static final int A_OKAY = 0x59414b4f; // OKAY
    private static final int A_CLSE = 0x45534c43; // CLSE
    private static final int A_WRTE = 0x45545257; // WRTE

    private static final int ADB_VERSION = 0x01000000;
    private static final int MAX_PAYLOAD = 4096;

    private static final int AUTH_TOKEN = 1;
    private static final int AUTH_SIGNATURE = 2;
    private static final int AUTH_RSAPUBLICKEY = 3;

    // SHA-1 DigestInfo ASN.1 prefix for PKCS#1 v1.5 signing of raw 20-byte ADB token
    private static final byte[] SHA1_ASN1_PREFIX = new byte[] {
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14
    };

    public interface Listener {
        void onAdbLog(String msg);
        void onAdbBridgeReady(String localHost);
        void onAdbNeedAoaWakeup(UsbDevice device);
        void onAdbDisconnected();
    }

    private final Context context;
    private final Listener listener;

    private volatile boolean running = false;
    private volatile boolean cnxnReady = false;
    private volatile boolean authReceived = false;
    private volatile int remoteMaxData = MAX_PAYLOAD;

    private UsbDeviceConnection usbConn;
    private UsbInterface usbIntf;
    private UsbEndpoint epIn;
    private UsbEndpoint epOut;
    private final Object usbTxLock = new Object();

    private final AtomicInteger nextLocalId = new AtomicInteger(1);
    private final Map<Integer, AdbStream> streams = new ConcurrentHashMap<Integer, AdbStream>();
    private final Map<Integer, ServerSocket> forwardServers = new ConcurrentHashMap<Integer, ServerSocket>();

    private KeyPair rsaKeyPair;
    private boolean sentSignature = false;

    private static class AdbStream {
        final int localId;
        volatile int remoteId = 0;
        volatile boolean open = false;
        volatile boolean closed = false;
        final Object stateLock = new Object();
        final Object writeReadyLock = new Object();
        volatile boolean writeReady = true;
        final Socket tcpSocket;
        final OutputStream tcpOut;
        final StringBuilder shellBuf;

        AdbStream(int localId, Socket tcpSocket, OutputStream tcpOut, boolean collectShell) {
            this.localId = localId;
            this.tcpSocket = tcpSocket;
            this.tcpOut = tcpOut;
            this.shellBuf = collectShell ? new StringBuilder() : null;
        }
    }

    public UsbAdbBridge(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    public static UsbInterface findAdbInterface(UsbDevice device) {
        if (device == null) return null;
        for (int i = 0; i < device.getInterfaceCount(); i++) {
            UsbInterface intf = device.getInterface(i);
            if (intf.getInterfaceClass() == 0xFF
                    && intf.getInterfaceSubclass() == 0x42
                    && intf.getInterfaceProtocol() == 0x01) {
                return intf;
            }
        }
        return null;
    }

    public boolean isRunning() {
        return running;
    }

    public void start(final UsbManager usbManager, final UsbDevice device) {
        stop();
        new Thread(new Runnable() {
            @Override
            public void run() {
                runSession(usbManager, device);
            }
        }, "CarLife-USB-ADB").start();
    }

    /**
     * 轻量唤醒模式（专用于 RNDIS USB 共享网络）：
     * 仅短暂占用 ADB 接口 -> 完成 CNXN/AUTH 握手 -> 执行 am start 拉起手机端 CarWith/CarLife
     * -> 等待手机 7240 监听就绪 -> 立即释放 ADB 接口，不建立 127.0.0.1 隧道。
     * 后续全部音视频与触控流量 100% 走 RNDIS 有线 TCP/IP。
     */
    public boolean wakeCarLifeAndRelease(UsbManager usbManager, UsbDevice device, String rndisGatewayIp) {
        stop();
        UsbInterface intf = findAdbInterface(device);
        if (intf == null) {
            log("RNDIS 轻量唤醒：未找到 ADB 接口");
            return false;
        }
        UsbDeviceConnection conn = usbManager.openDevice(device);
        if (conn == null) {
            log("RNDIS 轻量唤醒：打开 USB 设备失败");
            return false;
        }
        if (!conn.claimInterface(intf, true)) {
            log("RNDIS 轻量唤醒：占用 ADB 接口失败");
            conn.close();
            return false;
        }
        UsbEndpoint inEp = null;
        UsbEndpoint outEp = null;
        for (int i = 0; i < intf.getEndpointCount(); i++) {
            UsbEndpoint ep = intf.getEndpoint(i);
            if (ep.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.getDirection() == UsbConstants.USB_DIR_IN) inEp = ep;
                else outEp = ep;
            }
        }
        if (inEp == null || outEp == null) {
            conn.releaseInterface(intf);
            conn.close();
            return false;
        }
        try {
            rsaKeyPair = loadOrCreateKeyPair();
        } catch (Throwable t) {
            conn.releaseInterface(intf);
            conn.close();
            return false;
        }

        this.usbConn = conn;
        this.usbIntf = intf;
        this.epIn = inEp;
        this.epOut = outEp;
        this.running = true;
        this.cnxnReady = false;
        this.authReceived = false;
        this.sentSignature = false;

        try {
            log("RNDIS 已就绪但 7240 未启动，使用 ADB 轻量唤醒手机 CarWith...");
            startUsbReader();
            byte[] banner = "host::\0".getBytes("UTF-8");
            sendAdbPacket(A_CNXN, ADB_VERSION, 4096, banner);

            long deadline = System.currentTimeMillis() + 12000L;
            long lastRetry = System.currentTimeMillis();
            while (running && !cnxnReady && System.currentTimeMillis() < deadline) {
                try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                if (!authReceived && !cnxnReady && System.currentTimeMillis() - lastRetry >= 2000L) {
                    lastRetry = System.currentTimeMillis();
                    try {
                        sendAdbPacket(A_CNXN, ADB_VERSION, MAX_PAYLOAD, banner);
                    } catch (Exception ignored) {}
                }
            }
            if (!running || !cnxnReady) {
                log("RNDIS ADB 唤醒握手超时（请在手机上允许 USB 调试）");
                return false;
            }

            launchXiaomiCarWith();

            // 额外确认 RNDIS 网关上的 7240 端口已可 TCP 直连
            if (rndisGatewayIp != null) {
                for (int i = 0; i < 6 && running; i++) {
                    if (com.bydsong.carlife.net.NetworkHelper.isCarLifePortOpen(rndisGatewayIp, 350)) {
                        log("RNDIS 网关 " + rndisGatewayIp + ":7240 已就绪，立即释放 ADB 接口！");
                        return true;
                    }
                    try { Thread.sleep(500); } catch (InterruptedException ignored) {}
                }
            }
            String chk = runShellCommandForOutput("grep -q ':1C48 ' /proc/net/tcp /proc/net/tcp6 2>/dev/null && echo READY");
            return chk != null && chk.contains("READY");
        } catch (Throwable t) {
            log("RNDIS ADB 唤醒异常: " + t.getMessage());
            return false;
        } finally {
            // 无论唤醒成功与否，立刻释放 ADB 接口，绝不长期占用 USB
            stop();
        }
    }

    public void stop() {
        running = false;
        cnxnReady = false;
        for (ServerSocket ss : forwardServers.values()) {
            try { ss.close(); } catch (IOException ignored) {}
        }
        forwardServers.clear();
        for (AdbStream st : streams.values()) {
            st.closed = true;
            synchronized (st.stateLock) { st.stateLock.notifyAll(); }
            synchronized (st.writeReadyLock) { st.writeReadyLock.notifyAll(); }
            if (st.tcpSocket != null) {
                try { st.tcpSocket.close(); } catch (IOException ignored) {}
            }
        }
        streams.clear();
        if (usbConn != null) {
            try {
                if (usbIntf != null) usbConn.releaseInterface(usbIntf);
            } catch (Throwable ignored) {}
            try { usbConn.close(); } catch (Throwable ignored) {}
            usbConn = null;
            usbIntf = null;
        }
        epIn = null;
        epOut = null;
    }

    private void runSession(UsbManager usbManager, UsbDevice device) {
        UsbInterface intf = findAdbInterface(device);
        if (intf == null) {
            log("未找到 USB ADB 接口");
            return;
        }
        UsbDeviceConnection conn = usbManager.openDevice(device);
        if (conn == null) {
            log("打开 USB ADB 设备失败");
            return;
        }
        if (!conn.claimInterface(intf, true)) {
            log("占用 USB ADB 接口失败");
            conn.close();
            return;
        }
        UsbEndpoint inEp = null;
        UsbEndpoint outEp = null;
        for (int i = 0; i < intf.getEndpointCount(); i++) {
            UsbEndpoint ep = intf.getEndpoint(i);
            if (ep.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.getDirection() == UsbConstants.USB_DIR_IN) inEp = ep;
                else outEp = ep;
            }
        }
        if (inEp == null || outEp == null) {
            log("未找到 USB ADB Bulk 端点");
            conn.releaseInterface(intf);
            conn.close();
            return;
        }

        try {
            rsaKeyPair = loadOrCreateKeyPair();
        } catch (Throwable t) {
            log("初始化 ADB RSA 密钥失败: " + t.getMessage());
            conn.releaseInterface(intf);
            conn.close();
            return;
        }

        this.usbConn = conn;
        this.usbIntf = intf;
        this.epIn = inEp;
        this.epOut = outEp;
        this.running = true;
        this.cnxnReady = false;
        this.authReceived = false;
        this.sentSignature = false;

        log("检测到小米 USB ADB 接口 (maxIn=" + inEp.getMaxPacketSize()
                + ", maxOut=" + outEp.getMaxPacketSize() + ")，正在握手...");
        startUsbReader();

        try {
            byte[] banner = "host::\0".getBytes("UTF-8");
            sendAdbPacket(A_CNXN, ADB_VERSION, 4096, banner);
            log("已发送 ADB CNXN (len=" + banner.length + ")");
        } catch (Exception e) {
            log("发送 ADB CNXN 失败: " + e.getMessage());
            stop();
            return;
        }

        long deadline = System.currentTimeMillis() + 30000L;
        long lastRetry = System.currentTimeMillis();
        while (running && !cnxnReady && System.currentTimeMillis() < deadline) {
            try { Thread.sleep(100); } catch (InterruptedException ignored) {}
            // 若 2 秒内既未收到 AUTH 也未收到 CNXN，重发一次 CNXN（解决 USB toggle 不同步丢首包问题）
            if (!authReceived && !cnxnReady && System.currentTimeMillis() - lastRetry >= 2000L) {
                lastRetry = System.currentTimeMillis();
                try {
                    byte[] banner = "host::\0".getBytes("UTF-8");
                    sendAdbPacket(A_CNXN, ADB_VERSION, MAX_PAYLOAD, banner);
                    log("重试发送 ADB CNXN...");
                } catch (Exception ignored) {}
            }
        }

        if (!running || !cnxnReady) {
            log("USB ADB 握手超时（请在小米手机上点击「允许 USB 调试」后重试）");
            stop();
            return;
        }

        log("USB ADB 有线隧道已建立！正在检测手机 CarWith 服务...");
        launchXiaomiCarWith();

        int[] ports = new int[] {
                CarLifeProtocol.PORT_CMD,
                CarLifeProtocol.PORT_VIDEO,
                CarLifeProtocol.PORT_AUDIO_MEDIA,
                CarLifeProtocol.PORT_AUDIO_TTS,
                CarLifeProtocol.PORT_AUDIO_VR,
                CarLifeProtocol.PORT_TOUCH
        };
        for (int port : ports) {
            startPortForwardServer(port);
        }

        // 默认直接走纯 USB ADB 6 通道（绝不主动触发 AOA 重枚举断开 USB）
        String chk = runShellCommandForOutput("grep -q ':1C48 ' /proc/net/tcp /proc/net/tcp6 2>/dev/null && echo READY");
        boolean portReady = (chk != null && chk.contains("READY"));

        if (!running) return;
        log(portReady
                ? "检测到手机 CarWith 7240 已就绪！USB 有线 6 通道开始投屏..."
                : "USB ADB 6 通道隧道已就绪 (127.0.0.1)，直接发起投屏连接...");
        if (listener != null) {
            listener.onAdbBridgeReady("127.0.0.1");
        }
    }

    private void launchXiaomiCarWith() {
        String check = runShellCommandForOutput("grep -q ':1C48 ' /proc/net/tcp /proc/net/tcp6 2>/dev/null && echo READY");
        if (check != null && check.contains("READY")) {
            log("手机 CarLife 服务已在运行，直接建立 USB ADB 隧道");
            return;
        }
        // 自动通过 ADB 拉起百度 CarLife / 小米 CarWith 服务端，让 7240 端口自动进入 LISTEN 状态
        log("手机 7240 尚未监听，正在通过 ADB 自动启动百度 CarLife...");
        runShellCommand("am start -n com.baidu.carlife/com.baidu.carlife.CarlifeActivity 2>/dev/null || "
                + "am start -n com.baidu.carlife.xiaomi/com.baidu.carlife.CarlifeActivity 2>/dev/null");
        for (int i = 0; i < 8 && running; i++) {
            try { Thread.sleep(1000); } catch (InterruptedException ignored) {}
            String c2 = runShellCommandForOutput("grep -q ':1C48 ' /proc/net/tcp /proc/net/tcp6 2>/dev/null && echo READY");
            if (c2 != null && c2.contains("READY")) {
                log("手机 CarLife 7240 端口已自动启动就绪！");
                return;
            }
        }
        log("保持纯 USB ADB 隧道（未检测到 7240，请确认手机已打开 CarWith/CarLife）");
    }

    private void runShellCommand(String cmd) {
        int localId = nextLocalId.getAndIncrement();
        AdbStream st = new AdbStream(localId, null, null, true);
        streams.put(localId, st);
        try {
            byte[] dest = ("shell:" + cmd + "\0").getBytes("UTF-8");
            sendAdbPacket(A_OPEN, localId, 0, dest);
            synchronized (st.stateLock) {
                if (!st.open && !st.closed) {
                    st.stateLock.wait(3000);
                }
            }
            if (st.open) {
                long end = System.currentTimeMillis() + 2000;
                while (!st.closed && System.currentTimeMillis() < end) {
                    Thread.sleep(50);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            streams.remove(localId);
        }
    }

    /** 仅在调试诊断时用：不要在握手期间抢占 USB */
    public String runShellCommandForOutput(String cmd) {
        int localId = nextLocalId.getAndIncrement();
        AdbStream st = new AdbStream(localId, null, null, true);
        streams.put(localId, st);
        try {
            byte[] dest = ("shell:" + cmd + "\0").getBytes("UTF-8");
            sendAdbPacket(A_OPEN, localId, 0, dest);
            synchronized (st.stateLock) {
                if (!st.open && !st.closed) {
                    st.stateLock.wait(3000);
                }
            }
            if (st.open) {
                long end = System.currentTimeMillis() + 2500;
                while (!st.closed && System.currentTimeMillis() < end) {
                    Thread.sleep(50);
                }
            }
            return st.shellBuf != null ? st.shellBuf.toString() : "";
        } catch (Throwable t) {
            return "ERR:" + t.getMessage();
        } finally {
            streams.remove(localId);
        }
    }

    private void startPortForwardServer(final int port) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    ServerSocket server = new ServerSocket(port, 4, InetAddress.getByName("127.0.0.1"));
                    forwardServers.put(port, server);
                    while (running && !server.isClosed()) {
                        final Socket client = server.accept();
                        client.setTcpNoDelay(true);
                        new Thread(new Runnable() {
                            @Override
                            public void run() {
                                handleForwardSocket(client, port);
                            }
                        }, "ADB-Fwd-" + port).start();
                    }
                } catch (IOException e) {
                    if (running) {
                        log("本地桥接端口 " + port + " 监听失败: " + e.getMessage());
                    }
                }
            }
        }, "ADB-Srv-" + port).start();
    }

    private void handleForwardSocket(Socket client, int port) {
        int localId = nextLocalId.getAndIncrement();
        AdbStream st = null;
        try {
            st = new AdbStream(localId, client, client.getOutputStream(), false);
            streams.put(localId, st);
            byte[] dest = ("tcp:" + port + "\0").getBytes("UTF-8");
            sendAdbPacket(A_OPEN, localId, 0, dest);

            synchronized (st.stateLock) {
                if (!st.open && !st.closed) {
                    st.stateLock.wait(5000);
                }
            }
            if (!st.open || st.closed) {
                return;
            }

            BufferedInputStream bis = new BufferedInputStream(client.getInputStream());
            int chunkMax = Math.min(remoteMaxData, MAX_PAYLOAD);
            byte[] buf = new byte[chunkMax];
            while (running && !st.closed && !client.isClosed()) {
                int n = bis.read(buf);
                if (n < 0) break;
                if (n > 0) {
                    synchronized (st.writeReadyLock) {
                        while (running && !st.closed && !st.writeReady) {
                            st.writeReadyLock.wait(1000);
                        }
                        if (!running || st.closed) break;
                        st.writeReady = false;
                    }
                    byte[] payload = (n == buf.length) ? buf : copyOf(buf, n);
                    sendAdbPacket(A_WRTE, localId, st.remoteId, payload);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (st != null) {
                st.closed = true;
                if (st.remoteId != 0 && running) {
                    sendAdbPacket(A_CLSE, localId, st.remoteId, null);
                }
            }
            streams.remove(localId);
            try { client.close(); } catch (IOException ignored) {}
        }
    }

    private void startUsbReader() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                int rxSize = Math.max(512, epIn.getMaxPacketSize());
                byte[] rxBuf = new byte[rxSize];
                while (running && usbConn != null && epIn != null) {
                    // 1. 先检查并重同步：收到非包头/残包时继续读，直到拿到合法的 24 字节 ADB 包头
                    int n = usbConn.bulkTransfer(epIn, rxBuf, rxSize, 60000);
                    if (n <= 0) continue; // timeout or idle
                    if (n < 24) {
                        log("ADB 忽略非包头数据: len=" + n);
                        continue;
                    }
                    ByteBuffer bb = ByteBuffer.wrap(rxBuf, 0, 24).order(ByteOrder.LITTLE_ENDIAN);
                    int cmd = bb.getInt();
                    int arg0 = bb.getInt();
                    int arg1 = bb.getInt();
                    int dataLen = bb.getInt();
                    int dataCrc = bb.getInt();
                    int magic = bb.getInt();
                    if (magic != (cmd ^ 0xFFFFFFFF)) {
                        log("ADB 包头校验失败，重新同步: cmd=0x" + Integer.toHexString(cmd) + " len=" + n);
                        continue;
                    }

                    byte[] payload = null;
                    if (dataLen > 0) {
                        if (dataLen > 1024 * 1024) {
                            log("ADB 异常包长: " + dataLen);
                            continue;
                        }
                        payload = new byte[dataLen];
                        int already = Math.min(n - 24, dataLen);
                        if (already > 0) {
                            System.arraycopy(rxBuf, 24, payload, 0, already);
                        }
                        if (already < dataLen) {
                            int remain = dataLen - already;
                            byte[] rest = new byte[remain];
                            int r = bulkReadExact(rest, remain, 15000);
                            if (r != remain) {
                                if (running) {
                                    log("USB ADB 读取数据断开 (got=" + (already + Math.max(0, r)) + ", expect=" + dataLen + ")");
                                    stop();
                                    if (listener != null) listener.onAdbDisconnected();
                                }
                                break;
                            }
                            System.arraycopy(rest, 0, payload, already, remain);
                        }
                    }
                    handleAdbPacket(cmd, arg0, arg1, payload);
                }
            }
        }, "CarLife-ADB-Rx").start();
    }

    private void handleAdbPacket(int cmd, int arg0, int arg1, byte[] payload) {
        if (cmd == A_CNXN) {
            remoteMaxData = Math.max(4096, Math.min(arg1, 256 * 1024));
            cnxnReady = true;
            log("ADB CNXN 成功 (maxData=" + remoteMaxData + ")");
        } else if (cmd == A_AUTH) {
            authReceived = true;
            log("收到 ADB AUTH: type=" + arg0 + " len=" + (payload == null ? 0 : payload.length));
            if (arg0 == AUTH_TOKEN && payload != null) {
                if (!sentSignature) {
                    sentSignature = true;
                    try {
                        byte[] sig = signAdbToken(payload, (RSAPrivateKey) rsaKeyPair.getPrivate());
                        sendAdbPacket(A_AUTH, AUTH_SIGNATURE, 0, sig);
                    } catch (Throwable t) {
                        log("ADB 签名失败: " + t.getMessage());
                    }
                } else {
                    try {
                        byte[] pub = encodeAdbPublicKey((RSAPublicKey) rsaKeyPair.getPublic());
                        log("正在向小米手机请求 USB 调试授权，请在手机屏幕上点「允许」...");
                        sendAdbPacket(A_AUTH, AUTH_RSAPUBLICKEY, 0, pub);
                    } catch (Throwable t) {
                        log("发送 ADB 公钥失败: " + t.getMessage());
                    }
                }
            }
        } else if (cmd == A_OKAY) {
            // arg0 = remoteId, arg1 = localId
            AdbStream st = streams.get(arg1);
            if (st != null) {
                if (!st.open) {
                    st.remoteId = arg0;
                    st.open = true;
                    synchronized (st.stateLock) { st.stateLock.notifyAll(); }
                } else {
                    synchronized (st.writeReadyLock) {
                        st.writeReady = true;
                        st.writeReadyLock.notifyAll();
                    }
                }
            }
        } else if (cmd == A_WRTE) {
            // arg0 = remoteId, arg1 = localId
            AdbStream st = streams.get(arg1);
            // 1. 收到远端发来的流数据后，必须先回复 A_OKAY，再写本地 TCP，避免大视频帧写阻塞导致 USB 读线程死锁
            sendAdbPacket(A_OKAY, arg1, arg0, null);
            if (st != null && !st.closed) {
                if (payload != null && payload.length > 0) {
                    if (st.tcpOut != null) {
                        try {
                            st.tcpOut.write(payload);
                            st.tcpOut.flush();
                        } catch (IOException e) {
                            st.closed = true;
                            sendAdbPacket(A_CLSE, arg1, arg0, null);
                            return;
                        }
                    } else if (st.shellBuf != null) {
                        try {
                            st.shellBuf.append(new String(payload, "UTF-8"));
                        } catch (Exception ignored) {}
                    }
                }
            } else {
                sendAdbPacket(A_CLSE, arg1, arg0, null);
            }
        } else if (cmd == A_CLSE) {
            AdbStream st = streams.remove(arg1);
            if (st != null) {
                st.closed = true;
                synchronized (st.stateLock) { st.stateLock.notifyAll(); }
                synchronized (st.writeReadyLock) { st.writeReadyLock.notifyAll(); }
                if (st.tcpSocket != null) {
                    try { st.tcpSocket.close(); } catch (IOException ignored) {}
                }
            }
        }
    }

    private int bulkReadExact(byte[] dst, int len, int timeoutMs) {
        int off = 0;
        long deadline = System.currentTimeMillis() + timeoutMs;
        // Android 4.2.2 usbdevfs + EHCI 按 512 字节（USB 2.0 硬件原生包长）逐包读满，既不会 EOVERFLOW 也不会超 URB 限制
        int maxPkt = epIn != null ? Math.max(512, epIn.getMaxPacketSize()) : 512;
        byte[] tmp = new byte[maxPkt];
        while (off < len && running && usbConn != null && epIn != null) {
            int remain = len - off;
            int n = usbConn.bulkTransfer(epIn, tmp, maxPkt, 5000);
            if (n > 0) {
                int copy = Math.min(n, remain);
                System.arraycopy(tmp, 0, dst, off, copy);
                off += copy;
            } else if (n < 0) {
                if (System.currentTimeMillis() >= deadline) {
                    return off > 0 ? off : -1;
                }
                try { Thread.sleep(5); } catch (InterruptedException ignored) {}
            }
        }
        return off == len ? len : off;
    }

    private void sendAdbPacket(int cmd, int arg0, int arg1, byte[] payload) {
        if (!running || usbConn == null || epOut == null) return;
        int len = payload == null ? 0 : payload.length;
        int crc = 0;
        if (payload != null) {
            for (int i = 0; i < len; i++) {
                crc += (payload[i] & 0xFF);
            }
        }
        ByteBuffer hdr = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
        hdr.putInt(cmd);
        hdr.putInt(arg0);
        hdr.putInt(arg1);
        hdr.putInt(len);
        hdr.putInt(crc);
        hdr.putInt(cmd ^ 0xFFFFFFFF);
        byte[] headerBytes = hdr.array();

        synchronized (usbTxLock) {
            if (!running || usbConn == null) return;
            int hSent = usbConn.bulkTransfer(epOut, headerBytes, headerBytes.length, 2000);
            if (hSent < 0) {
                log("ADB 发送包头失败 (cmd=0x" + Integer.toHexString(cmd) + ", ret=" + hSent + ")");
                return;
            }
            if (payload != null && len > 0) {
                int maxPkt = epOut.getMaxPacketSize();
                int off = 0;
                while (off < len && running) {
                    int chunk = Math.min(4096, len - off);
                    byte[] slice;
                    if (off == 0 && chunk == len) {
                        slice = payload;
                    } else {
                        slice = new byte[chunk];
                        System.arraycopy(payload, off, slice, 0, chunk);
                    }
                    int sent = usbConn.bulkTransfer(epOut, slice, slice.length, 2000);
                    if (sent <= 0) {
                        log("ADB 发送数据失败 (cmd=0x" + Integer.toHexString(cmd) + ", ret=" + sent + ", len=" + slice.length + ")");
                        break;
                    }
                    off += sent;
                }
                // USB Bulk ZLP: 当发送字节数是端点最大包长(如 64/512)的整数倍时，需补发 0 字节包结束事务
                if (maxPkt > 0 && (len % maxPkt) == 0) {
                    usbConn.bulkTransfer(epOut, new byte[0], 0, 500);
                }
            }
        }
    }

    // ==================== ADB RSA Auth Helpers ====================

    private KeyPair loadOrCreateKeyPair() throws Exception {
        File dir = context.getFilesDir();
        File privFile = new File(dir, "adb_key.priv");
        File pubFile = new File(dir, "adb_key.pub");
        if (privFile.exists() && pubFile.exists()) {
            byte[] privBytes = readFileBytes(privFile);
            byte[] pubBytes = readFileBytes(pubFile);
            KeyFactory kf = KeyFactory.getInstance("RSA");
            return new KeyPair(
                    kf.generatePublic(new X509EncodedKeySpec(pubBytes)),
                    kf.generatePrivate(new PKCS8EncodedKeySpec(privBytes)));
        }
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        KeyPair kp = kpg.generateKeyPair();
        writeFileBytes(privFile, kp.getPrivate().getEncoded());
        writeFileBytes(pubFile, kp.getPublic().getEncoded());
        return kp;
    }

    private byte[] signAdbToken(byte[] token, RSAPrivateKey privateKey) throws Exception {
        byte[] digestInfo = new byte[SHA1_ASN1_PREFIX.length + token.length];
        System.arraycopy(SHA1_ASN1_PREFIX, 0, digestInfo, 0, SHA1_ASN1_PREFIX.length);
        System.arraycopy(token, 0, digestInfo, SHA1_ASN1_PREFIX.length, token.length);
        Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        cipher.init(Cipher.ENCRYPT_MODE, privateKey);
        return cipher.doFinal(digestInfo);
    }

    /**
     * 将 2048-bit RSA 公钥编码为 Android adbd 要求的 RSAPublicKey 结构体 + Base64 格式
     */
    private byte[] encodeAdbPublicKey(RSAPublicKey pubKey) throws Exception {
        final int numWords = 64; // 2048 / 32
        BigInteger n = pubKey.getModulus();
        BigInteger r32 = BigInteger.ONE.shiftLeft(32);
        BigInteger n0inv = r32.subtract(n.modInverse(r32));
        BigInteger r = BigInteger.ONE.shiftLeft(2048);
        BigInteger rr = r.modPow(BigInteger.valueOf(2), n);

        ByteBuffer bb = ByteBuffer.allocate(4 + 4 + 256 + 256 + 4).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(numWords);
        bb.putInt(n0inv.intValue());

        BigInteger tmpN = n;
        for (int i = 0; i < numWords; i++) {
            bb.putInt(tmpN.and(BigInteger.valueOf(0xFFFFFFFFL)).intValue());
            tmpN = tmpN.shiftRight(32);
        }
        BigInteger tmpRR = rr;
        for (int i = 0; i < numWords; i++) {
            bb.putInt(tmpRR.and(BigInteger.valueOf(0xFFFFFFFFL)).intValue());
            tmpRR = tmpRR.shiftRight(32);
        }
        bb.putInt(pubKey.getPublicExponent().intValue());

        String b64 = Base64.encodeToString(bb.array(), Base64.NO_WRAP);
        return (b64 + " byd-carlife@headunit\0").getBytes("UTF-8");
    }

    private static byte[] copyOf(byte[] src, int len) {
        byte[] dst = new byte[len];
        System.arraycopy(src, 0, dst, 0, len);
        return dst;
    }

    private static byte[] readFileBytes(File f) throws IOException {
        FileInputStream fis = new FileInputStream(f);
        try {
            byte[] buf = new byte[(int) f.length()];
            int off = 0;
            while (off < buf.length) {
                int n = fis.read(buf, off, buf.length - off);
                if (n < 0) break;
                off += n;
            }
            return buf;
        } finally {
            fis.close();
        }
    }

    private static void writeFileBytes(File f, byte[] data) throws IOException {
        FileOutputStream fos = new FileOutputStream(f);
        try {
            fos.write(data);
        } finally {
            fos.close();
        }
    }

    private void log(String msg) {
        Log.d(TAG, msg);
        if (listener != null) {
            listener.onAdbLog(msg);
        }
    }
}
