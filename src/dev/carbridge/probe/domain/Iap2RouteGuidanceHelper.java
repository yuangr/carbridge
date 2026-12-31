// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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

    // 0x1D01 IdentificationInformation TLV IDs
    public static final int IDENT_PARAM_MESSAGES_RECEIVED_FROM_DEVICE = 0x0007;
    public static final int IDENT_PARAM_ROUTE_GUIDANCE_COMPONENT = 0x001E;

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

    // Nested LaneInfo sub-TLV IDs inside 0x5204 / 0x0002 (Apple iAP2 spec)
    public static final int LANE_INFO_TLV_POSITION = 0x0000;
    public static final int LANE_INFO_TLV_STATUS = 0x0001;
    public static final int LANE_INFO_TLV_ANGLES = 0x0002;
    public static final int LANE_INFO_TLV_HIGHLIGHTED_ANGLE = 0x0003;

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

    /** Parsed numeric capabilities from {@code 0x1D01} TLV {@code 0x001E RouteGuidanceDisplayComponent}. */
    public static final class RouteGuidanceComponentCaps {
        public final int componentId;
        public final int maxCurrentRoadBytes;
        public final int maxDestinationBytes;
        public final int maxAfterRoadBytes;
        public final int maxManeuverDescBytes;
        public final int maneuverCapacity;
        public final int laneGuidanceCapacity;

        public RouteGuidanceComponentCaps(
                int componentId,
                int maxCurrentRoadBytes,
                int maxDestinationBytes,
                int maxAfterRoadBytes,
                int maxManeuverDescBytes,
                int maneuverCapacity,
                int laneGuidanceCapacity) {
            this.componentId = componentId;
            this.maxCurrentRoadBytes = maxCurrentRoadBytes;
            this.maxDestinationBytes = maxDestinationBytes;
            this.maxAfterRoadBytes = maxAfterRoadBytes;
            this.maxManeuverDescBytes = maxManeuverDescBytes;
            this.maneuverCapacity = maneuverCapacity;
            this.laneGuidanceCapacity = laneGuidanceCapacity;
        }

        public String sanitizedSummary() {
            return "comp=" + componentId
                + " roadMax=" + maxCurrentRoadBytes
                + " dstMax=" + maxDestinationBytes
                + " afterMax=" + maxAfterRoadBytes
                + " descMax=" + maxManeuverDescBytes
                + " manCap=" + maneuverCapacity
                + " laneCap=" + laneGuidanceCapacity;
        }
    }

    /**
     * Extracts numeric {@code RouteGuidanceDisplayComponent} ({@code 0x001E}) limits from a
     * complete {@code 0x1D01 IdentificationInformation} control message without retaining names.
     */
    public static Map<Integer, RouteGuidanceComponentCaps> parseRouteGuidanceCapsFromIdentification(
            byte[] data, int offset, int size) {
        if (data == null || offset < 0 || size < 6 || offset > data.length - size) {
            return Collections.emptyMap();
        }
        if ((data[offset] & 0xFF) != 0x40 || (data[offset + 1] & 0xFF) != 0x40) {
            return Collections.emptyMap();
        }
        int msgId = ((data[offset + 4] & 0xFF) << 8) | (data[offset + 5] & 0xFF);
        if (msgId != 0x1D01) {
            return Collections.emptyMap();
        }
        int declared = ((data[offset + 2] & 0xFF) << 8) | (data[offset + 3] & 0xFF);
        int limit = offset + Math.min(size, declared);
        int pos = offset + 6;
        Map<Integer, RouteGuidanceComponentCaps> out = new LinkedHashMap<>();
        while (pos + 4 <= limit) {
            int tlvLen = ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
            int tlvId = ((data[pos + 2] & 0xFF) << 8) | (data[pos + 3] & 0xFF);
            if (tlvLen < 4 || pos + tlvLen > limit) {
                break;
            }
            if (tlvId == IDENT_PARAM_ROUTE_GUIDANCE_COMPONENT && out.size() < 8) {
                RouteGuidanceComponentCaps caps = parseRouteGuidanceComponentSubTlvs(data, pos + 4, tlvLen - 4);
                if (caps != null) {
                    out.put(caps.componentId, caps);
                }
            }
            pos += tlvLen;
        }
        return out.isEmpty() ? Collections.emptyMap() : Collections.unmodifiableMap(out);
    }

    /**
     * Extracts {@code MessagesReceivedFromDevice} ({@code 0x0007}) uint16 message IDs from a complete
     * {@code 0x1D01 IdentificationInformation} control message. Returns {@code null} when TLV
     * {@code 0x0007} is absent (distinct from an explicitly empty allowlist).
     */
    public static java.util.Set<Integer> parseDeclaredReceiveMessageIdsFromIdentification(
            byte[] data, int offset, int size) {
        if (data == null || offset < 0 || size < 6 || offset > data.length - size) {
            return null;
        }
        if ((data[offset] & 0xFF) != 0x40 || (data[offset + 1] & 0xFF) != 0x40) {
            return null;
        }
        int msgId = ((data[offset + 4] & 0xFF) << 8) | (data[offset + 5] & 0xFF);
        if (msgId != 0x1D01) {
            return null;
        }
        int declared = ((data[offset + 2] & 0xFF) << 8) | (data[offset + 3] & 0xFF);
        int limit = offset + Math.min(size, declared);
        int pos = offset + 6;
        boolean found = false;
        java.util.Set<Integer> out = new java.util.LinkedHashSet<>();
        while (pos + 4 <= limit) {
            int tlvLen = ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
            int tlvId = ((data[pos + 2] & 0xFF) << 8) | (data[pos + 3] & 0xFF);
            if (tlvLen < 4 || pos + tlvLen > limit) {
                break;
            }
            if (tlvId == IDENT_PARAM_MESSAGES_RECEIVED_FROM_DEVICE) {
                found = true;
                int valStart = pos + 4;
                int valEnd = pos + tlvLen;
                for (int p = valStart; p + 1 < valEnd && out.size() < 256; p += 2) {
                    int idVal = ((data[p] & 0xFF) << 8) | (data[p + 1] & 0xFF);
                    out.add(idVal);
                }
            }
            pos += tlvLen;
        }
        if (!found) return null;
        return out.isEmpty() ? Collections.emptySet() : Collections.unmodifiableSet(out);
    }

    private static RouteGuidanceComponentCaps parseRouteGuidanceComponentSubTlvs(byte[] data, int offset, int size) {
        int end = offset + size;
        int pos = offset;
        int compId = -1, roadMax = -1, dstMax = -1, afterMax = -1, descMax = -1, manCap = -1, laneCap = -1;
        while (pos + 4 <= end) {
            int subLen = ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
            int subId = ((data[pos + 2] & 0xFF) << 8) | (data[pos + 3] & 0xFF);
            if (subLen < 4 || pos + subLen > end) {
                return null;
            }
            if (subLen == 6) {
                int val = ((data[pos + 4] & 0xFF) << 8) | (data[pos + 5] & 0xFF);
                switch (subId) {
                    case 0: compId = val; break;
                    case 2: roadMax = val; break;
                    case 3: dstMax = val; break;
                    case 4: afterMax = val; break;
                    case 5: descMax = val; break;
                    case 6: manCap = val; break;
                    case 8: laneCap = val; break;
                    default: break;
                }
            }
            pos += subLen;
        }
        if (compId < 0) return null;
        return new RouteGuidanceComponentCaps(compId, roadMax, dstMax, afterMax, descMax, manCap, laneCap);
    }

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
        public static final int NO_HIGHLIGHTED_ANGLE = Integer.MIN_VALUE;

        public final int position;
        public final int[] angles;
        public final int status;
        public final int highlightedAngle;

        public LaneInfo(int position, int[] angles, int status) {
            this(position, angles, status,
                (status != LANE_STATUS_NOT_GOOD && angles != null && angles.length == 1)
                    ? angles[0] : NO_HIGHLIGHTED_ANGLE);
        }

        public LaneInfo(int position, int[] angles, int status, int highlightedAngle) {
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
            this.highlightedAngle = (this.status != LANE_STATUS_NOT_GOOD)
                ? highlightedAngle
                : NO_HIGHLIGHTED_ANGLE;
        }

        public String fingerprint() {
            StringBuilder sb = new StringBuilder();
            sb.append(position).append(':').append(status).append(':').append(highlightedAngle).append(':');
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
        public final List<SecondaryManeuver> routeSegments;
        public final int currentSegmentIndex;
        public final long routePathId;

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
                null, Collections.emptyList(), Collections.emptyList(), -1, -1L);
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
            this(routeState, maneuverState, maneuverType, junctionType, roundaboutExitNum,
                currentRoadName, afterRoadName, destinationName, sourceName,
                segRemainDisM, routeRemainDisM, routeRemainTimeSec, etaEpochSec, updatedAtElapsedMs,
                secondaryManeuver, lanes, Collections.emptyList(), -1, -1L);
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
                List<LaneInfo> lanes,
                List<SecondaryManeuver> routeSegments,
                int currentSegmentIndex,
                long routePathId) {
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
            this.routeSegments = (routeSegments != null && !routeSegments.isEmpty())
                ? Collections.unmodifiableList(new ArrayList<>(routeSegments))
                : Collections.emptyList();
            this.currentSegmentIndex = currentSegmentIndex >= 0 ? currentSegmentIndex : -1;
            this.routePathId = routePathId > 0L ? routePathId : -1L;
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
     * Builds a bare iAP2 Control Session payload ({@code 40 40 [len] 52 02 ...}) for the primary
     * {@code RouteGuidanceManeuverUpdate (0x5202)} slot (fields {@code 0x00..0x04} only).
     */
    public static byte[] buildManeuverUpdateControlPayload(
            int componentId,
            int maneuverIndex,
            RouteGuidanceSnapshot snap) {
        return buildManeuverUpdateControlPayload(componentId, maneuverIndex, snap, null);
    }

    /**
     * Builds a primary {@code RouteGuidanceManeuverUpdate (0x5202)} respecting peer {@code 0x001E}
     * UTF-8 byte limits when declared.
     */
    public static byte[] buildManeuverUpdateControlPayload(
            int componentId,
            int maneuverIndex,
            RouteGuidanceSnapshot snap,
            RouteGuidanceComponentCaps caps) {
        RouteGuidanceSnapshot eff = snap != null ? snap : RouteGuidanceSnapshot.idle();
        ByteArrayOutputStream params = new ByteArrayOutputStream(192);
        writeU16Tlv(params, MAN_TLV_COMPONENT_ID, componentId > 0 ? componentId : 1);
        writeU16Tlv(params, MAN_TLV_INDEX, Math.max(0, maneuverIndex));

        if (caps == null || caps.maxManeuverDescBytes != 0) {
            int descMax = caps != null ? caps.maxManeuverDescBytes : -1;
            String desc = buildManeuverDescription(
                eff.maneuverType, eff.roundaboutExitNum, eff.afterRoadName, descMax);
            writeUtf8Tlv(params, MAN_TLV_DESCRIPTION, desc, descMax);
        }
        writeU8Tlv(params, MAN_TLV_TYPE, eff.maneuverType);
        if (!eff.afterRoadName.isEmpty() && (caps == null || caps.maxAfterRoadBytes != 0)) {
            writeUtf8Tlv(params, MAN_TLV_AFTER_ROAD_NAME, eff.afterRoadName,
                caps != null ? caps.maxAfterRoadBytes : -1);
        }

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
        return buildManeuverDescription(maneuverType, roundaboutExitNum, afterRoadName, -1);
    }

    private static String buildManeuverDescription(
            int maneuverType,
            int roundaboutExitNum,
            String afterRoadName,
            int maxBytesIncludingNul) {
        String action;
        String shortAction;
        switch (maneuverType) {
            case MAN_TYPE_LEFT_TURN:
                action = "左转";
                shortAction = "左转";
                break;
            case MAN_TYPE_RIGHT_TURN:
                action = "右转";
                shortAction = "右转";
                break;
            case MAN_TYPE_SLIGHT_LEFT_TURN:
                action = "向左前方行驶";
                shortAction = "左前";
                break;
            case MAN_TYPE_SLIGHT_RIGHT_TURN:
                action = "向右前方行驶";
                shortAction = "右前";
                break;
            case MAN_TYPE_SHARP_LEFT_TURN:
                action = "向左后方行驶";
                shortAction = "左后";
                break;
            case MAN_TYPE_SHARP_RIGHT_TURN:
                action = "向右后方行驶";
                shortAction = "右后";
                break;
            case MAN_TYPE_U_TURN:
                action = "掉头";
                shortAction = "掉头";
                break;
            case MAN_TYPE_ENTER_ROUNDABOUT:
                action = "进入环岛";
                shortAction = "环岛";
                break;
            case MAN_TYPE_EXIT_ROUNDABOUT:
                action = "驶出环岛";
                shortAction = "出环岛";
                break;
            case MAN_TYPE_OFF_RAMP:
                action = "进入匝道";
                shortAction = "匝道";
                break;
            case MAN_TYPE_ARRIVE_AT_DESTINATION:
                action = "到达目的地";
                shortAction = "到达";
                break;
            case MAN_TYPE_KEEP_LEFT:
                action = "靠左行驶";
                shortAction = "靠左";
                break;
            case MAN_TYPE_KEEP_RIGHT:
                action = "靠右行驶";
                shortAction = "靠右";
                break;
            default:
                if (maneuverType >= MAN_TYPE_ROUNDABOUT_EXIT_1 && maneuverType <= 46) {
                    int exit = (maneuverType - MAN_TYPE_ROUNDABOUT_EXIT_1) + 1;
                    action = "环岛第" + exit + "出口驶出";
                    shortAction = exit + "出口";
                } else if (roundaboutExitNum > 0 && maneuverType == MAN_TYPE_ENTER_ROUNDABOUT) {
                    action = "环岛第" + roundaboutExitNum + "出口驶出";
                    shortAction = roundaboutExitNum + "出口";
                } else {
                    action = "直行";
                    shortAction = "直行";
                }
                break;
        }
        if (afterRoadName != null && !afterRoadName.isEmpty() && maneuverType != MAN_TYPE_ARRIVE_AT_DESTINATION) {
            if (maxBytesIncludingNul > 0 && maxBytesIncludingNul <= 32) {
                int maxContent = maxBytesIncludingNul - 1;
                String compact = shortAction + " " + afterRoadName;
                if (compact.getBytes(StandardCharsets.UTF_8).length <= maxContent) {
                    return compact;
                }
                // Preserve the road name being turned into instead of truncating it off behind verbose verbs.
                return afterRoadName;
            }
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
        writeUtf8Tlv(out, paramId, text, -1);
    }

    private static void writeUtf8Tlv(
            ByteArrayOutputStream out, int paramId, String text, int maxBytesIncludingNul) {
        String s = text != null ? text : "";
        int effectiveCap = maxBytesIncludingNul > 0
            ? Math.min(MAX_UTF8_FIELD_BYTES, maxBytesIncludingNul - 1)
            : MAX_UTF8_FIELD_BYTES;
        if (effectiveCap < 0) {
            effectiveCap = 0;
        }
        byte[] raw = s.getBytes(StandardCharsets.UTF_8);
        int copyLen = raw.length;
        if (copyLen > effectiveCap) {
            copyLen = effectiveCap;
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
     * Builds a secondary {@code RouteGuidanceManeuverUpdate (0x5202)} previewing the turn after next
     * (fields {@code 0x00..0x03} plus inter-maneuver distance {@code 0x05..0x07}).
     */
    public static byte[] buildSecondaryManeuverUpdateControlPayload(
            int componentId,
            int maneuverIndex,
            SecondaryManeuver sec) {
        return buildSecondaryManeuverUpdateControlPayload(componentId, maneuverIndex, sec, null);
    }

    /**
     * Builds a secondary {@code RouteGuidanceManeuverUpdate (0x5202)} previewing the turn after next,
     * aligned with HyperCar's BMW MGU22-verified minimal schema (fields {@code 0x00..0x03} plus
     * inter-maneuver distance {@code 0x05..0x07}, omitting {@code 0x04}/{@code 0x08}/{@code 0x09}).
     */
    public static byte[] buildSecondaryManeuverUpdateControlPayload(
            int componentId,
            int maneuverIndex,
            SecondaryManeuver sec,
            RouteGuidanceComponentCaps caps) {
        if (sec == null) {
            return buildManeuverUpdateControlPayload(componentId, maneuverIndex, RouteGuidanceSnapshot.idle(), caps);
        }
        ByteArrayOutputStream params = new ByteArrayOutputStream(192);
        writeU16Tlv(params, MAN_TLV_COMPONENT_ID, componentId > 0 ? componentId : 1);
        writeU16Tlv(params, MAN_TLV_INDEX, Math.max(0, maneuverIndex));
        if (caps == null || caps.maxManeuverDescBytes != 0) {
            int descMax = caps != null ? caps.maxManeuverDescBytes : -1;
            String desc = buildManeuverDescription(
                sec.maneuverType, sec.roundaboutExitNum, sec.afterRoadName, descMax);
            writeUtf8Tlv(params, MAN_TLV_DESCRIPTION, desc, descMax);
        }
        writeU8Tlv(params, MAN_TLV_TYPE, sec.maneuverType);
        writeU32Tlv(params, MAN_TLV_DISTANCE_BETWEEN, sec.distanceBetweenM);
        writeUtf8Tlv(params, MAN_TLV_DISTANCE_STRING, formatDistanceValueString(sec.distanceBetweenM));
        writeU8Tlv(params, MAN_TLV_DISTANCE_UNITS, selectDistanceUnit(sec.distanceBetweenM));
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
                writeU8Tlv(laneGroup, LANE_INFO_TLV_STATUS, lane.status);
                for (int angle : lane.angles) {
                    writeS16Tlv(laneGroup, LANE_INFO_TLV_ANGLES, angle);
                }
                if (lane.status != LANE_STATUS_NOT_GOOD && lane.highlightedAngle != LaneInfo.NO_HIGHLIGHTED_ANGLE) {
                    writeS16Tlv(laneGroup, LANE_INFO_TLV_HIGHLIGHTED_ANGLE, lane.highlightedAngle);
                }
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
     * {@code 0x5204} lane guidance binding, and BMW MGU22/MGU-59's strict 4-field metadata gate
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
        return buildRouteGuidanceUpdateControlPayload(
            componentId, maneuverIndex, secondaryManeuverIndex, laneGuidanceIndex,
            snap, includeSourceName, includeSourceSupports, false, null);
    }

    /**
     * BMW MGU22/MGU-59 aligned {@code RouteGuidanceUpdate (0x5201)} builder: omits {@code 0x02}/
     * {@code 0x0F}, emits {@code 0x0E} (count) strictly before {@code 0x0D} (list), enforces
     * {@code 0x001E} byte limits, and optionally clears previously published lane guidance.
     */
    public static byte[] buildRouteGuidanceUpdateControlPayload(
            int componentId,
            int maneuverIndex,
            int secondaryManeuverIndex,
            int laneGuidanceIndex,
            RouteGuidanceSnapshot snap,
            boolean includeSourceName,
            boolean includeSourceSupports,
            boolean clearPublishedLanes,
            RouteGuidanceComponentCaps caps) {
        RouteGuidanceSnapshot eff = snap != null ? snap : RouteGuidanceSnapshot.idle();
        List<Integer> indices;
        if (maneuverIndex < 0) {
            indices = Collections.emptyList();
        } else if (secondaryManeuverIndex >= 0 && eff.hasSecondaryManeuver()) {
            indices = new ArrayList<>(2);
            indices.add(Math.max(0, maneuverIndex));
            indices.add(Math.max(0, secondaryManeuverIndex));
        } else {
            indices = Collections.singletonList(Math.max(0, maneuverIndex));
        }
        return buildRouteGuidanceUpdateControlPayload(
            componentId, indices, laneGuidanceIndex, eff,
            includeSourceName, includeSourceSupports, clearPublishedLanes, caps);
    }

    /**
     * Multi-maneuver {@code 0x5201} builder supporting upcoming route-preview maneuver lists
     * (up to head-unit {@code manCap}) with {@code 0x0E} count strictly before {@code 0x0D} list.
     */
    public static byte[] buildRouteGuidanceUpdateControlPayload(
            int componentId,
            List<Integer> maneuverIndices,
            int laneGuidanceIndex,
            RouteGuidanceSnapshot snap,
            boolean includeSourceName,
            boolean includeSourceSupports,
            boolean clearPublishedLanes,
            RouteGuidanceComponentCaps caps) {
        RouteGuidanceSnapshot eff = snap != null ? snap : RouteGuidanceSnapshot.idle();
        ByteArrayOutputStream params = new ByteArrayOutputStream(256);
        writeU16Tlv(params, RGD_TLV_COMPONENT_ID, componentId > 0 ? componentId : 1);
        writeU8Tlv(params, RGD_TLV_ROUTE_GUIDANCE_STATE, eff.routeState);

        if (eff.isActiveRoute()) {
            if (!eff.currentRoadName.isEmpty() && (caps == null || caps.maxCurrentRoadBytes != 0)) {
                writeUtf8Tlv(params, RGD_TLV_CURRENT_ROAD_NAME, eff.currentRoadName,
                    caps != null ? caps.maxCurrentRoadBytes : -1);
            }
            String effDest = eff.destinationName;
            if (effDest.isEmpty() && eff.routeSegments != null && !eff.routeSegments.isEmpty()) {
                for (int i = eff.routeSegments.size() - 1; i >= 0; i--) {
                    SecondaryManeuver tail = eff.routeSegments.get(i);
                    if (tail != null && !tail.afterRoadName.isEmpty()) {
                        effDest = tail.afterRoadName;
                        break;
                    }
                }
            }
            if (effDest.isEmpty() && !eff.afterRoadName.isEmpty()) {
                effDest = eff.afterRoadName;
            }
            if (effDest.isEmpty() && !eff.currentRoadName.isEmpty()) {
                effDest = eff.currentRoadName;
            }
            if (effDest.isEmpty()) {
                effDest = !eff.sourceName.isEmpty() ? eff.sourceName : "目的地";
            }
            if (!effDest.isEmpty() && (caps == null || caps.maxDestinationBytes != 0)) {
                writeUtf8Tlv(params, RGD_TLV_DESTINATION_NAME, effDest,
                    caps != null ? caps.maxDestinationBytes : -1);
            }
            // BMW MGU22/MGU-59 firmware activates HUD guidance only when all 4 fields (0x05, 0x07, 0x08, 0x09) are present.
            long effEta = eff.etaEpochSec > 0L ? eff.etaEpochSec : Math.max(1L, eff.routeRemainTimeSec);
            writeU64Tlv(params, RGD_TLV_ETA, effEta);
            writeU64Tlv(params, RGD_TLV_TIME_REMAINING, eff.routeRemainTimeSec);
            writeU32Tlv(params, RGD_TLV_DISTANCE_REMAINING, eff.routeRemainDisM);
            writeUtf8Tlv(params, RGD_TLV_DISTANCE_STRING, formatDistanceValueString(eff.routeRemainDisM));
            writeU8Tlv(params, RGD_TLV_DISTANCE_UNITS, selectDistanceUnit(eff.routeRemainDisM));
            if (maneuverIndices == null || maneuverIndices.isEmpty()) {
                writeU16Tlv(params, RGD_TLV_MANEUVER_COUNT, 0);
                writeTlv(params, RGD_TLV_MANEUVER_LIST, new byte[0]);
            } else {
                int count = maneuverIndices.size();
                writeU16Tlv(params, RGD_TLV_MANEUVER_COUNT, count);
                byte[] listBytes = new byte[count * 2];
                for (int i = 0; i < count; i++) {
                    Integer idxObj = maneuverIndices.get(i);
                    int idx = idxObj != null ? Math.max(0, idxObj.intValue()) : 0;
                    listBytes[i * 2] = (byte) ((idx >>> 8) & 0xFF);
                    listBytes[i * 2 + 1] = (byte) (idx & 0xFF);
                }
                writeTlv(params, RGD_TLV_MANEUVER_LIST, listBytes);
            }
            writeU32Tlv(params, RGD_TLV_DIST_TO_MANEUVER, eff.segRemainDisM);
            writeUtf8Tlv(params, RGD_TLV_DIST_TO_MANEUVER_STRING, formatDistanceValueString(eff.segRemainDisM));
            writeU8Tlv(params, RGD_TLV_DIST_TO_MANEUVER_UNITS, selectDistanceUnit(eff.segRemainDisM));
            if (laneGuidanceIndex >= 0 && eff.hasLaneGuidance()) {
                writeU16Tlv(params, RGD_TLV_LANE_GUIDANCE_INDEX, Math.max(0, laneGuidanceIndex));
                writeU16Tlv(params, RGD_TLV_LANE_GUIDANCE_TOTAL_COUNT, 1);
                writeU8Tlv(params, RGD_TLV_LANE_GUIDANCE_SHOWING, 1);
            } else if (clearPublishedLanes) {
                writeU16Tlv(params, RGD_TLV_LANE_GUIDANCE_TOTAL_COUNT, 0);
                writeU8Tlv(params, RGD_TLV_LANE_GUIDANCE_SHOWING, 0);
            }
            if (includeSourceName) {
                writeUtf8Tlv(params, RGD_TLV_SOURCE_NAME, eff.sourceName);
            }
            if (includeSourceSupports) {
                writeU8Tlv(params, RGD_TLV_SOURCE_SUPPORTS_RG, 1);
            }
        } else {
            writeU16Tlv(params, RGD_TLV_MANEUVER_COUNT, 0);
            writeTlv(params, RGD_TLV_MANEUVER_LIST, new byte[0]);
            if (clearPublishedLanes) {
                writeU16Tlv(params, RGD_TLV_LANE_GUIDANCE_TOTAL_COUNT, 0);
                writeU8Tlv(params, RGD_TLV_LANE_GUIDANCE_SHOWING, 0);
            }
            if (includeSourceName) {
                writeUtf8Tlv(params, RGD_TLV_SOURCE_NAME, eff.sourceName);
            }
            if (includeSourceSupports) {
                // Keep SourceSupportsRouteGuidance=1 on trip end so BMW MGU accepts subsequent routes.
                writeU8Tlv(params, RGD_TLV_SOURCE_SUPPORTS_RG, 1);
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
     * Three-way selector that preserves Amap Auto / AmapLink priority and falls back to a fresh
     * parsed navigation notification snapshot when neither primary IPC source is active.
     */
    public static RouteGuidanceSnapshot selectFresherSnapshot(
            RouteGuidanceSnapshot autoSnap,
            RouteGuidanceSnapshot linkSnap,
            RouteGuidanceSnapshot notifSnap,
            long nowElapsedMs) {
        RouteGuidanceSnapshot primary = selectFresherSnapshot(autoSnap, linkSnap, nowElapsedMs);
        RouteGuidanceSnapshot effNotif = resolveFreshSnapshot(notifSnap, nowElapsedMs);
        if (primary.isActiveRoute()) {
            if (primary.destinationName.isEmpty() && effNotif.isActiveRoute() && !effNotif.destinationName.isEmpty()) {
                return new RouteGuidanceSnapshot(
                    primary.routeState, primary.maneuverState, primary.maneuverType,
                    primary.junctionType, primary.roundaboutExitNum,
                    primary.currentRoadName, primary.afterRoadName, effNotif.destinationName,
                    primary.sourceName, primary.segRemainDisM, primary.routeRemainDisM,
                    primary.routeRemainTimeSec, primary.etaEpochSec, primary.updatedAtElapsedMs,
                    primary.secondaryManeuver, primary.lanes, primary.routeSegments,
                    primary.currentSegmentIndex, primary.routePathId);
            }
            return primary;
        }
        if (effNotif.isActiveRoute()) {
            return effNotif;
        }
        return primary;
    }

    private static final Pattern NOTIF_DIST_PATTERN =
        Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*(公里|千米|km|米|m)", Pattern.CASE_INSENSITIVE);
    private static final Pattern NOTIF_REMAIN_DIST_PATTERN =
        Pattern.compile("(?:剩余|全程)\\s*(\\d+(?:\\.\\d+)?)\\s*(公里|千米|km|米|m)", Pattern.CASE_INSENSITIVE);
    private static final Pattern NOTIF_TIME_PATTERN =
        Pattern.compile("(?:(\\d+)\\s*小时(?:\\s*(\\d+)\\s*分(?:钟)?)?)|(?:(\\d+)\\s*分(?:钟)?)");
    private static final Pattern NOTIF_ROAD_PATTERN =
        Pattern.compile("(?:进入|沿|前往)\\s*([^\\s,，。；;、()（）·|]+)");

    /**
     * Parses Chinese turn-by-turn text from Amap navigation notifications as a zero-IPC fallback
     * when {@code AmapLinkService} binding is rejected or unavailable. Returns {@code null} for
     * non-navigation notifications.
     */
    public static RouteGuidanceSnapshot parseAmapNavigationNotification(
            String title,
            String text,
            String bigText,
            String subText,
            long nowElapsedMs,
            long nowWallMs) {
        return parseNavigationNotification(
            title, text, bigText, subText, DEFAULT_SOURCE_NAME, nowElapsedMs, nowWallMs);
    }

    /**
     * Parses Chinese turn-by-turn text from navigation notifications (e.g. Amap / Baidu Map) as a
     * zero-IPC fallback when {@code AmapLinkService} binding is rejected or unavailable. Returns
     * {@code null} for non-navigation notifications.
     */
    public static RouteGuidanceSnapshot parseNavigationNotification(
            String title,
            String text,
            String bigText,
            String subText,
            String sourceName,
            long nowElapsedMs,
            long nowWallMs) {
        StringBuilder sb = new StringBuilder();
        for (String part : new String[] { title, text, bigText, subText }) {
            if (part == null) continue;
            String t = part.replace('\n', ' ').replace('\r', ' ').trim();
            if (!t.isEmpty()) {
                if (sb.length() > 0) sb.append(' ');
                sb.append(t);
            }
        }
        if (sb.length() == 0) return null;
        String combined = sb.toString();

        int manType = -1;
        if (combined.contains("到达目的地") || combined.contains("到达终点")) {
            manType = MAN_TYPE_ARRIVE_AT_DESTINATION;
        } else if (combined.contains("向右前方") || combined.contains("右前方")) {
            manType = MAN_TYPE_SLIGHT_RIGHT_TURN;
        } else if (combined.contains("向左前方") || combined.contains("左前方")) {
            manType = MAN_TYPE_SLIGHT_LEFT_TURN;
        } else if (combined.contains("右后方")) {
            manType = MAN_TYPE_SHARP_RIGHT_TURN;
        } else if (combined.contains("左后方")) {
            manType = MAN_TYPE_SHARP_LEFT_TURN;
        } else if (combined.contains("调头") || combined.contains("掉头")) {
            manType = MAN_TYPE_U_TURN;
        } else if (combined.contains("进入环岛") || combined.contains("环岛")) {
            manType = MAN_TYPE_ENTER_ROUNDABOUT;
        } else if (combined.contains("靠左")) {
            manType = MAN_TYPE_KEEP_LEFT;
        } else if (combined.contains("靠右")) {
            manType = MAN_TYPE_KEEP_RIGHT;
        } else if (combined.contains("左转") || combined.contains("向左")) {
            manType = MAN_TYPE_LEFT_TURN;
        } else if (combined.contains("右转") || combined.contains("向右")) {
            manType = MAN_TYPE_RIGHT_TURN;
        } else if (combined.contains("下高速") || combined.contains("驶出") || combined.contains("出口")) {
            manType = MAN_TYPE_OFF_RAMP;
        } else if (combined.contains("上高速") || combined.contains("驶入")) {
            manType = MAN_TYPE_ON_RAMP;
        } else if (combined.contains("直行") || combined.contains("继续沿")) {
            manType = MAN_TYPE_STRAIGHT_AHEAD;
        }
        if (manType < 0) return null;

        int routeRemainDisM = 0;
        Matcher remM = NOTIF_REMAIN_DIST_PATTERN.matcher(combined);
        if (remM.find()) {
            routeRemainDisM = parseDistanceMeters(remM.group(1), remM.group(2));
        }

        int segRemainDisM = 0;
        Matcher distM = NOTIF_DIST_PATTERN.matcher(combined);
        while (distM.find()) {
            int start = distM.start();
            String prefix = combined.substring(Math.max(0, start - 4), start);
            if (prefix.contains("剩余") || prefix.contains("全程")) {
                continue;
            }
            int meters = parseDistanceMeters(distM.group(1), distM.group(2));
            if (meters > 0) {
                segRemainDisM = meters;
                break;
            }
        }

        String afterRoadName = "";
        Matcher roadM = NOTIF_ROAD_PATTERN.matcher(combined);
        if (roadM.find()) {
            String candidate = roadM.group(1).trim();
            for (String suffix : new String[] { "行驶", "预计", "剩余", "约", "方向" }) {
                int sIdx = candidate.indexOf(suffix);
                if (sIdx > 0) {
                    candidate = candidate.substring(0, sIdx).trim();
                }
            }
            if (!candidate.equals("环岛")) {
                afterRoadName = sanitizeField(candidate);
            }
        }

        int routeRemainTimeSec = 0;
        Matcher timeM = NOTIF_TIME_PATTERN.matcher(combined);
        if (timeM.find()) {
            int hours = 0;
            int mins = 0;
            if (timeM.group(1) != null) {
                try { hours = Integer.parseInt(timeM.group(1)); } catch (NumberFormatException ignored) {}
                if (timeM.group(2) != null) {
                    try { mins = Integer.parseInt(timeM.group(2)); } catch (NumberFormatException ignored) {}
                }
            } else if (timeM.group(3) != null) {
                try { mins = Integer.parseInt(timeM.group(3)); } catch (NumberFormatException ignored) {}
            }
            routeRemainTimeSec = Math.max(0, hours * 3600 + mins * 60);
        }

        if (manType != MAN_TYPE_ARRIVE_AT_DESTINATION
                && segRemainDisM <= 0
                && afterRoadName.isEmpty()
                && routeRemainDisM <= 0
                && routeRemainTimeSec <= 0) {
            return null;
        }

        long etaEpochSec = (nowWallMs > 0L && routeRemainTimeSec > 0)
            ? (nowWallMs / 1000L + routeRemainTimeSec)
            : 0L;
        int routeState = (manType == MAN_TYPE_ARRIVE_AT_DESTINATION)
            ? ROUTE_STATE_ARRIVED
            : ROUTE_STATE_ROUTE_SET;
        String effSource = (sourceName != null && !sourceName.trim().isEmpty())
            ? sourceName.trim() : DEFAULT_SOURCE_NAME;
        return new RouteGuidanceSnapshot(
            routeState,
            MANEUVER_STATE_CONTINUE,
            manType,
            0,
            0,
            "",
            afterRoadName,
            "",
            effSource,
            segRemainDisM,
            routeRemainDisM,
            routeRemainTimeSec,
            etaEpochSec,
            nowElapsedMs);
    }

    private static int parseDistanceMeters(String numStr, String unitStr) {
        if (numStr == null || unitStr == null) return 0;
        try {
            double val = Double.parseDouble(numStr);
            if (val <= 0d || Double.isNaN(val) || Double.isInfinite(val)) return 0;
            String u = unitStr.toLowerCase(Locale.ROOT);
            double mult = (u.equals("km") || u.equals("公里") || u.equals("千米")) ? 1000d : 1d;
            return (int) Math.min(Integer.MAX_VALUE, Math.round(val * mult));
        } catch (NumberFormatException ignored) {
            return 0;
        }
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
            int highlightedAngle = LaneInfo.NO_HIGHLIGHTED_ANGLE;
            if (preferred) {
                int[] frontAngles = mapAmapLaneCodeToAngles(frontCode);
                if (frontAngles.length == 1) {
                    int candidate = frontAngles[0];
                    boolean foundInBack = false;
                    for (int a : angles) {
                        if (a == candidate) {
                            foundInBack = true;
                            break;
                        }
                    }
                    if (foundInBack) {
                        highlightedAngle = candidate;
                    } else if (angles.length == 1) {
                        highlightedAngle = angles[0];
                    }
                } else if (angles.length == 1) {
                    highlightedAngle = angles[0];
                }
            }
            out.add(new LaneInfo(out.size(), angles, status, highlightedAngle));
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
                parsedLanes,
                effPrev.routeSegments,
                effPrev.currentSegmentIndex,
                effPrev.routePathId);
        }

        if (callbackType == AMAP_LINK_CB_ROUTE_SEGMENT) {
            long pathId = extractJsonLong(jsonPayload, "pathID",
                extractJsonLong(jsonPayload, "pathId", -1L));
            List<SecondaryManeuver> segs = extractRouteSegmentsFromRouteJson(jsonPayload);
            SecondaryManeuver fallbackSec = segs.isEmpty() ? extractSecondaryManeuverFromRouteJson(jsonPayload) : null;
            String parsedDest = extractJsonString(jsonPayload, "destinationName");
            if (parsedDest.isEmpty()) parsedDest = extractJsonString(jsonPayload, "destName");
            if (parsedDest.isEmpty()) parsedDest = extractJsonString(jsonPayload, "endPoiName");
            if (parsedDest.isEmpty()) parsedDest = extractJsonString(jsonPayload, "toPoiName");
            if (parsedDest.isEmpty()) parsedDest = extractJsonString(jsonPayload, "poiName");
            if (parsedDest.isEmpty()) parsedDest = extractJsonString(jsonPayload, "endName");
            if (parsedDest.isEmpty()) parsedDest = extractJsonString(jsonPayload, "toName");
            if (parsedDest.isEmpty()) parsedDest = extractJsonString(jsonPayload, "destination");
            if (parsedDest.isEmpty() && !segs.isEmpty()) {
                SecondaryManeuver lastSeg = segs.get(segs.size() - 1);
                if (lastSeg != null && !lastSeg.afterRoadName.isEmpty()) {
                    parsedDest = lastSeg.afterRoadName;
                }
            }
            String effDest = !parsedDest.isEmpty() ? parsedDest : effPrev.destinationName;
            if (segs.isEmpty() && fallbackSec == null && effDest.equals(effPrev.destinationName)) {
                return effPrev;
            }
            long effPathId = pathId > 0L ? pathId : effPrev.routePathId;
            SecondaryManeuver sec = !segs.isEmpty()
                ? resolveSecondaryManeuverForSegment(segs, effPrev.currentSegmentIndex)
                : fallbackSec;
            return new RouteGuidanceSnapshot(
                effPrev.routeState,
                effPrev.maneuverState,
                effPrev.maneuverType,
                effPrev.junctionType,
                effPrev.roundaboutExitNum,
                effPrev.currentRoadName,
                effPrev.afterRoadName,
                effDest,
                effPrev.sourceName,
                effPrev.segRemainDisM,
                effPrev.routeRemainDisM,
                effPrev.routeRemainTimeSec,
                effPrev.etaEpochSec,
                effPrev.isActiveRoute() && nowElapsedMs > 0L ? nowElapsedMs : effPrev.updatedAtElapsedMs,
                effPrev.isActiveRoute() ? sec : null,
                effPrev.lanes,
                segs,
                effPrev.currentSegmentIndex,
                effPathId);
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
            int segIdx = extractJsonInt(jsonPayload, "curSegIdx",
                extractJsonInt(jsonPayload, "curSegIndex", -1));
            long pathId = extractJsonLong(jsonPayload, "pathID",
                extractJsonLong(jsonPayload, "pathId", -1L));

            RouteGuidanceSnapshot base = fromAmapAutoGuideInfo(
                guideType, icon, -1, roundExit, curRoad, nextRoad,
                segRemainM, routeRemainM, routeRemainSec, nowElapsedMs, nowEpochSec);
            if (!base.isActiveRoute()) {
                return base;
            }
            boolean pathChanged = pathId > 0L && effPrev.routePathId > 0L && pathId != effPrev.routePathId;
            List<SecondaryManeuver> keptSegs = pathChanged ? Collections.emptyList() : effPrev.routeSegments;
            long effPathId = pathId > 0L ? pathId : (pathChanged ? -1L : effPrev.routePathId);
            int effSegIdx = segIdx >= 0 ? segIdx : (pathChanged ? -1 : effPrev.currentSegmentIndex);
            SecondaryManeuver nextSec = !keptSegs.isEmpty()
                ? resolveSecondaryManeuverForSegment(keptSegs, effSegIdx)
                : (pathChanged ? null : effPrev.secondaryManeuver);
            String effDest = !base.destinationName.isEmpty() ? base.destinationName : effPrev.destinationName;
            return new RouteGuidanceSnapshot(
                base.routeState,
                base.maneuverState,
                base.maneuverType,
                base.junctionType,
                base.roundaboutExitNum,
                base.currentRoadName,
                base.afterRoadName,
                effDest,
                base.sourceName,
                base.segRemainDisM,
                base.routeRemainDisM,
                base.routeRemainTimeSec,
                base.etaEpochSec,
                base.updatedAtElapsedMs,
                nextSec,
                effPrev.lanes,
                keptSegs,
                effSegIdx,
                effPathId);
        }

        return effPrev;
    }

    /** Parses up to 128 {@code segmentInfo} entries preserving 0-based indices for dynamic preview lookup. */
    public static List<SecondaryManeuver> extractRouteSegmentsFromRouteJson(String json) {
        if (json == null || json.isEmpty()) return Collections.emptyList();
        int segIdx = json.indexOf("\"segmentInfo\"");
        if (segIdx < 0) return Collections.emptyList();
        int arrStart = json.indexOf('[', segIdx);
        if (arrStart < 0) return Collections.emptyList();
        List<SecondaryManeuver> out = new ArrayList<>();
        int pos = arrStart + 1;
        int len = json.length();
        boolean inStr = false;
        while (pos < len && out.size() < 128) {
            char c = json.charAt(pos);
            if (c == '"' && (pos == 0 || json.charAt(pos - 1) != '\\')) {
                inStr = !inStr;
                pos++;
                continue;
            }
            if (inStr) {
                pos++;
                continue;
            }
            if (c == ']') {
                break;
            }
            if (c == '{') {
                int objEnd = findMatchingBrace(json, pos);
                if (objEnd < 0) break;
                out.add(parseSecondaryManeuverObject(json.substring(pos, objEnd + 1)));
                pos = objEnd + 1;
                continue;
            }
            pos++;
        }
        return out.isEmpty() ? Collections.emptyList() : Collections.unmodifiableList(out);
    }

    /** Resolves the upcoming secondary maneuver immediately following {@code curSegIdx} (defaults to index 1 when unknown). */
    public static SecondaryManeuver resolveSecondaryManeuverForSegment(
            List<SecondaryManeuver> segments, int curSegIdx) {
        if (segments == null || segments.isEmpty()) return null;
        int targetIdx = curSegIdx >= 0 ? (curSegIdx + 1) : 1;
        if (targetIdx < 0 || targetIdx >= segments.size()) return null;
        return segments.get(targetIdx);
    }

    private static SecondaryManeuver parseSecondaryManeuverObject(String segJson) {
        int icon = extractJsonInt(segJson, "iconType",
            extractJsonInt(segJson, "icon", extractJsonInt(segJson, "mainAction", -1)));
        if (icon <= 0) return null;
        int roundExit = extractJsonInt(segJson, "roundAboutNum", 0);
        int mType = mapAmapAutoIconToManeuverType(icon, roundExit);
        int jType = (icon == 11 || icon == 12) ? 1 : 0;
        String roadName = "";
        for (String key : new String[] {
                "nextRouteName", "nextRoadName", "afterRoadName",
                "roadName", "routeName", "curRouteName", "segmentName", "exitName" }) {
            roadName = extractJsonString(segJson, key);
            if (!roadName.isEmpty()) break;
        }
        if (roadName.isEmpty()) {
            roadName = extractFirstLinkRoadName(segJson);
        }
        int dist = extractJsonInt(segJson, "distance",
            extractJsonInt(segJson, "segLength", extractJsonInt(segJson, "length", 0)));
        return new SecondaryManeuver(mType, jType, roundExit, roadName, dist);
    }

    private static String extractFirstLinkRoadName(String segJson) {
        if (segJson == null || segJson.isEmpty()) return "";
        for (String arrayKey : new String[] { "linkInfo", "links" }) {
            String raw = AmapLinkProtocol.extractJsonValueRaw(segJson, arrayKey);
            if (raw == null || !raw.trim().startsWith("[")) continue;
            List<String> objs = AmapLinkProtocol.splitTopLevelJsonObjects(raw.trim(), 8);
            for (String obj : objs) {
                String rn = extractJsonString(obj, "roadName");
                if (rn.isEmpty()) rn = extractJsonString(obj, "routeName");
                if (!rn.isEmpty()) return rn;
            }
        }
        return "";
    }

    private static SecondaryManeuver extractSecondaryManeuverFromRouteJson(String json) {
        List<SecondaryManeuver> segs = extractRouteSegmentsFromRouteJson(json);
        return resolveSecondaryManeuverForSegment(segs, -1);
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
        boolean sawNonTerminalItem = false;
        for (AmapLinkProtocol.NavItem item : items) {
            if (item.type != AMAP_LINK_CB_CANCEL && item.type != AMAP_LINK_CB_ARRIVED) {
                sawNonTerminalItem = true;
            }
            cur = parseAmapLinkJsonEvent(item.type, item.dataJson, cur, nowElapsedMs, nowEpochSec);
        }
        if (sawNonTerminalItem && cur.isActiveRoute() && nowElapsedMs > cur.updatedAtElapsedMs) {
            cur = new RouteGuidanceSnapshot(
                cur.routeState,
                cur.maneuverState,
                cur.maneuverType,
                cur.junctionType,
                cur.roundaboutExitNum,
                cur.currentRoadName,
                cur.afterRoadName,
                cur.destinationName,
                cur.sourceName,
                cur.segRemainDisM,
                cur.routeRemainDisM,
                cur.routeRemainTimeSec,
                cur.etaEpochSec,
                nowElapsedMs,
                cur.secondaryManeuver,
                cur.lanes,
                cur.routeSegments,
                cur.currentSegmentIndex,
                cur.routePathId);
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

    private static long extractJsonLong(String json, String key, long fallback) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(-?\\d+)");
        Matcher m = p.matcher(json);
        if (m.find()) {
            try {
                return Long.parseLong(m.group(1));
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
