package com.bydsong.carlife.protocol;

/**
 * CarLife Protobuf 消息构造与解析辅助类
 */
public final class CarLifeMessages {
    private CarLifeMessages() {}

    /**
     * CarlifeProtocolVersion:
     *   required int32 majorVersion = 1;
     *   required int32 minorVersion = 2;
     */
    public static byte[] buildProtocolVersion(int major, int minor) {
        return new ProtoBufLite.Writer()
                .writeInt32(1, major)
                .writeInt32(2, minor)
                .toByteArray();
    }

    /**
     * CarlifeProtocolVersionMatchStatus:
     *   required int32 matchStatus = 1; (1 = MATCH, 2 = NOT_MATCH)
     */
    public static int parseProtocolMatchStatus(byte[] payload) {
        ProtoBufLite.Reader r = new ProtoBufLite.Reader(payload);
        while (r.hasMore()) {
            int tag = r.readTag();
            int field = ProtoBufLite.Reader.getFieldNumber(tag);
            int wire = ProtoBufLite.Reader.getWireType(tag);
            if (field == 1 && wire == ProtoBufLite.WIRE_VARINT) {
                return r.readInt32();
            }
            r.skipField(wire);
        }
        return -1;
    }

    /**
     * CarlifeDeviceInfo (HU_INFO):
     *   optional string os = 1;
     *   optional string board = 2;
     *   optional string bootloader = 3;
     *   optional string brand = 4;
     *   optional string cpu_abi = 5;
     *   optional string cpu_abi2 = 6;
     *   optional string device = 7;
     *   optional string display = 8;
     *   optional string fingerprint = 9;
     *   optional string hardware = 10;
     *   optional string host = 11;
     *   optional string cid = 12;
     *   optional string manufacturer = 13;
     *   optional string model = 14;
     *   optional string product = 15;
     *   optional string serial = 16;
     *   optional string codename = 17;
     *   optional string incremental = 18;
     *   optional string release = 19;
     *   optional string sdk = 20;
     *   optional int32 sdk_int = 21;
     *   optional string token = 22;
     *   optional string btaddress = 23;
     */
    public static byte[] buildHuInfo(String btAddress) {
        ProtoBufLite.Writer w = new ProtoBufLite.Writer()
                .writeString(1, "Android")
                .writeString(4, "BYD")
                .writeString(7, "BYD_SONG_2016")
                .writeString(12, "20022100") // 通用车机渠道号
                .writeString(13, "BYD")
                .writeString(14, "Song-2016-CarPad")
                .writeString(19, android.os.Build.VERSION.RELEASE)
                .writeString(20, String.valueOf(android.os.Build.VERSION.SDK_INT))
                .writeInt32(21, android.os.Build.VERSION.SDK_INT);
        if (btAddress != null && btAddress.length() > 0) {
            w.writeString(23, btAddress);
        }
        return w.toByteArray();
    }

    /**
     * CarlifeVideoEncoderInfo (VIDEO_ENCODER_INIT):
     *   required int32 width = 1;
     *   required int32 height = 2;
     *   required int32 frameRate = 3;
     */
    public static byte[] buildVideoEncoderInit(int width, int height, int fps) {
        return new ProtoBufLite.Writer()
                .writeInt32(1, width)
                .writeInt32(2, height)
                .writeInt32(3, fps)
                .toByteArray();
    }

    /**
     * CarlifeFeatureConfigList (HU_FEATURE_CONFIG_REQUEST)
     * 仅在蓝牙模式发送 AUDIO_TRANSMISSION_MODE=1；车机直出模式使用标准独立音轨模式 (2)
     * 0 = 独立通道(旧版), 1 = 蓝牙通道, 2 = 独立通道(新版 CarLife+)
     */
    public static byte[] buildFeatureConfigRequest(boolean useBluetoothAudio) {
        byte[] itemFocusUi = new ProtoBufLite.Writer()
                .writeString(1, "FOCUS_UI")
                .writeInt32(2, 0)
                .toByteArray();
        byte[] itemAudioMode = new ProtoBufLite.Writer()
                .writeString(1, "AUDIO_TRANSMISSION_MODE")
                .writeInt32(2, useBluetoothAudio ? 1 : 2)
                .toByteArray();
        byte[] itemBluetoothInternalUi = new ProtoBufLite.Writer()
                .writeString(1, "BLUETOOTH_INTERNAL_UI")
                .writeInt32(2, 1)
                .toByteArray();

        return new ProtoBufLite.Writer()
                .writeInt32(1, 3)
                .writeBytes(2, itemFocusUi)
                .writeBytes(2, itemAudioMode)
                .writeBytes(2, itemBluetoothInternalUi)
                .toByteArray();
    }

    /**
     * 解析音频初始化参数 (CarlifeMusicInitParameters / CarlifeTTSInitParameters):
     *   required int32 sampleRate = 1;
     *   required int32 channelConfig = 2; (1=单声道, 2=双声道)
     *   required int32 sampleFormat = 3;  (8=8bit, 16=16bit)
     */
    public static int[] parseAudioInitParams(byte[] payload) {
        int[] params = new int[] { 44100, 2, 16 };
        ProtoBufLite.Reader r = new ProtoBufLite.Reader(payload);
        while (r.hasMore()) {
            int tag = r.readTag();
            int field = ProtoBufLite.Reader.getFieldNumber(tag);
            int wire = ProtoBufLite.Reader.getWireType(tag);
            if (wire == ProtoBufLite.WIRE_VARINT) {
                int val = r.readInt32();
                if (field == 1 && val > 0) params[0] = val;
                else if (field == 2 && val > 0) params[1] = val;
                else if (field == 3 && val > 0) params[2] = val;
            } else {
                r.skipField(wire);
            }
        }
        return params;
    }

    /**
     * CarlifeTouchAction:
     *   required int32 action = 1; // 0=DOWN, 1=UP, 2=MOVE
     *   required int32 x = 2;
     *   required int32 y = 3;
     */
    public static byte[] buildTouchAction(int action, int x, int y) {
        return new ProtoBufLite.Writer()
                .writeInt32(1, action)
                .writeInt32(2, x)
                .writeInt32(3, y)
                .toByteArray();
    }

    /**
     * CarlifeTouchSinglePoint (用于 ACTION_DOWN / ACTION_UP / ACTION_MOVE 单点消息):
     *   required int32 x = 1;
     *   required int32 y = 2;
     */
    public static byte[] buildTouchSinglePoint(int x, int y) {
        return new ProtoBufLite.Writer()
                .writeInt32(1, x)
                .writeInt32(2, y)
                .toByteArray();
    }

    /**
     * CarlifeCarHardKeyCode:
     *   required int32 keycode = 1;
     */
    public static byte[] buildHardKeyCode(int keycode) {
        return new ProtoBufLite.Writer()
                .writeInt32(1, keycode)
                .toByteArray();
    }

    /**
     * 解析 CarlifeVideoEncoderInfo (VIDEO_ENCODER_INIT_DONE)
     */
    public static int[] parseVideoEncoderInfo(byte[] payload) {
        int[] info = new int[] { 0, 0, 0 }; // width, height, fps
        ProtoBufLite.Reader r = new ProtoBufLite.Reader(payload);
        while (r.hasMore()) {
            int tag = r.readTag();
            int field = ProtoBufLite.Reader.getFieldNumber(tag);
            int wire = ProtoBufLite.Reader.getWireType(tag);
            if (wire == ProtoBufLite.WIRE_VARINT) {
                int val = r.readInt32();
                if (field == 1) info[0] = val;
                else if (field == 2) info[1] = val;
                else if (field == 3) info[2] = val;
            } else {
                r.skipField(wire);
            }
        }
        return info;
    }

    /**
     * 从 MD_INFO 中尽量解析出手机品牌/型号用于日志展示
     */
    public static String parseMdInfoSummary(byte[] payload) {
        String brand = "";
        String model = "";
        String release = "";
        ProtoBufLite.Reader r = new ProtoBufLite.Reader(payload);
        while (r.hasMore()) {
            int tag = r.readTag();
            int field = ProtoBufLite.Reader.getFieldNumber(tag);
            int wire = ProtoBufLite.Reader.getWireType(tag);
            if (wire == ProtoBufLite.WIRE_LEN) {
                if (field == 4) brand = r.readString();
                else if (field == 14) model = r.readString();
                else if (field == 19) release = r.readString();
                else r.skipField(wire);
            } else {
                r.skipField(wire);
            }
        }
        return (brand + " " + model + " (Android " + release + ")").trim();
    }
}
