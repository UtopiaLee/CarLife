package com.bydsong.carlife.protocol;

import java.io.ByteArrayOutputStream;
import java.io.UnsupportedEncodingException;

/**
 * 极简 Protobuf Wire-Format 编解码器（零依赖，完全兼容 Android 4.2.2）
 * 仅覆盖 CarLife 所需的 Varint (int32/uint32/bool) 与 Length-delimited (string/bytes/submessage)
 */
public final class ProtoBufLite {
    private ProtoBufLite() {}

    public static final int WIRE_VARINT = 0;
    public static final int WIRE_FIXED64 = 1;
    public static final int WIRE_LEN = 2;
    public static final int WIRE_FIXED32 = 5;

    public static final class Writer {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream(128);

        public Writer writeInt32(int fieldNumber, int value) {
            writeTag(fieldNumber, WIRE_VARINT);
            writeRawVarint64(value);
            return this;
        }

        public Writer writeUInt32(int fieldNumber, int value) {
            writeTag(fieldNumber, WIRE_VARINT);
            writeRawVarint32(value);
            return this;
        }

        public Writer writeBool(int fieldNumber, boolean value) {
            writeTag(fieldNumber, WIRE_VARINT);
            out.write(value ? 1 : 0);
            return this;
        }

        public Writer writeString(int fieldNumber, String value) {
            if (value == null) return this;
            try {
                byte[] bytes = value.getBytes("UTF-8");
                writeBytes(fieldNumber, bytes);
            } catch (UnsupportedEncodingException ignored) {
            }
            return this;
        }

        public Writer writeBytes(int fieldNumber, byte[] value) {
            if (value == null) return this;
            writeTag(fieldNumber, WIRE_LEN);
            writeRawVarint32(value.length);
            out.write(value, 0, value.length);
            return this;
        }

        public byte[] toByteArray() {
            return out.toByteArray();
        }

        private void writeTag(int fieldNumber, int wireType) {
            writeRawVarint32((fieldNumber << 3) | wireType);
        }

        private void writeRawVarint32(int value) {
            int v = value;
            while (true) {
                if ((v & ~0x7F) == 0) {
                    out.write(v);
                    return;
                } else {
                    out.write((v & 0x7F) | 0x80);
                    v >>>= 7;
                }
            }
        }

        private void writeRawVarint64(long value) {
            long v = value;
            while (true) {
                if ((v & ~0x7FL) == 0) {
                    out.write((int) v);
                    return;
                } else {
                    out.write(((int) v & 0x7F) | 0x80);
                    v >>>= 7;
                }
            }
        }
    }

    public static final class Reader {
        private final byte[] data;
        private int pos;

        public Reader(byte[] data) {
            this.data = data != null ? data : new byte[0];
            this.pos = 0;
        }

        public boolean hasMore() {
            return pos < data.length;
        }

        public int readTag() {
            if (!hasMore()) return 0;
            return (int) readRawVarint64();
        }

        public static int getFieldNumber(int tag) {
            return tag >>> 3;
        }

        public static int getWireType(int tag) {
            return tag & 0x07;
        }

        public int readInt32() {
            return (int) readRawVarint64();
        }

        public String readString() {
            byte[] bytes = readBytes();
            try {
                return new String(bytes, "UTF-8");
            } catch (UnsupportedEncodingException e) {
                return new String(bytes);
            }
        }

        public byte[] readBytes() {
            int len = (int) readRawVarint64();
            if (len < 0 || pos + len > data.length) {
                pos = data.length;
                return new byte[0];
            }
            byte[] res = new byte[len];
            System.arraycopy(data, pos, res, 0, len);
            pos += len;
            return res;
        }

        public void skipField(int wireType) {
            switch (wireType) {
                case WIRE_VARINT:
                    readRawVarint64();
                    break;
                case WIRE_FIXED64:
                    pos = Math.min(data.length, pos + 8);
                    break;
                case WIRE_LEN:
                    int len = (int) readRawVarint64();
                    pos = Math.min(data.length, pos + Math.max(0, len));
                    break;
                case WIRE_FIXED32:
                    pos = Math.min(data.length, pos + 4);
                    break;
                default:
                    pos = data.length;
                    break;
            }
        }

        private long readRawVarint64() {
            long result = 0;
            int shift = 0;
            while (pos < data.length && shift < 64) {
                byte b = data[pos++];
                result |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) {
                    return result;
                }
                shift += 7;
            }
            return result;
        }
    }
}
