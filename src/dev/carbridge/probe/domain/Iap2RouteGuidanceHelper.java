// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java iAP2 RouteGuidance ({@code 0x5200}–{@code 0x5204}) protocol codec, AutoNavi Amap Auto
 * ({@code com.autonavi.amapauto}) standard-broadcast adapter, and phone AmapLink
 * ({@code com.autonavi.minimap}) parser (zero {@code android.*} dependencies).
 */
public final class Iap2RouteGuidanceHelper {

    public static final int MSG_START_ROUTE_GUIDANCE_UPDATES = 0x5200;
    public static final int MSG_ROUTE_GUIDANCE_UPDATE = 0x5201;
    public static final int MSG_ROUTE_GUIDANCE_MANEUVER_UPDATE = 0x5202;
    public static final int MSG_STOP_ROUTE_GUIDANCE_UPDATES = 0x5203;
    public static final int MSG_ROUTE_GUIDANCE_LANE_GUIDANCE_UPDATE = 0x5204;

    // 0x5200 StartRouteGuidanceUpdates TLV IDs
    public static final int START_TLV_COMPONENT_ID = 0x0000;
    public static final int START_TLV_SOURCE_NAME = 0x0001;
    public static final int START_TLV_SOURCE_SUPPORTS_RG = 0x0002;
    public static final int START_TLV_SUPPORTS_EXIT_INFO = 0x0003;

    // 0x5201 RouteGuidanceUpdate TLV IDs
    public static final int RGD_TLV_COMPONENT_ID = 0x0000;
    public static final int RGD_TLV_ROUTE_GUIDANCE_STATE = 0x0001;
    public static final int RGD_TLV_MANEUVER_STATE = 0x0002;
    public static final int RGD_TLV_CURRENT_ROAD_NAME = 0x0003;
    public static final int RGD_TLV_DESTINATION_NAME = 0x0004;
    public static final int RGD_TLV_ETA = 0x0005;
    public static final int RGD_TLV_TIME_REMAINING = 0x0006;
    public static final int RGD_TLV_DISTANCE_REMAINING = 0x0007;
    public static final int RGD_TLV_DISTANCE_STRING = 0x0008;
    public static final int RGD_TLV_DISTANCE_UNITS = 0x0009;
    public static final int RGD_TLV_DIST_TO_MANEUVER = 0x000A;
    public static final int RGD_TLV_DIST_TO_MANEUVER_STRING = 0x000B;
    public static final int RGD_TLV_DIST_TO_MANEUVER_UNITS = 0x000C;
    public static final int RGD_TLV_MANEUVER_LIST = 0x000D;
    public static final int RGD_TLV_MANEUVER_COUNT = 0x000E;
    public static final int RGD_TLV_VISIBLE_IN_APP = 0x000F;
    public static final int RGD_TLV_LANE_GUIDANCE_INDEX = 0x0010;
    public static final int RGD_TLV_LANE_GUIDANCE_TOTAL_COUNT = 0x0011;
    public static final int RGD_TLV_LANE_GUIDANCE_SHOWING = 0x0012;
    public static final int RGD_TLV_SOURCE_NAME = 0x0013;
    public static final int RGD_TLV_SOURCE_SUPPORTS_RG = 0x0014;

    // 0x5204 RouteGuidanceLaneGuidanceUpdate TLV IDs
    public static final int LANE_TLV_COMPONENT_ID = 0x0000;
    public static final int LANE_TLV_INDEX = 0x0001;
    public static final int LANE_TLV_LANE_INFO = 0x0002;
    public static final int LANE_TLV_DESCRIPTION = 0x0003;

    // Nested LaneInfo sub-TLV IDs inside 0x5204 / 0x0002
    public static final int LANE_INFO_TLV_POSITION = 0x0000;
    public static final int LANE_INFO_TLV_ANGLES = 0x0001;
    public static final int LANE_INFO_TLV_STATUS = 0x0002;

    public static final int LANE_STATUS_NOT_GOOD = 0;
    public static final int LANE_STATUS_GOOD = 1;
    public static final int LANE_STATUS_PREFERRED = 2;
    public static final int MAX_LANES_PER_UPDATE = 12;

    // AmapLinkService callback message types (com.autonavi.minimap)
    public static final int AMAP_LINK_CB_ROUTE_SEGMENT = 2;
    public static final int AMAP_LINK_CB_TURN_INFO = 4;
    public static final int AMAP_LINK_CB_LANE_INFO = 14;
    public static final int AMAP_LINK_CB_CANCEL = 100;
    public static final int AMAP_LINK_CB_ARRIVED = 200;

    // 0x5202 RouteGuidanceManeuverUpdate TLV IDs
    public static final int MAN_TLV_COMPONENT_ID = 0x0000;
    public static final int MAN_TLV_INDEX = 0x0001;
    public static final int MAN_TLV_DESCRIPTION = 0x0002;
    public static final int MAN_TLV_TYPE = 0x0003;
    public static final int MAN_TLV_AFTER_ROAD_NAME = 0x0004;
    public static final int MAN_TLV_DISTANCE_BETWEEN = 0x0005;
    public static final int MAN_TLV_DISTANCE_STRING = 0x0006;
    public static final int MAN_TLV_DISTANCE_UNITS = 0x0007;
    public static final int MAN_TLV_DRIVING_SIDE = 0x0008;
    public static final int MAN_TLV_JUNCTION_TYPE = 0x0009;

    // RouteGuidanceState (0x5201 / 0x0001)
    public static final int ROUTE_STATE_NO_ROUTE_SET = 0;
    public static final int ROUTE_STATE_ROUTE_SET = 1;
    public static final int ROUTE_STATE_ARRIVED = 2;
    public static final int ROUTE_STATE_LOADING = 3;
    public static final int ROUTE_STATE_LOCATING = 4;
    public static final int ROUTE_STATE_REROUTING = 5;
    public static final int ROUTE_STATE_PROCEED_TO_ROUTE = 6;

    // ManeuverState (0x5201 / 0x0002)
    public static final int MANEUVER_STATE_CONTINUE = 0;
    public static final int MANEUVER_STATE_INITIAL = 1;
    public static final int MANEUVER_STATE_PREPARE = 2;
    public static final int MANEUVER_STATE_EXECUTE = 3;

    // DistanceDisplayUnits (0x5201 / 0x0009, 0x000C & 0x5202 / 0x0007)
    public static final int DIST_UNIT_KM = 0;
    public static final int DIST_UNIT_MILES = 1;
    public static final int DIST_UNIT_METERS = 2;
    public static final int DIST_UNIT_YARDS = 3;
    public static final int DIST_UNIT_FEET = 4;

    // ManeuverType (0x5202 / 0x0003)
    public static final int MAN_TYPE_NO_TURN = 0;
    public static final int MAN_TYPE_LEFT_TURN = 1;
    public static final int MAN_TYPE_RIGHT_TURN = 2;
    public static final int MAN_TYPE_STRAIGHT_AHEAD = 3;
    public static final int MAN_TYPE_U_TURN = 4;
    public static final int MAN_TYPE_FOLLOW_ROAD = 5;
    public static final int MAN_TYPE_ENTER_ROUNDABOUT = 6;
    public static final int MAN_TYPE_EXIT_ROUNDABOUT = 7;
    public static final int MAN_TYPE_OFF_RAMP = 8;
    public static final int MAN_TYPE_ON_RAMP = 9;
    public static final int MAN_TYPE_ARRIVE_AT_DESTINATION = 12;
    public static final int MAN_TYPE_KEEP_LEFT = 13;
    public static final int MAN_TYPE_KEEP_RIGHT = 14;
    public static final int MAN_TYPE_ROUNDABOUT_EXIT_1 = 28;
    public static final int MAN_TYPE_SHARP_LEFT_TURN = 47;
    public static final int MAN_TYPE_SHARP_RIGHT_TURN = 48;
    public static final int MAN_TYPE_SLIGHT_LEFT_TURN = 49;
    public static final int MAN_TYPE_SLIGHT_RIGHT_TURN = 50;

    // AutoNavi Amap Auto (com.autonavi.amapauto) Standard Broadcast Constants
    public static final String AMAP_ACTION_SEND = "AUTONAVI_STANDARD_BROADCAST_SEND";
    public static final int AMAP_KEY_TYPE_GUIDE_INFO = 10001;
    public static final int AMAP_KEY_TYPE_STATE = 10019;
    public static final long STALE_GUIDANCE_TIMEOUT_MS = 15_000L;
    public static final String DEFAULT_SOURCE_NAME = "高德地图";

    private static final int MAX_UTF8_FIELD_BYTES = 128;

    private Iap2RouteGuidanceHelper() {}

    /** Parsed subscription parameters from an accessory {@code 0x5200 StartRouteGuidanceUpdates}. */
    public static final class StartSubscription {
        public final int componentId;
        public final boolean requestSourceName;
        public final boolean requestSourceSupportsRg;
        public final boolean requestExitInfo;

        public StartSubscription(
                int componentId,
                boolean requestSourceName,
                boolean requestSourceSupportsRg,
                boolean requestExitInfo) {
            this.componentId = componentId > 0 ? componentId : 1;
            this.requestSourceName = requestSourceName;
            this.requestSourceSupportsRg = requestSourceSupportsRg;
            this.requestExitInfo = requestExitInfo;
        }
    }

    /** Immutable lane item for iAP2 {@code 0x5204 RouteGuidanceLaneGuidanceUpdate}. */
    public static final class LaneInfo {
        public final int position;
        public final int[] angles;
        public final int status;

        public LaneInfo(int position, int[] angles, int status) {
            this.position = Math.max(0, position);
            if (angles != null && angles.length > 0) {
                int len = Math.min(angles.length, 4);
                this.angles = new int[len];
                System.arraycopy(angles, 0, this.angles, 0, len);
            } else {
                this.angles = new int[] { 0 };
            }
            this.status = (status == LANE_STATUS_PREFERRED || status == LANE_STATUS_GOOD)
                ? status
                : LANE_STATUS_NOT_GOOD;
        }

        public String fingerprint() {
            StringBuilder sb = new StringBuilder();
            sb.append(position).append(':').append(status).append(':');
            for (int i = 0; i < angles.length; i++) {
                if (i > 0) sb.append('/');
                sb.append(angles[i]);
            }
            return sb.toString();
        }
    }

    /** Immutable preview of the upcoming second maneuver for dual-maneuver HUD/cluster panels. */
    public static final class SecondaryManeuver {
        public final int maneuverType;
        public final int junctionType;
        public final int roundaboutExitNum;
        public final String afterRoadName;
        public final int distanceBetweenM;

        public SecondaryManeuver(
                int maneuverType,
                int junctionType,
                int roundaboutExitNum,
                String afterRoadName,
                int distanceBetweenM) {
            this.maneuverType = maneuverType;
            this.junctionType = junctionType;
            this.roundaboutExitNum = Math.max(0, roundaboutExitNum);
            this.afterRoadName = sanitizeField(afterRoadName);
            this.distanceBetweenM = Math.max(0, distanceBetweenM);
        }

        public String fingerprint() {
            return maneuverType + "|" + junctionType + "|" + roundaboutExitNum + "|"
                + afterRoadName + "|" + (distanceBetweenM / 50);
        }
    }

    /** Immutable route-guidance snapshot ready for iAP2 {@code 0x5201}/{@code 0x5202}/{@code 0x5204} encoding. */
    public static final class RouteGuidanceSnapshot {
        public final int routeState;
        public final int maneuverState;
        public final int maneuverType;
        public final int junctionType;
        public final int roundaboutExitNum;
        public final String currentRoadName;
        public final String afterRoadName;
        public final String destinationName;
        public final String sourceName;
        public final int segRemainDisM;
        public final int routeRemainDisM;
        public final int routeRemainTimeSec;
        public final long etaEpochSec;
        public final long updatedAtElapsedMs;
        public final SecondaryManeuver secondaryManeuver;
        public final List<LaneInfo> lanes;

        public RouteGuidanceSnapshot(
                int routeState,
                int maneuverState,
                int maneuverType,
                int junctionType,
                int roundaboutExitNum,
                String currentRoadName,
                String afterRoadName,
                String destinationName,
                String sourceName,
                int segRemainDisM,
                int routeRemainDisM,
                int routeRemainTimeSec,
                long etaEpochSec,
                long updatedAtElapsedMs) {
            this(routeState, maneuverState, maneuverType, junctionType, roundaboutExitNum,
                currentRoadName, afterRoadName, destinationName, sourceName,
                segRemainDisM, routeRemainDisM, routeRemainTimeSec, etaEpochSec, updatedAtElapsedMs,
                null, Collections.emptyList());
        }

        public RouteGuidanceSnapshot(
                int routeState,
                int maneuverState,
                int maneuverType,
                int junctionType,
                int roundaboutExitNum,
                String currentRoadName,
                String afterRoadName,
                String destinationName,
                String sourceName,
                int segRemainDisM,
                int routeRemainDisM,
                int routeRemainTimeSec,
                long etaEpochSec,
                long updatedAtElapsedMs,
                SecondaryManeuver secondaryManeuver,
                List<LaneInfo> lanes) {
            this.routeState = routeState;
            this.maneuverState = maneuverState;
            this.maneuverType = maneuverType;
            this.junctionType = junctionType;
            this.roundaboutExitNum = Math.max(0, roundaboutExitNum);
            this.currentRoadName = sanitizeField(currentRoadName);
            this.afterRoadName = sanitizeField(afterRoadName);
            this.destinationName = sanitizeField(destinationName);
            String effSource = sanitizeField(sourceName);
            this.sourceName = effSource.isEmpty() ? DEFAULT_SOURCE_NAME : effSource;
            this.segRemainDisM = Math.max(0, segRemainDisM);
            this.routeRemainDisM = Math.max(0, routeRemainDisM);
            this.routeRemainTimeSec = Math.max(0, routeRemainTimeSec);
            this.etaEpochSec = Math.max(0L, etaEpochSec);
            this.updatedAtElapsedMs = Math.max(0L, updatedAtElapsedMs);
            this.secondaryManeuver = secondaryManeuver;
            this.lanes = (lanes != null && !lanes.isEmpty())
                ? Collections.unmodifiableList(new ArrayList<>(lanes))
                : Collections.emptyList();
        }

        public static RouteGuidanceSnapshot idle() {
            return new RouteGuidanceSnapshot(
                ROUTE_STATE_NO_ROUTE_SET,
                MANEUVER_STATE_CONTINUE,
                MAN_TYPE_NO_TURN,
                0,
                0,
                "",
                "",
                "",
                DEFAULT_SOURCE_NAME,
                0,
                0,
                0,
                0L,
                0L);
        }

        public boolean isActiveRoute() {
            return routeState == ROUTE_STATE_ROUTE_SET
                || routeState == ROUTE_STATE_ARRIVED
                || routeState == ROUTE_STATE_REROUTING
                || routeState == ROUTE_STATE_PROCEED_TO_ROUTE;
        }

        public boolean hasManeuver() {
            return isActiveRoute() && maneuverType >= 0 && maneuverType <= 53;
        }

        public boolean hasSecondaryManeuver() {
            return isActiveRoute() && secondaryManeuver != null
                && secondaryManeuver.maneuverType >= 0 && secondaryManeuver.maneuverType <= 53;
        }

        public boolean hasLaneGuidance() {
            return isActiveRoute() && lanes != null && !lanes.isEmpty();
        }

        public String maneuverFingerprint() {
            if (!hasManeuver()) {
                return "none";
            }
            return maneuverType + "|" + junctionType + "|" + roundaboutExitNum + "|" + afterRoadName;
        }

        public String secondaryManeuverFingerprint() {
            return hasSecondaryManeuver() ? secondaryManeuver.fingerprint() : "none";
        }

        public String laneFingerprint() {
            if (!hasLaneGuidance()) {
                return "none";
            }
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < lanes.size(); i++) {
                if (i > 0) sb.append(';');
                sb.append(lanes.get(i).fingerprint());
            }
            return sb.toString();
        }

        public String updateFingerprint() {
            if (!isActiveRoute()) {
                return "S=" + routeState + "|" + sourceName;
            }
            StringBuilder fp = new StringBuilder();
            fp.append("S=").append(routeState)
              .append("|MS=").append(maneuverState)
              .append("|MT=").append(maneuverType)
              .append("|J=").append(junctionType)
              .append("|R=").append(roundaboutExitNum)
              .append("|C=").append(currentRoadName)
              .append("|A=").append(afterRoadName)
              .append("|SD=").append(quantizeSegmentMeters(segRemainDisM))
              .append("|RD=").append(routeRemainDisM / 100)
              .append("|RT=").append(routeRemainTimeSec / 60);
            if (hasSecondaryManeuver()) {
                fp.append("|SM=").append(secondaryManeuverFingerprint());
            }
            if (hasLaneGuidance()) {
                fp.append("|LG=").append(laneFingerprint());
            }
            return fp.toString();
        }

        private static int quantizeSegmentMeters(int meters) {
            if (meters < 200) {
                return meters / 10;
            }
            if (meters < 1000) {
                return 20 + (meters / 20);
            }
            return 100 + (meters / 100);
        }
    }

    /** Parses an inbound {@code 0x5200 StartRouteGuidanceUpdates} control payload. */
    public static StartSubscription parseRouteGuidanceStart(byte[] data, int offset, int size) {
        List<Iap2MediaHidHelper.TlvParam> params = Iap2MediaHidHelper.parseControlTlvs(data, offset, size);
        int compId = 1;
        boolean reqSourceName = false;
        boolean reqSupportsRg = false;
        boolean reqExitInfo = false;
        for (Iap2MediaHidHelper.TlvParam p : params) {
            if (p.id == START_TLV_COMPONENT_ID && p.value.length == 2) {
                compId = ((p.value[0] & 0xFF) << 8) | (p.value[1] & 0xFF);
            } else if (p.id == START_TLV_SOURCE_NAME) {
                reqSourceName = true;
            } else if (p.id == START_TLV_SOURCE_SUPPORTS_RG) {
                reqSupportsRg = true;
            } else if (p.id == START_TLV_SUPPORTS_EXIT_INFO) {
                reqExitInfo = true;
            }
        }
        return new StartSubscription(compId, reqSourceName, reqSupportsRg, reqExitInfo);
    }

    /** Maps an AutoNavi Amap Auto {@code ICON}/{@code NEW_ICON} value to iAP2 {@code ManeuverType}. */
    public static int mapAmapAutoIconToManeuverType(int amapIcon, int roundaboutExitNum) {
        switch (amapIcon) {
            case 2:
                return MAN_TYPE_LEFT_TURN;
            case 3:
                return MAN_TYPE_RIGHT_TURN;
            case 4:
                return MAN_TYPE_SLIGHT_LEFT_TURN;
            case 5:
                return MAN_TYPE_SLIGHT_RIGHT_TURN;
            case 6:
                return MAN_TYPE_SHARP_LEFT_TURN;
            case 7:
                return MAN_TYPE_SHARP_RIGHT_TURN;
            case 8:
            case 19:
                return MAN_TYPE_U_TURN;
            case 9:
            case 14:
            case 16:
                return MAN_TYPE_STRAIGHT_AHEAD;
            case 10:
            case 15:
                return MAN_TYPE_ARRIVE_AT_DESTINATION;
            case 11:
                if (roundaboutExitNum >= 1 && roundaboutExitNum <= 19) {
                    return MAN_TYPE_ROUNDABOUT_EXIT_1 + (roundaboutExitNum - 1);
                }
                return MAN_TYPE_ENTER_ROUNDABOUT;
            case 12:
                return MAN_TYPE_EXIT_ROUNDABOUT;
            case 13:
                return MAN_TYPE_OFF_RAMP;
            case 17:
                return MAN_TYPE_KEEP_LEFT;
            case 18:
                return MAN_TYPE_KEEP_RIGHT;
            case 20:
                return MAN_TYPE_FOLLOW_ROAD;
            default:
                return MAN_TYPE_STRAIGHT_AHEAD;
        }
    }

    /** Maps remaining segment distance (meters) to iAP2 {@code ManeuverState}. */
    public static int computeManeuverState(int segRemainDisM) {
        if (segRemainDisM <= 80) {
            return MANEUVER_STATE_EXECUTE;
        }
        if (segRemainDisM <= 300) {
            return MANEUVER_STATE_PREPARE;
        }
        if (segRemainDisM <= 800) {
            return MANEUVER_STATE_INITIAL;
        }
        return MANEUVER_STATE_CONTINUE;
    }

    /** Selects iAP2 {@code DistanceDisplayUnits} ({@code 2=METERS}, {@code 0=KM}). */
    public static int selectDistanceUnit(int meters) {
        return Math.max(0, meters) < 1000 ? DIST_UNIT_METERS : DIST_UNIT_KM;
    }

    /** Formats a distance numeric string paired with {@link #selectDistanceUnit(int)}. */
    public static String formatDistanceValueString(int meters) {
        int clamped = Math.max(0, meters);
        if (clamped < 1000) {
            return Integer.toString(clamped);
        }
        if (clamped < 100_000) {
            return String.format(Locale.ROOT, "%.1f", clamped / 1000.0);
        }
        return Integer.toString(clamped / 1000);
    }

    /**
     * Converts an AutoNavi Amap Auto {@code KEY_TYPE=10001} guide-info broadcast into a
     * normalized {@link RouteGuidanceSnapshot}. Returns {@link RouteGuidanceSnapshot#idle()} when
     * cruise-without-route or stop sentinels are detected.
     */
    public static RouteGuidanceSnapshot fromAmapAutoGuideInfo(
            int guideType,
            int icon,
            int newIcon,
            int roundaboutExitNum,
            String curRoadName,
            String nextRoadName,
            int segRemainDisM,
            int routeRemainDisM,
            int routeRemainTimeSec,
            long nowElapsedMs,
            long nowEpochSec) {
        int effIcon = icon > 0 ? icon : (newIcon > 0 ? newIcon : -1);
        if (guideType == 9
                || (effIcon <= 0 && segRemainDisM < 0 && routeRemainDisM <= 0)
                || (guideType == 2 && routeRemainDisM <= 0)) {
            return RouteGuidanceSnapshot.idle();
        }
        if (effIcon <= 0 && routeRemainDisM <= 0) {
            return RouteGuidanceSnapshot.idle();
        }

        int routeState = (effIcon == 15 && routeRemainDisM <= 0)
            ? ROUTE_STATE_ARRIVED
            : ROUTE_STATE_ROUTE_SET;
        int effSegM = Math.max(0, segRemainDisM);
        int effRouteM = Math.max(0, routeRemainDisM);
        int effRouteSec = Math.max(0, routeRemainTimeSec);
        int maneuverState = computeManeuverState(effSegM);
        int maneuverType = effIcon > 0
            ? mapAmapAutoIconToManeuverType(effIcon, roundaboutExitNum)
            : MAN_TYPE_STRAIGHT_AHEAD;
        int junctionType = (effIcon == 11 || effIcon == 12) ? 1 : 0;
        long etaEpochSec = (nowEpochSec > 0L && effRouteSec > 0) ? (nowEpochSec + effRouteSec) : 0L;

        return new RouteGuidanceSnapshot(
            routeState,
            maneuverState,
            maneuverType,
            junctionType,
            roundaboutExitNum,
            curRoadName,
            nextRoadName,
            "",
            DEFAULT_SOURCE_NAME,
            effSegM,
            effRouteM,
            effRouteSec,
            etaEpochSec,
            nowElapsedMs);
    }

    /** Applies an AutoNavi Amap Auto {@code KEY_TYPE=10019} {@code EXTRA_STATE} lifecycle event. */
    public static RouteGuidanceSnapshot applyAmapAutoStateEvent(
            RouteGuidanceSnapshot current,
            int extraState,
            long nowElapsedMs) {
        if (extraState == 9 || extraState == 12 || extraState == 2 || extraState == 39) {
            return RouteGuidanceSnapshot.idle();
        }
        if (extraState == 8 || extraState == 10) {
            if (current == null || !current.isActiveRoute()) {
                return new RouteGuidanceSnapshot(
                    ROUTE_STATE_LOADING,
                    MANEUVER_STATE_CONTINUE,
                    MAN_TYPE_NO_TURN,
                    0,
                    0,
                    "",
                    "",
                    "",
                    DEFAULT_SOURCE_NAME,
                    0,
                    0,
                    0,
                    0L,
                    nowElapsedMs);
            }
            return current;
        }
        return current != null ? current : RouteGuidanceSnapshot.idle();
    }

    /** Expires stale snapshots past {@link #STALE_GUIDANCE_TIMEOUT_MS} so cluster overlays clear. */
    public static RouteGuidanceSnapshot resolveFreshSnapshot(
            RouteGuidanceSnapshot latest,
            long nowElapsedMs) {
        if (latest == null) {
            return RouteGuidanceSnapshot.idle();
        }
        if (latest.routeState != ROUTE_STATE_NO_ROUTE_SET
                && latest.updatedAtElapsedMs > 0L
                && nowElapsedMs > latest.updatedAtElapsedMs
                && (nowElapsedMs - latest.updatedAtElapsedMs) > STALE_GUIDANCE_TIMEOUT_MS) {
            return RouteGuidanceSnapshot.idle();
        }
        return latest;
    }

    /**
     * Builds a bare iAP2 Control Session payload ({@code 40 40 [len] 52 02 ...}) for
     * {@code RouteGuidanceManeuverUpdate (0x5202)}.
     */
    public static byte[] buildManeuverUpdateControlPayload(
            int componentId,
            int maneuverIndex,
            RouteGuidanceSnapshot snap) {
        RouteGuidanceSnapshot eff = snap != null ? snap : RouteGuidanceSnapshot.idle();
        ByteArrayOutputStream params = new ByteArrayOutputStream(192);
        writeU16Tlv(params, MAN_TLV_COMPONENT_ID, componentId > 0 ? componentId : 1);
        writeU16Tlv(params, MAN_TLV_INDEX, Math.max(0, maneuverIndex));

        String desc = buildManeuverDescription(eff.maneuverType, eff.roundaboutExitNum, eff.afterRoadName);
        writeUtf8Tlv(params, MAN_TLV_DESCRIPTION, desc);
        writeU8Tlv(params, MAN_TLV_TYPE, eff.maneuverType);
        if (!eff.afterRoadName.isEmpty()) {
            writeUtf8Tlv(params, MAN_TLV_AFTER_ROAD_NAME, eff.afterRoadName);
        }
        writeU32Tlv(params, MAN_TLV_DISTANCE_BETWEEN, eff.segRemainDisM);
        writeUtf8Tlv(params, MAN_TLV_DISTANCE_STRING, formatDistanceValueString(eff.segRemainDisM));
        writeU8Tlv(params, MAN_TLV_DISTANCE_UNITS, selectDistanceUnit(eff.segRemainDisM));
        writeU8Tlv(params, MAN_TLV_DRIVING_SIDE, 0);
        writeU8Tlv(params, MAN_TLV_JUNCTION_TYPE, eff.junctionType);

        return wrapControlHeader(MSG_ROUTE_GUIDANCE_MANEUVER_UPDATE, params.toByteArray());
    }

    /**
     * Builds a bare iAP2 Control Session payload ({@code 40 40 [len] 52 01 ...}) for
     * {@code RouteGuidanceUpdate (0x5201)}.
     */
    public static byte[] buildRouteGuidanceUpdateControlPayload(
            int componentId,
            int maneuverIndex,
            RouteGuidanceSnapshot snap,
            boolean includeSourceName,
            boolean includeSourceSupports) {
        return buildRouteGuidanceUpdateControlPayload(
            componentId, maneuverIndex, -1, -1, snap, includeSourceName, includeSourceSupports);
    }

    private static String buildManeuverDescription(int maneuverType, int roundaboutExitNum, String afterRoadName) {
        String action;
        switch (maneuverType) {
            case MAN_TYPE_LEFT_TURN:
                action = "左转";
                break;
            case MAN_TYPE_RIGHT_TURN:
                action = "右转";
                break;
            case MAN_TYPE_SLIGHT_LEFT_TURN:
                action = "向左前方行驶";
                break;
            case MAN_TYPE_SLIGHT_RIGHT_TURN:
                action = "向右前方行驶";
                break;
            case MAN_TYPE_SHARP_LEFT_TURN:
                action = "向左后方行驶";
                break;
            case MAN_TYPE_SHARP_RIGHT_TURN:
                action = "向右后方行驶";
                break;
            case MAN_TYPE_U_TURN:
                action = "掉头";
                break;
            case MAN_TYPE_ENTER_ROUNDABOUT:
                action = "进入环岛";
                break;
            case MAN_TYPE_EXIT_ROUNDABOUT:
                action = "驶出环岛";
                break;
            case MAN_TYPE_OFF_RAMP:
                action = "进入匝道";
                break;
            case MAN_TYPE_ARRIVE_AT_DESTINATION:
                action = "到达目的地";
                break;
            case MAN_TYPE_KEEP_LEFT:
                action = "靠左行驶";
                break;
            case MAN_TYPE_KEEP_RIGHT:
                action = "靠右行驶";
                break;
            default:
                if (maneuverType >= MAN_TYPE_ROUNDABOUT_EXIT_1 && maneuverType <= 46) {
                    int exit = (maneuverType - MAN_TYPE_ROUNDABOUT_EXIT_1) + 1;
                    action = "环岛第" + exit + "出口驶出";
                } else if (roundaboutExitNum > 0 && maneuverType == MAN_TYPE_ENTER_ROUNDABOUT) {
                    action = "环岛第" + roundaboutExitNum + "出口驶出";
                } else {
                    action = "直行";
                }
                break;
        }
        if (afterRoadName != null && !afterRoadName.isEmpty() && maneuverType != MAN_TYPE_ARRIVE_AT_DESTINATION) {
            return action + "进入" + afterRoadName;
        }
        return action;
    }

    private static String sanitizeField(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replace('\r', ' ').replace('\n', ' ').trim();
    }

    private static byte[] wrapControlHeader(int msgId, byte[] paramBytes) {
        int totalLen = 6 + paramBytes.length;
        byte[] ctrl = new byte[totalLen];
        ctrl[0] = 0x40;
        ctrl[1] = 0x40;
        ctrl[2] = (byte) ((totalLen >>> 8) & 0xFF);
        ctrl[3] = (byte) (totalLen & 0xFF);
        ctrl[4] = (byte) ((msgId >>> 8) & 0xFF);
        ctrl[5] = (byte) (msgId & 0xFF);
        System.arraycopy(paramBytes, 0, ctrl, 6, paramBytes.length);
        return ctrl;
    }

    private static void writeTlv(ByteArrayOutputStream out, int paramId, byte[] value) {
        int vLen = value != null ? value.length : 0;
        int pLen = 4 + vLen;
        out.write((pLen >>> 8) & 0xFF);
        out.write(pLen & 0xFF);
        out.write((paramId >>> 8) & 0xFF);
        out.write(paramId & 0xFF);
        if (vLen > 0) {
            out.write(value, 0, vLen);
        }
    }

    private static void writeU8Tlv(ByteArrayOutputStream out, int paramId, int val) {
        writeTlv(out, paramId, new byte[] { (byte) (val & 0xFF) });
    }

    private static void writeU16Tlv(ByteArrayOutputStream out, int paramId, int val) {
        writeTlv(out, paramId, new byte[] {
            (byte) ((val >>> 8) & 0xFF),
            (byte) (val & 0xFF)
        });
    }

    private static void writeU32Tlv(ByteArrayOutputStream out, int paramId, long val) {
        long clamped = Math.max(0L, Math.min(0xFFFFFFFFL, val));
        writeTlv(out, paramId, new byte[] {
            (byte) ((clamped >>> 24) & 0xFF),
            (byte) ((clamped >>> 16) & 0xFF),
            (byte) ((clamped >>> 8) & 0xFF),
            (byte) (clamped & 0xFF)
        });
    }

    private static void writeU64Tlv(ByteArrayOutputStream out, int paramId, long val) {
        writeTlv(out, paramId, new byte[] {
            (byte) ((val >>> 56) & 0xFF),
            (byte) ((val >>> 48) & 0xFF),
            (byte) ((val >>> 40) & 0xFF),
            (byte) ((val >>> 32) & 0xFF),
            (byte) ((val >>> 24) & 0xFF),
            (byte) ((val >>> 16) & 0xFF),
            (byte) ((val >>> 8) & 0xFF),
            (byte) (val & 0xFF)
        });
    }

    private static void writeUtf8Tlv(ByteArrayOutputStream out, int paramId, String text) {
        String s = text != null ? text : "";
        byte[] raw = s.getBytes(StandardCharsets.UTF_8);
        int copyLen = raw.length;
        if (copyLen > MAX_UTF8_FIELD_BYTES) {
            copyLen = MAX_UTF8_FIELD_BYTES;
            while (copyLen > 0 && (raw[copyLen] & 0xC0) == 0x80) {
                copyLen--;
            }
        }
        byte[] nulTerminated = new byte[copyLen + 1];
        if (copyLen > 0) {
            System.arraycopy(raw, 0, nulTerminated, 0, copyLen);
        }
        nulTerminated[copyLen] = 0;
        writeTlv(out, paramId, nulTerminated);
    }

    /**
     * Builds a secondary {@code RouteGuidanceManeuverUpdate (0x5202)} previewing the turn after next.
     */
    public static byte[] buildSecondaryManeuverUpdateControlPayload(
            int componentId,
            int maneuverIndex,
            SecondaryManeuver sec) {
        if (sec == null) {
            return buildManeuverUpdateControlPayload(componentId, maneuverIndex, RouteGuidanceSnapshot.idle());
        }
        ByteArrayOutputStream params = new ByteArrayOutputStream(192);
        writeU16Tlv(params, MAN_TLV_COMPONENT_ID, componentId > 0 ? componentId : 1);
        writeU16Tlv(params, MAN_TLV_INDEX, Math.max(0, maneuverIndex));
        String desc = buildManeuverDescription(sec.maneuverType, sec.roundaboutExitNum, sec.afterRoadName);
        writeUtf8Tlv(params, MAN_TLV_DESCRIPTION, desc);
        writeU8Tlv(params, MAN_TLV_TYPE, sec.maneuverType);
        if (!sec.afterRoadName.isEmpty()) {
            writeUtf8Tlv(params, MAN_TLV_AFTER_ROAD_NAME, sec.afterRoadName);
        }
        writeU32Tlv(params, MAN_TLV_DISTANCE_BETWEEN, sec.distanceBetweenM);
        writeUtf8Tlv(params, MAN_TLV_DISTANCE_STRING, formatDistanceValueString(sec.distanceBetweenM));
        writeU8Tlv(params, MAN_TLV_DISTANCE_UNITS, selectDistanceUnit(sec.distanceBetweenM));
        writeU8Tlv(params, MAN_TLV_DRIVING_SIDE, 0);
        writeU8Tlv(params, MAN_TLV_JUNCTION_TYPE, sec.junctionType);
        return wrapControlHeader(MSG_ROUTE_GUIDANCE_MANEUVER_UPDATE, params.toByteArray());
    }

    /**
     * Builds a bare iAP2 Control Session payload ({@code 40 40 [len] 52 04 ...}) for
     * {@code RouteGuidanceLaneGuidanceUpdate (0x5204)}.
     */
    public static byte[] buildLaneGuidanceUpdateControlPayload(
            int componentId,
            int laneIndex,
            List<LaneInfo> lanes,
            String description) {
        ByteArrayOutputStream params = new ByteArrayOutputStream(256);
        writeU16Tlv(params, LANE_TLV_COMPONENT_ID, componentId > 0 ? componentId : 1);
        writeU16Tlv(params, LANE_TLV_INDEX, Math.max(0, laneIndex));
        if (lanes != null) {
            int limit = Math.min(lanes.size(), MAX_LANES_PER_UPDATE);
            for (int i = 0; i < limit; i++) {
                LaneInfo lane = lanes.get(i);
                if (lane == null) continue;
                ByteArrayOutputStream laneGroup = new ByteArrayOutputStream(48);
                writeU16Tlv(laneGroup, LANE_INFO_TLV_POSITION, lane.position);
                for (int angle : lane.angles) {
                    writeS16Tlv(laneGroup, LANE_INFO_TLV_ANGLES, angle);
                }
                writeU8Tlv(laneGroup, LANE_INFO_TLV_STATUS, lane.status);
                writeTlv(params, LANE_TLV_LANE_INFO, laneGroup.toByteArray());
            }
        }
        if (description != null && !description.trim().isEmpty()) {
            writeUtf8Tlv(params, LANE_TLV_DESCRIPTION, sanitizeField(description));
        }
        return wrapControlHeader(MSG_ROUTE_GUIDANCE_LANE_GUIDANCE_UPDATE, params.toByteArray());
    }

    /**
     * Extended {@code RouteGuidanceUpdate (0x5201)} builder supporting dual-maneuver indices,
     * {@code 0x5204} lane guidance binding, and BMW MGU22's strict 4-field metadata gate
     * ({@code 0x05} ETA + {@code 0x07} remDis + {@code 0x08} distStr + {@code 0x09} distUnit).
     */
    public static byte[] buildRouteGuidanceUpdateControlPayload(
            int componentId,
            int maneuverIndex,
            int secondaryManeuverIndex,
            int laneGuidanceIndex,
            RouteGuidanceSnapshot snap,
            boolean includeSourceName,
            boolean includeSourceSupports) {
        RouteGuidanceSnapshot eff = snap != null ? snap : RouteGuidanceSnapshot.idle();
        ByteArrayOutputStream params = new ByteArrayOutputStream(256);
        writeU16Tlv(params, RGD_TLV_COMPONENT_ID, componentId > 0 ? componentId : 1);
        writeU8Tlv(params, RGD_TLV_ROUTE_GUIDANCE_STATE, eff.routeState);

        if (eff.isActiveRoute()) {
            writeU8Tlv(params, RGD_TLV_MANEUVER_STATE, eff.maneuverState);
            if (!eff.currentRoadName.isEmpty()) {
                writeUtf8Tlv(params, RGD_TLV_CURRENT_ROAD_NAME, eff.currentRoadName);
            }
            if (!eff.destinationName.isEmpty()) {
                writeUtf8Tlv(params, RGD_TLV_DESTINATION_NAME, eff.destinationName);
            }
            // BMW MGU22 firmware activates HUD guidance only when all 4 fields (0x05, 0x07, 0x08, 0x09) are present.
            long effEta = eff.etaEpochSec > 0L ? eff.etaEpochSec : Math.max(1L, eff.routeRemainTimeSec);
            writeU64Tlv(params, RGD_TLV_ETA, effEta);
            writeU64Tlv(params, RGD_TLV_TIME_REMAINING, eff.routeRemainTimeSec);
            writeU32Tlv(params, RGD_TLV_DISTANCE_REMAINING, eff.routeRemainDisM);
            writeUtf8Tlv(params, RGD_TLV_DISTANCE_STRING, formatDistanceValueString(eff.routeRemainDisM));
            writeU8Tlv(params, RGD_TLV_DISTANCE_UNITS, selectDistanceUnit(eff.routeRemainDisM));
            writeU32Tlv(params, RGD_TLV_DIST_TO_MANEUVER, eff.segRemainDisM);
            writeUtf8Tlv(params, RGD_TLV_DIST_TO_MANEUVER_STRING, formatDistanceValueString(eff.segRemainDisM));
            writeU8Tlv(params, RGD_TLV_DIST_TO_MANEUVER_UNITS, selectDistanceUnit(eff.segRemainDisM));
            if (secondaryManeuverIndex >= 0 && eff.hasSecondaryManeuver()) {
                int pIdx = Math.max(0, maneuverIndex);
                int sIdx = Math.max(0, secondaryManeuverIndex);
                writeTlv(params, RGD_TLV_MANEUVER_LIST, new byte[] {
                    (byte) ((pIdx >>> 8) & 0xFF), (byte) (pIdx & 0xFF),
                    (byte) ((sIdx >>> 8) & 0xFF), (byte) (sIdx & 0xFF)
                });
                writeU16Tlv(params, RGD_TLV_MANEUVER_COUNT, 2);
            } else {
                writeU16Tlv(params, RGD_TLV_MANEUVER_LIST, Math.max(0, maneuverIndex));
                writeU16Tlv(params, RGD_TLV_MANEUVER_COUNT, 1);
            }
            writeU8Tlv(params, RGD_TLV_VISIBLE_IN_APP, 1);
            if (laneGuidanceIndex >= 0 && eff.hasLaneGuidance()) {
                writeU16Tlv(params, RGD_TLV_LANE_GUIDANCE_INDEX, Math.max(0, laneGuidanceIndex));
                writeU16Tlv(params, RGD_TLV_LANE_GUIDANCE_TOTAL_COUNT, 1);
                writeU8Tlv(params, RGD_TLV_LANE_GUIDANCE_SHOWING, 1);
            }
            if (includeSourceName) {
                writeUtf8Tlv(params, RGD_TLV_SOURCE_NAME, eff.sourceName);
            }
            if (includeSourceSupports) {
                writeU8Tlv(params, RGD_TLV_SOURCE_SUPPORTS_RG, 1);
            }
        } else {
            writeTlv(params, RGD_TLV_MANEUVER_LIST, new byte[0]);
            writeU16Tlv(params, RGD_TLV_MANEUVER_COUNT, 0);
            writeU8Tlv(params, RGD_TLV_VISIBLE_IN_APP, 0);
            if (includeSourceName) {
                writeUtf8Tlv(params, RGD_TLV_SOURCE_NAME, eff.sourceName);
            }
            if (includeSourceSupports) {
                writeU8Tlv(params, RGD_TLV_SOURCE_SUPPORTS_RG, 0);
            }
        }
        return wrapControlHeader(MSG_ROUTE_GUIDANCE_UPDATE, params.toByteArray());
    }

    /** Chooses the fresher active snapshot between Amap Auto broadcasts and Phone AmapLink IPC. */
    public static RouteGuidanceSnapshot selectFresherSnapshot(
            RouteGuidanceSnapshot autoSnap,
            RouteGuidanceSnapshot linkSnap,
            long nowElapsedMs) {
        RouteGuidanceSnapshot effAuto = resolveFreshSnapshot(autoSnap, nowElapsedMs);
        RouteGuidanceSnapshot effLink = resolveFreshSnapshot(linkSnap, nowElapsedMs);
        if (effAuto.isActiveRoute() && effLink.isActiveRoute()) {
            return effLink.updatedAtElapsedMs >= effAuto.updatedAtElapsedMs ? effLink : effAuto;
        }
        if (effLink.isActiveRoute()) {
            return effLink;
        }
        if (effAuto.isActiveRoute()) {
            return effAuto;
        }
        return effLink.routeState != ROUTE_STATE_NO_ROUTE_SET ? effLink : effAuto;
    }

    /**
     * Converts phone Amap {@code AmapLinkService} lane arrays ({@code backLane} background and
     * {@code frontLane} recommended) into iAP2 {@link LaneInfo} entries for {@code 0x5204}.
     */
    public static List<LaneInfo> parseAmapLinkLaneArrays(int[] backLanes, int[] frontLanes) {
        if (backLanes == null || backLanes.length == 0) {
            return Collections.emptyList();
        }
        int count = Math.min(backLanes.length, MAX_LANES_PER_UPDATE);
        List<LaneInfo> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int backCode = backLanes[i];
            if (backCode < 0 || backCode >= 255) {
                continue;
            }
            int frontCode = (frontLanes != null && i < frontLanes.length) ? frontLanes[i] : 255;
            int[] angles = mapAmapLaneCodeToAngles(backCode);
            boolean preferred = (frontCode >= 0 && frontCode < 255);
            int status = preferred ? LANE_STATUS_PREFERRED : LANE_STATUS_NOT_GOOD;
            out.add(new LaneInfo(out.size(), angles, status));
        }
        return out;
    }

    private static int[] mapAmapLaneCodeToAngles(int code) {
        switch (code) {
            case 0:  // straight
                return new int[] { 0 };
            case 1:  // left turn
                return new int[] { -90 };
            case 2:  // straight or left
                return new int[] { 0, -90 };
            case 3:  // right turn
                return new int[] { 90 };
            case 4:  // straight or right
                return new int[] { 0, 90 };
            case 5:  // left u-turn
                return new int[] { -180 };
            case 6:  // left or right
                return new int[] { -90, 90 };
            case 7:  // straight, left, or right
                return new int[] { -90, 0, 90 };
            case 8:  // right u-turn
                return new int[] { 180 };
            case 9:  // straight or left u-turn
                return new int[] { 0, -180 };
            case 10: // straight or right u-turn
                return new int[] { 0, 180 };
            case 11: // left turn or left u-turn
                return new int[] { -90, -180 };
            case 12: // right turn or right u-turn
                return new int[] { 90, 180 };
            default:
                return new int[] { 0 };
        }
    }

    /**
     * Parses a JSON payload emitted by phone Amap {@code AmapLinkService} into an immutable
     * {@link RouteGuidanceSnapshot}, preserving existing lane/secondary fields when orthogonal
     * updates arrive. Pure Java with no {@code org.json} or {@code android.*} dependency.
     */
    public static RouteGuidanceSnapshot parseAmapLinkJsonEvent(
            int callbackType,
            String jsonPayload,
            RouteGuidanceSnapshot prev,
            long nowElapsedMs,
            long nowEpochSec) {
        if (callbackType == AMAP_LINK_CB_CANCEL) {
            return RouteGuidanceSnapshot.idle();
        }
        RouteGuidanceSnapshot effPrev = prev != null ? prev : RouteGuidanceSnapshot.idle();
        if (callbackType == AMAP_LINK_CB_ARRIVED) {
            if (jsonPayload != null && !jsonPayload.trim().isEmpty()) {
                String arrivedRaw = AmapLinkProtocol.extractJsonValueRaw(jsonPayload, "isArrived");
                if (arrivedRaw != null) {
                    String norm = arrivedRaw.trim();
                    if (norm.startsWith("\"") && norm.endsWith("\"") && norm.length() >= 2) {
                        norm = norm.substring(1, norm.length() - 1).trim();
                    }
                    if ("false".equalsIgnoreCase(norm) || "0".equals(norm)) {
                        return RouteGuidanceSnapshot.idle();
                    }
                }
            }
            return new RouteGuidanceSnapshot(
                ROUTE_STATE_ARRIVED,
                MANEUVER_STATE_EXECUTE,
                MAN_TYPE_ARRIVE_AT_DESTINATION,
                0,
                0,
                effPrev.currentRoadName,
                effPrev.afterRoadName,
                effPrev.destinationName,
                DEFAULT_SOURCE_NAME,
                0,
                0,
                0,
                nowEpochSec > 0L ? nowEpochSec : effPrev.etaEpochSec,
                nowElapsedMs);
        }
        if (jsonPayload == null || jsonPayload.trim().isEmpty()) {
            return effPrev;
        }

        if (callbackType == AMAP_LINK_CB_LANE_INFO) {
            int[] back = extractJsonIntArray(jsonPayload, "backLane", "driveWayBack");
            int[] front = extractJsonIntArray(jsonPayload, "frontLane", "driveWayFront");
            List<LaneInfo> parsedLanes = parseAmapLinkLaneArrays(back, front);
            if (!effPrev.isActiveRoute()) {
                return effPrev;
            }
            return new RouteGuidanceSnapshot(
                effPrev.routeState,
                effPrev.maneuverState,
                effPrev.maneuverType,
                effPrev.junctionType,
                effPrev.roundaboutExitNum,
                effPrev.currentRoadName,
                effPrev.afterRoadName,
                effPrev.destinationName,
                effPrev.sourceName,
                effPrev.segRemainDisM,
                effPrev.routeRemainDisM,
                effPrev.routeRemainTimeSec,
                effPrev.etaEpochSec,
                nowElapsedMs > 0L ? nowElapsedMs : effPrev.updatedAtElapsedMs,
                effPrev.secondaryManeuver,
                parsedLanes);
        }

        if (callbackType == AMAP_LINK_CB_ROUTE_SEGMENT) {
            SecondaryManeuver sec = extractSecondaryManeuverFromRouteJson(jsonPayload);
            if (!effPrev.isActiveRoute() || sec == null) {
                return effPrev;
            }
            return new RouteGuidanceSnapshot(
                effPrev.routeState,
                effPrev.maneuverState,
                effPrev.maneuverType,
                effPrev.junctionType,
                effPrev.roundaboutExitNum,
                effPrev.currentRoadName,
                effPrev.afterRoadName,
                effPrev.destinationName,
                effPrev.sourceName,
                effPrev.segRemainDisM,
                effPrev.routeRemainDisM,
                effPrev.routeRemainTimeSec,
                effPrev.etaEpochSec,
                nowElapsedMs > 0L ? nowElapsedMs : effPrev.updatedAtElapsedMs,
                sec,
                effPrev.lanes);
        }

        if (callbackType == AMAP_LINK_CB_TURN_INFO) {
            int guideType = extractJsonInt(jsonPayload, "type",
                extractJsonInt(jsonPayload, "eventType", 0));
            int rawCurManeuver = extractJsonInt(jsonPayload, "curManeuverID", -1);
            if (rawCurManeuver == 65535) rawCurManeuver = -1;
            int icon = rawCurManeuver > 0 ? rawCurManeuver
                : extractJsonInt(jsonPayload, "icon",
                    extractJsonInt(jsonPayload, "iconType",
                        extractJsonInt(jsonPayload, "maneuver", -1)));
            int roundExit = extractJsonInt(jsonPayload, "roundAboutNum",
                extractJsonInt(jsonPayload, "roundaboutOutAngle", 0));
            String curRoad = extractJsonString(jsonPayload, "curRouteName");
            if (curRoad.isEmpty()) {
                curRoad = extractJsonString(jsonPayload, "curRoadName");
            }
            String nextRoad = extractJsonString(jsonPayload, "nextRouteName");
            if (nextRoad.isEmpty()) {
                nextRoad = extractJsonString(jsonPayload, "nextRoadName");
            }
            int segRemainM = extractJsonNonNegDist(jsonPayload, "segmentRemainDist", "segRemainDis", 0);
            int routeRemainM = extractJsonNonNegDist(jsonPayload, "routeRemainDist", "routeRemainDis", 0);
            int routeRemainSec = extractJsonNonNegDist(jsonPayload, "routeRemainTime", null, 0);

            RouteGuidanceSnapshot base = fromAmapAutoGuideInfo(
                guideType, icon, -1, roundExit, curRoad, nextRoad,
                segRemainM, routeRemainM, routeRemainSec, nowElapsedMs, nowEpochSec);
            if (!base.isActiveRoute()) {
                return base;
            }
            return new RouteGuidanceSnapshot(
                base.routeState,
                base.maneuverState,
                base.maneuverType,
                base.junctionType,
                base.roundaboutExitNum,
                base.currentRoadName,
                base.afterRoadName,
                base.destinationName,
                base.sourceName,
                base.segRemainDisM,
                base.routeRemainDisM,
                base.routeRemainTimeSec,
                base.etaEpochSec,
                base.updatedAtElapsedMs,
                effPrev.secondaryManeuver,
                effPrev.lanes);
        }

        return effPrev;
    }

    private static SecondaryManeuver extractSecondaryManeuverFromRouteJson(String json) {
        int segIdx = json.indexOf("\"segmentInfo\"");
        if (segIdx < 0) return null;
        int arrStart = json.indexOf('[', segIdx);
        if (arrStart < 0) return null;
        int obj1Start = json.indexOf('{', arrStart + 1);
        if (obj1Start < 0) return null;
        int obj1End = findMatchingBrace(json, obj1Start);
        if (obj1End < 0) return null;
        int obj2Start = json.indexOf('{', obj1End + 1);
        if (obj2Start < 0) return null;
        int obj2End = findMatchingBrace(json, obj2Start);
        if (obj2End < 0) return null;
        String seg2 = json.substring(obj2Start, obj2End + 1);
        int icon = extractJsonInt(seg2, "iconType", extractJsonInt(seg2, "icon", extractJsonInt(seg2, "mainAction", -1)));
        if (icon <= 0) return null;
        int roundExit = extractJsonInt(seg2, "roundAboutNum", 0);
        int mType = mapAmapAutoIconToManeuverType(icon, roundExit);
        int jType = (icon == 11 || icon == 12) ? 1 : 0;
        String roadName = extractJsonString(seg2, "nextRoadName");
        if (roadName.isEmpty()) roadName = extractJsonString(seg2, "roadName");
        int dist = extractJsonInt(seg2, "distance",
            extractJsonInt(seg2, "segLength", extractJsonInt(seg2, "length", 0)));
        return new SecondaryManeuver(mType, jType, roundExit, roadName, dist);
    }

    /**
     * Folds a decoded {@code bizType == 113} AmapLink JSON envelope through
     * {@link #parseAmapLinkJsonEvent(int, String, RouteGuidanceSnapshot, long, long)}.
     */
    public static RouteGuidanceSnapshot parseAmapLinkBiz113Payload(
            String decodedJson,
            RouteGuidanceSnapshot prev,
            long nowElapsedMs,
            long nowEpochSec) {
        RouteGuidanceSnapshot cur = prev != null ? prev : RouteGuidanceSnapshot.idle();
        List<AmapLinkProtocol.NavItem> items = AmapLinkProtocol.extractNavItems(decodedJson);
        if (items.isEmpty()) {
            return cur;
        }
        for (AmapLinkProtocol.NavItem item : items) {
            cur = parseAmapLinkJsonEvent(item.type, item.dataJson, cur, nowElapsedMs, nowEpochSec);
        }
        return cur;
    }

    private static int findMatchingBrace(String s, int openIdx) {
        int depth = 0;
        boolean inStr = false;
        for (int i = openIdx; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' && (i == 0 || s.charAt(i - 1) != '\\')) {
                inStr = !inStr;
            } else if (!inStr) {
                if (c == '{') depth++;
                else if (c == '}') {
                    depth--;
                    if (depth == 0) return i;
                }
            }
        }
        return -1;
    }

    private static int extractJsonNonNegDist(String json, String primaryKey, String fallbackKey, int fallback) {
        for (String key : new String[] { primaryKey, fallbackKey }) {
            if (key == null) continue;
            Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(-?\\d+)");
            Matcher m = p.matcher(json);
            if (m.find()) {
                try {
                    long val = Long.parseLong(m.group(1));
                    if (val >= 0L && val < 0xFFFFFFFFL && val <= Integer.MAX_VALUE) {
                        return (int) val;
                    }
                } catch (NumberFormatException ignored) {}
            }
        }
        return fallback;
    }

    private static int extractJsonInt(String json, String key, int fallback) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(-?\\d+)");
        Matcher m = p.matcher(json);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignored) {}
        }
        return fallback;
    }

    private static String extractJsonString(String json, String key) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"");
        Matcher m = p.matcher(json);
        if (m.find()) {
            return m.group(1).replace("\\\"", "\"").replace("\\\\", "\\");
        }
        return "";
    }

    private static int[] extractJsonIntArray(String json, String key1, String key2) {
        for (String key : new String[] { key1, key2 }) {
            if (key == null) continue;
            Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\\[([^\\]]*)\\]");
            Matcher m = p.matcher(json);
            if (m.find()) {
                String inner = m.group(1).trim();
                if (inner.isEmpty()) return new int[0];
                String[] parts = inner.split(",");
                int[] arr = new int[Math.min(parts.length, MAX_LANES_PER_UPDATE)];
                int idx = 0;
                for (int i = 0; i < arr.length; i++) {
                    try {
                        arr[idx++] = Integer.parseInt(parts[i].trim());
                    } catch (NumberFormatException ignored) {}
                }
                if (idx == arr.length) return arr;
                int[] trimmed = new int[idx];
                System.arraycopy(arr, 0, trimmed, 0, idx);
                return trimmed;
            }
        }
        return null;
    }

    private static void writeS16Tlv(ByteArrayOutputStream out, int paramId, int val) {
        writeTlv(out, paramId, new byte[] {
            (byte) ((val >>> 8) & 0xFF),
            (byte) (val & 0xFF)
        });
    }
}
