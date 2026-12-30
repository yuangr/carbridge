// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java parser for Amap CarLink ({@code bizType == 113}, {@code type == 12} traffic lights &amp;
 * {@code type == 2} link endpoints) and Amap navigation notification traffic-light countdown text.
 * Zero {@code android.*} or external JSON library dependencies.
 */
public final class AmapTrafficLightHelper {

    public static final int COLOR_NONE = 0;
    public static final int COLOR_RED = 1;
    public static final int COLOR_GREEN = 2;
    public static final int COLOR_YELLOW = 3;

    public static final int ITEM_TYPE_LINK_ENDPOINTS = 2;
    public static final int ITEM_TYPE_TRAFFIC_LIGHT = 12;

    /** Maximum validity window for a captured traffic-light reading without refresh. */
    public static final long MAX_SIGNAL_AGE_MS = 4_000L;
    private static final long MAX_RANGE_METERS = 350L;
    private static final double MAX_ENDPOINT_MATCH_DIST_SQ_M = 625.0; // 25m tolerance for GPS/link snap

    private static final Pattern NOTIF_SIGNAL_PATTERN = Pattern.compile(
        "(直行)?\\s*(红灯|绿灯|黄灯)\\s*(?:剩余|倒计时|约)?\\s*(\\d{1,3})\\s*(?:秒|s|S)");

    public static final class LinkEndpoint {
        public final double lon;
        public final double lat;
        public final long metersToTurn;

        public LinkEndpoint(double lon, double lat, long metersToTurn) {
            this.lon = lon;
            this.lat = lat;
            this.metersToTurn = metersToTurn;
        }
    }

    public static final class TrafficSignal {
        public final int color;
        public final int initialSeconds;
        public final long capturedAtElapsedMs;
        public final boolean straightThrough;

        public TrafficSignal(int color, int initialSeconds, long capturedAtElapsedMs, boolean straightThrough) {
            this.color = color;
            this.initialSeconds = initialSeconds;
            this.capturedAtElapsedMs = capturedAtElapsedMs;
            this.straightThrough = straightThrough;
        }

        public boolean isFresh(long nowElapsedMs) {
            if (color == COLOR_NONE || initialSeconds <= 0) return false;
            long age = nowElapsedMs - capturedAtElapsedMs;
            long maxAge = Math.min(MAX_SIGNAL_AGE_MS, initialSeconds * 1000L);
            return age >= 0L && age < maxAge && remainingSeconds(nowElapsedMs) > 0;
        }

        public int remainingSeconds(long nowElapsedMs) {
            long age = Math.max(0L, nowElapsedMs - capturedAtElapsedMs);
            return Math.max(0, initialSeconds - (int) (age / 1000L));
        }

        public String formatLabel(long nowElapsedMs) {
            int left = remainingSeconds(nowElapsedMs);
            if (left <= 0 || color == COLOR_NONE) return "";
            String colorText;
            if (color == COLOR_RED) colorText = "红灯";
            else if (color == COLOR_GREEN) colorText = "绿灯";
            else colorText = "黄灯";
            return (straightThrough ? "直行" : "") + colorText + " " + left + "s";
        }
    }

    private AmapTrafficLightHelper() {}

    /**
     * Parses Amap {@code bizType == 113, type == 2} segment {@code linkInfo} endpoints so
     * {@code type == 12} lights can be matched by position along the active route segment.
     */
    public static List<LinkEndpoint> parseLinkEndpoints(String type2DataJson, long segmentLengthM) {
        if (type2DataJson == null || type2DataJson.isEmpty() || segmentLengthM <= 0L) {
            return Collections.emptyList();
        }
        String linkInfoRaw = AmapLinkProtocol.extractJsonValueRaw(type2DataJson, "linkInfo");
        if (linkInfoRaw == null || !linkInfoRaw.trim().startsWith("[")) {
            return Collections.emptyList();
        }
        List<String> links = AmapLinkProtocol.splitTopLevelJsonObjects(linkInfoRaw.trim(), 256);
        if (links.isEmpty()) return Collections.emptyList();

        long tail = segmentLengthM;
        List<LinkEndpoint> out = new ArrayList<>(links.size());
        for (String link : links) {
            int len = AmapLinkProtocol.extractJsonInt(link, "length", -1);
            if (len <= 0) return Collections.emptyList();
            tail -= len;
            double x = extractLastDoubleFromArray(link, "lon");
            double y = extractLastDoubleFromArray(link, "lat");
            if (Double.isNaN(x) || Double.isNaN(y) || Math.abs(x) > 180.0 || Math.abs(y) > 90.0) {
                return Collections.emptyList();
            }
            out.add(new LinkEndpoint(x, y, Math.max(0L, tail)));
        }
        long tolerance = Math.max(15L, segmentLengthM / 20L);
        return Math.abs(tail) <= tolerance ? out : Collections.emptyList();
    }

    /**
     * Parses Amap {@code bizType == 113, type == 12} traffic-light payload.
     * Matches nearest upcoming light via {@code endpoints} when available, or falls back to
     * scanning {@code commonInfos} for the first valid upcoming countdown signal.
     */
    public static TrafficSignal parseType12TrafficLight(
            String type12DataJson,
            List<LinkEndpoint> endpoints,
            int segRemainDisM,
            int maneuverType,
            long nowElapsedMs) {
        if (type12DataJson == null || type12DataJson.isEmpty()) {
            return null;
        }
        String commonRaw = AmapLinkProtocol.extractJsonValueRaw(type12DataJson, "commonInfos");
        if (commonRaw == null || !commonRaw.trim().startsWith("[")) {
            return null;
        }
        List<String> lights = AmapLinkProtocol.splitTopLevelJsonObjects(commonRaw.trim(), 32);
        if (lights.isEmpty()) return null;

        String selectedLight = null;
        long selectedMetersToTurn = 0L;

        if (endpoints != null && !endpoints.isEmpty() && segRemainDisM >= 0) {
            long nearest = -1L;
            boolean ambiguous = false;
            for (String light : lights) {
                String posObj = AmapLinkProtocol.extractJsonObject(light, "pos");
                if (posObj.isEmpty()) continue;
                double x = extractDouble(posObj, "lon");
                double y = extractDouble(posObj, "lat");
                if (Double.isNaN(x) || Double.isNaN(y) || Math.abs(x) > 180.0 || Math.abs(y) > 90.0) {
                    continue;
                }
                double scale = 111_320.0 * Math.cos(Math.toRadians(y));
                LinkEndpoint matched = null;
                double bestDistSq = Double.MAX_VALUE;
                for (LinkEndpoint end : endpoints) {
                    double dx = (end.lon - x) * scale;
                    double dy = (end.lat - y) * 111_320.0;
                    double distSq = dx * dx + dy * dy;
                    if (distSq <= MAX_ENDPOINT_MATCH_DIST_SQ_M && distSq < bestDistSq) {
                        matched = end;
                        bestDistSq = distSq;
                    }
                }
                if (matched == null) continue;
                long distToLight = segRemainDisM - matched.metersToTurn;
                if (distToLight < -15L || distToLight > MAX_RANGE_METERS) continue;
                if (matched.metersToTurn < nearest) continue;
                ambiguous = (matched.metersToTurn == nearest);
                selectedLight = light;
                nearest = matched.metersToTurn;
            }
            if (!ambiguous && selectedLight != null) {
                selectedMetersToTurn = nearest;
            } else {
                selectedLight = null;
            }
        }
        if (endpoints != null && !endpoints.isEmpty()) {
            if (selectedLight != null) {
                return extractSignalFromLight(selectedLight, selectedMetersToTurn, maneuverType, nowElapsedMs);
            }
            return null;
        }
        // Fallback: scan commonInfos in order only when endpoints are absent
        long fallbackMetersToTurn = segRemainDisM > 120 ? segRemainDisM : 0L;
        for (String light : lights) {
            TrafficSignal sig = extractSignalFromLight(light, fallbackMetersToTurn, maneuverType, nowElapsedMs);
            if (sig != null) {
                return sig;
            }
        }
        return null;
    }

    private static TrafficSignal extractSignalFromLight(
            String lightJson,
            long metersToTurn,
            int maneuverType,
            long nowElapsedMs) {
        String statesRaw = AmapLinkProtocol.extractJsonValueRaw(lightJson, "statusInfos");
        if (statesRaw == null || !statesRaw.trim().startsWith("[")) {
            return null;
        }
        List<String> states = AmapLinkProtocol.splitTopLevelJsonObjects(statesRaw.trim(), 16);
        if (states.isEmpty()) return null;

        int expectedAction = metersToTurn > 0L ? 8 : mapManeuverToMainAction(maneuverType);
        TrafficSignal exactMatch = null;
        TrafficSignal fallbackMatch = null;
        for (String st : states) {
            int mainAction = AmapLinkProtocol.extractJsonInt(st, "mainAction", -1);
            int showType = AmapLinkProtocol.extractJsonInt(st, "showType", -1);
            if (showType != 2 && showType != 1 && showType > 0) continue;
            int status = AmapLinkProtocol.extractJsonInt(st, "status", -1);
            int color = mapStatusToColor(status);
            if (color == COLOR_NONE) continue;
            int sec = AmapLinkProtocol.extractJsonInt(st, "remainTime", -1);
            if (sec < 1 || sec > 300) continue;
            TrafficSignal candidate = new TrafficSignal(color, sec, nowElapsedMs, metersToTurn > 0L);
            if (expectedAction <= 0 || mainAction == expectedAction) {
                if (exactMatch != null) {
                    return null;
                }
                exactMatch = candidate;
            } else if (fallbackMatch == null) {
                fallbackMatch = candidate;
            }
        }
        if (exactMatch != null) {
            return exactMatch;
        }
        return (expectedAction <= 0 || states.size() == 1) ? fallbackMatch : null;
    }

    /**
     * Fallback parser for Amap navigation notification text containing traffic light countdowns,
     * e.g. {@code "前方红灯 28秒"} or {@code "直行绿灯剩余12秒"}.
     */
    public static TrafficSignal parseNotificationText(String text, long nowElapsedMs) {
        if (text == null || text.trim().isEmpty()) return null;
        Matcher m = NOTIF_SIGNAL_PATTERN.matcher(text);
        if (!m.find()) return null;
        boolean straight = m.group(1) != null && !m.group(1).isEmpty();
        String colorWord = m.group(2);
        int sec;
        try {
            sec = Integer.parseInt(m.group(3));
        } catch (NumberFormatException ignored) {
            return null;
        }
        if (sec < 1 || sec > 300) return null;
        int color = COLOR_NONE;
        if ("红灯".equals(colorWord)) color = COLOR_RED;
        else if ("绿灯".equals(colorWord)) color = COLOR_GREEN;
        else if ("黄灯".equals(colorWord)) color = COLOR_YELLOW;
        if (color == COLOR_NONE) return null;
        return new TrafficSignal(color, sec, nowElapsedMs, straight);
    }

    private static int mapStatusToColor(int status) {
        if (status == 2 || status == 3) return COLOR_RED;
        if (status == 4 || status == 5) return COLOR_GREEN;
        if (status == 8) return COLOR_YELLOW;
        return COLOR_NONE;
    }

    /** Maps iAP2/Amap maneuver type to Amap type=12 mainAction (1=left, 2=right, 8=straight). */
    private static int mapManeuverToMainAction(int maneuverType) {
        // Iap2RouteGuidanceHelper maneuverType: 1=left, 2=right, 0/3/4/5/8/9=straight/keep/enter
        if (maneuverType == 1 || maneuverType == 17 || maneuverType == 19) return 1;
        if (maneuverType == 2 || maneuverType == 18 || maneuverType == 20) return 2;
        return 8;
    }

    private static double extractDouble(String json, String key) {
        String raw = AmapLinkProtocol.extractJsonValueRaw(json, key);
        if (raw == null) return Double.NaN;
        try {
            double v = Double.parseDouble(raw.trim());
            return Double.isFinite(v) ? v : Double.NaN;
        } catch (NumberFormatException ignored) {
            return Double.NaN;
        }
    }

    private static double extractLastDoubleFromArray(String json, String key) {
        String raw = AmapLinkProtocol.extractJsonValueRaw(json, key);
        if (raw == null) return Double.NaN;
        String trimmed = raw.trim();
        if (!trimmed.startsWith("[") || !trimmed.endsWith("]")) return Double.NaN;
        String inner = trimmed.substring(1, trimmed.length() - 1).trim();
        if (inner.isEmpty()) return Double.NaN;
        int lastComma = inner.lastIndexOf(',');
        String tail = (lastComma >= 0 ? inner.substring(lastComma + 1) : inner).trim();
        try {
            double v = Double.parseDouble(tail);
            return Double.isFinite(v) ? v : Double.NaN;
        } catch (NumberFormatException ignored) {
            return Double.NaN;
        }
    }
}
