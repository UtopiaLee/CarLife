package com.bydsong.carlife.video;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.view.Surface;

import java.nio.ByteBuffer;

/**
 * 兼容 Android 4.2.2 (API 17) 的 H.264 硬件解码器
 * 使用经典 getInputBuffers / getOutputBuffers API，直接渲染到 SurfaceView。
 */
public class H264Decoder {
    private static final String MIME_AVC = "video/avc";

    private MediaCodec codec;
    private ByteBuffer[] inputBuffers;
    private final MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
    private volatile boolean started = false;
    private int width;
    private int height;
    // 缓存最近一次收到的 SPS/PPS 配置帧，切回桌面重建解码器时立即重喂，确保秒出画面
    private byte[] lastSpsPps = null;

    public synchronized boolean start(Surface surface, int width, int height) {
        stop();
        if (surface == null || !surface.isValid()) {
            return false;
        }
        this.width = width > 0 ? width : 800;
        this.height = height > 0 ? height : 480;
        try {
            codec = MediaCodec.createDecoderByType(MIME_AVC);
            MediaFormat format = MediaFormat.createVideoFormat(MIME_AVC, this.width, this.height);
            // 降低老款车机硬件解码缓冲延迟
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, this.width * this.height);
            codec.configure(format, surface, null, 0);
            codec.start();
            inputBuffers = codec.getInputBuffers();
            started = true;
            if (lastSpsPps != null && lastSpsPps.length > 0) {
                feedBufferLocked(lastSpsPps, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG);
            }
            return true;
        } catch (Throwable t) {
            stop();
            return false;
        }
    }

    public synchronized void clearCachedConfig() {
        lastSpsPps = null;
    }

    public synchronized void decodeFrame(byte[] data, long presentationTimeUs) {
        if (data == null || data.length == 0) {
            return;
        }
        boolean isCfg = isConfigNal(data);
        if (isCfg) {
            lastSpsPps = new byte[data.length];
            System.arraycopy(data, 0, lastSpsPps, 0, data.length);
        }
        if (!started || codec == null) {
            return;
        }
        try {
            feedBufferLocked(data, presentationTimeUs, isCfg ? MediaCodec.BUFFER_FLAG_CODEC_CONFIG : 0);

            int outIndex = codec.dequeueOutputBuffer(bufferInfo, 0);
            while (outIndex >= 0 || outIndex == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED
                    || outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (outIndex >= 0) {
                    codec.releaseOutputBuffer(outIndex, true);
                }
                outIndex = codec.dequeueOutputBuffer(bufferInfo, 0);
            }
        } catch (Throwable ignored) {
        }
    }

    private void feedBufferLocked(byte[] data, long presentationTimeUs, int flags) {
        int inIndex = codec.dequeueInputBuffer(10000);
        if (inIndex >= 0) {
            ByteBuffer inBuf = inputBuffers[inIndex];
            inBuf.clear();
            if (data.length > inBuf.capacity()) {
                codec.queueInputBuffer(inIndex, 0, 0, presentationTimeUs, 0);
            } else {
                inBuf.put(data);
                codec.queueInputBuffer(inIndex, 0, data.length, presentationTimeUs, flags);
            }
        }
    }

    /**
     * 判断是否为 SPS (7) 或 PPS (8) 配置 NAL 单元
     */
    private boolean isConfigNal(byte[] data) {
        if (data.length < 5) return false;
        int nalType = -1;
        if (data[0] == 0 && data[1] == 0 && data[2] == 0 && data[3] == 1) {
            nalType = data[4] & 0x1F;
        } else if (data[0] == 0 && data[1] == 0 && data[2] == 1) {
            nalType = data[3] & 0x1F;
        }
        return nalType == 7 || nalType == 8;
    }

    public synchronized void stop() {
        started = false;
        inputBuffers = null;
        if (codec != null) {
            try {
                codec.stop();
            } catch (Throwable ignored) {
            }
            try {
                codec.release();
            } catch (Throwable ignored) {
            }
            codec = null;
        }
    }

    public boolean isStarted() {
        return started;
    }

    public int getWidth() {
        return width;
    }

    public int getHeight() {
        return height;
    }
}
