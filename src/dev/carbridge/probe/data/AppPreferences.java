// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import dev.carbridge.probe.domain.CarDisplayLayout;
import dev.carbridge.probe.domain.CarPlayTouchMapper;
import dev.carbridge.probe.domain.HeadunitProfileRegistry;
import dev.carbridge.probe.domain.Iap2RouteGuidanceHelper;
import dev.carbridge.probe.domain.RtspRunState;
import dev.carbridge.probe.domain.StreamSetupProbe;
import dev.carbridge.probe.domain.VerifiedChannel;
import java.util.Locale;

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
    private static final String PREF_LAST_SELECTED_PEER = "last_selected_peer_v1";
    private static final String PREF_HEADUNIT_PROFILE_ID = "headunit_profile_id_v1";
    private static final String PREF_VEHICLE_WIFI_SSID_PREFIX = "vehicle_wifi_ssid_";
    private static final String PREF_VEHICLE_WIFI_PASS_PREFIX = "vehicle_wifi_pass_";
    private static final String PREF_DEBUG_RTSP_HOST = "debug_rtsp_host";
    private static final String PREF_CONTROLLER_BT_MAC = "controller_bt_mac";
    private static final String PREF_CONTROLLER_BT_MAC_AUTO = "controller_bt_mac_auto_v1";
    private static final String PREF_MIRROR_PHONE_SCREEN = "mirror_phone_screen";
    private static final String PREF_FORCE_LANDSCAPE = "force_landscape";
    private static final String PREF_PRESERVE_BT_AUDIO = "preserve_bt_audio_hfp";
    private static final String PREF_CARPLAY_WIFI_AUDIO = "carplay_wifi_audio";
    private static final String PREF_MIRROR_SCALE_MODE = "mirror_scale_mode";
    private static final String PREF_VEHICLE_WIFI_SSID = "vehicle_wifi_ssid";
    private static final String PREF_VEHICLE_WIFI_PASS = "vehicle_wifi_pass";
    private static final String LEGACY_PREF_BMW_WIFI_SSID = "bmw_wifi_ssid";
    private static final String LEGACY_PREF_BMW_WIFI_PASS = "bmw_wifi_pass";
    private static final String PREF_LAST_DISPLAY_W = "last_negotiated_display_w";
    private static final String PREF_LAST_DISPLAY_H = "last_negotiated_display_h";
    private static final String PREF_VEHICLE_GNSS_INJECTION = "vehicle_gnss_injection_v1";
    private static final String PREF_UI_THEME_MODE = "ui_theme_mode";
    private static final String PREF_DEVELOPER_MODE = "developer_mode_enabled";
    private static final String PREF_HIGH_FPS_MODE_V2 = "smooth_60fps_v2";
    private static final String PREF_ADAPTIVE_CRUISE_FPS = "carplay_adaptive_cruise_fps";
    private static final String PREF_AUTO_CONNECT_BT = "carplay_auto_connect_bt_v1";
    private static final String PREF_AUTO_RESUME_MUSIC = "carplay_auto_resume_music_v1";
    private static final String PREF_LAST_MEDIA_PACKAGE = "carplay_last_media_pkg_v1";
    private static final String PREF_PREFER_HEVC = "prefer_hevc_v1";
    private static final String PREF_CLUSTER_MAP_ALT_SCREEN = "cluster_map_alt_screen_v1";
    private static final String PREF_CLUSTER_NAV_CARD_ONLY = "cluster_nav_card_only";
    private static final String PREF_ALT_SCREEN_STRIP_SPS_PPS = "cluster_alt_strip_sps_pps_v2";
    private static final String PREF_INDEPENDENT_NAV_AUDIO = "independent_nav_audio_v1";
    private static final String PREF_CAR_MIC_UPLINK = "car_mic_uplink_v2";
    private static final String PREF_TELEPHONY_CALL_BRIDGE = "carplay_telephony_call_bridge_v1";
    private static final String PREF_VOIP_CALL_BRIDGE = "carplay_voip_call_bridge_v1";
    private static final String PREF_SPLIT_SCREEN_ENABLED = "carplay_split_screen_enabled";
    private static final String PREF_AUTO_LAUNCH_SPLIT = "carplay_auto_launch_split_apps";
    private static final String PREF_CAR_FONT_SCALE = "carplay_font_scale";
    private static final String PREF_PRIMARY_CARD_ZOOM = "carplay_primary_card_zoom";
    private static final String PREF_DISPLAY_SCALE_MODE = "carplay_display_scale_mode_v1";
    private static final String PREF_PRESERVE_HOST_DENSITY = "carplay_preserve_host_density_v1";
    private static final String PREF_AMAP_UCAR_MODE = "carplay_amap_ucar_mode_v1";
    private static final String PREF_UPDATE_DISMISSED_VERSION = "update_dismissed_version_v1";
    private static final String PREF_UPDATE_LAST_CHECK_MS = "update_last_check_ms_v1";
    private static final String PREF_REMOTE_HEADUNIT_PROFILES_JSON = "remote_headunit_profiles_json_v1";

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

    public static void saveLastSelectedPeer(Context ctx, String address) {
        if (ctx == null || address == null) return;
        String trimmed = address.trim();
        if (!trimmed.matches("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}")
                || BluetoothTransport.UNBONDED_PLACEHOLDER_ADDRESS.equalsIgnoreCase(trimmed)
                || "00:00:00:00:00:00".equalsIgnoreCase(trimmed)) {
            return;
        }
        try {
            SharedPreferences.Editor ed = prefs(ctx).edit().putString(PREF_LAST_SELECTED_PEER, trimmed);
            if (VerifiedChannel.matches(trimmed)) {
                ed.putString(PREF_LAST_VERIFIED_PEER, trimmed);
            }
            ed.apply();
        } catch (Exception ignored) {}
    }

    public static String loadLastSelectedPeer(Context ctx) {
        if (ctx == null) return null;
        try {
            String saved = prefs(ctx).getString(PREF_LAST_SELECTED_PEER, null);
            if (saved != null && saved.matches("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}")
                    && !BluetoothTransport.UNBONDED_PLACEHOLDER_ADDRESS.equalsIgnoreCase(saved)
                    && !"00:00:00:00:00:00".equalsIgnoreCase(saved)) {
                return saved;
            }
            String legacy = loadLastVerifiedPeer(ctx);
            if (!BluetoothTransport.UNBONDED_PLACEHOLDER_ADDRESS.equalsIgnoreCase(legacy)) {
                return legacy;
            }
        } catch (Exception ignored) {}
        return null;
    }

    public static String loadHeadunitProfileId(Context ctx) {
        if (ctx == null) return HeadunitProfileRegistry.PROFILE_AUTO;
        try {
            String v = prefs(ctx).getString(PREF_HEADUNIT_PROFILE_ID, HeadunitProfileRegistry.PROFILE_AUTO);
            if (v == null || v.trim().isEmpty()) return HeadunitProfileRegistry.PROFILE_AUTO;
            String trimmed = v.trim();
            if (HeadunitProfileRegistry.PROFILE_AUTO.equalsIgnoreCase(trimmed)
                    || HeadunitProfileRegistry.byId(trimmed) != null) {
                return trimmed;
            }
        } catch (Exception ignored) {}
        return HeadunitProfileRegistry.PROFILE_AUTO;
    }

    public static void saveHeadunitProfileId(Context ctx, String profileId) {
        if (ctx == null) return;
        String safe = (profileId == null || profileId.trim().isEmpty()
                || HeadunitProfileRegistry.PROFILE_AUTO.equalsIgnoreCase(profileId.trim()))
            ? HeadunitProfileRegistry.PROFILE_AUTO
            : (HeadunitProfileRegistry.byId(profileId.trim()) != null
                ? HeadunitProfileRegistry.byId(profileId.trim()).id
                : HeadunitProfileRegistry.PROFILE_AUTO);
        try {
            prefs(ctx).edit().putString(PREF_HEADUNIT_PROFILE_ID, safe).apply();
        } catch (Exception ignored) {}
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
            prefs(ctx).edit()
                .putString(PREF_CONTROLLER_BT_MAC, val)
                .putBoolean(PREF_CONTROLLER_BT_MAC_AUTO, false)
                .apply();
        } catch (Exception ignored) {}
    }

    public static void saveAutoDetectedControllerBtMac(Context ctx, String mac) {
        if (ctx == null || mac == null || mac.trim().isEmpty()) return;
        try {
            String normalized = RtspRunState.normalizeControllerDeviceId(mac);
            if (normalized == null || normalized.isEmpty()) return;
            prefs(ctx).edit()
                .putString(PREF_CONTROLLER_BT_MAC, normalized)
                .putBoolean(PREF_CONTROLLER_BT_MAC_AUTO, true)
                .apply();
        } catch (Exception ignored) {}
    }

    public static boolean isControllerBtMacAutoDetected(Context ctx) {
        if (ctx == null) return false;
        try {
            return prefs(ctx).getBoolean(PREF_CONTROLLER_BT_MAC_AUTO, false)
                && !loadControllerBtMac(ctx).trim().isEmpty();
        } catch (Exception ignored) {
            return false;
        }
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
                .putString(PREF_VEHICLE_WIFI_SSID, ssid.trim())
                .putString(PREF_VEHICLE_WIFI_PASS, pass == null ? "" : pass)
                .apply();
        } catch (Exception ignored) {}
    }

    public static String loadBmwWifiSsid(Context ctx) {
        if (ctx == null) return "";
        try {
            String v = prefs(ctx).getString(PREF_VEHICLE_WIFI_SSID, "");
            if (v == null || v.isEmpty()) {
                v = prefs(ctx).getString(LEGACY_PREF_BMW_WIFI_SSID, "");
            }
            return v != null ? v : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    public static String loadBmwWifiPass(Context ctx) {
        if (ctx == null) return "";
        try {
            String v = prefs(ctx).getString(PREF_VEHICLE_WIFI_PASS, "");
            if (v == null || v.isEmpty()) {
                v = prefs(ctx).getString(LEGACY_PREF_BMW_WIFI_PASS, "");
            }
            return v != null ? v : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    public static boolean hasSavedBmwWifiCredentials(Context ctx) {
        return !loadBmwWifiSsid(ctx).isEmpty();
    }

    private static String normalizePeerKey(String peerBtAddress) {
        if (peerBtAddress == null || peerBtAddress.trim().isEmpty()
                || VerifiedChannel.matches(peerBtAddress)) {
            return null;
        }
        StringBuilder hex = new StringBuilder(12);
        String lower = peerBtAddress.trim().toLowerCase(Locale.ROOT);
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if ((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')) {
                hex.append(c);
            }
        }
        return hex.length() == 12 ? hex.toString() : null;
    }

    public static void saveVehicleWifiCredentials(Context ctx, String peerBtAddress, String ssid, String pass) {
        if (ctx == null || ssid == null || ssid.trim().isEmpty()) return;
        String peerKey = normalizePeerKey(peerBtAddress);
        if (peerKey == null) {
            saveBmwWifiCredentials(ctx, ssid, pass);
            return;
        }
        try {
            prefs(ctx).edit()
                .putString(PREF_VEHICLE_WIFI_SSID_PREFIX + peerKey, ssid.trim())
                .putString(PREF_VEHICLE_WIFI_PASS_PREFIX + peerKey, pass == null ? "" : pass)
                .apply();
        } catch (Exception ignored) {}
    }

    public static String loadVehicleWifiSsid(Context ctx, String peerBtAddress) {
        if (ctx == null) return "";
        String peerKey = normalizePeerKey(peerBtAddress);
        if (peerKey == null) {
            return loadBmwWifiSsid(ctx);
        }
        try {
            String v = prefs(ctx).getString(PREF_VEHICLE_WIFI_SSID_PREFIX + peerKey, "");
            return v != null ? v : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    public static String loadVehicleWifiPass(Context ctx, String peerBtAddress) {
        if (ctx == null) return "";
        String peerKey = normalizePeerKey(peerBtAddress);
        if (peerKey == null) {
            return loadBmwWifiPass(ctx);
        }
        try {
            String v = prefs(ctx).getString(PREF_VEHICLE_WIFI_PASS_PREFIX + peerKey, "");
            return v != null ? v : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    public static boolean hasSavedVehicleWifiCredentials(Context ctx, String peerBtAddress) {
        return !loadVehicleWifiSsid(ctx, peerBtAddress).isEmpty();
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
        if (ctx == null) return THEME_SYSTEM;
        try {
            int mode = prefs(ctx).getInt(PREF_UI_THEME_MODE, THEME_SYSTEM);
            return (mode >= THEME_DARK && mode <= THEME_LIGHT) ? mode : THEME_SYSTEM;
        } catch (Exception ignored) {
            return THEME_SYSTEM;
        }
    }

    public static void saveThemeMode(Context ctx, int mode) {
        if (ctx == null) return;
        int safe = (mode >= THEME_DARK && mode <= THEME_LIGHT) ? mode : THEME_SYSTEM;
        try {
            prefs(ctx).edit().putInt(PREF_UI_THEME_MODE, safe).apply();
        } catch (Exception ignored) {}
    }

    public static String loadDismissedUpdateVersion(Context ctx) {
        if (ctx == null) return "";
        try {
            String v = prefs(ctx).getString(PREF_UPDATE_DISMISSED_VERSION, "");
            return v != null ? v.trim() : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    public static void saveDismissedUpdateVersion(Context ctx, String version) {
        if (ctx == null) return;
        try {
            prefs(ctx).edit().putString(
                PREF_UPDATE_DISMISSED_VERSION, version == null ? "" : version.trim()).apply();
        } catch (Exception ignored) {}
    }

    public static long loadLastUpdateCheckMs(Context ctx) {
        if (ctx == null) return 0L;
        try {
            return Math.max(0L, prefs(ctx).getLong(PREF_UPDATE_LAST_CHECK_MS, 0L));
        } catch (Exception ignored) {
            return 0L;
        }
    }

    public static void saveLastUpdateCheckMs(Context ctx, long epochMs) {
        if (ctx == null) return;
        try {
            prefs(ctx).edit().putLong(PREF_UPDATE_LAST_CHECK_MS, Math.max(0L, epochMs)).apply();
        } catch (Exception ignored) {}
    }

    public static String loadRemoteHeadunitProfilesJson(Context ctx) {
        if (ctx == null) return "";
        try {
            String raw = prefs(ctx).getString(PREF_REMOTE_HEADUNIT_PROFILES_JSON, "");
            return raw != null ? raw.trim() : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    public static void saveRemoteHeadunitProfilesJson(Context ctx, String json) {
        if (ctx == null) return;
        try {
            prefs(ctx).edit().putString(
                PREF_REMOTE_HEADUNIT_PROFILES_JSON, json != null ? json.trim() : "").apply();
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

    public static boolean loadAltScreenStripSpsPps(Context ctx) {
        if (ctx == null) return false;
        try {
            return prefs(ctx).getBoolean(PREF_ALT_SCREEN_STRIP_SPS_PPS, false);
        } catch (Exception ignored) {
            return false;
        }
    }

    public static void saveAltScreenStripSpsPps(Context ctx, boolean enabled) {
        if (ctx == null) return;
        try {
            prefs(ctx).edit().putBoolean(PREF_ALT_SCREEN_STRIP_SPS_PPS, enabled).apply();
            syncRuntimeOptions(ctx);
        } catch (Exception ignored) {}
    }

    public static String loadLastMediaPackage(Context ctx) {
        if (ctx == null) return "";
        try {
            String v = prefs(ctx).getString(PREF_LAST_MEDIA_PACKAGE, "");
            return v != null ? v.trim() : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    public static void saveLastMediaPackage(Context ctx, String pkg) {
        if (ctx == null || pkg == null || pkg.trim().isEmpty()) return;
        try {
            String trimmed = pkg.trim();
            String cur = prefs(ctx).getString(PREF_LAST_MEDIA_PACKAGE, "");
            if (!trimmed.equals(cur)) {
                prefs(ctx).edit().putString(PREF_LAST_MEDIA_PACKAGE, trimmed).apply();
            }
        } catch (Exception ignored) {}
    }

    public static boolean loadClusterNavCardOnly(Context ctx) {
        if (ctx == null) return true;
        try {
            return prefs(ctx).getBoolean(PREF_CLUSTER_NAV_CARD_ONLY, true);
        } catch (Exception ignored) {
            return true;
        }
    }

    public static void saveClusterNavCardOnly(Context ctx, boolean enabled) {
        if (ctx == null) return;
        try {
            prefs(ctx).edit().putBoolean(PREF_CLUSTER_NAV_CARD_ONLY, enabled).apply();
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
        if (ctx == null) return false;
        try {
            return prefs(ctx).getBoolean(PREF_CAR_MIC_UPLINK, false);
        } catch (Exception ignored) {
            return false;
        }
    }

    public static void saveCarMicUplink(Context ctx, boolean enabled) {
        if (ctx == null) return;
        try {
            prefs(ctx).edit().putBoolean(PREF_CAR_MIC_UPLINK, enabled).apply();
            syncRuntimeOptions(ctx);
        } catch (Exception ignored) {}
    }

    public static boolean loadTelephonyCallBridge(Context ctx) {
        if (ctx == null) return true;
        try {
            return prefs(ctx).getBoolean(PREF_TELEPHONY_CALL_BRIDGE, true);
        } catch (Exception ignored) {
            return true;
        }
    }

    public static void saveTelephonyCallBridge(Context ctx, boolean enabled) {
        if (ctx == null) return;
        try {
            prefs(ctx).edit().putBoolean(PREF_TELEPHONY_CALL_BRIDGE, enabled).apply();
            syncRuntimeOptions(ctx);
        } catch (Exception ignored) {}
    }

    public static boolean loadVoipCallBridge(Context ctx) {
        if (ctx == null) return true;
        try {
            return prefs(ctx).getBoolean(PREF_VOIP_CALL_BRIDGE, true);
        } catch (Exception ignored) {
            return true;
        }
    }

    public static void saveVoipCallBridge(Context ctx, boolean enabled) {
        if (ctx == null) return;
        try {
            prefs(ctx).edit().putBoolean(PREF_VOIP_CALL_BRIDGE, enabled).apply();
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

    public static boolean loadPreserveHostDensity(Context ctx) {
        if (ctx == null) return true;
        try {
            return prefs(ctx).getBoolean(PREF_PRESERVE_HOST_DENSITY, true);
        } catch (Exception ignored) {
            return true;
        }
    }

    public static void savePreserveHostDensity(Context ctx, boolean enabled) {
        if (ctx == null) return;
        try {
            prefs(ctx).edit().putBoolean(PREF_PRESERVE_HOST_DENSITY, enabled).apply();
            syncRuntimeOptions(ctx);
        } catch (Exception ignored) {}
    }

    public static boolean loadAmapUcarMode(Context ctx) {
        if (ctx == null) return false;
        try {
            return prefs(ctx).getBoolean(PREF_AMAP_UCAR_MODE, false);
        } catch (Exception ignored) {
            return false;
        }
    }

    public static void saveAmapUcarMode(Context ctx, boolean enabled) {
        if (ctx == null) return;
        try {
            prefs(ctx).edit().putBoolean(PREF_AMAP_UCAR_MODE, enabled).apply();
            syncRuntimeOptions(ctx);
        } catch (Exception ignored) {}
    }

    public static boolean loadAutoConnectOnBt(Context ctx) {
        if (ctx == null) return false;
        try {
            return prefs(ctx).getBoolean(PREF_AUTO_CONNECT_BT, false);
        } catch (Exception e) {
            return false;
        }
    }

    public static void saveAutoConnectOnBt(Context ctx, boolean enabled) {
        if (ctx == null) return;
        try {
            prefs(ctx).edit().putBoolean(PREF_AUTO_CONNECT_BT, enabled).apply();
        } catch (Exception ignored) {}
    }

    public static boolean loadAutoResumeMusic(Context ctx) {
        if (ctx == null) return false;
        try {
            return prefs(ctx).getBoolean(PREF_AUTO_RESUME_MUSIC, false);
        } catch (Exception e) {
            return false;
        }
    }

    public static void saveAutoResumeMusic(Context ctx, boolean enabled) {
        if (ctx == null) return;
        try {
            prefs(ctx).edit().putBoolean(PREF_AUTO_RESUME_MUSIC, enabled).apply();
        } catch (Exception ignored) {}
    }

    public static void syncRuntimeOptions(Context ctx) {
        if (ctx == null) return;
        RemoteProfileUpdater.loadCachedProfiles(ctx);
        ScreenCaptureService.setMirrorOptions(loadMirrorScaleMode(ctx), loadForceLandscape(ctx));
        StreamSetupProbe.setSkipDisableBluetooth(loadPreserveBtAudio(ctx));
        StreamSetupProbe.setCarPlayWifiAudioEnabled(loadCarPlayWifiAudio(ctx));
        CarDisplayController.setDisplayScaleMode(loadDisplayScaleMode(ctx));
        CarDisplayController.setPreserveHostDensity(loadPreserveHostDensity(ctx));
        CarDisplayController.setAmapUcarModeEnabled(loadAmapUcarMode(ctx));
        StreamSetupProbe.setMainSafeAreaListener(CarDisplayController::setMainSafeArea);
        boolean hiFps = loadHighFpsMode(ctx);
        MediaCodecVideoSource.setHighFpsMode(hiFps);
        CarDisplayGlCompositor.setHighFpsMode(hiFps);
        CarDisplayGlCompositor.setAdaptiveCruiseFps(loadAdaptiveCruiseFps(ctx));
        RtspRunState.preferHevcEnabled = loadPreferHevc(ctx) && MediaCodecVideoSource.hasHardwareHevcEncoder();
        RtspRunState.clusterMapAltScreenEnabled = loadClusterMapAltScreen(ctx);
        RtspRunState.altScreenStripSpsPps = loadAltScreenStripSpsPps(ctx);
        boolean cardOnly = loadClusterNavCardOnly(ctx);
        RtspRunState.clusterNavCardOnly = cardOnly;
        CarDisplayController.setClusterCardOnlyMode(cardOnly);
        RtspRunState.independentNavAudioEnabled = loadIndependentNavAudio(ctx);
        RtspRunState.carMicUplinkEnabled = loadCarMicUplink(ctx);
        RtspRunState.telephonyCallBridgeEnabled = loadTelephonyCallBridge(ctx);
        RtspRunState.voipCallBridgeEnabled = loadVoipCallBridge(ctx);
        StreamSetupProbe.setNightModeListener(CarDisplayController::setCarNightMode);
        StreamSetupProbe.setConsumerKeyListener(CarDisplayController::dispatchConsumerAction);
        StreamSetupProbe.setVoiceAssistListener(CarDisplayController::dispatchVoiceAssist);
        StreamSetupProbe.setCarMicCaptureHandler(CarMicVoiceBridge::startCapture);
        StreamSetupProbe.setCarTelephonyHandler(CarPlayTelephonyBridge::startBridge);
        StreamSetupProbe.setTelephonyMediaResumeHandler(new StreamSetupProbe.TelephonyMediaResumeHandler() {
            @Override
            public boolean wasMediaPlayingRecently() {
                return CarDisplayController.wasMediaPlayingRecentlyForTelephony();
            }

            @Override
            public void scheduleResumeAfterTelephony(dev.carbridge.probe.domain.ProbeSession.Log log) {
                CarDisplayController.scheduleResumeMediaAfterTelephony(log);
            }
        });
        StreamSetupProbe.setClusterSafeAreaListener(CarDisplayController::setClusterConfig);
        StreamSetupProbe.setNowPlayingSupplier(CarDisplayController::queryCurrentNowPlayingInfo);
        StreamSetupProbe.setVfrTierSupplier(CarDisplayGlCompositor::getCurrentVfrTierLabel);
        StreamSetupProbe.setRouteGuidanceSupplier(() -> Iap2RouteGuidanceHelper.selectFresherSnapshot(
            AmapAutoNavTracker.queryCurrentSnapshot(),
            AmapLinkNavTracker.queryCurrentSnapshot(),
            CarMediaNotificationListener.queryNavNotificationSnapshot(),
            SystemClock.elapsedRealtime()));
    }
}
