// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.app.Notification;
import android.os.Bundle;
import android.os.SystemClock;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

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

    @Override
    public void onListenerConnected() {
        CarMediaSessionTracker.notifyChanged();
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        CarMediaSessionTracker.notifyChanged();
        maybeSampleAmapNavigationNotification(sbn);
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        CarMediaSessionTracker.notifyChanged();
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
