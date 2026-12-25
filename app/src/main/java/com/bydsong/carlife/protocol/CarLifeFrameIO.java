package com.bydsong.carlife.protocol;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * CarLife 控制通道(8字节头) & 媒体通道(12字节头) 二进制帧读写器
 *
 * 控制/触控通道帧格式（Big-Endian）：
 *   [0..1] uint16 payloadLength
 *   [2..3] uint16 reserved (0)
 *   [4..7] uint32 serviceType
 *   [8..]  byte[payloadLength] protobuf payload
 *
 * 视频/音频通道帧格式（Big-Endian）：
 *   [0..3] uint32 payloadLength
 *   [4..7] uint32 timestamp
 *   [8..11] uint32 serviceType
 *   [12..] byte[payloadLength] raw H.264 / PCM payload
 */
public final class CarLifeFrameIO {
    private CarLifeFrameIO() {}

    public static final class CmdPacket {
        public final int serviceType;
        public final byte[] payload;

        public CmdPacket(int serviceType, byte[] payload) {
            this.serviceType = serviceType;
            this.payload = payload;
        }
    }

    public static final class MediaPacket {
        public final int serviceType;
        public final int timestamp;
        public final byte[] payload;

        public MediaPacket(int serviceType, int timestamp, byte[] payload) {
            this.serviceType = serviceType;
            this.timestamp = timestamp;
            this.payload = payload;
        }
    }

    public static void writeCmdPacket(OutputStream out, int serviceType, byte[] payload) throws IOException {
        int len = payload != null ? payload.length : 0;
        DataOutputStream dos = (out instanceof DataOutputStream) ? (DataOutputStream) out : new DataOutputStream(out);
        synchronized (dos) {
            dos.writeShort(len & 0xFFFF);
            dos.writeShort(0);
            dos.writeInt(serviceType);
            if (len > 0) {
                dos.write(payload, 0, len);
            }
            dos.flush();
        }
    }

    public static CmdPacket readCmdPacket(InputStream in) throws IOException {
        DataInputStream dis = (in instanceof DataInputStream) ? (DataInputStream) in : new DataInputStream(in);
        int len = dis.readUnsignedShort();
        dis.readUnsignedShort(); // reserved
        int serviceType = dis.readInt();
        byte[] payload = new byte[len];
        if (len > 0) {
            dis.readFully(payload);
        }
        return new CmdPacket(serviceType, payload);
    }

    public static MediaPacket readMediaPacket(InputStream in) throws IOException {
        DataInputStream dis = (in instanceof DataInputStream) ? (DataInputStream) in : new DataInputStream(in);
        int len = dis.readInt();
        int timestamp = dis.readInt();
        int serviceType = dis.readInt();
        if (len < 0 || len > 8 * 1024 * 1024) {
            throw new IOException("Invalid media frame length: " + len);
        }
        byte[] payload = new byte[len];
        if (len > 0) {
            dis.readFully(payload);
        }
        return new MediaPacket(serviceType, timestamp, payload);
    }
}
