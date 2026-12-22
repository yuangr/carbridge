// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

/**
 * Pure-Java registry of well-known navigation and media Android package identifiers.
 * Centralizes package names so UI, daemon, notification, and display modules do not scatter
 * hardcoded app IDs across the codebase.
 */
public final class AppCatalog {

    public static final String PKG_AMAP_PHONE = "com.autonavi.minimap";
    public static final String PKG_AMAP_AUTO = "com.autonavi.amapauto";
    public static final String PKG_BAIDU_MAP = "com.baidu.BaiduMap";
    public static final String PKG_TENCENT_MAP = "com.tencent.map";
    public static final String PKG_GOOGLE_MAPS = "com.google.android.apps.maps";

    public static final String PKG_APPLE_MUSIC = "com.apple.android.music";
    public static final String PKG_NETEASE_MUSIC = "com.netease.cloudmusic";
    public static final String PKG_QQ_MUSIC = "com.tencent.qqmusic";
    public static final String PKG_SPOTIFY = "com.spotify.music";
    public static final String PKG_YOUTUBE_MUSIC = "com.google.android.apps.youtube.music";
    public static final String PKG_WECHAT = "com.tencent.mm";

    public static final String[] AMAP_PACKAGES = new String[] {
        PKG_AMAP_PHONE,
        PKG_AMAP_AUTO
    };

    public static final String[] KNOWN_NAV_PACKAGES = new String[] {
        PKG_AMAP_PHONE,
        PKG_AMAP_AUTO,
        PKG_BAIDU_MAP,
        PKG_TENCENT_MAP,
        PKG_GOOGLE_MAPS
    };

    public static final String[] KNOWN_MEDIA_PACKAGES = new String[] {
        PKG_APPLE_MUSIC,
        PKG_NETEASE_MUSIC,
        PKG_QQ_MUSIC,
        PKG_SPOTIFY,
        PKG_YOUTUBE_MUSIC
    };

    private AppCatalog() {}

    public static boolean isAmapPackage(String pkg) {
        return PKG_AMAP_PHONE.equals(pkg) || PKG_AMAP_AUTO.equals(pkg);
    }

    public static boolean isKnownNavPackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        for (String p : KNOWN_NAV_PACKAGES) {
            if (p.equals(pkg)) return true;
        }
        return false;
    }

    public static boolean isKnownMediaPackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        for (String p : KNOWN_MEDIA_PACKAGES) {
            if (p.equals(pkg)) return true;
        }
        return false;
    }
}
