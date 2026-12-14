// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import dev.carbridge.probe.domain.CarDisplayLayout;
import dev.carbridge.probe.domain.CarPlayTouchMapper;
import dev.carbridge.probe.domain.Iap2RouteGuidanceHelper;
import dev.carbridge.probe.domain.RtspRunState;
import dev.carbridge.probe.domain.StreamSetupProbe;
import dev.carbridge.probe.domain.VerifiedChannel;

/**
 * Typed SharedPreferences repository preserving all legacy {@code carbridge_device_prefs} keys
 * while adding theme and developer-mode preferences for the v0.2.0 consumer UI.
 */
public final class AppPreferences {

    public static final String PREFS_NAME = "carbridge_device_prefs";

    public static final int THEME_DARK = 0;
    public static final int THEME_SYSTEM = 1;
    public static final int THEME_LIGHT = 2;

    private static final String PREF_LAST_VERIFIED_PEER = "last_verified_peer";
    private static final String PREF_DEBUG_RTSP_HOST = "debug_rtsp_host";
    private static final String PREF_CONTROLLER_BT_MAC = "controller_bt_mac";
    private static final String PREF_MIRROR_PHONE_SCREEN = "mirror_phone_screen";
    private static final String PREF_FORCE_LANDSCAPE = "force_landscape";
    private static final String PREF_PRESERVE_BT_AUDIO = "preserve_bt_audio_hfp";
    private static final String PREF_CARPLAY_WIFI_AUDIO = "carplay_wifi_audio";
    private static final String PREF_MIRROR_SCALE_MODE = "mirror_scale_mode";
    private static final String PREF_BMW_WIFI_SSID = "bmw_wifi_ssid";
    private static final String PREF_BMW_WIFI_PASS = "bmw_wifi_pass";
    private static final String PREF_LAST_DISPLAY_W = "last_negotiated_display_w";
    private static final String PREF_LAST_DISPLAY_H = "last_negotiated_display_h";
    private static final String PREF_VEHICLE_GNSS_INJECTION = "vehicle_gnss_injection_v1";
    private static final String PREF_UI_THEME_MODE = "ui_theme_mode";
    private static final String PREF_DEVELOPER_MODE = "developer_mode_enabled";
    private static final String PREF_HIGH_FPS_MODE_V2 = "smooth_60fps_v2";
    private static final String PREF_ADAPTIVE_CRUISE_FPS = "carplay_adaptive_cruise_fps";
    private static final String PREF_PREFER_HEVC = "prefer_hevc_v1";
    private static final String PREF_CLUSTER_MAP_ALT_SCREEN = "cluster_map_alt_screen_v1";
    private static final String PREF_INDEPENDENT_NAV_AUDIO = "independent_nav_audio_v1";
    private static final String PREF_CAR_MIC_UPLINK = "car_mic_uplink_v1";
    private static final String PREF_SPLIT_SCREEN_ENABLED = "carplay_split_screen_enabled";
    private static final String PREF_AUTO_LAUNCH_SPLIT = "carplay_auto_launch_split_apps";
    private static final String PREF_CAR_FONT_SCALE = "carplay_font_scale";
    private static final String PREF_PRIMARY_CARD_ZOOM = "carplay_primary_card_zoom";
    private static final String PREF_DISPLAY_SCALE_MODE = "carplay_display_scale_mode_v1";

    private AppPreferences() {}

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static void saveLastVerifiedPeer(Context ctx, String address) {
        if (ctx == null || !VerifiedChannel.matches(address)) return;
        try {
            prefs(ctx).edit().putString(PREF_LAST_VERIFIED_PEER, address).apply();
        } catch (Exception ignored) {}
    }

    public static String loadLastVerifiedPeer(Context ctx) {
        if (ctx == null) return BluetoothTransport.UNBONDED_PLACEHOLDER_ADDRESS;
        try {
            String saved = prefs(ctx).getString(PREF_LAST_VERIFIED_PEER, null);
            if (VerifiedChannel.matches(saved)
                    && !BluetoothTransport.UNBONDED_PLACEHOLDER_ADDRESS.equalsIgnoreCase(saved)) {
                return saved;
            }
        } catch (Exception ignored) {}
        return BluetoothTransport.UNBONDED_PLACEHOLDER_ADDRESS;
    }

    public static String loadDebugRtspHost(Context ctx) {
        if (ctx == null) return "";
        try {
            String v = prefs(ctx).getString(PREF_DEBUG_RTSP_HOST, "");
            return v != null ? v : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    public static void saveDebugRtspHost(Context ctx, String host) {
        if (ctx == null) return;
        try {
            prefs(ctx).edit().putString(PREF_DEBUG_RTSP_HOST, host == null ? "" : host.trim()).apply();
        } catch (Exception ignored) {}
    }

    public static String loadControllerBtMac(Context ctx) {
        if (ctx == null) return "";
        try {
            String v = prefs(ctx).getString(PREF_CONTROLLER_BT_MAC, "");
            return v != null ? v : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    public static void saveControllerBtMac(Context ctx, String mac) {
        if (ctx == null) return;
        try {
            String normalized = RtspRunState.normalizeControllerDeviceId(mac);
            String val = (mac == null || mac.trim().isEmpty())
                ? ""
                : (normalized != null ? normalized : mac.trim());
            prefs(ctx).edit().putString(PREF_CONTROLLER_BT_MAC, val).apply();
        } catch (Exception ignored) {}
    }

    public static boolean loadMirrorPhoneScreen(Context ctx) {
        if (ctx == null) return true;
        try {
            return prefs(ctx).getBoolean(PREF_MIRROR_PHONE_SCREEN, true);
        } catch (Exception ignored) {
            return true;
        }
    }

    public static void saveMirrorPhoneScreen(Context ctx, boolean enabled) {
        if (ctx == null) return;
        try {
            prefs(ctx).edit().putBoolean(PREF_MIRROR_PHONE_SCREEN, enabled).apply();
        } catch (Exception ignored) {}
    }

    public static boolean loadForceLandscape(Context ctx) {
        if (ctx == null) return true;
        try {
            return prefs(ctx).getBoolean(PREF_FORCE_LANDSCAPE, true);
        } catch (Exception ignored) {
            return true;
        }
    }

    public static void saveForceLandscape(Context ctx, boolean enabled) {
        if (ctx == null) return;
        try {
            prefs(ctx).edit().putBoolean(PREF_FORCE_LANDSCAPE, enabled).apply();
            syncRuntimeOptions(ctx);
        } catch (Exception ignored) {}
    }

    public static boolean loadPreserveBtAudio(Context ctx) {
        if (ctx == null) return true;
        try {
            return prefs(ctx).getBoolean(PREF_PRESERVE_BT_AUDIO, true);
        } catch (Exception ignored) {
            return true;
        }
    }

    public static void savePreserveBtAudio(Context ctx, boolean enabled) {
        if (ctx == null) return;
        try {
            prefs(ctx).edit().putBoolean(PREF_PRESERVE_BT_AUDIO, enabled).apply();
            syncRuntimeOptions(ctx);
        } catch (Exception ignored) {}
    }

    public static boolean loadCarPlayWifiAudio(Context ctx) {
        if (ctx == null) return true;
        try {
            return prefs(ctx).getBoolean(PREF_CARPLAY_WIFI_AUDIO, true);
        } catch (Exception ignored) {
            return true;
        }
    }

    public static void saveCarPlayWifiAudio(Context ctx, boolean enabled) {
        if (ctx == null) return;
        try {
            prefs(ctx).edit().putBoolean(PREF_CARPLAY_WIFI_AUDIO, enabled).apply();
            syncRuntimeOptions(ctx);
        } catch (Exception ignored) {}
    }

    public static int loadMirrorScaleIndex(Context ctx) {
        if (ctx == null) return 0;
        try {
            int idx = prefs(ctx).getInt(PREF_MIRROR_SCALE_MODE, 0);
            return (idx >= 0 && idx <= 3) ? idx : 0;
        } catch (Exception ignored) {
            return 0;
        }
    }

    public static void saveMirrorScaleIndex(Context ctx, int idx) {
        if (ctx == null) return;
        int clamped = (idx >= 0 && idx <= 3) ? idx : 0;
        try {
            prefs(ctx).edit().putInt(PREF_MIRROR_SCALE_MODE, clamped).apply();
            syncRuntimeOptions(ctx);
        } catch (Exception ignored) {}
    }

    public static CarPlayTouchMapper.ScaleMode scaleModeForIndex(int idx) {
        if (idx == 1) return CarPlayTouchMapper.ScaleMode.FIT_CENTER;
        if (idx == 2) return CarPlayTouchMapper.ScaleMode.CENTER_CROP;
        if (idx == 3) return CarPlayTouchMapper.ScaleMode.FILL_FULLSCREEN;
        return CarPlayTouchMapper.ScaleMode.SMART_DOCK;
    }

    public static CarPlayTouchMapper.ScaleMode loadMirrorScaleMode(Context ctx) {
        return scaleModeForIndex(loadMirrorScaleIndex(ctx));
    }

    public static void saveBmwWifiCredentials(Context ctx, String ssid, String pass) {
        if (ctx == null || ssid == null || ssid.trim().isEmpty()) return;
        try {
            prefs(ctx).edit()
                .putString(PREF_BMW_WIFI_SSID, ssid.trim())
                .putString(PREF_BMW_WIFI_PASS, pass == null ? "" : pass)
                .apply();
        } catch (Exception ignored) {}
    }

    public static String loadBmwWifiSsid(Context ctx) {
        if (ctx == null) return "";
        try {
            String v = prefs(ctx).getString(PREF_BMW_WIFI_SSID, "");
            return v != null ? v : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    public static String loadBmwWifiPass(Context ctx) {
        if (ctx == null) return "";
        try {
            String v = prefs(ctx).getString(PREF_BMW_WIFI_PASS, "");
            return v != null ? v : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    public static boolean hasSavedBmwWifiCredentials(Context ctx) {
        return !loadBmwWifiSsid(ctx).isEmpty();
    }

    public static void saveLastDisplaySize(Context ctx, int width, int height) {
        if (ctx == null || width < 640 || width > 4096 || height < 360 || height > 2160) {
            return;
        }
        try {
            prefs(ctx).edit()
                .putInt(PREF_LAST_DISPLAY_W, width)
                .putInt(PREF_LAST_DISPLAY_H, height)
                .apply();
        } catch (Exception ignored) {}
    }

    public static int[] loadLastDisplaySize(Context ctx) {
        int defW = dev.carbridge.probe.domain.H264VideoStreamer.DEFAULT_DISPLAY_WIDTH;
        int defH = dev.carbridge.probe.domain.H264VideoStreamer.DEFAULT_DISPLAY_HEIGHT;
        if (ctx == null) {
            return new int[] { defW, defH };
        }
        try {
            int w = prefs(ctx).getInt(PREF_LAST_DISPLAY_W, 0);
            int h = prefs(ctx).getInt(PREF_LAST_DISPLAY_H, 0);
            if (w >= 640 && w <= 4096 && h >= 360 && h <= 2160) {
                return new int[] { w, h };
            }
        } catch (Exception ignored) {}
        return new int[] { defW, defH };
    }

    /** Opt-in experimental BMW GNSS + $PASCD wheel speed injection to Android GPS_PROVIDER (default false). */
    public static boolean loadVehicleGnssInjection(Context ctx) {
        if (ctx == null) return false;
        try {
            return prefs(ctx).getBoolean(PREF_VEHICLE_GNSS_INJECTION, false);
        } catch (Exception ignored) {
            return false;
        }
    }

    public static void saveVehicleGnssInjection(Context ctx, boolean enabled) {
        if (ctx == null) return;
        try {
            prefs(ctx).edit().putBoolean(PREF_VEHICLE_GNSS_INJECTION, enabled).apply();
        } catch (Exception ignored) {}
    }

    public static int loadThemeMode(Context ctx) {
        if (ctx == null) return THEME_DARK;
        try {
            int mode = prefs(ctx).getInt(PREF_UI_THEME_MODE, THEME_DARK);
            return (mode >= THEME_DARK && mode <= THEME_LIGHT) ? mode : THEME_DARK;
        } catch (Exception ignored) {
            return THEME_DARK;
        }
    }

    public static void saveThemeMode(Context ctx, int mode) {
        if (ctx == null) return;
        int safe = (mode >= THEME_DARK && mode <= THEME_LIGHT) ? mode : THEME_DARK;
        try {
            prefs(ctx).edit().putInt(PREF_UI_THEME_MODE, safe).apply();
        } catch (Exception ignored) {}
    }

    public static boolean isDeveloperModeEnabled(Context ctx) {
        if (ctx == null) return false;
        try {
            return prefs(ctx).getBoolean(PREF_DEVELOPER_MODE, false);
        } catch (Exception ignored) {
            return false;
        }
    }

    public static void setDeveloperModeEnabled(Context ctx, boolean enabled) {
        if (ctx == null) return;
        try {
            prefs(ctx).edit().putBoolean(PREF_DEVELOPER_MODE, enabled).apply();
        } catch (Exception ignored) {}
    }

    public static boolean loadHighFpsMode(Context ctx) {
        if (ctx == null) return true;
        try {
            return prefs(ctx).getBoolean(PREF_HIGH_FPS_MODE_V2, true);
        } catch (Exception ignored) {
            return true;
        }
    }

    public static void saveHighFpsMode(Context ctx, boolean enabled) {
        if (ctx == null) return;
        try {
            prefs(ctx).edit().putBoolean(PREF_HIGH_FPS_MODE_V2, enabled).apply();
            syncRuntimeOptions(ctx);
        } catch (Exception ignored) {}
    }

    public static boolean loadSplitScreenEnabled(Context ctx) {
        if (ctx == null) return true;
        try {
            return prefs(ctx).getBoolean(PREF_SPLIT_SCREEN_ENABLED, true);
        } catch (Exception ignored) {
            return true;
        }
    }

    public static void saveSplitScreenEnabled(Context ctx, boolean enabled) {
        if (ctx == null) return;
        try {
            prefs(ctx).edit().putBoolean(PREF_SPLIT_SCREEN_ENABLED, enabled).apply();
        } catch (Exception ignored) {}
    }

    public static boolean loadAutoLaunchSplitApps(Context ctx) {
        if (ctx == null) return true;
        try {
            return prefs(ctx).getBoolean(PREF_AUTO_LAUNCH_SPLIT, true);
        } catch (Exception ignored) {
            return true;
        }
    }

    public static void saveAutoLaunchSplitApps(Context ctx, boolean enabled) {
        if (ctx == null) return;
        try {
            prefs(ctx).edit().putBoolean(PREF_AUTO_LAUNCH_SPLIT, enabled).apply();
        } catch (Exception ignored) {}
    }

    public static float loadCarFontScale(Context ctx) {
        return 1.0f;
    }

    public static void saveCarFontScale(Context ctx, float scale) {
        if (ctx == null) return;
        try {
            prefs(ctx).edit().putFloat(PREF_CAR_FONT_SCALE, 1.0f).apply();
        } catch (Exception ignored) {}
    }

    public static float loadPrimaryCardZoom(Context ctx) {
        if (ctx == null) return 1.0f;
        try {
            float v = prefs(ctx).getFloat(PREF_PRIMARY_CARD_ZOOM, 1.0f);
            return Math.max(1.0f, Math.min(1.30f, v));
        } catch (Exception ignored) {
            return 1.0f;
        }
    }

    public static void savePrimaryCardZoom(Context ctx, float zoom) {
        if (ctx == null) return;
        float clamped = Math.max(1.0f, Math.min(1.30f, zoom));
        try {
            prefs(ctx).edit().putFloat(PREF_PRIMARY_CARD_ZOOM, clamped).apply();
            CarDisplayController.setPrimaryCardZoom(clamped);
        } catch (Exception ignored) {}
    }

    public static boolean loadAdaptiveCruiseFps(Context ctx) {
        if (ctx == null) return true;
        try {
            return prefs(ctx).getBoolean(PREF_ADAPTIVE_CRUISE_FPS, true);
        } catch (Exception ignored) {
            return true;
        }
    }

    public static void saveAdaptiveCruiseFps(Context ctx, boolean enabled) {
        if (ctx == null) return;
        try {
            prefs(ctx).edit().putBoolean(PREF_ADAPTIVE_CRUISE_FPS, enabled).apply();
            CarDisplayGlCompositor.setAdaptiveCruiseFps(enabled);
        } catch (Exception ignored) {}
    }

    public static boolean loadPreferHevc(Context ctx) {
        if (ctx == null) return true;
        try {
            return prefs(ctx).getBoolean(PREF_PREFER_HEVC, true);
        } catch (Exception ignored) {
            return true;
        }
    }

    public static void savePreferHevc(Context ctx, boolean enabled) {
        if (ctx == null) return;
        try {
            prefs(ctx).edit().putBoolean(PREF_PREFER_HEVC, enabled).apply();
            syncRuntimeOptions(ctx);
        } catch (Exception ignored) {}
    }

    public static boolean loadClusterMapAltScreen(Context ctx) {
        if (ctx == null) return false;
        try {
            return prefs(ctx).getBoolean(PREF_CLUSTER_MAP_ALT_SCREEN, false);
        } catch (Exception ignored) {
            return false;
        }
    }

    public static void saveClusterMapAltScreen(Context ctx, boolean enabled) {
        if (ctx == null) return;
        try {
            prefs(ctx).edit().putBoolean(PREF_CLUSTER_MAP_ALT_SCREEN, enabled).apply();
            syncRuntimeOptions(ctx);
        } catch (Exception ignored) {}
    }

    public static boolean loadIndependentNavAudio(Context ctx) {
        if (ctx == null) return false;
        try {
            return prefs(ctx).getBoolean(PREF_INDEPENDENT_NAV_AUDIO, false);
        } catch (Exception ignored) {
            return false;
        }
    }

    public static void saveIndependentNavAudio(Context ctx, boolean enabled) {
        if (ctx == null) return;
        try {
            prefs(ctx).edit().putBoolean(PREF_INDEPENDENT_NAV_AUDIO, enabled).apply();
            syncRuntimeOptions(ctx);
        } catch (Exception ignored) {}
    }

    public static boolean loadCarMicUplink(Context ctx) {
        if (ctx == null) return true;
        try {
            return prefs(ctx).getBoolean(PREF_CAR_MIC_UPLINK, true);
        } catch (Exception ignored) {
            return true;
        }
    }

    public static void saveCarMicUplink(Context ctx, boolean enabled) {
        if (ctx == null) return;
        try {
            prefs(ctx).edit().putBoolean(PREF_CAR_MIC_UPLINK, enabled).apply();
            syncRuntimeOptions(ctx);
        } catch (Exception ignored) {}
    }

    public static int loadDisplayScaleMode(Context ctx) {
        if (ctx == null) return CarDisplayLayout.DISPLAY_SCALE_MODE_CAR_LARGE;
        try {
            int mode = prefs(ctx).getInt(PREF_DISPLAY_SCALE_MODE, CarDisplayLayout.DISPLAY_SCALE_MODE_CAR_LARGE);
            return (mode == CarDisplayLayout.DISPLAY_SCALE_MODE_TABLET_WIDE)
                ? CarDisplayLayout.DISPLAY_SCALE_MODE_TABLET_WIDE
                : CarDisplayLayout.DISPLAY_SCALE_MODE_CAR_LARGE;
        } catch (Exception ignored) {
            return CarDisplayLayout.DISPLAY_SCALE_MODE_CAR_LARGE;
        }
    }

    public static void saveDisplayScaleMode(Context ctx, int mode) {
        if (ctx == null) return;
        int safe = (mode == CarDisplayLayout.DISPLAY_SCALE_MODE_TABLET_WIDE)
            ? CarDisplayLayout.DISPLAY_SCALE_MODE_TABLET_WIDE
            : CarDisplayLayout.DISPLAY_SCALE_MODE_CAR_LARGE;
        try {
            prefs(ctx).edit().putInt(PREF_DISPLAY_SCALE_MODE, safe).apply();
            syncRuntimeOptions(ctx);
        } catch (Exception ignored) {}
    }

    public static void syncRuntimeOptions(Context ctx) {
        if (ctx == null) return;
        ScreenCaptureService.setMirrorOptions(loadMirrorScaleMode(ctx), loadForceLandscape(ctx));
        StreamSetupProbe.setSkipDisableBluetooth(loadPreserveBtAudio(ctx));
        StreamSetupProbe.setCarPlayWifiAudioEnabled(loadCarPlayWifiAudio(ctx));
        CarDisplayController.setDisplayScaleMode(loadDisplayScaleMode(ctx));
        StreamSetupProbe.setMainSafeAreaListener(CarDisplayController::setMainSafeArea);
        boolean hiFps = loadHighFpsMode(ctx);
        MediaCodecVideoSource.setHighFpsMode(hiFps);
        CarDisplayGlCompositor.setHighFpsMode(hiFps);
        CarDisplayGlCompositor.setAdaptiveCruiseFps(loadAdaptiveCruiseFps(ctx));
        RtspRunState.preferHevcEnabled = loadPreferHevc(ctx) && MediaCodecVideoSource.hasHardwareHevcEncoder();
        RtspRunState.clusterMapAltScreenEnabled = loadClusterMapAltScreen(ctx);
        RtspRunState.independentNavAudioEnabled = loadIndependentNavAudio(ctx);
        RtspRunState.carMicUplinkEnabled = loadCarMicUplink(ctx);
        StreamSetupProbe.setNightModeListener(CarDisplayController::setCarNightMode);
        StreamSetupProbe.setConsumerKeyListener(CarDisplayController::dispatchConsumerAction);
        StreamSetupProbe.setVoiceAssistListener(CarDisplayController::dispatchVoiceAssist);
        StreamSetupProbe.setCarMicCaptureHandler(CarMicVoiceBridge::startCapture);
        StreamSetupProbe.setCarTelephonyHandler(CarPlayTelephonyBridge::startBridge);
        StreamSetupProbe.setClusterSafeAreaListener(CarDisplayController::setClusterConfig);
        StreamSetupProbe.setNowPlayingSupplier(CarDisplayController::queryCurrentNowPlayingInfo);
        StreamSetupProbe.setRouteGuidanceSupplier(() -> Iap2RouteGuidanceHelper.selectFresherSnapshot(
            AmapAutoNavTracker.queryCurrentSnapshot(),
            AmapLinkNavTracker.queryCurrentSnapshot(),
            SystemClock.elapsedRealtime()));
    }
}
