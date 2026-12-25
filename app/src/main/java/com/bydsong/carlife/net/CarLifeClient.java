package com.bydsong.carlife.net;

import android.util.Log;
import android.view.Surface;

import com.bydsong.carlife.audio.PcmAudioPlayer;
import com.bydsong.carlife.protocol.CarLifeFrameIO;
import com.bydsong.carlife.protocol.CarLifeMessages;
import com.bydsong.carlife.protocol.CarLifeProtocol;
import com.bydsong.carlife.video.H264Decoder;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 百度 CarLife / 小米 CarWith 车机端多通道 TCP 客户端
 * 负责：
 *  1. 连接到手机端 CarWith / CarLife 开放的 7240(控制)、8240(视频)、9340(触控) 端口
 *     （可选同时保活 9240/9241/9242 音频端口，防止部分 CarWith 版本等待全通道就绪）
 *  2. 执行 CarLife 握手：HU_PROTOCOL_VERSION -> HU_INFO -> FEATURE_CONFIG -> VIDEO_ENCODER_INIT -> VIDEO_ENCODER_START
 *  3. 接收 H.264 视频帧并交给 H264Decoder 硬解显示
 *  4. 将车机触控与虚拟按键通过 9340 端口实时发送给手机
 */
public class CarLifeClient {

    public interface Listener {
        void onStateChanged(boolean connected, String status);
        void onLog(String message);
        void onVideoSizeChanged(int width, int height);
    }

    private final Listener listener;
    private final H264Decoder decoder = new H264Decoder();
    private final PcmAudioPlayer mediaAudioPlayer = new PcmAudioPlayer();
    private final PcmAudioPlayer ttsAudioPlayer = new PcmAudioPlayer();
    private final ExecutorService touchExecutor = Executors.newSingleThreadExecutor();

    private volatile boolean running = false;
    private volatile boolean videoRunning = false;
    private volatile boolean useBluetoothAudio = true; // true=走原车蓝牙, false=车机直接播放9240/9241音频流

    private Socket cmdSocket;
    private Socket videoSocket;
    private Socket touchSocket;
    private Socket audioMediaSocket;
    private Socket audioTtsSocket;
    private Socket audioVrSocket;

    private DataOutputStream cmdOut;
    private DataOutputStream touchOut;

    private Surface targetSurface;
    private int requestWidth = 800;
    private int requestHeight = 480;
    private int requestFps = 25;
    private int negotiatedWidth = 800;
    private int negotiatedHeight = 480;

    public CarLifeClient(Listener listener) {
        this.listener = listener;
    }

    public void setSurface(Surface surface) {
        Surface prev = this.targetSurface;
        this.targetSurface = surface;
        if (surface == null || !surface.isValid()) {
            // 返回车机桌面时 Surface 被销毁，必须立刻停止绑定旧 Surface 的 MediaCodec，
            // 否则切回前台后 decoder.isStarted() 仍为 true 且持续往失效 Surface 渲染导致黑屏
            decoder.stop();
            return;
        }
        if (videoRunning && (prev != surface || !decoder.isStarted())) {
            boolean ok = decoder.start(surface, negotiatedWidth, negotiatedHeight);
            log("前台恢复 Surface，重建 H.264 解码器: " + (ok ? "成功" : "失败"));
            // 立即请求手机重发 IDR 关键帧 + 切回前台，确保切回瞬间秒出画面
            requestKeyFrameReset();
        }
    }

    public void setVideoConfig(int width, int height, int fps) {
        this.requestWidth = width;
        this.requestHeight = height;
        this.requestFps = fps;
    }

    public void setUseBluetoothAudio(boolean useBluetoothAudio) {
        this.useBluetoothAudio = useBluetoothAudio;
    }

    public boolean isRunning() {
        return running;
    }

    public int getNegotiatedWidth() {
        return negotiatedWidth;
    }

    public int getNegotiatedHeight() {
        return negotiatedHeight;
    }

    public void connect(final String hostIp, final String btAddress) {
        disconnect();
        running = true;
        new Thread(new Runnable() {
            @Override
            public void run() {
                runSession(hostIp, btAddress);
            }
        }, "CarLife-Session").start();
    }

    public void disconnect() {
        running = false;
        videoRunning = false;
        closeQuietly(cmdSocket);
        closeQuietly(videoSocket);
        closeQuietly(touchSocket);
        closeQuietly(audioMediaSocket);
        closeQuietly(audioTtsSocket);
        closeQuietly(audioVrSocket);
        cmdSocket = null;
        decoder.clearCachedConfig();
        videoSocket = null;
        touchSocket = null;
        audioMediaSocket = null;
        audioTtsSocket = null;
        mediaAudioPlayer.release();
        ttsAudioPlayer.release();
        audioVrSocket = null;
        cmdOut = null;
        touchOut = null;
        decoder.stop();
        notifyState(false, "已断开连接");
    }

    private void runSession(String hostIp, String btAddress) {
        try {
            notifyState(false, "正在连接 " + hostIp + " ...");
            log("目标手机 IP: " + hostIp);

            // 1. 建立控制通道 (7240)
            cmdSocket = connectSocket(hostIp, CarLifeProtocol.PORT_CMD, 5000);
            cmdOut = new DataOutputStream(new BufferedOutputStream(cmdSocket.getOutputStream()));
            final DataInputStream cmdIn = new DataInputStream(new BufferedInputStream(cmdSocket.getInputStream()));
            log("控制通道 7240 已连接");

            // 2. 建立视频通道 (8240) 和触控通道 (9340)
            videoSocket = connectSocket(hostIp, CarLifeProtocol.PORT_VIDEO, 5000);
            log("视频通道 8240 已连接");

            touchSocket = connectSocket(hostIp, CarLifeProtocol.PORT_TOUCH, 5000);
            touchOut = new DataOutputStream(new BufferedOutputStream(touchSocket.getOutputStream()));
            log("触控通道 9340 已连接");

            // 3. 连接音频通道 (9240 媒体音乐 / 9241 导航语音 TTS / 9242 录音)
            audioMediaSocket = tryConnectOptional(hostIp, CarLifeProtocol.PORT_AUDIO_MEDIA);
            audioTtsSocket = tryConnectOptional(hostIp, CarLifeProtocol.PORT_AUDIO_TTS);
            audioVrSocket = tryConnectOptional(hostIp, CarLifeProtocol.PORT_AUDIO_VR);
            startAudioReceiveThread(audioMediaSocket, mediaAudioPlayer, true, "AudioMedia");
            startAudioReceiveThread(audioTtsSocket, ttsAudioPlayer, false, "AudioTTS");
            startAudioReceiveThread(audioVrSocket, ttsAudioPlayer, false, "AudioVR9242");

            // 3.1 向 9240/9241/9242 检查端口保活（部分版本需车机连接后持续等待）
            log("音频通道全部启动监听: 9240=" + (audioMediaSocket != null)
                    + " 9241=" + (audioTtsSocket != null)
                    + " 9242=" + (audioVrSocket != null));

            // 4. 启动视频接收线程
            startVideoReceiveThread(videoSocket);

            // 5. 发送握手序列
            // 严格按标准 CarLife 握手顺序：先发 PROTOCOL_VERSION + HU_INFO + FEATURE_CONFIG，
            // 等收到手机 PROTOCOL_VERSION_MATCH_STATUS (MATCH) 后再发 VIDEO_ENCODER_INIT，
            // 避免手机在未完成协议匹配/虚拟屏初始化前提前收到 VIDEO_ENCODER_INIT 导致 bindEncodeSurface 死锁！
            notifyState(true, "已连接，正在握手...");
            sendCmd(CarLifeProtocol.MSG_CMD_HU_PROTOCOL_VERSION,
                    CarLifeMessages.buildProtocolVersion(
                            CarLifeProtocol.PROTOCOL_MAJOR_VERSION,
                            CarLifeProtocol.PROTOCOL_MINOR_VERSION));
            sendCmd(CarLifeProtocol.MSG_CMD_HU_INFO, CarLifeMessages.buildHuInfo(btAddress));
            sendCmd(CarLifeProtocol.MSG_CMD_HU_FEATURE_CONFIG_RESPONSE,
                    CarLifeMessages.buildFeatureConfigRequest(useBluetoothAudio));
            log("已发送握手: PROTOCOL_VERSION + HU_INFO + FEATURE_CONFIG(0x00018052, "
                    + (useBluetoothAudio ? "蓝牙=1" : "车机直出=0") + ")");

            // 6. 控制通道主循环
            while (running && !cmdSocket.isClosed()) {
                CarLifeFrameIO.CmdPacket pkt = CarLifeFrameIO.readCmdPacket(cmdIn);
                handleCmdPacket(pkt);
            }
        } catch (IOException e) {
            if (running) {
                log("连接异常: " + e.getMessage());
                notifyState(false, "连接失败: " + e.getMessage());
            }
        } finally {
            if (running) {
                disconnect();
            }
        }
    }

    private void handleCmdPacket(CarLifeFrameIO.CmdPacket pkt) throws IOException {
        int type = pkt.serviceType;
        switch (type) {
            case CarLifeProtocol.MSG_CMD_PROTOCOL_VERSION_MATCH_STATUS: {
                int status = CarLifeMessages.parseProtocolMatchStatus(pkt.payload);
                log("协议匹配结果: " + (status == 1 ? "MATCH" : "CODE=" + status));
                if (status == 1) {
                    sendCmd(CarLifeProtocol.MSG_CMD_VIDEO_ENCODER_INIT,
                            CarLifeMessages.buildVideoEncoderInit(requestWidth, requestHeight, requestFps));
                    log("协议匹配完成，已请求视频编码器: " + requestWidth + "x" + requestHeight + " @" + requestFps + "fps");
                }
                break;
            }
            case CarLifeProtocol.MSG_CMD_VIDEO_ENCODER_INIT_DONE: {
                int[] info = CarLifeMessages.parseVideoEncoderInfo(pkt.payload);
                negotiatedWidth = info[0] > 0 ? info[0] : requestWidth;
                negotiatedHeight = info[1] > 0 ? info[1] : requestHeight;
                log("视频编码器就绪: " + negotiatedWidth + "x" + negotiatedHeight + " @" + info[2] + "fps");
                if (listener != null) {
                    listener.onVideoSizeChanged(negotiatedWidth, negotiatedHeight);
                }
                if (targetSurface != null && targetSurface.isValid()) {
                    boolean ok = decoder.start(targetSurface, negotiatedWidth, negotiatedHeight);
                    log("车机 H.264 硬解启动: " + (ok ? "成功" : "失败"));
                }
                // 通知手机开始推流并切到前台
                sendCmd(CarLifeProtocol.MSG_CMD_VIDEO_ENCODER_START, null);
                sendCmd(CarLifeProtocol.MSG_CMD_GO_TO_FOREGROUND, null);
                sendCmd(CarLifeProtocol.MSG_CMD_LAUNCH_MODE_NORMAL, null);
                log("已发送 VIDEO_ENCODER_START & FOREGROUND");
                notifyState(true, "投屏中 (" + negotiatedWidth + "x" + negotiatedHeight + ")");
                break;
            }
            case CarLifeProtocol.MSG_CMD_MD_INFO: {
                String md = CarLifeMessages.parseMdInfoSummary(pkt.payload);
                log("已识别手机: " + md);
                notifyState(true, "已连接: " + md);
                break;
            }
            case CarLifeProtocol.MSG_CMD_MD_FEATURE_CONFIG_REQUEST: {
                // 标准 CarLife 协议：手机发 0x00010051 (MD_FEATURE_CONFIG_REQUEST)，
                // 车机必须回复 0x00018052 (HU_FEATURE_CONFIG_RESPONSE)！
                sendCmd(CarLifeProtocol.MSG_CMD_HU_FEATURE_CONFIG_RESPONSE,
                        CarLifeMessages.buildFeatureConfigRequest(useBluetoothAudio));
                // 通知手机端：蓝牙未连接（强制走 CarLife 独立音频通道，避免 CarWith 把音频路由到空气蓝牙）
                if (!useBluetoothAudio) {
                    sendCmd(CarLifeProtocol.MSG_CMD_BT_HFP_STATUS_RESPONSE,
                            CarLifeMessages.buildBtHfpStatus(0));
                }
                log("收到手机 FEATURE_CONFIG_REQUEST (0x00010051)，已回复 0x00018052 "
                        + (useBluetoothAudio ? "蓝牙模式=1" : "车机独立音频模式=0 + BT未连接"));
                break;
            }
            case CarLifeProtocol.MSG_CMD_MODULE_STATUS: {
                log("收到 MODULE_STATUS (len=" + pkt.payload.length + "): " + toHex(pkt.payload, 32));
                break;
            }
            case CarLifeProtocol.MSG_CMD_CONNECT_EXCEPTION:
                log("收到手机端 CONNECT_EXCEPTION");
                break;
            case CarLifeProtocol.MSG_CMD_SCREEN_OFF:
                log("手机息屏事件 (SCREEN_OFF)");
                break;
            case CarLifeProtocol.MSG_CMD_SCREEN_ON:
                log("手机亮屏事件 (SCREEN_ON)");
                break;
            default:
                log("收到控制消息: " + CarLifeProtocol.msgName(type) + " (len=" + pkt.payload.length + ")");
                break;
        }
    }

    private void startVideoReceiveThread(final Socket socket) {
        videoRunning = true;
        new Thread(new Runnable() {
            @Override
            public void run() {
                long frameCount = 0;
                try {
                    DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 65536));
                    while (running && videoRunning && !socket.isClosed()) {
                        CarLifeFrameIO.MediaPacket pkt = CarLifeFrameIO.readMediaPacket(in);
                        if (pkt.serviceType == CarLifeProtocol.MSG_VIDEO_DATA && pkt.payload.length > 0) {
                            if (!decoder.isStarted() && targetSurface != null && targetSurface.isValid()) {
                                decoder.start(targetSurface, negotiatedWidth, negotiatedHeight);
                            }
                            decoder.decodeFrame(pkt.payload, 0L);
                            frameCount++;
                            if (frameCount == 1) {
                                log("已收到首帧 H.264 视频 (" + pkt.payload.length + " bytes)");
                            }
                        }
                    }
                } catch (IOException e) {
                    if (running) {
                        log("视频流中断: " + e.getMessage());
                    }
                }
            }
        }, "CarLife-Video").start();
    }

    public void sendTouch(final int action, final int x, final int y) {
        if (!running || touchOut == null) return;
        touchExecutor.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    byte[] payload = CarLifeMessages.buildTouchAction(action, x, y);
                    CarLifeFrameIO.writeCmdPacket(touchOut, CarLifeProtocol.MSG_TOUCH_ACTION, payload);
                } catch (IOException ignored) {
                }
            }
        });
    }

    public void sendHardKey(final int keycode) {
        if (!running || touchOut == null) return;
        touchExecutor.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    byte[] payload = CarLifeMessages.buildHardKeyCode(keycode);
                    CarLifeFrameIO.writeCmdPacket(touchOut, CarLifeProtocol.MSG_TOUCH_CAR_HARD_KEY_CODE, payload);
                } catch (IOException ignored) {
                }
            }
        });
    }

    public void requestKeyFrameReset() {
        touchExecutor.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    sendCmd(CarLifeProtocol.MSG_CMD_VIDEO_ENCODER_RESET, null);
                    sendCmd(CarLifeProtocol.MSG_CMD_GO_TO_FOREGROUND, null);
                    sendCmd(CarLifeProtocol.MSG_CMD_VIDEO_ENCODER_START, null);
                    log("已请求手机重置视频关键帧");
                } catch (IOException ignored) {
                }
            }
        });
    }

    private void sendCmd(int serviceType, byte[] payload) throws IOException {
        if (cmdOut != null) {
            CarLifeFrameIO.writeCmdPacket(cmdOut, serviceType, payload);
        }
    }

    private Socket connectSocket(String host, int port, int timeoutMs) throws IOException {
        Socket s = new Socket();
        s.setTcpNoDelay(true);
        s.connect(new InetSocketAddress(host, port), timeoutMs);
        return s;
    }

    private Socket tryConnectOptional(String host, int port) {
        try {
            Socket s = connectSocket(host, port, 1500);
            log("辅助音频通道 " + port + " 已连接");
            return s;
        } catch (IOException e) {
            return null;
        }
    }

    private void startAudioReceiveThread(final Socket socket, final PcmAudioPlayer player,
                                         final boolean isMedia, final String name) {
        if (socket == null) return;
        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean loggedFirstAudio = false;
                try {
                    DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 32768));
                    while (running && !socket.isClosed()) {
                        int w0 = in.readInt();
                        int w1 = in.readInt();
                        int len;
                        int type;

                        if (isAudioServiceType(w1)) {
                            // 8字节帧头: 兼容 [len:2][0:2][type:4] 与 [len:4][type:4]
                            if ((w0 & 0xFFFF) == 0 && (w0 >>> 16) > 0) {
                                len = w0 >>> 16;
                            } else {
                                len = w0;
                            }
                            type = w1;
                        } else {
                            // 12字节帧头: [len:4][timestamp:4][type:4]
                            int w2 = in.readInt();
                            len = w0;
                            type = w2;
                        }

                        if (len < 0 || len > 4 * 1024 * 1024) {
                            log(name + " 帧头异常: len=" + len);
                            break;
                        }

                        byte[] payload = new byte[len];
                        if (len > 0) {
                            in.readFully(payload);
                        }

                        if (isMedia) {
                            if (type == CarLifeProtocol.MSG_MEDIA_INIT) {
                                int[] p = CarLifeMessages.parseAudioInitParams(payload);
                                log("媒体音频初始化: " + p[0] + "Hz, " + p[1] + "ch, " + p[2] + "bit");
                                player.init(p[0], p[1], p[2]);
                            } else if (type == CarLifeProtocol.MSG_MEDIA_DATA
                                    || type == CarLifeProtocol.MSG_MEDIA_NORMAL_DATA) {
                                if (payload.length > 0) {
                                    if (!loggedFirstAudio) {
                                        loggedFirstAudio = true;
                                        log("已开始播放车机媒体音频 (" + payload.length + "B/帧)");
                                    }
                                    player.write(payload);
                                }
                            } else if (type == CarLifeProtocol.MSG_MEDIA_PAUSE || type == CarLifeProtocol.MSG_MEDIA_STOP) {
                                player.pause();
                            } else if (type == CarLifeProtocol.MSG_MEDIA_RESUME_PLAY) {
                                player.resume();
                            }
                        } else {
                            if (type == CarLifeProtocol.MSG_TTS_INIT) {
                                int[] p = CarLifeMessages.parseAudioInitParams(payload);
                                log("导航语音初始化: " + p[0] + "Hz, " + p[1] + "ch, " + p[2] + "bit");
                                player.init(p[0], p[1], p[2]);
                            } else if (type == CarLifeProtocol.MSG_TTS_DATA
                                    || type == CarLifeProtocol.MSG_TTS_NORMAL_DATA) {
                                if (payload.length > 0) {
                                    if (!loggedFirstAudio) {
                                        loggedFirstAudio = true;
                                        log("已开始播放导航语音 (" + payload.length + "B/帧)");
                                    }
                                    player.write(payload);
                                }
                            } else if (type == CarLifeProtocol.MSG_TTS_STOP) {
                                player.pause();
                            }
                        }
                    }
                } catch (IOException e) {
                    if (running) {
                        log(name + " 通道断开: " + e.getMessage());
                    }
                } finally {
                    player.release();
                }
            }
        }, "CarLife-" + name).start();
    }

    private boolean isAudioServiceType(int val) {
        return (val >= 0x00030001 && val <= 0x00030010)
                || (val >= 0x00040001 && val <= 0x00040010);
    }

    private String toHex(byte[] data, int maxLen) {
        if (data == null || data.length == 0) return "";
        int n = Math.min(data.length, maxLen);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            sb.append(String.format("%02X ", data[i] & 0xFF));
        }
        return sb.toString().trim();
    }

    private void closeQuietly(Socket s) {
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void notifyState(boolean connected, String status) {
        if (listener != null) {
            listener.onStateChanged(connected, status);
        }
    }

    private void log(String msg) {
        Log.d("BYDCarLife", msg);
        if (listener != null) {
            listener.onLog(msg);
        }
    }
}
