// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Pure-Java instrument cluster map layout, {@code showUI} option parser, and navigation HUD
 * banner formatter (zero {@code android.*} dependencies).
 */
public final class ClusterMapLayout {

    public static final int MAX_CLUSTER_LANES = 8;

    private ClusterMapLayout() {}

    /** Geometry derived from the secondary {@code type=111} display and its visible {@code safeArea}. */
    public static final class Layout {
        public final int viewW;
        public final int viewH;
        public final int safeX;
        public final int safeY;
        public final int safeW;
        public final int safeH;
        public final float bannerTop;
        public final float bannerBottom;
        public final float bannerHeight;
        public final float textSize;
        public final float padding;
        public final float compassRadius;
        public final float compassY;
        public final boolean topBanner;

        public Layout(
                int viewW,
                int viewH,
                int safeX,
                int safeY,
                int safeW,
                int safeH,
                float bannerTop,
                float bannerBottom,
                float bannerHeight,
                float textSize,
                float padding,
                float compassRadius,
                float compassY,
                boolean topBanner) {
            this.viewW = viewW;
            this.viewH = viewH;
            this.safeX = safeX;
            this.safeY = safeY;
            this.safeW = safeW;
            this.safeH = safeH;
            this.bannerTop = bannerTop;
            this.bannerBottom = bannerBottom;
            this.bannerHeight = bannerHeight;
            this.textSize = textSize;
            this.padding = padding;
            this.compassRadius = compassRadius;
            this.compassY = compassY;
            this.topBanner = topBanner;
        }
    }

    /** Display toggles extracted from the head unit's {@code showUI} query string. */
    public static final class ShowUiOptions {
        public static final ShowUiOptions DEFAULT = new ShowUiOptions(false, true, false);

        public final boolean showCompass;
        public final boolean showEta;
        public final boolean hideSpeedLimit;

        public ShowUiOptions(boolean showCompass, boolean showEta, boolean hideSpeedLimit) {
            this.showCompass = showCompass;
            this.showEta = showEta;
            this.hideSpeedLimit = hideSpeedLimit;
        }
    }

    /** Normalized navigation HUD banner model for the secondary cluster overlay. */
    public static final class BannerModel {
        public final boolean activeRoute;
        public final int maneuverType;
        public final String distanceText;
        public final String roadText;
        public final String remainingText;
        public final String etaText;
        public final List<Iap2RouteGuidanceHelper.LaneInfo> lanes;
        public final String fingerprint;

        public BannerModel(
                boolean activeRoute,
                int maneuverType,
                String distanceText,
                String roadText,
                String remainingText,
                String etaText,
                List<Iap2RouteGuidanceHelper.LaneInfo> lanes,
                String fingerprint) {
            this.activeRoute = activeRoute;
            this.maneuverType = maneuverType;
            this.distanceText = distanceText != null ? distanceText : "";
            this.roadText = roadText != null ? roadText : "";
            this.remainingText = remainingText != null ? remainingText : "";
            this.etaText = etaText != null ? etaText : "";
            this.lanes = lanes != null
                ? Collections.unmodifiableList(new ArrayList<>(lanes))
                : Collections.emptyList();
            this.fingerprint = fingerprint != null ? fingerprint : "";
        }
    }

    /** Computes banner placement and typography sizes inside {@code safeArea}. */
    public static Layout compute(int viewW, int viewH, int safeX, int safeY, int safeW, int safeH) {
        int vw = Math.max(1, viewW);
        int vh = Math.max(1, viewH);
        int sx = (safeX >= 0 && safeX < vw) ? safeX : 0;
        int sy = (safeY >= 0 && safeY < vh) ? safeY : 0;
        int sw = (safeW > 0 && sx + safeW <= vw) ? safeW : (vw - sx);
        int sh = (safeH > 0 && sy + safeH <= vh) ? safeH : (vh - sy);

        float baseSize = Math.min(sh * 0.36f, sw * 0.22f);
        float normalHeight = Math.min(baseSize, Math.max(52f, baseSize * 0.76f));
        float bannerHeight = (sw < vw) ? Math.min(normalHeight, Math.max(52f, sw / 8f)) : normalHeight;
        boolean topBanner = (sy + sh) < vh;
        float bannerTop = topBanner ? sy : (sy + sh - bannerHeight);
        float bannerBottom = topBanner ? (sy + bannerHeight) : (sy + sh);
        float textSize = bannerHeight * 0.44f;
        float padding = bannerHeight * 0.16f;
        float compassRadius = baseSize * 0.38f;
        float compassY = (topBanner ? bannerBottom : sy) + compassRadius * 1.25f;

        return new Layout(vw, vh, sx, sy, sw, sh,
            bannerTop, bannerBottom, bannerHeight, textSize, padding, compassRadius, compassY, topBanner);
    }

    /** Parses optional query flags on CarPlay {@code showUI} URLs (defaults: compass off, ETA on). */
    public static ShowUiOptions parseShowUiOptions(String url) {
        if (url == null || url.trim().isEmpty()) {
            return ShowUiOptions.DEFAULT;
        }
        int q = url.indexOf('?');
        if (q < 0 || q + 1 >= url.length()) {
            return ShowUiOptions.DEFAULT;
        }
        boolean showCompass = false;
        boolean showEta = true;
        boolean hideSpeedLimit = false;
        String query = url.substring(q + 1);
        String[] parts = query.split("&");
        for (String part : parts) {
            if ("showCompass=user".equals(part)) {
                showCompass = true;
            } else if ("showETA=yes".equals(part)) {
                showEta = true;
            } else if ("showETA=no".equals(part)) {
                showEta = false;
            } else if ("showSpeedLimit=no".equals(part)) {
                hideSpeedLimit = true;
            }
        }
        return new ShowUiOptions(showCompass, showEta, hideSpeedLimit);
    }

    /** Formats distance in meters cleanly for cluster HUD overlays. */
    public static String formatDistanceMeters(int meters) {
        if (meters <= 0) {
            return "前方";
        }
        if (meters < 1000) {
            int rounded = meters > 100 ? ((meters + 5) / 10) * 10 : meters;
            return rounded + " 米";
        }
        return String.format(Locale.ROOT, "%.1f 公里", meters / 1000.0);
    }

    /** Splits distance into {@code [number, unit]} for large hero typography. */
    public static String[] splitDistance(int meters) {
        if (meters <= 0) {
            return new String[] { "前方", "" };
        }
        if (meters < 1000) {
            int rounded = meters > 100 ? ((meters + 5) / 10) * 10 : meters;
            return new String[] { String.valueOf(rounded), "米" };
        }
        return new String[] { String.format(Locale.ROOT, "%.1f", meters / 1000.0), "公里" };
    }

    /** Formats remaining route duration concisely in Chinese. */
    public static String formatRemainTimeMinutes(int seconds) {
        if (seconds <= 0) return "";
        int totalMin = Math.max(1, Math.round(seconds / 60.0f));
        if (totalMin < 60) {
            return totalMin + " 分钟";
        }
        int hours = totalMin / 60;
        int remMin = totalMin % 60;
        return remMin > 0 ? (hours + " 小时 " + remMin + " 分") : (hours + " 小时");
    }

    /** Formats upcoming secondary maneuver preview text for the cluster card. */
    public static String formatSecondaryManeuver(Iap2RouteGuidanceHelper.SecondaryManeuver sm) {
        if (sm == null) return "";
        String turn;
        switch (sm.maneuverType) {
            case Iap2RouteGuidanceHelper.MAN_TYPE_LEFT_TURN:
            case Iap2RouteGuidanceHelper.MAN_TYPE_SHARP_LEFT_TURN:
                turn = "左转";
                break;
            case Iap2RouteGuidanceHelper.MAN_TYPE_RIGHT_TURN:
            case Iap2RouteGuidanceHelper.MAN_TYPE_SHARP_RIGHT_TURN:
                turn = "右转";
                break;
            case Iap2RouteGuidanceHelper.MAN_TYPE_SLIGHT_LEFT_TURN:
            case Iap2RouteGuidanceHelper.MAN_TYPE_KEEP_LEFT:
                turn = "靠左";
                break;
            case Iap2RouteGuidanceHelper.MAN_TYPE_SLIGHT_RIGHT_TURN:
            case Iap2RouteGuidanceHelper.MAN_TYPE_KEEP_RIGHT:
            case Iap2RouteGuidanceHelper.MAN_TYPE_OFF_RAMP:
                turn = "靠右";
                break;
            case Iap2RouteGuidanceHelper.MAN_TYPE_U_TURN:
                turn = "掉头";
                break;
            case Iap2RouteGuidanceHelper.MAN_TYPE_ENTER_ROUNDABOUT:
            case Iap2RouteGuidanceHelper.MAN_TYPE_EXIT_ROUNDABOUT:
                turn = "环岛";
                break;
            case Iap2RouteGuidanceHelper.MAN_TYPE_ARRIVE_AT_DESTINATION:
                turn = "到达终点";
                break;
            default:
                turn = "直行";
                break;
        }
        String distPart = sm.distanceBetweenM > 0 ? (formatDistanceMeters(sm.distanceBetweenM) + " ") : "";
        return "随后 " + distPart + turn;
    }

    /** Human-readable cluster banner label for the foreground map app package. */
    public static String clusterMapLabel(String primaryPackage) {
        if (AppCatalog.isAmapPackage(primaryPackage)) return "高德地图 · 仪表盘";
        if (AppCatalog.PKG_BAIDU_MAP.equals(primaryPackage)) return "百度地图 · 仪表盘";
        if (AppCatalog.PKG_TENCENT_MAP.equals(primaryPackage)) return "腾讯地图 · 仪表盘";
        if (AppCatalog.PKG_GOOGLE_MAPS.equals(primaryPackage)) return "Google 地图 · 仪表盘";
        return "地图 · 仪表盘";
    }

    /** Converts a route-guidance snapshot into an immutable cluster overlay model with fingerprint. */
    public static BannerModel fromSnapshot(
            Iap2RouteGuidanceHelper.RouteGuidanceSnapshot snap,
            boolean showEta,
            String formattedEtaClock) {
        return fromSnapshot(snap, showEta, formattedEtaClock, "高德地图 · 仪表盘");
    }

    /** Same as {@link #fromSnapshot(RouteGuidanceSnapshot, boolean, String)} with an explicit cruise label. */
    public static BannerModel fromSnapshot(
            Iap2RouteGuidanceHelper.RouteGuidanceSnapshot snap,
            boolean showEta,
            String formattedEtaClock,
            String cruiseLabel) {
        if (snap == null || !snap.isActiveRoute()) {
            String label = (cruiseLabel != null && !cruiseLabel.trim().isEmpty())
                ? cruiseLabel.trim() : "高德地图 · 仪表盘";
            String fp = "cruise|" + label + "|" + (formattedEtaClock != null ? formattedEtaClock : "");
            return new BannerModel(false, Iap2RouteGuidanceHelper.MAN_TYPE_NO_TURN,
                "", label, "", formattedEtaClock != null ? formattedEtaClock : "",
                Collections.<Iap2RouteGuidanceHelper.LaneInfo>emptyList(), fp);
        }

        String dist = formatDistanceMeters(snap.segRemainDisM);
        String road = (snap.afterRoadName != null && !snap.afterRoadName.trim().isEmpty())
            ? snap.afterRoadName.trim()
            : ((snap.currentRoadName != null && !snap.currentRoadName.trim().isEmpty())
                ? snap.currentRoadName.trim()
                : "沿当前道路行驶");
        String rem = snap.routeRemainDisM > 0
            ? ("剩余 " + formatDistanceMeters(snap.routeRemainDisM))
            : "";
        String eta = (showEta && formattedEtaClock != null && !formattedEtaClock.trim().isEmpty())
            ? ("预计 " + formattedEtaClock.trim() + " 到达")
            : "";

        List<Iap2RouteGuidanceHelper.LaneInfo> lanes = new ArrayList<>();
        StringBuilder laneFp = new StringBuilder();
        if (snap.lanes != null) {
            int limit = Math.min(MAX_CLUSTER_LANES, snap.lanes.size());
            for (int i = 0; i < limit; i++) {
                Iap2RouteGuidanceHelper.LaneInfo li = snap.lanes.get(i);
                if (li != null) {
                    lanes.add(li);
                    if (laneFp.length() > 0) laneFp.append(',');
                    laneFp.append(li.fingerprint());
                }
            }
        }

        String fp = "nav|" + snap.maneuverType + "|" + dist + "|" + road + "|"
            + rem + "|" + eta + "|" + laneFp.toString();
        return new BannerModel(true, snap.maneuverType, dist, road, rem, eta, lanes, fp);
    }

    /** Returns true when {@code packageName} is a supported navigation map app eligible for cluster map mirror. */
    public static boolean isNavigationMapPackage(String packageName) {
        if (packageName == null) return false;
        String pkg = packageName.trim().toLowerCase(Locale.ROOT);
        return "com.autonavi.minimap".equals(pkg)
            || "com.autonavi.amapauto".equals(pkg)
            || "com.baidu.baidumap".equals(pkg)
            || "com.tencent.map".equals(pkg)
            || "com.google.android.apps.maps".equals(pkg);
    }

    /**
     * Decides whether the cluster {@code type=111} surface should mirror the live map app.
     * When card-only mode is enabled, non-Amap map apps (e.g. Baidu Map) without active structured
     * TBT guidance automatically fall back to live map mirroring instead of staying on standby.
     */
    public static boolean shouldShowClusterLiveMap(
            boolean cardOnlyMode,
            boolean primaryIsMapApp,
            String primaryPackage,
            boolean hasActiveStructuredGuidance,
            boolean homeOverlayVisible,
            boolean hasFirstFrame) {
        if (!primaryIsMapApp || homeOverlayVisible || !hasFirstFrame) {
            return false;
        }
        if (!cardOnlyMode) {
            return true;
        }
        return !hasActiveStructuredGuidance && !AppCatalog.isAmapPackage(primaryPackage);
    }
}
