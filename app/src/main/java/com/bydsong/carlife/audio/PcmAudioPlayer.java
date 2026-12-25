package com.bydsong.carlife.audio;

import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;

/**
 * 兼容 Android 4.2.2 (API 17) 的 PCM 音频播放器
 * 用于播放 CarLife 9240 (媒体音乐) 与 9241 (导航语音 TTS) 通道发来的原始 PCM 数据。
 */
public class PcmAudioPlayer {
    private AudioTrack audioTrack;
    private int currentSampleRate = 0;
    private int currentChannels = 0;
    private int currentBits = 0;

    public synchronized void init(int sampleRate, int channels, int bits) {
        if (sampleRate <= 0) sampleRate = 44100;
        if (channels <= 0) channels = 2;
        if (bits <= 0) bits = 16;

        if (audioTrack != null
                && currentSampleRate == sampleRate
                && currentChannels == channels
                && currentBits == bits) {
            if (audioTrack.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
                try {
                    audioTrack.play();
                } catch (Throwable ignored) {
                }
            }
            return;
        }

        release();
        int channelMask = (channels == 1)
                ? AudioFormat.CHANNEL_OUT_MONO
                : AudioFormat.CHANNEL_OUT_STEREO;
        int encoding = (bits == 8)
                ? AudioFormat.ENCODING_PCM_8BIT
                : AudioFormat.ENCODING_PCM_16BIT;

        int minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, encoding);
        if (minBuf <= 0) {
            minBuf = sampleRate * channels * (bits / 8) / 10;
        }
        int bufSize = Math.max(minBuf * 2, 8192);

        try {
            audioTrack = new AudioTrack(
                    AudioManager.STREAM_MUSIC,
                    sampleRate,
                    channelMask,
                    encoding,
                    bufSize,
                    AudioTrack.MODE_STREAM
            );
            audioTrack.play();
            currentSampleRate = sampleRate;
            currentChannels = channels;
            currentBits = bits;
        } catch (Throwable t) {
            release();
        }
    }

    public synchronized void write(byte[] pcm) {
        if (pcm == null || pcm.length == 0) return;
        if (audioTrack == null) {
            init(44100, 2, 16);
        }
        if (audioTrack != null) {
            try {
                if (audioTrack.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
                    audioTrack.play();
                }
                audioTrack.write(pcm, 0, pcm.length);
            } catch (Throwable ignored) {
            }
        }
    }

    public synchronized void pause() {
        if (audioTrack != null) {
            try {
                audioTrack.pause();
                audioTrack.flush();
            } catch (Throwable ignored) {
            }
        }
    }

    public synchronized void resume() {
        if (audioTrack != null) {
            try {
                audioTrack.play();
            } catch (Throwable ignored) {
            }
        }
    }

    public synchronized void release() {
        currentSampleRate = 0;
        currentChannels = 0;
        currentBits = 0;
        if (audioTrack != null) {
            try {
                audioTrack.stop();
            } catch (Throwable ignored) {
            }
            try {
                audioTrack.release();
            } catch (Throwable ignored) {
            }
            audioTrack = null;
        }
    }
}
