// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java headunit JSON capability profile catalog and live codec/display pre-assessment
 * (zero {@code android.*} or external JSON library dependencies).
 */
public final class HeadunitProfileRegistry {

    public static final class HeadunitProfile {
        public final String id;
        public final List<String> modelKeywords;
        public final List<String> manufacturerKeywords;
        public final boolean hevcPreferred;
        public final boolean supportsClusterAltScreen;
        public final boolean supportsDualManeuver;
        public final boolean supportsNavAudio101;
        public final int recommendedFps;

        public HeadunitProfile(
                String id,
                List<String> modelKeywords,
                List<String> manufacturerKeywords,
                boolean hevcPreferred,
                boolean supportsClusterAltScreen,
                boolean supportsDualManeuver,
                boolean supportsNavAudio101,
                int recommendedFps) {
            this.id = id != null ? id : "generic_carplay";
            this.modelKeywords = modelKeywords != null
                ? Collections.unmodifiableList(new ArrayList<>(modelKeywords))
                : Collections.emptyList();
            this.manufacturerKeywords = manufacturerKeywords != null
                ? Collections.unmodifiableList(new ArrayList<>(manufacturerKeywords))
                : Collections.emptyList();
            this.hevcPreferred = hevcPreferred;
            this.supportsClusterAltScreen = supportsClusterAltScreen;
            this.supportsDualManeuver = supportsDualManeuver;
            this.supportsNavAudio101 = supportsNavAudio101;
            this.recommendedFps = recommendedFps > 0 ? recommendedFps : 30;
        }
    }

    public static final class CapabilityAssessment {
        public final String profileId;
        public final String selectedCodec;
        public final int targetFps;
        public final boolean mediaAudio102Ready;
        public final boolean navAudio101Ready;
        public final boolean altScreenReady;
        public final boolean dualManeuverReady;

        public CapabilityAssessment(
                String profileId,
                String selectedCodec,
                int targetFps,
                boolean mediaAudio102Ready,
                boolean navAudio101Ready,
                boolean altScreenReady,
                boolean dualManeuverReady) {
            this.profileId = profileId;
            this.selectedCodec = selectedCodec;
            this.targetFps = targetFps;
            this.mediaAudio102Ready = mediaAudio102Ready;
            this.navAudio101Ready = navAudio101Ready;
            this.altScreenReady = altScreenReady;
            this.dualManeuverReady = dualManeuverReady;
        }

        public String summary() {
            return String.format(Locale.ROOT,
                "profile=%s codec=%s fps=%d media102=%s nav101=%s altScreen=%s dualManeuver=%s",
                profileId, selectedCodec, targetFps,
                mediaAudio102Ready, navAudio101Ready, altScreenReady, dualManeuverReady);
        }
    }

    private static final String BUILTIN_PROFILES_JSON =
        "[\n"
        + "  {\"id\":\"bmw_mgu\",\"models\":[\"MGU-48\",\"MGU22\",\"MGU\"],\"manufacturers\":[\"BMW\",\"Harman\"],\"hevcPreferred\":true,\"supportsClusterAltScreen\":true,\"supportsDualManeuver\":true,\"supportsNavAudio101\":true,\"recommendedFps\":60},\n"
        + "  {\"id\":\"bmw_nbt\",\"models\":[\"NBTEVO\",\"NBT\"],\"manufacturers\":[\"BMW\"],\"hevcPreferred\":false,\"supportsClusterAltScreen\":false,\"supportsDualManeuver\":false,\"supportsNavAudio101\":true,\"recommendedFps\":30},\n"
        + "  {\"id\":\"audi_mib\",\"models\":[\"MIB3\",\"MIB2\",\"MIB\"],\"manufacturers\":[\"Audi\",\"Aptiv\"],\"hevcPreferred\":true,\"supportsClusterAltScreen\":true,\"supportsDualManeuver\":true,\"supportsNavAudio101\":true,\"recommendedFps\":60},\n"
        + "  {\"id\":\"mercedes_mbux\",\"models\":[\"MBUX\",\"NTG7\",\"NTG6\"],\"manufacturers\":[\"Mercedes\",\"Daimler\"],\"hevcPreferred\":true,\"supportsClusterAltScreen\":true,\"supportsDualManeuver\":true,\"supportsNavAudio101\":true,\"recommendedFps\":60},\n"
        + "  {\"id\":\"vw_porsche_mib\",\"models\":[\"PCM\",\"Discover\",\"MIB3\"],\"manufacturers\":[\"Porsche\",\"Volkswagen\",\"VW\"],\"hevcPreferred\":true,\"supportsClusterAltScreen\":false,\"supportsDualManeuver\":true,\"supportsNavAudio101\":true,\"recommendedFps\":60},\n"
        + "  {\"id\":\"honda_connect\",\"models\":[\"Honda\",\"Civic\",\"Accord\"],\"manufacturers\":[\"Honda\"],\"hevcPreferred\":false,\"supportsClusterAltScreen\":false,\"supportsDualManeuver\":false,\"supportsNavAudio101\":false,\"recommendedFps\":30},\n"
        + "  {\"id\":\"toyota_entune\",\"models\":[\"Toyota\",\"Lexus\",\"Entune\",\"T-Connect\"],\"manufacturers\":[\"Toyota\",\"Lexus\",\"Denso\",\"Panasonic\"],\"hevcPreferred\":false,\"supportsClusterAltScreen\":false,\"supportsDualManeuver\":false,\"supportsNavAudio101\":false,\"recommendedFps\":30},\n"
        + "  {\"id\":\"generic_carplay\",\"models\":[],\"manufacturers\":[],\"hevcPreferred\":true,\"supportsClusterAltScreen\":false,\"supportsDualManeuver\":true,\"supportsNavAudio101\":false,\"recommendedFps\":60}\n"
        + "]";

    private static volatile List<HeadunitProfile> cachedProfiles;

    private HeadunitProfileRegistry() {}

    public static List<HeadunitProfile> loadBuiltInProfiles() {
        List<HeadunitProfile> cur = cachedProfiles;
        if (cur == null) {
            cur = Collections.unmodifiableList(parseProfilesJson(BUILTIN_PROFILES_JSON));
            cachedProfiles = cur;
        }
        return cur;
    }

    public static List<HeadunitProfile> parseProfilesJson(String json) {
        List<HeadunitProfile> out = new ArrayList<>();
        if (json == null || json.trim().isEmpty()) {
            return out;
        }
        int idx = 0;
        while (idx < json.length()) {
            int open = json.indexOf('{', idx);
            if (open < 0) break;
            int close = findMatchingBrace(json, open);
            if (close < 0) break;
            String obj = json.substring(open, close + 1);
            String id = extractString(obj, "id", "generic_carplay");
            List<String> models = extractStringArray(obj, "models");
            List<String> mfrs = extractStringArray(obj, "manufacturers");
            boolean hevc = extractBoolean(obj, "hevcPreferred", false);
            boolean alt = extractBoolean(obj, "supportsClusterAltScreen", false);
            boolean dual = extractBoolean(obj, "supportsDualManeuver", false);
            boolean nav101 = extractBoolean(obj, "supportsNavAudio101", false);
            int fps = extractInt(obj, "recommendedFps", 30);
            out.add(new HeadunitProfile(id, models, mfrs, hevc, alt, dual, nav101, fps));
            idx = close + 1;
        }
        return out;
    }

    public static HeadunitProfile match(String model, String manufacturer, String sourceVersion) {
        List<HeadunitProfile> profiles = loadBuiltInProfiles();
        String normModel = model != null ? model.trim().toLowerCase(Locale.ROOT) : "";
        String normMfr = manufacturer != null ? manufacturer.trim().toLowerCase(Locale.ROOT) : "";
        String normSrc = sourceVersion != null ? sourceVersion.trim().toLowerCase(Locale.ROOT) : "";

        HeadunitProfile generic = null;
        for (HeadunitProfile p : profiles) {
            if ("generic_carplay".equals(p.id)) {
                generic = p;
                continue;
            }
            for (String mk : p.modelKeywords) {
                String k = mk.toLowerCase(Locale.ROOT);
                if ((!normModel.isEmpty() && normModel.contains(k))
                        || (!normSrc.isEmpty() && normSrc.contains(k))) {
                    return p;
                }
            }
        }
        for (HeadunitProfile p : profiles) {
            if ("generic_carplay".equals(p.id)) continue;
            for (String mfrK : p.manufacturerKeywords) {
                String k = mfrK.toLowerCase(Locale.ROOT);
                if (!normMfr.isEmpty() && normMfr.contains(k)) {
                    return p;
                }
            }
        }
        return generic != null
            ? generic
            : new HeadunitProfile("generic_carplay", Collections.emptyList(), Collections.emptyList(),
                true, false, true, false, 60);
    }

    public static CapabilityAssessment assess(
            HeadunitProfile profile,
            boolean phoneHasHevc,
            boolean infoType102,
            boolean infoType101,
            boolean infoAltDisplay) {
        HeadunitProfile eff = profile != null
            ? profile
            : match(null, null, null);
        String codec = (eff.hevcPreferred && phoneHasHevc) ? "hevc" : "h264";
        boolean altReady = eff.supportsClusterAltScreen && infoAltDisplay;
        boolean navReady = eff.supportsNavAudio101 && infoType101;
        return new CapabilityAssessment(
            eff.id, codec, eff.recommendedFps, infoType102, navReady, altReady, eff.supportsDualManeuver);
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

    private static String extractString(String obj, String key, String fallback) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"([^\"]*)\"");
        Matcher m = p.matcher(obj);
        return m.find() ? m.group(1) : fallback;
    }

    private static boolean extractBoolean(String obj, String key, boolean fallback) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(true|false)");
        Matcher m = p.matcher(obj);
        return m.find() ? "true".equals(m.group(1)) : fallback;
    }

    private static int extractInt(String obj, String key, int fallback) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(\\d+)");
        Matcher m = p.matcher(obj);
        if (m.find()) {
            try { return Integer.parseInt(m.group(1)); } catch (NumberFormatException ignored) {}
        }
        return fallback;
    }

    private static List<String> extractStringArray(String obj, String key) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\\[([^\\]]*)\\]");
        Matcher m = p.matcher(obj);
        if (!m.find()) return Collections.emptyList();
        String inner = m.group(1).trim();
        if (inner.isEmpty()) return Collections.emptyList();
        List<String> list = new ArrayList<>();
        Matcher itemM = Pattern.compile("\"([^\"]+)\"").matcher(inner);
        while (itemM.find()) {
            list.add(itemM.group(1));
        }
        return list;
    }
}
