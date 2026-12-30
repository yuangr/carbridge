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
    public static final String PKG_WEWORK = "com.tencent.wework";
    public static final String PKG_QQ = "com.tencent.mobileqq";
    public static final String PKG_FEISHU = "com.ss.android.lark";

    public static final String[] KNOWN_VOIP_PACKAGES = new String[] {
        PKG_WECHAT,
        PKG_WEWORK,
        PKG_QQ,
        PKG_FEISHU
    };

    public static boolean isKnownVoipPackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        for (String p : KNOWN_VOIP_PACKAGES) {
            if (p.equals(pkg)) return true;
        }
        return false;
    }

    public static final String[] KNOWN_VIDEO_PACKAGES = new String[] {
        "tv.danmaku.bili",
        "com.bilibili.app.in",
        "com.ss.android.ugc.aweme",
        "com.tencent.qqlive",
        "com.qiyi.video",
        "com.youku.phone",
        "com.google.android.youtube",
        "app.morphe.android.youtube",
        "app.revanced.android.youtube",
        "com.hunantv.imgo.activity",
        "com.smile.gifmaker",
        "com.netflix.mediaclient",
        "org.videolan.vlc",
        "com.mxtech.videoplayer.ad"
    };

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
        "com.apple.android.music.classical",
        PKG_NETEASE_MUSIC,
        PKG_QQ_MUSIC,
        PKG_SPOTIFY,
        PKG_YOUTUBE_MUSIC,
        "com.kugou.android",
        "com.kugou.android.lite",
        "cn.kuwo.player",
        "com.luna.music",
        "cmccwm.mobilemusic",
        "com.sec.android.app.music",
        "com.miui.player",
        "com.huawei.music",
        "com.maxmpz.audioplayer",
        "com.aspiro.tidal",
        "deezer.android.app",
        "com.amazon.mp3"
    };

    public static final String[] KNOWN_PODCAST_AUDIOBOOK_PACKAGES = new String[] {
        "com.ximalaya.ting.android",
        "com.ximalaya.ting.lite",
        "com.ximalaya.ting.kid",
        "app.podcast.cosmos",
        "com.tencent.weread.audio",
        "bubei.tingshu",
        "fm.qingting.qtradio",
        "com.yibasan.lizhifm",
        "com.xs.fm",
        "com.xs.fm.lite",
        "com.apple.android.podcasts",
        "au.com.shiftyjelly.pocketcasts",
        "com.audible.application",
        "de.danoeh.antennapod",
        "fm.castbox.audiobook.radio.podcast"
    };

    private static final java.util.concurrent.CopyOnWriteArraySet<String> DYNAMIC_VIDEO_PACKAGES =
        new java.util.concurrent.CopyOnWriteArraySet<>();

    private static final java.util.concurrent.CopyOnWriteArraySet<String> DYNAMIC_AUDIO_MEDIA_PACKAGES =
        new java.util.concurrent.CopyOnWriteArraySet<>();

    private AppCatalog() {}

    public static void registerDetectedVideoPackages(java.util.Collection<String> pkgs) {
        if (pkgs == null || pkgs.isEmpty()) return;
        for (String pkg : pkgs) {
            registerDetectedVideoPackage(pkg);
        }
    }

    public static boolean registerDetectedVideoPackage(String pkg) {
        if (pkg == null) return false;
        String trimmed = pkg.trim();
        if (trimmed.isEmpty() || isKnownNavPackage(trimmed) || isKnownMediaPackage(trimmed)
                || isKnownPodcastOrAudiobookPackage(trimmed)) {
            return false;
        }
        DYNAMIC_AUDIO_MEDIA_PACKAGES.remove(trimmed);
        return DYNAMIC_VIDEO_PACKAGES.add(trimmed);
    }

    public static void clearDetectedVideoPackages() {
        DYNAMIC_VIDEO_PACKAGES.clear();
    }

    public static void registerDetectedAudioMediaPackages(java.util.Collection<String> pkgs) {
        if (pkgs == null || pkgs.isEmpty()) return;
        for (String pkg : pkgs) {
            registerDetectedAudioMediaPackage(pkg);
        }
    }

    public static boolean registerDetectedAudioMediaPackage(String pkg) {
        if (pkg == null) return false;
        String trimmed = pkg.trim();
        if (trimmed.isEmpty() || isKnownNavPackage(trimmed) || isKnownVideoPackage(trimmed)) {
            return false;
        }
        return DYNAMIC_AUDIO_MEDIA_PACKAGES.add(trimmed);
    }

    public static void clearDetectedAudioMediaPackages() {
        DYNAMIC_AUDIO_MEDIA_PACKAGES.clear();
    }

    public static String[] getAllKnownVideoPackages() {
        java.util.LinkedHashSet<String> all = new java.util.LinkedHashSet<>();
        for (String p : KNOWN_VIDEO_PACKAGES) {
            all.add(p);
        }
        all.addAll(DYNAMIC_VIDEO_PACKAGES);
        return all.toArray(new String[0]);
    }

    public static boolean isAmapPackage(String pkg) {
        return PKG_AMAP_PHONE.equals(pkg) || PKG_AMAP_AUTO.equals(pkg);
    }

    public static boolean isKnownNavPackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        for (String p : KNOWN_NAV_PACKAGES) {
            if (p.equals(pkg)) return true;
        }
        return "com.waze".equals(pkg);
    }

    public static boolean isKnownMediaPackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        for (String p : KNOWN_MEDIA_PACKAGES) {
            if (p.equals(pkg)) return true;
        }
        return false;
    }

    public static boolean isKnownPodcastOrAudiobookPackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        for (String p : KNOWN_PODCAST_AUDIOBOOK_PACKAGES) {
            if (p.equals(pkg)) return true;
        }
        return false;
    }

    /**
     * Returns {@code true} only for music, podcast, audiobook, or verified audio-only
     * {@code MediaBrowserService} apps eligible for the CarPlay right-side media card and
     * background auto-resume. Video players and navigation apps are always excluded.
     */
    public static boolean isEligibleMediaCardPackage(String pkg) {
        if (pkg == null) return false;
        String trimmed = pkg.trim();
        if (trimmed.isEmpty() || isKnownVideoPackage(trimmed) || isKnownNavPackage(trimmed)) {
            return false;
        }
        return isKnownMediaPackage(trimmed)
            || isKnownPodcastOrAudiobookPackage(trimmed)
            || DYNAMIC_AUDIO_MEDIA_PACKAGES.contains(trimmed);
    }

    public static boolean isKnownVideoPackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        for (String p : KNOWN_VIDEO_PACKAGES) {
            if (p.equals(pkg)) return true;
        }
        return DYNAMIC_VIDEO_PACKAGES.contains(pkg);
    }
}
