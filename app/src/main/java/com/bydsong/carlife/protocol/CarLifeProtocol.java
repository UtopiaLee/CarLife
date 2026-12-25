package com.bydsong.carlife.protocol;

/**
 * 百度 CarLife / 小米 CarWith 兼容协议常量定义
 * 基于 CarLife 开放通信协议规范（TCP 6 通道 + Protobuf 载荷）
 */
public final class CarLifeProtocol {
    private CarLifeProtocol() {}

    // 默认 TCP 端口（百度 CarLife / 小米 CarWith 车机端连接手机端服务）
    public static final int PORT_CMD = 7240;
    public static final int PORT_VIDEO = 8240;
    public static final int PORT_AUDIO_MEDIA = 9240;
    public static final int PORT_AUDIO_TTS = 9241;
    public static final int PORT_AUDIO_VR = 9242;
    public static final int PORT_TOUCH = 9340;

    // 帧头长度
    public static final int CMD_HEADER_SIZE = 8;    // [len:2][reserved:2][serviceType:4]
    public static final int MEDIA_HEADER_SIZE = 12; // [len:4][timestamp:4][serviceType:4]

    // ===== Control Channel (7240) 消息类型 =====
    public static final int MSG_CMD_HU_PROTOCOL_VERSION = 0x00018001;
    public static final int MSG_CMD_PROTOCOL_VERSION_MATCH_STATUS = 0x00010002;
    public static final int MSG_CMD_HU_INFO = 0x00018003;
    public static final int MSG_CMD_MD_INFO = 0x00010004;
    public static final int MSG_CMD_HU_BT_OOB_INFO = 0x00018005;
    public static final int MSG_CMD_MD_BT_OOB_INFO = 0x00010006;
    public static final int MSG_CMD_VIDEO_ENCODER_INIT = 0x00018007;
    public static final int MSG_CMD_VIDEO_ENCODER_INIT_DONE = 0x00010008;
    public static final int MSG_CMD_VIDEO_ENCODER_START = 0x00018009;
    public static final int MSG_CMD_VIDEO_ENCODER_PAUSE = 0x0001800A;
    public static final int MSG_CMD_VIDEO_ENCODER_RESET = 0x0001800B;
    public static final int MSG_CMD_VIDEO_ENCODER_FRAME_RATE_CHANGE = 0x0001800C;
    public static final int MSG_CMD_VIDEO_ENCODER_FRAME_RATE_CHANGE_DONE = 0x0001000D;
    public static final int MSG_CMD_PAUSE_MEDIA = 0x0001800E;
    public static final int MSG_CMD_CAR_VELOCITY = 0x0001800F;
    public static final int MSG_CMD_CAR_GPS = 0x00018010;
    public static final int MSG_CMD_CAR_GYROSCOPE = 0x00018011;
    public static final int MSG_CMD_CAR_ACCELERATION = 0x00018012;
    public static final int MSG_CMD_CAR_OIL = 0x00018013;
    public static final int MSG_CMD_LAUNCH_MODE_NORMAL = 0x00018014;
    public static final int MSG_CMD_LAUNCH_MODE_PHONE = 0x00018015;
    public static final int MSG_CMD_LAUNCH_MODE_MAP = 0x00018016;
    public static final int MSG_CMD_LAUNCH_MODE_MUSIC = 0x00018017;
    public static final int MSG_CMD_GO_TO_FOREGROUND = 0x00018018;
    public static final int MSG_CMD_GO_TO_DESKTOP = 0x00010019;
    public static final int MSG_CMD_MIC_RECORD_WAKEUP_START = 0x0001001A;
    public static final int MSG_CMD_MIC_RECORD_END = 0x0001001B;
    public static final int MSG_CMD_MIC_RECORD_RECOG_START = 0x0001001C;
    public static final int MSG_CMD_GO_TO_BACKGROUND = 0x00018020;
    public static final int MSG_CMD_MD_FEATURE_CONFIG_REQUEST = 0x00010051;
    public static final int MSG_CMD_HU_FEATURE_CONFIG_RESPONSE = 0x00018052;
    public static final int MSG_CMD_SCREEN_ON = 0x00010023;
    public static final int MSG_CMD_SCREEN_OFF = 0x00010024;
    public static final int MSG_CMD_SCREEN_USERPRESENT = 0x00010025;
    public static final int MSG_CMD_MODULE_CONTROL = 0x00018025;
    public static final int MSG_CMD_MODULE_STATUS = 0x00010026;
    public static final int MSG_CMD_FOREGROUND = 0x00018026;
    public static final int MSG_CMD_BACKGROUND = 0x00018027;
    public static final int MSG_CMD_STATISTIC_INFO = 0x00018028;
    public static final int MSG_CMD_HU_FEATURE_CONFIG_REQUEST = 0x00018036;
    public static final int MSG_CMD_MD_FEATURE_CONFIG_RESPONSE = 0x00010037;
    public static final int MSG_CMD_VIDEO_ENCODER_JPEG = 0x00018038;
    public static final int MSG_CMD_VIDEO_ENCODER_JPEG_ACK = 0x00010039;
    public static final int MSG_CMD_CONNECT_EXCEPTION = 0x0001003B;
    public static final int MSG_CMD_REQUEST_GO_TO_FOREGROUND = 0x0001003C;
    public static final int MSG_CMD_UI_ACTION_SOUND = 0x0001003D;
    public static final int MSG_CMD_BT_HFP_STATUS_REQUEST = 0x00018040;
    public static final int MSG_CMD_BT_HFP_STATUS_RESPONSE = 0x00010041;
    public static final int MSG_CMD_CAR_DATA_SUBSCRIBE = 0x00010047;
    public static final int MSG_CMD_CAR_DATA_SUBSCRIBE_DONE = 0x00018048;
    public static final int MSG_CMD_NAVI_NEXT_TURN_INFO = 0x0001004B;
    public static final int MSG_CMD_MEDIA_INFO = 0x00010035;
    public static final int MSG_CMD_MEDIA_PROGRESS_BAR = 0x0001003A;
    public static final int MSG_CMD_HU_AUTHEN_REQUEST = 0x0001804D;
    public static final int MSG_CMD_MD_AUTHEN_RESPONSE = 0x0001004E;
    public static final int MSG_CMD_HU_AUTHEN_RESULT = 0x0001804F;
    public static final int MSG_CMD_MD_AUTHEN_RESULT = 0x00010050;

    // ===== Video Channel (8240) 消息类型 =====
    public static final int MSG_VIDEO_DATA = 0x00020001;
    public static final int MSG_VIDEO_HEARTBEAT = 0x00020002;

    // ===== Media Audio Channel (9240) 消息类型 =====
    public static final int MSG_MEDIA_INIT = 0x00030001;
    public static final int MSG_MEDIA_STOP = 0x00030002;
    public static final int MSG_MEDIA_PAUSE = 0x00030003;
    public static final int MSG_MEDIA_RESUME_PLAY = 0x00030004;
    public static final int MSG_MEDIA_SEEK_TO = 0x00030005;
    public static final int MSG_MEDIA_DATA = 0x00030006;
    public static final int MSG_MEDIA_NORMAL_DATA = 0x00030005; // 兼容旧版

    // ===== TTS / 导航播报 Audio Channel (9241) 消息类型 =====
    public static final int MSG_TTS_INIT = 0x00040001;
    public static final int MSG_TTS_STOP = 0x00040002;
    public static final int MSG_TTS_DATA = 0x00040003;
    public static final int MSG_TTS_NORMAL_DATA = 0x00040004; // 兼容旧版

    // ===== Touch Channel (9340) 消息类型 =====
    public static final int MSG_TOUCH_ACTION = 0x00068001;
    public static final int MSG_TOUCH_ACTION_DOWN = 0x00068002;
    public static final int MSG_TOUCH_ACTION_UP = 0x00068003;
    public static final int MSG_TOUCH_ACTION_MOVE = 0x00068004;
    public static final int MSG_TOUCH_SINGLE_CLICK = 0x00068005;
    public static final int MSG_TOUCH_DOUBLE_CLICK = 0x00068006;
    public static final int MSG_TOUCH_LONG_PRESS = 0x00068007;
    public static final int MSG_TOUCH_CAR_HARD_KEY_CODE = 0x00068008;
    public static final int MSG_TOUCH_UI_ACTION_SOUND = 0x00060009;

    // 硬件按键码（CarLife 规范）
    public static final int KEYCODE_HOME = 0x00000001;
    public static final int KEYCODE_PHONE_CALL = 0x00000002;
    public static final int KEYCODE_PHONE_END = 0x00000003;
    public static final int KEYCODE_BACK = 0x0000000E;
    public static final int KEYCODE_SEEK_SUB = 0x0000000F;
    public static final int KEYCODE_SEEK_ADD = 0x00000010;
    public static final int KEYCODE_MEDIA_PLAY_PAUSE = 0x0000001A;
    public static final int KEYCODE_VR_START = 0x0000001C;
    public static final int KEYCODE_NAVI = 0x0000001B;

    // Touch Action 枚举值
    public static final int TOUCH_ACTION_DOWN = 0;
    public static final int TOUCH_ACTION_UP = 1;
    public static final int TOUCH_ACTION_MOVE = 2;

    // 协议版本（CarLife 常用版本 2.0）
    public static final int PROTOCOL_MAJOR_VERSION = 2;
    public static final int PROTOCOL_MINOR_VERSION = 0;

    public static String msgName(int serviceType) {
        switch (serviceType) {
            case MSG_CMD_HU_PROTOCOL_VERSION: return "HU_PROTOCOL_VERSION";
            case MSG_CMD_PROTOCOL_VERSION_MATCH_STATUS: return "PROTOCOL_VERSION_MATCH_STATUS";
            case MSG_CMD_HU_INFO: return "HU_INFO";
            case MSG_CMD_MD_INFO: return "MD_INFO";
            case MSG_CMD_VIDEO_ENCODER_INIT: return "VIDEO_ENCODER_INIT";
            case MSG_CMD_VIDEO_ENCODER_INIT_DONE: return "VIDEO_ENCODER_INIT_DONE";
            case MSG_CMD_VIDEO_ENCODER_START: return "VIDEO_ENCODER_START";
            case MSG_CMD_VIDEO_ENCODER_PAUSE: return "VIDEO_ENCODER_PAUSE";
            case MSG_CMD_VIDEO_ENCODER_RESET: return "VIDEO_ENCODER_RESET";
            case MSG_CMD_GO_TO_FOREGROUND: return "GO_TO_FOREGROUND";
            case MSG_CMD_GO_TO_DESKTOP: return "GO_TO_DESKTOP";
            case MSG_CMD_SCREEN_ON: return "SCREEN_ON";
            case MSG_CMD_SCREEN_OFF: return "SCREEN_OFF";
            case MSG_CMD_MODULE_STATUS: return "MODULE_STATUS";
            case MSG_CMD_MD_FEATURE_CONFIG_RESPONSE: return "MD_FEATURE_CONFIG_RESPONSE";
            case MSG_CMD_CONNECT_EXCEPTION: return "CONNECT_EXCEPTION";
            case MSG_CMD_VIDEO_HEARTBEAT_ALIAS: return "VIDEO_HEARTBEAT";
            case MSG_VIDEO_DATA: return "VIDEO_DATA";
            default: return String.format("0x%08X", serviceType);
        }
    }

    private static final int MSG_CMD_VIDEO_HEARTBEAT_ALIAS = MSG_VIDEO_HEARTBEAT;
}
