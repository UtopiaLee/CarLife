package com.bydsong.carlife.net;

import android.content.Context;
import android.net.DhcpInfo;
import android.net.wifi.WifiManager;

import com.bydsong.carlife.protocol.CarLifeProtocol;

import java.io.BufferedReader;
import java.io.FileReader;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 网络辅助工具：
 * 1. 自动读取当前 Wi-Fi 热点网关 IP（小米/华为/OPPO/vivo/苹果等任意热点）
 * 2. 局域网自动发现 CarLife / CarWith 手机端 IP：
 *    - 优先极速探测当前热点网关 + 历史 IP
 *    - 并行监听 CarLife 手机端发出的 UDP 广播 (7999/7998/7240)
 *    - 并发扫描当前 Wi-Fi /24 网段（254 个地址）开放 TCP 7240 端口的设备，1~2 秒内精准锁定手机 IP
 */
public final class NetworkHelper {
    private static final int[] CARLIFE_UDP_PORTS = new int[] { 7999, 7998 };

    public interface DiscoverListener {
        void onFound(String ip, String source);
        void onNotFound();
    }

    private NetworkHelper() {}

    /**
     * 检测车机是否已通过 USB 网络共享 (RNDIS / CDC-Ether) 拿到 usb0/rndis0 网卡的手机网关 IP。
     * 通过读取 /proc/net/route 解析 usb0 / rndis0 / ncm* 的默认网关（兼容 Android 4.2.2 API 17 无需 root）。
     */
    public static String getUsbTetherGatewayIp() {
        String ifaceIp = null;
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                String name = ni.getName();
                if (name == null || !ni.isUp() || ni.isLoopback()) continue;
                String lower = name.toLowerCase();
                if (!(lower.startsWith("usb") || lower.startsWith("rndis") || lower.startsWith("ncm"))) {
                    continue;
                }
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        ifaceIp = addr.getHostAddress();
                        break;
                    }
                }
                if (ifaceIp != null) break;
            }
        } catch (Throwable ignored) {
        }

        // 1. 优先从 /proc/net/route 读取 usb*/rndis* 的默认网关 (Destination == 00000000)
        BufferedReader br = null;
        try {
            br = new BufferedReader(new FileReader("/proc/net/route"));
            String line;
            while ((line = br.readLine()) != null) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length < 3) continue;
                String dev = parts[0].toLowerCase();
                if (!(dev.startsWith("usb") || dev.startsWith("rndis") || dev.startsWith("ncm"))) {
                    continue;
                }
                if ("00000000".equals(parts[1]) && !"00000000".equals(parts[2])) {
                    long gwHex = Long.parseLong(parts[2], 16);
                    String gw = intToIp((int) gwHex);
                    if (isValidLanIp(gw)) {
                        return gw;
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (br != null) {
                try { br.close(); } catch (Throwable ignored) {}
            }
        }

        // 2. 若已存在 usb0/rndis0 网卡但未写默认路由，按常见 RNDIS 手机端网关推断
        if (ifaceIp != null) {
            if (ifaceIp.startsWith("192.168.42.")) {
                return "192.168.42.129";
            }
            String prefix = getSubnetPrefix(ifaceIp);
            if (prefix != null) {
                if (isCarLifePortOpen(prefix + "129", 200)) return prefix + "129";
                if (isCarLifePortOpen(prefix + "1", 200)) return prefix + "1";
                return prefix + "129";
            }
        }
        return null;
    }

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
        // 兜底常见默认热点网关
        return "192.168.43.1";
    }

    public static String getLocalWifiIp(Context context) {
        try {
            WifiManager wm = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                DhcpInfo dhcp = wm.getDhcpInfo();
                if (dhcp != null && dhcp.ipAddress != 0) {
                    return intToIp(dhcp.ipAddress);
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * 异步自动发现局域网内开放 CarLife (TCP 7240) 的手机 IP
     */
    public static void discoverCarLifeHost(final Context context, final String lastIp, final DiscoverListener listener) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                String foundSource = null;
                String foundIp = null;

                // 第 1 步：极速优先探测 USB 网络共享 (RNDIS) 网关 -> 当前 Wi-Fi 热点网关 -> 历史 IP
                Set<String> quickTargets = new LinkedHashSet<String>();
                String usbGw = getUsbTetherGatewayIp();
                if (isValidLanIp(usbGw)) quickTargets.add(usbGw);
                String gw = getHotspotGatewayIp(context);
                if (isValidLanIp(gw)) quickTargets.add(gw);
                if (isValidLanIp(lastIp)) quickTargets.add(lastIp);
                // 常见品牌手机热点默认网关（小米/三星/OPPO/vivo/华为/苹果）
                quickTargets.add("192.168.42.129");
                quickTargets.add("192.168.43.1");
                quickTargets.add("192.168.137.1");
                quickTargets.add("172.20.10.1");

                for (String ip : quickTargets) {
                    if (isCarLifePortOpen(ip, 350)) {
                        foundIp = ip;
                        if (ip.equals(usbGw)) {
                            foundSource = "USB 共享网络 (RNDIS)";
                        } else if (ip.equals(gw)) {
                            foundSource = "当前热点网关";
                        } else {
                            foundSource = "快速探测";
                        }
                        break;
                    }
                }

                // 第 2 步：若快速探测未命中，同时开启 UDP 广播监听 + 局域网 /24 并发扫描 TCP 7240
                if (foundIp == null) {
                    final AtomicReference<String> resultIp = new AtomicReference<String>(null);
                    final AtomicReference<String> resultSource = new AtomicReference<String>(null);

                    // 2a. 后台监听 CarLife UDP 广播（手机端每 2 秒发一次广播）
                    List<Thread> udpThreads = new ArrayList<Thread>();
                    for (final int udpPort : CARLIFE_UDP_PORTS) {
                        Thread ut = new Thread(new Runnable() {
                            @Override
                            public void run() {
                                DatagramSocket ds = null;
                                try {
                                    ds = new DatagramSocket(udpPort);
                                    ds.setBroadcast(true);
                                    ds.setSoTimeout(2200);
                                    byte[] buf = new byte[512];
                                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                                    while (resultIp.get() == null) {
                                        ds.receive(pkt);
                                        String sender = pkt.getAddress() != null ? pkt.getAddress().getHostAddress() : null;
                                        if (isValidLanIp(sender) && isCarLifePortOpen(sender, 400)) {
                                            if (resultIp.compareAndSet(null, sender)) {
                                                resultSource.set("UDP 广播发现");
                                            }
                                            break;
                                        }
                                    }
                                } catch (Throwable ignored) {
                                } finally {
                                    if (ds != null) {
                                        try { ds.close(); } catch (Throwable ignored) {}
                                    }
                                }
                            }
                        }, "CarLife-UDP-" + udpPort);
                        ut.start();
                        udpThreads.add(ut);
                    }

                    // 2b. 并发扫描当前子网 /24（如 192.168.11.1~254 或 192.168.x.1~254）
                    String localIp = getLocalWifiIp(context);
                    String baseIp = isValidLanIp(localIp) ? localIp : gw;
                    String prefix = getSubnetPrefix(baseIp);
                    if (prefix != null) {
                        ExecutorService pool = Executors.newFixedThreadPool(32);
                        final CountDownLatch latch = new CountDownLatch(254);
                        for (int i = 1; i <= 254; i++) {
                            final String candidate = prefix + i;
                            pool.execute(new Runnable() {
                                @Override
                                public void run() {
                                    try {
                                        if (resultIp.get() != null) return;
                                        if (candidate.equals(localIp)) return;
                                        if (isCarLifePortOpen(candidate, 280)) {
                                            if (resultIp.compareAndSet(null, candidate)) {
                                                resultSource.set("局域网扫描");
                                            }
                                        }
                                    } finally {
                                        latch.countDown();
                                    }
                                }
                            });
                        }
                        try {
                            latch.await(2600, TimeUnit.MILLISECONDS);
                        } catch (InterruptedException ignored) {
                        }
                        pool.shutdownNow();
                    }

                    foundIp = resultIp.get();
                    foundSource = resultSource.get();
                }

                if (listener != null) {
                    if (foundIp != null) {
                        listener.onFound(foundIp, foundSource != null ? foundSource : "自动发现");
                    } else {
                        listener.onNotFound();
                    }
                }
            }
        }, "CarLife-Discover").start();
    }

    public static boolean isCarLifePortOpen(String ip, int timeoutMs) {
        Socket s = null;
        try {
            s = new Socket();
            s.connect(new InetSocketAddress(ip, CarLifeProtocol.PORT_CMD), timeoutMs);
            return true;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (s != null) {
                try { s.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private static boolean isValidLanIp(String ip) {
        return ip != null && ip.length() >= 7
                && !"0.0.0.0".equals(ip)
                && !"127.0.0.1".equals(ip)
                && ip.indexOf(':') < 0;
    }

    private static String getSubnetPrefix(String ip) {
        if (!isValidLanIp(ip)) return null;
        int lastDot = ip.lastIndexOf('.');
        if (lastDot <= 0) return null;
        return ip.substring(0, lastDot + 1);
    }

    private static String intToIp(int ip) {
        return (ip & 0xFF) + "."
                + ((ip >> 8) & 0xFF) + "."
                + ((ip >> 16) & 0xFF) + "."
                + ((ip >> 24) & 0xFF);
    }
}
