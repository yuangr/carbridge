// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.app.Notification;
import android.os.Bundle;
import android.os.SystemClock;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import dev.carbridge.probe.domain.MediaControlPolicy;
import dev.carbridge.probe.domain.MusicLyricsHelper;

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

    private static final String PKG_AMAP = "com.autonavi.minimap";
    private static final String PKG_AMAP_AUTO = "com.autonavi.amapauto";
    private static final long AMAP_SAMPLE_MIN_INTERVAL_MS = 5_000L;
    private static final int AMAP_MAX_SAMPLES_PER_SESSION = 15;
    private static final int MAX_FIELD_CHARS = 80;

    private static final Object AMAP_SAMPLE_LOCK = new Object();
    private static int sampledSessionGen = -1;
    private static int sampledCount = 0;
    private static long lastSampleMs = 0L;
    private static volatile CarMediaNotificationListener activeInstance;

    @Override
    public void onListenerConnected() {
        activeInstance = this;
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
        if (isMediaOrLyricNotification(sbn)) {
            CarMediaSessionTracker.notifyChanged();
        }
        maybeSampleAmapNavigationNotification(sbn);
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

    private static void maybeExtractNotificationLyric(StatusBarNotification sbn) {
        if (sbn == null) return;
        String pkg = sbn.getPackageName();
        if (!MusicLyricsHelper.supportsNotificationLyrics(pkg)) return;
        Notification n = sbn.getNotification();
        if (n == null) return;
        Bundle extras = n.extras;
        if (extras != null) {
            for (String key : extras.keySet()) {
                if (MusicLyricsHelper.isLyricExtraKey(key)) {
                    CharSequence cs = extras.getCharSequence(key);
                    if (cs != null && cs.length() > 0) {
                        String raw = cs.toString().trim();
                        if (!raw.isEmpty()) {
                            CarMediaSessionTracker.updateNotificationLyric(
                                pkg, raw, MusicLyricsHelper.looksLikeTimedLrc(raw));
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
                CarMediaSessionTracker.updateNotificationLyric(pkg, ticker, false);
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

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        if (activeInstance == null) activeInstance = this;
        if (isMediaOrLyricNotification(sbn)) {
            CarMediaSessionTracker.notifyChanged();
        }
    }

    @SuppressWarnings("deprecation")
    private static void maybeSampleAmapNavigationNotification(StatusBarNotification sbn) {
        if (sbn == null) return;
        String pkg = sbn.getPackageName();
        if (!PKG_AMAP.equals(pkg) && !PKG_AMAP_AUTO.equals(pkg)) {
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
