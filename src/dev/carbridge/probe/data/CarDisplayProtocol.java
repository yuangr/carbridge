// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.os.IBinder;

/**
 * Shared Binder protocol constants between {@link CarDisplayDaemon} (running at UID 2000 via
 * Shizuku/ADB) and in-app {@link CarDisplayController}.
 */
public final class CarDisplayProtocol {

    public static final String DESCRIPTOR = "dev.carbridge.probe.ICarDisplayDaemon";
    public static final String AUTHORITY = "dev.carbridge.probe.shizuku";
    public static final String METHOD_REGISTER_DISPLAY_DAEMON = "registerDisplayDaemon";
    public static final String EXTRA_DAEMON_BINDER = "daemon";
    public static final String EXTRA_APP_TOKEN = "app_token";
    public static final String EXTRA_REG_TOKEN = "reg_token";
    public static final int PROTOCOL_VERSION_V3 = 3;
    public static final int PROTOCOL_VERSION_V4 = 4;
    public static final int PROTOCOL_VERSION_V5 = 5;
    public static final int PROTOCOL_VERSION_V6 = 6;
    public static final int PROTOCOL_VERSION_V7 = 7;
    public static final int PROTOCOL_VERSION_SELF_UPGRADE = 8;
    public static final int PROTOCOL_VERSION_TELEPHONY_IPC = 9;
    public static final int PROTOCOL_VERSION_TELEPHONY_REDIRECT = 10;
    public static final int PROTOCOL_VERSION_IAUDIO_REDIRECT = 11;
    public static final int PROTOCOL_VERSION_COMM_AUDIO_MIX = 12;
    public static final int PROTOCOL_VERSION_CONTEXT_POLICY_SINK = 13;
    public static final int PROTOCOL_VERSION_COMM_NAV_DUCK = 14;
    public static final int PROTOCOL_VERSION_ONE_CLICK_GRANT = 15;
    public static final int PROTOCOL_VERSION_HEADLESS_BRIGHTNESS_GUARD = 16;
    public static final int PROTOCOL_VERSION_FAST_HEADLESS_FOCUS = 17;
    public static final int PROTOCOL_VERSION_GNSS_LOCATION_PERM = 18;
    public static final int PROTOCOL_VERSION_SHELL_TIMEOUT_AND_AUDIO_LOCK = 19;
    public static final int PROTOCOL_VERSION_DISPLAY_CONTROL_POWER_OFF = 20;
    public static final int PROTOCOL_VERSION_VOICE_ASSIST_AND_COMPAT_FIX = 21;
    public static final int PROTOCOL_VERSION_FREEFORM_LANDSCAPE_DIAG = 22;
    public static final int PROTOCOL_VERSION_FULLSCREEN_SWITCH_AND_NAV_FIX = 23;
    public static final int PROTOCOL_VERSION_SHELL_DEVNULL_FIX = 24;
    public static final int PROTOCOL_VERSION_VOIP_CALL_BRIDGE = 25;
    public static final int PROTOCOL_VERSION_DAEMON_BUILD_STAMP = 26;
    public static final int PROTOCOL_VERSION_FRESH_SLEEP_REASON = 27;
    public static final int PROTOCOL_VERSION_BILIBILI_LANDSCAPE_MODE = 28;
    public static final int PROTOCOL_VERSION_ROTARY_SCROLL_AND_AUTO_VIDEO = 29;
    public static final int PROTOCOL_VERSION_V0835_MEDIA_BACK = 30;
    public static final int PROTOCOL_VERSION_TOUCH_BLANKING = 32;
    public static final int PROTOCOL_VERSION_DUAL_APP_DISPLAY = 33;
    public static final int PROTOCOL_VERSION = PROTOCOL_VERSION_DUAL_APP_DISPLAY;
    public static final int DAEMON_BUILD_REVISION = 858;

    public static final int WAKE_MODE_FAILED = 0;
    public static final int WAKE_MODE_INDEPENDENT_GROUP = 1;
    public static final int WAKE_MODE_SHARED_GROUP0 = 2;
    public static final int WAKE_MODE_SHARED_TOUCH_REQUIRED = 3;

    public static final int TX_PING = IBinder.FIRST_CALL_TRANSACTION;
    public static final int TX_CREATE_VIRTUAL_DISPLAY = IBinder.FIRST_CALL_TRANSACTION + 1;
    public static final int TX_SET_SURFACE = IBinder.FIRST_CALL_TRANSACTION + 2;
    public static final int TX_RESIZE_DISPLAY = IBinder.FIRST_CALL_TRANSACTION + 3;
    public static final int TX_RELEASE_DISPLAY = IBinder.FIRST_CALL_TRANSACTION + 4;
    public static final int TX_INJECT_MOTION = IBinder.FIRST_CALL_TRANSACTION + 5;
    public static final int TX_INJECT_KEY = IBinder.FIRST_CALL_TRANSACTION + 6;
    public static final int TX_LAUNCH_ACTIVITY = IBinder.FIRST_CALL_TRANSACTION + 7;
    public static final int TX_SHUTDOWN = IBinder.FIRST_CALL_TRANSACTION + 8;
    public static final int TX_START_AUDIO_CAPTURE = IBinder.FIRST_CALL_TRANSACTION + 9;
    public static final int TX_STOP_AUDIO_CAPTURE = IBinder.FIRST_CALL_TRANSACTION + 10;
    public static final int TX_SET_PHYSICAL_SCREEN_POWER = IBinder.FIRST_CALL_TRANSACTION + 11;
    public static final int TX_WAKE_UP_DEVICE = IBinder.FIRST_CALL_TRANSACTION + 12;
    public static final int TX_CREATE_SECONDARY_DISPLAY = IBinder.FIRST_CALL_TRANSACTION + 13;
    public static final int TX_SET_FONT_SCALE = IBinder.FIRST_CALL_TRANSACTION + 14;
    public static final int TX_GRANT_WRITE_SECURE_SETTINGS = IBinder.FIRST_CALL_TRANSACTION + 15;
    public static final int TX_SET_HEADLESS_WAKE_LOCK = IBinder.FIRST_CALL_TRANSACTION + 16;
    public static final int TX_GET_LAST_SLEEP_REASON = IBinder.FIRST_CALL_TRANSACTION + 17;
    public static final int TX_WAKE_UP_VIRTUAL_DISPLAY = IBinder.FIRST_CALL_TRANSACTION + 18;
    public static final int TX_START_NAV_AUDIO_CAPTURE = IBinder.FIRST_CALL_TRANSACTION + 19;
    public static final int TX_STOP_NAV_AUDIO_CAPTURE = IBinder.FIRST_CALL_TRANSACTION + 20;
    public static final int TX_PROBE_PSTN_CALL_AUDIO = IBinder.FIRST_CALL_TRANSACTION + 21;
    public static final int TX_INJECT_KEY_META = IBinder.FIRST_CALL_TRANSACTION + 22;
    public static final int TX_LAUNCH_CAR_MODE_APP = IBinder.FIRST_CALL_TRANSACTION + 23;
    public static final int TX_GRANT_MOCK_LOCATION = IBinder.FIRST_CALL_TRANSACTION + 24;
    public static final int TX_SELF_UPGRADE = IBinder.FIRST_CALL_TRANSACTION + 25;
    public static final int TX_START_PSTN_CALL_AUDIO = IBinder.FIRST_CALL_TRANSACTION + 26;
    public static final int TX_STOP_PSTN_CALL_AUDIO = IBinder.FIRST_CALL_TRANSACTION + 27;
    public static final int TX_GRANT_ALL_APP_PERMS = IBinder.FIRST_CALL_TRANSACTION + 28;
    public static final int TX_GET_LOCAL_BT_MAC = IBinder.FIRST_CALL_TRANSACTION + 29;
    public static final int TX_INSPECT_DISPLAY_TOP_ACTIVITY = IBinder.FIRST_CALL_TRANSACTION + 30;
    public static final int TX_CONFIGURE_VOIP_CALL_BRIDGE = IBinder.FIRST_CALL_TRANSACTION + 31;
    public static final int TX_SET_WECHAT_CALL_HINT = IBinder.FIRST_CALL_TRANSACTION + 32;
    public static final int TX_QUERY_VOIP_CALL_AUDIO_READY = IBinder.FIRST_CALL_TRANSACTION + 33;
    public static final int TX_ATTACH_VOIP_CALL_AUDIO = IBinder.FIRST_CALL_TRANSACTION + 34;
    public static final int TX_STOP_VOIP_CALL_AUDIO = IBinder.FIRST_CALL_TRANSACTION + 35;
    public static final int TX_INJECT_SCROLL = IBinder.FIRST_CALL_TRANSACTION + 36;
    public static final int TX_INJECT_PINCH = IBinder.FIRST_CALL_TRANSACTION + 37;
    public static final int TX_PREWARM_VIDEO_COMPAT = IBinder.FIRST_CALL_TRANSACTION + 38;
    public static final int TX_QUERY_ACTIVE_VIDEO_PACKAGES = IBinder.FIRST_CALL_TRANSACTION + 39;
    public static final int TX_DISPATCH_MEDIA_PLAY = IBinder.FIRST_CALL_TRANSACTION + 40;
    public static final int TX_INJECT_BACK_SMART = IBinder.FIRST_CALL_TRANSACTION + 41;
    public static final int TX_LAUNCH_VIEW_URI_ON_DISPLAY = IBinder.FIRST_CALL_TRANSACTION + 42;
    public static final int TX_CREATE_APP_DISPLAY = IBinder.FIRST_CALL_TRANSACTION + 43;
    public static final int TX_RESIZE_APP_DISPLAY = IBinder.FIRST_CALL_TRANSACTION + 44;
    public static final int TX_SET_APP_DISPLAY_SURFACE = IBinder.FIRST_CALL_TRANSACTION + 45;

    private CarDisplayProtocol() {}
}
