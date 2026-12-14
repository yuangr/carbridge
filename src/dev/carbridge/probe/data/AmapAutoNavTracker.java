// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;

import java.util.Locale;

import dev.carbridge.probe.domain.Iap2RouteGuidanceHelper;

/**
 * Listens for AutoNavi Amap Auto ({@code com.autonavi.amapauto}) standard navigation broadcasts
 * ({@code AUTONAVI_STANDARD_BROADCAST_SEND}) and maintains the latest normalized route-guidance
 * snapshot for iAP2 {@code 0x5201}/{@code 0x5202} instrument-cluster and HUD forwarding.
 */
public final class AmapAutoNavTracker {

    private static final int MAX_RX_LOGS_PER_SESSION = 24;
    private static final Object LOCK = new Object();

    private static volatile Iap2RouteGuidanceHelper.RouteGuidanceSnapshot latestSnapshot =
        Iap2RouteGuidanceHelper.RouteGuidanceSnapshot.idle();
    private static BroadcastReceiver registeredReceiver;
    private static Context registeredAppContext;
    private static int rxLogCount = 0;

    private AmapAutoNavTracker() {}

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    public static void register(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        synchronized (LOCK) {
            if (registeredReceiver != null) {
                return;
            }
            BroadcastReceiver rx = new BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent intent) {
                    handleBroadcast(intent);
                }
            };
            IntentFilter filter = new IntentFilter(Iap2RouteGuidanceHelper.AMAP_ACTION_SEND);
            try {
                if (Build.VERSION.SDK_INT >= 33) {
                    app.registerReceiver(rx, filter, Context.RECEIVER_EXPORTED);
                } else {
                    app.registerReceiver(rx, filter);
                }
                registeredReceiver = rx;
                registeredAppContext = app;
                latestSnapshot = Iap2RouteGuidanceHelper.RouteGuidanceSnapshot.idle();
                rxLogCount = 0;
            } catch (Throwable ignored) {}
        }
    }

    public static void unregister(Context ctx) {
        synchronized (LOCK) {
            BroadcastReceiver rx = registeredReceiver;
            Context app = registeredAppContext != null
                ? registeredAppContext
                : (ctx != null && ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx);
            registeredReceiver = null;
            registeredAppContext = null;
            latestSnapshot = Iap2RouteGuidanceHelper.RouteGuidanceSnapshot.idle();
            rxLogCount = 0;
            if (rx != null && app != null) {
                try {
                    app.unregisterReceiver(rx);
                } catch (Throwable ignored) {}
            }
        }
    }

    public static Iap2RouteGuidanceHelper.RouteGuidanceSnapshot queryCurrentSnapshot() {
        return Iap2RouteGuidanceHelper.resolveFreshSnapshot(
            latestSnapshot, SystemClock.elapsedRealtime());
    }

    private static void handleBroadcast(Intent intent) {
        if (intent == null || !Iap2RouteGuidanceHelper.AMAP_ACTION_SEND.equals(intent.getAction())) {
            return;
        }
        Bundle extras = intent.getExtras();
        if (extras == null) {
            return;
        }
        int keyType = readIntExtra(extras, "KEY_TYPE", -1);
        long nowElapsed = SystemClock.elapsedRealtime();

        if (keyType == Iap2RouteGuidanceHelper.AMAP_KEY_TYPE_GUIDE_INFO) {
            int guideType = readIntExtra(extras, "TYPE", 0);
            int icon = readIntExtra(extras, "ICON", -1);
            int newIcon = readIntExtra(extras, "NEW_ICON", -1);
            int roundaboutExit = readIntExtra(extras, "ROUNG_ABOUT_NUM",
                readIntExtra(extras, "ROUND_ABOUT_NUM", 0));
            String curRoad = readStringExtra(extras, "CUR_ROAD_NAME");
            String nextRoad = readStringExtra(extras, "NEXT_ROAD_NAME");
            int segRemainM = readIntExtra(extras, "SEG_REMAIN_DIS", 0);
            int routeRemainM = readIntExtra(extras, "ROUTE_REMAIN_DIS", 0);
            int routeRemainSec = readIntExtra(extras, "ROUTE_REMAIN_TIME", 0);
            long nowEpochSec = System.currentTimeMillis() / 1000L;

            Iap2RouteGuidanceHelper.RouteGuidanceSnapshot next =
                Iap2RouteGuidanceHelper.fromAmapAutoGuideInfo(
                    guideType, icon, newIcon, roundaboutExit, curRoad, nextRoad,
                    segRemainM, routeRemainM, routeRemainSec, nowElapsed, nowEpochSec);
            latestSnapshot = next;
            logBoundedGuideRx(keyType, guideType, icon, newIcon, roundaboutExit, next);
        } else if (keyType == Iap2RouteGuidanceHelper.AMAP_KEY_TYPE_STATE) {
            int extraState = readIntExtra(extras, "EXTRA_STATE", -1);
            Iap2RouteGuidanceHelper.RouteGuidanceSnapshot prev = latestSnapshot;
            Iap2RouteGuidanceHelper.RouteGuidanceSnapshot next =
                Iap2RouteGuidanceHelper.applyAmapAutoStateEvent(prev, extraState, nowElapsed);
            latestSnapshot = next;
            if (prev == null || next.routeState != prev.routeState) {
                logBoundedStateRx(keyType, extraState, next);
            }
        }
    }

    private static void logBoundedGuideRx(
            int keyType,
            int guideType,
            int icon,
            int newIcon,
            int roundaboutExit,
            Iap2RouteGuidanceHelper.RouteGuidanceSnapshot snap) {
        boolean shouldLog;
        int idx;
        synchronized (LOCK) {
            shouldLog = rxLogCount < MAX_RX_LOGS_PER_SESSION;
            if (shouldLog) {
                rxLogCount++;
            }
            idx = rxLogCount;
        }
        if (shouldLog) {
            CarDisplayController.logSessionEvent("AMAP_AUTO_NAV_RX", String.format(Locale.ROOT,
                "idx=%d keyType=%d guideType=%d icon=%d newIcon=%d roundExit=%d "
                    + "state=%d mType=%d segDisM=%d remDisM=%d remTimeS=%d curLen=%d nextLen=%d",
                idx, keyType, guideType, icon, newIcon, roundaboutExit,
                snap.routeState, snap.maneuverType, snap.segRemainDisM, snap.routeRemainDisM,
                snap.routeRemainTimeSec, snap.currentRoadName.length(), snap.afterRoadName.length()));
        }
    }

    private static void logBoundedStateRx(
            int keyType,
            int extraState,
            Iap2RouteGuidanceHelper.RouteGuidanceSnapshot snap) {
        boolean shouldLog;
        int idx;
        synchronized (LOCK) {
            shouldLog = rxLogCount < MAX_RX_LOGS_PER_SESSION;
            if (shouldLog) {
                rxLogCount++;
            }
            idx = rxLogCount;
        }
        if (shouldLog) {
            CarDisplayController.logSessionEvent("AMAP_AUTO_NAV_RX", String.format(Locale.ROOT,
                "idx=%d keyType=%d extraState=%d state=%d",
                idx, keyType, extraState, snap.routeState));
        }
    }

    @SuppressWarnings("deprecation")
    private static int readIntExtra(Bundle extras, String key, int fallback) {
        if (extras == null || key == null || !extras.containsKey(key)) {
            return fallback;
        }
        try {
            Object raw = extras.get(key);
            if (raw instanceof Number) {
                return ((Number) raw).intValue();
            }
            if (raw instanceof String) {
                String s = ((String) raw).trim();
                if (!s.isEmpty()) {
                    return Integer.parseInt(s);
                }
            }
        } catch (Throwable ignored) {}
        return fallback;
    }

    @SuppressWarnings("deprecation")
    private static String readStringExtra(Bundle extras, String key) {
        if (extras == null || key == null || !extras.containsKey(key)) {
            return "";
        }
        try {
            Object raw = extras.get(key);
            return raw != null ? raw.toString() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }
}
