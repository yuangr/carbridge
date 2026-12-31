// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.app.Notification;
import android.media.session.MediaSession;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import dev.carbridge.probe.domain.AppCatalog;
import dev.carbridge.probe.domain.Iap2RouteGuidanceHelper;
import dev.carbridge.probe.domain.MediaControlPolicy;
import dev.carbridge.probe.domain.MusicLyricsHelper;
import dev.carbridge.probe.domain.RtspRunState;
import dev.carbridge.probe.domain.VoipCallAudioPolicy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * Enables {@link android.media.session.MediaSessionManager#getActiveSessions} so the CarPlay
 * Right Card ({@link dev.carbridge.probe.CarPlayMediaCardActivity}) and iAP2 {@code 0x5001}
 * NowPlaying bridge can display live song metadata, and performs bounded read-only sampling of
 * Amap navigation notifications during active CarPlay sessions for future cluster TBT support.
 */
public final class CarMediaNotificationListener extends NotificationListenerService {

    private static final String PKG_AMAP = dev.carbridge.probe.domain.AppCatalog.PKG_AMAP_PHONE;
    private static final String PKG_AMAP_AUTO = dev.carbridge.probe.domain.AppCatalog.PKG_AMAP_AUTO;
    private static final String PKG_BAIDU_MAP = dev.carbridge.probe.domain.AppCatalog.PKG_BAIDU_MAP;
    private static final String PKG_BAIDU_MAP_AUTO = "com.baidu.BaiduMap.auto";
    private static final long AMAP_SAMPLE_MIN_INTERVAL_MS = 5_000L;
    private static final int AMAP_MAX_SAMPLES_PER_SESSION = 15;
    private static final int MAX_FIELD_CHARS = 80;

    private static final Object AMAP_SAMPLE_LOCK = new Object();
    private static int sampledSessionGen = -1;
    private static int sampledCount = 0;
    private static long lastSampleMs = 0L;
    private static int navNotifParsedSessionGen = -1;
    private static volatile Iap2RouteGuidanceHelper.RouteGuidanceSnapshot latestNavNotifSnapshot =
        Iap2RouteGuidanceHelper.RouteGuidanceSnapshot.idle();
    private static volatile CarMediaNotificationListener activeInstance;
    private static volatile String activeWechatCallNotifKey = null;
    private static volatile String activeIncomingCallNotifKey = null;
    private static volatile VoipCallAudioPolicy.WechatNotifState lastWechatNotifState =
        VoipCallAudioPolicy.WechatNotifState.NONE;

    private static boolean isNavigationNotificationPackage(String pkg) {
        return PKG_AMAP.equals(pkg)
            || PKG_AMAP_AUTO.equals(pkg)
            || PKG_BAIDU_MAP.equals(pkg)
            || PKG_BAIDU_MAP_AUTO.equals(pkg);
    }

    @Override
    public void onListenerConnected() {
        activeInstance = this;
        try {
            StatusBarNotification[] active = getActiveNotifications();
            if (active != null) {
                for (StatusBarNotification sbn : active) {
                    if (sbn == null) continue;
                    maybeExtractNotificationLyric(sbn);
                    maybeExtractAmapNavigationGuidance(sbn);
                    maybeUpdateWechatCallHint(sbn, false);
                }
            }
        } catch (Throwable ignored) {}
        CarMediaSessionTracker.notifyChanged();
    }

    @Override
    public void onListenerDisconnected() {
        if (activeInstance == this) {
            activeInstance = null;
        }
        CarMediaSessionTracker.notifyChanged();
    }

    @Override
    public void onDestroy() {
        if (activeInstance == this) {
            activeInstance = null;
        }
        super.onDestroy();
    }

    /**
     * Dispatches a transport control command by invoking the target app's own {@code MediaStyle}
     * notification action {@link android.app.PendingIntent}. This is the exact mechanism SystemUI
     * uses and is accepted by AndroidX Media3 apps (such as Apple Music) that reject third-party
     * {@code MediaController.TransportControls} callers.
     */
    @SuppressWarnings("deprecation")
    public static boolean dispatchMediaNotificationAction(
            String packageName, MediaControlPolicy.Command command) {
        CarMediaNotificationListener svc = activeInstance;
        if (svc == null || packageName == null || packageName.isEmpty() || command == null) {
            return false;
        }
        StatusBarNotification[] active;
        try {
            active = svc.getActiveNotifications();
        } catch (Throwable ignored) {
            return false;
        }
        if (active == null || active.length == 0) {
            return false;
        }
        for (StatusBarNotification sbn : active) {
            if (sbn == null || !packageName.equals(sbn.getPackageName())) continue;
            Notification n = sbn.getNotification();
            if (n == null || n.actions == null || n.actions.length == 0) continue;
            Bundle extras = n.extras;
            String template = extras != null ? extras.getString(Notification.EXTRA_TEMPLATE, "") : "";
            boolean isMediaStyle = Notification.CATEGORY_TRANSPORT.equals(n.category)
                || (template != null && template.contains("MediaStyle"))
                || (extras != null && (extras.containsKey(Notification.EXTRA_MEDIA_SESSION)
                    || extras.containsKey("androidx.media3.session")));
            if (!isMediaStyle) continue;

            String[] titles = new String[n.actions.length];
            for (int i = 0; i < n.actions.length; i++) {
                Notification.Action a = n.actions[i];
                titles[i] = (a != null && a.title != null) ? a.title.toString() : "";
            }
            int[] compact = extras != null ? extras.getIntArray(Notification.EXTRA_COMPACT_ACTIONS) : null;
            int idx = MediaControlPolicy.resolveNotificationActionIndex(titles, compact, command);
            if (idx >= 0 && idx < n.actions.length) {
                Notification.Action chosen = n.actions[idx];
                if (chosen != null && chosen.actionIntent != null) {
                    try {
                        chosen.actionIntent.send();
                        return true;
                    } catch (Throwable ignored) {}
                }
            }
        }
        return false;
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (activeInstance == null) activeInstance = this;
        maybeExtractNotificationLyric(sbn);
        maybeExtractAmapTrafficLight(sbn);
        maybeExtractAmapNavigationGuidance(sbn);
        maybeUpdateWechatCallHint(sbn, false);
        maybeHandleIncomingCallNotification(sbn, false);
        if (isMediaOrLyricNotification(sbn)) {
            CarMediaSessionTracker.notifyChanged();
        }
        maybeSampleAmapNavigationNotification(sbn);
    }

    private static void maybeHandleIncomingCallNotification(StatusBarNotification sbn, boolean removed) {
        if (sbn == null || !CarDisplayController.isVirtualDisplaySessionMounted()) return;
        String key = sbn.getKey();
        if (removed) {
            if (key != null && key.equals(activeIncomingCallNotifKey)) {
                activeIncomingCallNotifKey = null;
                dev.carbridge.probe.domain.StreamSetupProbe.requestIncomingRingtoneStop("call_notif_removed");
            }
            return;
        }
        Notification n = sbn.getNotification();
        if (n == null) return;
        Bundle extras = n.extras;
        int callStyleType = extras != null ? extras.getInt(Notification.EXTRA_CALL_TYPE, 0) : 0;
        String channelId = n.getChannelId() != null ? n.getChannelId() : "";
        boolean ongoing = sbn.isOngoing() || (n.flags & Notification.FLAG_ONGOING_EVENT) != 0;
        boolean insistent = (n.flags & Notification.FLAG_INSISTENT) != 0;
        boolean isIncomingCall = VoipCallAudioPolicy.isIncomingCallNotification(
            n.category,
            callStyleType,
            n.fullScreenIntent != null,
            insistent,
            ongoing,
            channelId);
        if (isIncomingCall) {
            activeIncomingCallNotifKey = key;
            CarPlaySessionService.wakeScreenForIncomingCall("call_notif");
            boolean isVoipPkg = AppCatalog.isKnownVoipPackage(sbn.getPackageName());
            boolean allowAlert = VoipCallAudioPolicy.shouldAllowIncomingRingtoneAlert(
                isVoipPkg,
                RtspRunState.telephonyCallBridgeEnabled,
                RtspRunState.voipCallBridgeEnabled,
                CarPlayTelephonyBridge.isBluetoothHfpScoActiveNow(),
                CarPlayTelephonyBridge.isBluetoothScoDeviceAvailableNow());
            if (allowAlert
                    && !dev.carbridge.probe.domain.StreamSetupProbe.isTelephonyActive()
                    && !CarPlayTelephonyBridge.isInCallOrCommunicationModeNow()) {
                dev.carbridge.probe.domain.StreamSetupProbe.requestIncomingRingtoneStart("call_notif");
            }
        } else if (key != null && key.equals(activeIncomingCallNotifKey)) {
            activeIncomingCallNotifKey = null;
            dev.carbridge.probe.domain.StreamSetupProbe.requestIncomingRingtoneStop("call_notif_updated_non_incoming");
        }
    }

    private static void maybeUpdateWechatCallHint(StatusBarNotification sbn, boolean removed) {
        if (sbn == null
                || !AppCatalog.isKnownVoipPackage(sbn.getPackageName())
                || !VoipCallAudioPolicy.supportsVoipDuplexRedirect(Build.VERSION.SDK_INT)) {
            return;
        }
        String key = sbn.getKey();
        if (removed) {
            if (key != null && key.equals(activeWechatCallNotifKey)) {
                activeWechatCallNotifKey = null;
                lastWechatNotifState = VoipCallAudioPolicy.WechatNotifState.NONE;
                CarDisplayController.setWechatCallHintAsync(false, false, "");
            }
            return;
        }
        Notification n = sbn.getNotification();
        if (n == null) return;
        Bundle extras = n.extras;
        int callStyleType = extras != null ? extras.getInt(Notification.EXTRA_CALL_TYPE, 0) : 0;
        boolean ongoing = sbn.isOngoing() || (n.flags & Notification.FLAG_ONGOING_EVENT) != 0;
        boolean insistent = (n.flags & Notification.FLAG_INSISTENT) != 0;
        VoipCallAudioPolicy.WechatNotifState state =
            VoipCallAudioPolicy.classifyVoipCallNotification(
                sbn.getPackageName(),
                RtspRunState.enabledVoipPackages,
                n.category,
                n.getChannelId(),
                ongoing,
                insistent,
                callStyleType);
        if (state != VoipCallAudioPolicy.WechatNotifState.NONE) {
            activeWechatCallNotifKey = key;
            if (state != lastWechatNotifState) {
                lastWechatNotifState = state;
                CarDisplayController.setWechatCallHintAsync(
                    state == VoipCallAudioPolicy.WechatNotifState.INCOMING,
                    state == VoipCallAudioPolicy.WechatNotifState.ONGOING,
                    sbn.getPackageName());
            }
        } else if (key != null && key.equals(activeWechatCallNotifKey)) {
            activeWechatCallNotifKey = null;
            lastWechatNotifState = VoipCallAudioPolicy.WechatNotifState.NONE;
            CarDisplayController.setWechatCallHintAsync(false, false, "");
        }
    }

    private static boolean isMediaOrLyricNotification(StatusBarNotification sbn) {
        if (sbn == null) return false;
        String pkg = sbn.getPackageName();
        Notification n = sbn.getNotification();
        String category = n != null ? n.category : null;
        Bundle extras = n != null ? n.extras : null;
        String template = extras != null ? extras.getString(Notification.EXTRA_TEMPLATE, "") : "";
        boolean hasMediaSessionExtra = extras != null
            && (extras.containsKey(Notification.EXTRA_MEDIA_SESSION)
                || extras.containsKey("androidx.media3.session"));
        boolean supportsLyrics = MusicLyricsHelper.supportsNotificationLyrics(pkg);
        String activePkg = CarMediaSessionTracker.getLastActiveMediaPackage();
        boolean matchesActive = pkg != null && !pkg.isEmpty() && pkg.equals(activePkg);
        return MediaControlPolicy.shouldRefreshMediaSessionForNotification(
            pkg, category, template, hasMediaSessionExtra, supportsLyrics, matchesActive);
    }

    @SuppressWarnings("deprecation")
    private static MediaSession.Token extractMediaSessionToken(Bundle extras) {
        if (extras == null) return null;
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                return extras.getParcelable(Notification.EXTRA_MEDIA_SESSION, MediaSession.Token.class);
            }
            return extras.getParcelable(Notification.EXTRA_MEDIA_SESSION);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String extractRawCharSeq(Bundle extras, String key) {
        if (extras == null || key == null) return "";
        try {
            CharSequence cs = extras.getCharSequence(key);
            return cs != null ? cs.toString().replace('\n', ' ').replace('\r', ' ').trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static void maybeExtractNotificationLyric(StatusBarNotification sbn) {
        if (sbn == null) return;
        String pkg = sbn.getPackageName();
        if (!MusicLyricsHelper.supportsNotificationLyrics(pkg)) return;
        Notification n = sbn.getNotification();
        if (n == null) return;
        Bundle extras = n.extras;
        MediaSession.Token token = extractMediaSessionToken(extras);
        String extraTitle = extractRawCharSeq(extras, Notification.EXTRA_TITLE);
        if (extras != null) {
            for (String key : extras.keySet()) {
                if (MusicLyricsHelper.isLyricExtraKey(key)) {
                    CharSequence cs = extras.getCharSequence(key);
                    if (cs != null && cs.length() > 0) {
                        String raw = cs.toString().trim();
                        if (!raw.isEmpty()) {
                            CarMediaSessionTracker.updateNotificationLyric(
                                pkg, raw, MusicLyricsHelper.looksLikeTimedLrc(raw), token, extraTitle);
                            return;
                        }
                    }
                }
            }
        }
        boolean lyricFlag = (n.flags & (0x01000000 | 0x02000000)) != 0;
        boolean ongoing = sbn.isOngoing() || (n.flags & Notification.FLAG_FOREGROUND_SERVICE) != 0;
        if ((lyricFlag || ongoing) && n.tickerText != null && n.tickerText.length() > 0) {
            String ticker = n.tickerText.toString().trim();
            if (!ticker.isEmpty()) {
                CarMediaSessionTracker.updateNotificationLyric(pkg, ticker, false, token, extraTitle);
                return;
            }
        }
        if (ongoing && extras != null) {
            String extraText = extractRawCharSeq(extras, Notification.EXTRA_TEXT);
            String extraSub = extractRawCharSeq(extras, Notification.EXTRA_SUB_TEXT);
            if (MusicLyricsHelper.isLikelyNotificationBodyLyric(extraText, extraTitle, extraSub)) {
                CarMediaSessionTracker.updateNotificationLyric(pkg, extraText, false, token, extraTitle);
            }
        }
    }

    private static void maybeExtractAmapTrafficLight(StatusBarNotification sbn) {
        if (sbn == null) return;
        String pkg = sbn.getPackageName();
        if (!PKG_AMAP.equals(pkg) && !PKG_AMAP_AUTO.equals(pkg)) return;
        Notification n = sbn.getNotification();
        if (n == null || n.extras == null) return;
        String title = extractCharSeq(n.extras, Notification.EXTRA_TITLE);
        String text = extractCharSeq(n.extras, Notification.EXTRA_TEXT);
        String big = extractCharSeq(n.extras, Notification.EXTRA_BIG_TEXT);
        String combined = title + " " + text + " " + big;
        if (combined.contains("灯")) {
            AmapLinkNavTracker.onAmapNotificationText(combined);
        }
    }

    /** Returns the latest fresh navigation guidance parsed from Amap notification fallback, or idle. */
    public static Iap2RouteGuidanceHelper.RouteGuidanceSnapshot queryNavNotificationSnapshot() {
        return Iap2RouteGuidanceHelper.resolveFreshSnapshot(
            latestNavNotifSnapshot, SystemClock.elapsedRealtime());
    }

    private static void maybeExtractAmapNavigationGuidance(StatusBarNotification sbn) {
        if (sbn == null) return;
        String pkg = sbn.getPackageName();
        if (!isNavigationNotificationPackage(pkg)) return;
        Notification n = sbn.getNotification();
        if (n == null || n.extras == null) return;
        String title = extractCharSeq(n.extras, Notification.EXTRA_TITLE);
        String text = extractCharSeq(n.extras, Notification.EXTRA_TEXT);
        String big = extractCharSeq(n.extras, Notification.EXTRA_BIG_TEXT);
        try {
            CharSequence[] textLines = n.extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES);
            if (textLines != null && textLines.length > 0) {
                StringBuilder linesSb = new StringBuilder(big);
                for (CharSequence line : textLines) {
                    if (line == null) continue;
                    String s = sanitize(line.toString());
                    if (!s.isEmpty()) {
                        if (linesSb.length() > 0) linesSb.append(' ');
                        linesSb.append(s);
                    }
                }
                big = linesSb.toString();
            }
        } catch (Throwable ignored) {}
        String sub = extractCharSeq(n.extras, Notification.EXTRA_SUB_TEXT);
        String sourceName = (PKG_BAIDU_MAP.equals(pkg) || PKG_BAIDU_MAP_AUTO.equals(pkg))
            ? "BaiduMap" : Iap2RouteGuidanceHelper.DEFAULT_SOURCE_NAME;
        Iap2RouteGuidanceHelper.RouteGuidanceSnapshot parsed =
            Iap2RouteGuidanceHelper.parseNavigationNotification(
                title, text, big, sub, sourceName,
                SystemClock.elapsedRealtime(), System.currentTimeMillis());
        if (parsed != null) {
            latestNavNotifSnapshot = parsed;
            int gen = CarDisplayController.getSessionGeneration();
            boolean shouldLog;
            synchronized (AMAP_SAMPLE_LOCK) {
                shouldLog = (navNotifParsedSessionGen != gen);
                if (shouldLog) {
                    navNotifParsedSessionGen = gen;
                }
            }
            if (shouldLog && CarDisplayController.isVirtualDisplaySessionMounted()) {
                CarDisplayController.logSessionEvent(
                    "AMAP_NAV_NOTIF_PARSED",
                    "pkg=" + pkg + " mType=" + parsed.maneuverType
                        + " segM=" + parsed.segRemainDisM
                        + " remM=" + parsed.routeRemainDisM
                        + " remS=" + parsed.routeRemainTimeSec);
            }
            CarDisplayController.requestClusterRedraw();
        }
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        if (activeInstance == null) activeInstance = this;
        if (sbn != null) {
            maybeUpdateWechatCallHint(sbn, true);
            maybeHandleIncomingCallNotification(sbn, true);
            String pkg = sbn.getPackageName();
            Notification n = sbn.getNotification();
            boolean wasOngoing = sbn.isOngoing()
                || (n != null && (n.flags & Notification.FLAG_FOREGROUND_SERVICE) != 0);
            if (isNavigationNotificationPackage(pkg) && wasOngoing) {
                latestNavNotifSnapshot = Iap2RouteGuidanceHelper.RouteGuidanceSnapshot.idle();
            }
        }
        if (isMediaOrLyricNotification(sbn)) {
            CarMediaSessionTracker.notifyChanged();
        }
    }

    @SuppressWarnings("deprecation")
    private static void maybeSampleAmapNavigationNotification(StatusBarNotification sbn) {
        if (sbn == null) return;
        String pkg = sbn.getPackageName();
        if (!isNavigationNotificationPackage(pkg)) {
            return;
        }
        if (!CarDisplayController.isVirtualDisplaySessionMounted()) {
            return;
        }
        int gen = CarDisplayController.getSessionGeneration();
        long now = SystemClock.elapsedRealtime();
        int sampleIndex;
        synchronized (AMAP_SAMPLE_LOCK) {
            if (sampledSessionGen != gen) {
                sampledSessionGen = gen;
                sampledCount = 0;
                lastSampleMs = 0L;
            }
            if (sampledCount >= AMAP_MAX_SAMPLES_PER_SESSION) {
                return;
            }
            if (lastSampleMs > 0L && (now - lastSampleMs) < AMAP_SAMPLE_MIN_INTERVAL_MS) {
                return;
            }
            lastSampleMs = now;
            sampledCount++;
            sampleIndex = sampledCount;
        }

        try {
            Notification n = sbn.getNotification();
            if (n == null) return;
            Bundle extras = n.extras;
            String title = extractCharSeq(extras, Notification.EXTRA_TITLE);
            String text = extractCharSeq(extras, Notification.EXTRA_TEXT);
            String subText = extractCharSeq(extras, Notification.EXTRA_SUB_TEXT);
            String bigText = extractCharSeq(extras, Notification.EXTRA_BIG_TEXT);
            List<String> keys = new ArrayList<>();
            if (extras != null) {
                Set<String> ks = extras.keySet();
                if (ks != null) {
                    keys.addAll(ks);
                    Collections.sort(keys);
                }
            }
            boolean hasContentView = n.contentView != null;
            boolean hasBigContentView = n.bigContentView != null;
            String channel = n.getChannelId() != null ? n.getChannelId() : "";
            String detail = "idx=" + sampleIndex
                + " pkg=" + pkg
                + " channel=" + sanitize(channel)
                + " title=" + title
                + " text=" + text
                + " subText=" + subText
                + " bigText=" + bigText
                + " hasContentView=" + hasContentView
                + " hasBigContentView=" + hasBigContentView
                + " extraKeys=" + keys;
            CarDisplayController.logSessionEvent("AMAP_NAV_NOTIF_SAMPLE", detail);
        } catch (Throwable ignored) {}
    }

    private static String extractCharSeq(Bundle extras, String key) {
        if (extras == null || key == null) return "";
        try {
            CharSequence cs = extras.getCharSequence(key);
            return cs != null ? sanitize(cs.toString()) : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String sanitize(String raw) {
        if (raw == null) return "";
        String flat = raw.replace('\n', ' ').replace('\r', ' ').trim();
        if (flat.length() > MAX_FIELD_CHARS) {
            return flat.substring(0, MAX_FIELD_CHARS) + "...";
        }
        return flat;
    }
}
