// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import static dev.carbridge.probe.domain.RtspMessage.ACTIVE_REMOTE;
import static dev.carbridge.probe.domain.RtspMessage.CLIENT_INSTANCE;
import static dev.carbridge.probe.domain.RtspMessage.DACP_ID;
import static dev.carbridge.probe.domain.RtspMessage.MAX_BODY_BYTES;
import static dev.carbridge.probe.domain.RtspMessage.MAX_HEADER_BYTES;
import static dev.carbridge.probe.domain.RtspMessage.QUALIFIER_PLIST;
import static dev.carbridge.probe.domain.RtspMessage.RTSP_VERSION;
import static dev.carbridge.probe.domain.RtspMessage.USER_AGENT;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Binary/XML plist payload builders split from {@link RtspMessage}
 * (screen/dual/standard/mirroring stream plists, session plists, mode-change plists).
 * Bodies are verbatim copies; output bytes are unchanged.
 */
final class AirplayPlistBuilders {
    /**
     * Pure screenStreams bplist (Zero session-root pollution).
     * Directly matches BMW MGU22 response schema: 'screenStreams count:1, main screen data port:6030'.
     */
    public static byte[] buildPureScreenStreamsBinaryPlist(long streamConnectionId, String displayUuid) {
        long connId = streamConnectionId != 0 ? streamConnectionId : 1L;
        Map<String, Object> root = new LinkedHashMap<>();
        Map<String, Object> stream110 = new LinkedHashMap<>();
        stream110.put("type", 110);
        stream110.put("streamConnectionID", connId);
        if (displayUuid != null && !displayUuid.trim().isEmpty()) {
            stream110.put("displayUUID", displayUuid.trim());
        }
        List<Map<String, String>> tsList = new ArrayList<>();
        String[] tsNames = new String[]{"SubSu", "BePxT", "AfPxT", "BefEn", "EmEnc"};
        for (String name : tsNames) {
            Map<String, String> m = new HashMap<>();
            m.put("name", name);
            tsList.add(m);
        }
        stream110.put("timestampInfo", tsList);

        List<Map<String, Object>> screenStreams = new ArrayList<>();
        screenStreams.add(stream110);
        root.put("screenStreams", screenStreams);
        return BinaryPlistWriter.write(root);
    }

    /**
     * Pure dualStreams bplist (Zero session-root pollution, dual keys 'streams' + 'screenStreams')
     * using canonical Apple {@code StreamDescriptionScreen} keys ({@code uuid}, {@code latencyMs}).
     */
    public static byte[] buildPureDualStreamsBinaryPlist(long streamConnectionId, String displayUuid) {
        long connId = streamConnectionId != 0 ? streamConnectionId : 1L;
        Map<String, Object> root = new LinkedHashMap<>();
        List<Map<String, Object>> streams = new ArrayList<>();
        streams.add(buildStream110Dict(connId, displayUuid, 50, true));
        root.put("streams", streams);
        root.put("screenStreams", streams);
        return BinaryPlistWriter.write(root);
    }

    public static byte[] buildMirroringCombinedBinaryPlist(String sessionUuid, String deviceId, int timingPort, long streamConnectionId) {
        return buildMirroringCombinedBinaryPlist(sessionUuid, deviceId, timingPort, streamConnectionId, "13997179-6b5c-4b0c-b182-4de0b4b3ff43", true);
    }

    public static byte[] buildMirroringCombinedBinaryPlist(String sessionUuid, String deviceId, int timingPort, long streamConnectionId, String displayUuid) {
        return buildMirroringCombinedBinaryPlist(sessionUuid, deviceId, timingPort, streamConnectionId, displayUuid, true);
    }

    public static byte[] buildMirroringCombinedBinaryPlist(String sessionUuid, String deviceId, int timingPort, long streamConnectionId, String displayUuid, boolean dualKeys) {
        String uuid = sessionUuid != null && !sessionUuid.trim().isEmpty() ? sessionUuid.trim() : RtspRunState.CANONICAL_SESSION_UUID;
        String devId = deviceId != null && !deviceId.trim().isEmpty() ? deviceId.trim() : RtspRunState.DEFAULT_CONTROLLER_DEVICE_ID;
        int tPort = timingPort > 0 ? timingPort : 50003;
        long connId = streamConnectionId != 0 ? streamConnectionId : 1L;

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("timingProtocol", "NTP");
        root.put("sessionUUID", uuid);
        root.put("osName", "iPhone OS");
        root.put("osBuildVersion", "16A404");
        root.put("sourceVersion", "371.4.7");
        root.put("timingPort", tPort);
        root.put("isScreenMirroringSession", Boolean.TRUE);
        root.put("osVersion", "12.0.1");
        root.put("deviceID", devId);
        root.put("model", "iPhone9,1");
        root.put("name", "iPhone");
        root.put("macAddress", devId);

        Map<String, Object> stream110 = new LinkedHashMap<>();
        stream110.put("type", 110);
        stream110.put("streamConnectionID", connId);
        if (displayUuid != null && !displayUuid.trim().isEmpty()) {
            stream110.put("displayUUID", displayUuid.trim());
        }

        List<Map<String, String>> tsList = new ArrayList<>();
        String[] tsNames = new String[]{"SubSu", "BePxT", "AfPxT", "BefEn", "EmEnc"};
        for (String name : tsNames) {
            Map<String, String> m = new HashMap<>();
            m.put("name", name);
            tsList.add(m);
        }
        stream110.put("timestampInfo", tsList);

        List<Map<String, Object>> streams = new ArrayList<>();
        streams.add(stream110);
        root.put("streams", streams);
        if (dualKeys) {
            root.put("screenStreams", streams); // 兼容模式：附带 screenStreams 辅助键
        }

        return BinaryPlistWriter.write(root);
    }

    /**
     * Screen-only mirroring bplist with timing fields (timingPort + timingProtocol: NTP + sessionUUID).
     * Strictly omits 'streams' root array to comply with Track 1 syntax (prevents 400 Bad Request),
     * while providing timingPort so the car's AirTunes timing engine initiates NTP synchronization.
     */
    public static byte[] buildMirroringScreenBinaryPlist(String sessionUuid, String deviceId, int timingPort, long streamConnectionId, String displayUuid) {
        String uuid = sessionUuid != null && !sessionUuid.trim().isEmpty() ? sessionUuid.trim() : RtspRunState.CANONICAL_SESSION_UUID;
        String devId = deviceId != null && !deviceId.trim().isEmpty() ? deviceId.trim() : RtspRunState.DEFAULT_CONTROLLER_DEVICE_ID;
        int tPort = timingPort > 0 ? timingPort : 50003;
        long connId = streamConnectionId != 0 ? streamConnectionId : 1L;

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("timingProtocol", "NTP");
        root.put("sessionUUID", uuid);
        root.put("osName", "iPhone OS");
        root.put("osBuildVersion", "16A404");
        root.put("sourceVersion", "371.4.7");
        root.put("timingPort", tPort);
        root.put("isScreenMirroringSession", Boolean.TRUE);
        root.put("osVersion", "12.0.1");
        root.put("deviceID", devId);
        root.put("model", "iPhone9,1");
        root.put("name", "iPhone");
        root.put("macAddress", devId);

        Map<String, Object> stream110 = new LinkedHashMap<>();
        stream110.put("type", 110);
        stream110.put("streamConnectionID", connId);
        if (displayUuid != null && !displayUuid.trim().isEmpty()) {
            stream110.put("displayUUID", displayUuid.trim());
        }

        List<Map<String, String>> tsList = new ArrayList<>();
        String[] tsNames = new String[]{"SubSu", "BePxT", "AfPxT", "BefEn", "EmEnc"};
        for (String name : tsNames) {
            Map<String, String> m = new HashMap<>();
            m.put("name", name);
            tsList.add(m);
        }
        stream110.put("timestampInfo", tsList);

        List<Map<String, Object>> screenStreams = new ArrayList<>();
        screenStreams.add(stream110);
        root.put("screenStreams", screenStreams);

        return BinaryPlistWriter.write(root);
    }

    private static Map<String, Object> buildSessionBaseMap(String sessionUuid, String deviceId, int timingPort) {
        return buildSessionBaseMap(sessionUuid, deviceId, timingPort, "16A404", "371.4.7", "12.0.1", "iPhone9,1");
    }

    private static Map<String, Object> buildSessionBaseMap(
            String sessionUuid, String deviceId, int timingPort,
            String osBuildVersion, String sourceVersion, String osVersion, String model) {
        String uuid = sessionUuid != null && !sessionUuid.trim().isEmpty() ? sessionUuid.trim() : RtspRunState.CANONICAL_SESSION_UUID;
        String devId = deviceId != null && !deviceId.trim().isEmpty() ? deviceId.trim() : RtspRunState.DEFAULT_CONTROLLER_DEVICE_ID;
        int tPort = timingPort > 0 ? timingPort : 50003;

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("timingProtocol", "NTP");
        root.put("sessionUUID", uuid);
        root.put("osName", "iPhone OS");
        root.put("osBuildVersion", osBuildVersion);
        root.put("sourceVersion", sourceVersion);
        root.put("timingPort", tPort);
        root.put("osVersion", osVersion);
        root.put("deviceID", devId);
        root.put("model", model);
        root.put("name", "iPhone");
        root.put("macAddress", devId);
        return root;
    }

    public static byte[] buildMirroringSessionBinaryPlist(String sessionUuid, String deviceId, int timingPort) {
        Map<String, Object> root = buildSessionBaseMap(sessionUuid, deviceId, timingPort);
        root.put("isScreenMirroringSession", Boolean.TRUE);
        return BinaryPlistWriter.write(root);
    }

    /**
     * Builds a CarPlay session SETUP binary plist without {@code isScreenMirroringSession},
     * declaring {@code keepAliveLowPower} and {@code keepAliveSendStatsAsBody} per AirPlay 2 CarPlay specs.
     */
    public static byte[] buildCarPlaySessionBinaryPlist(String sessionUuid, String deviceId, int timingPort) {
        return buildCarPlaySessionBinaryPlist(sessionUuid, deviceId, timingPort, null);
    }

    /**
     * Builds a CarPlay session SETUP binary plist with optional {@code features} list (e.g. {@code ["hevc"]}).
     */
    public static byte[] buildCarPlaySessionBinaryPlist(
            String sessionUuid, String deviceId, int timingPort, List<String> features) {
        Map<String, Object> root = buildSessionBaseMap(sessionUuid, deviceId, timingPort);
        root.put("keepAliveLowPower", Boolean.TRUE);
        root.put("keepAliveSendStatsAsBody", Boolean.TRUE);
        if (features != null && !features.isEmpty()) {
            root.put("features", new ArrayList<>(features));
        }
        return BinaryPlistWriter.write(root);
    }

    /**
     * Builds an iOS 15.5 / AirPlay 566.25.21 CarPlay session SETUP plist, declaring
     * requested controller {@code features} (e.g. viewAreas, uiContext, focusTransfer, altScreen).
     */
    public static byte[] buildCarPlaySessionModernBinaryPlist(
            String sessionUuid, String deviceId, int timingPort, List<String> enabledFeatures) {
        Map<String, Object> root = buildSessionBaseMap(
            sessionUuid, deviceId, timingPort, "19F77", "566.25.21", "15.5", "iPhone13,2");
        root.put("keepAliveLowPower", Boolean.TRUE);
        root.put("keepAliveSendStatsAsBody", Boolean.TRUE);
        if (enabledFeatures != null && !enabledFeatures.isEmpty()) {
            root.put("features", new ArrayList<>(enabledFeatures));
            for (String feat : enabledFeatures) {
                if ("altScreen".equalsIgnoreCase(feat)) {
                    root.put("altScreenURLs", defaultBmwInstrumentClusterUrls());
                    break;
                }
            }
        }
        return BinaryPlistWriter.write(root);
    }

    /** Returns the canonical BMW instrument cluster URLs (root path required when HUD is absent/inactive). */
    public static List<String> defaultBmwInstrumentClusterUrls() {
        return new ArrayList<>(java.util.Arrays.asList(
            "maps:/car/instrumentcluster",
            "maps:/car/instrumentcluster/map"));
    }

    /**
     * Builds the post-SETUP {@code GET /info} binary plist body carrying {@code qualifier: ["txtAirPlay"]}
     * and, when negotiated on an authenticated session, {@code altScreenURLs} and {@code uiContextURLs}
     * so receivers such as BMW MGU22 store the supported instrument cluster and UI context URLs.
     */
    public static byte[] buildPostSetupInfoQualifierPlist(boolean advertiseAltScreenUrls) {
        return buildPostSetupInfoQualifierPlist(advertiseAltScreenUrls, false);
    }

    public static byte[] buildPostSetupInfoQualifierPlist(
            boolean advertiseAltScreenUrls, boolean advertiseUiContextUrls) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("qualifier", Collections.singletonList("txtAirPlay"));
        if (advertiseAltScreenUrls) {
            root.put("altScreenURLs", defaultBmwInstrumentClusterUrls());
        }
        if (advertiseUiContextUrls) {
            root.put("uiContextURLs", new ArrayList<>(java.util.Arrays.asList(
                "maps:", "mobilephone:", "nowplaying:")));
        }
        return BinaryPlistWriter.write(root);
    }

    private static Map<String, Object> buildStream110Dict(
            long streamConnectionId, String displayUuid, Integer latencyMs, boolean includeTimestampInfo) {
        return buildStream110Dict(streamConnectionId, displayUuid, latencyMs, includeTimestampInfo, true);
    }

    private static Map<String, Object> buildStream110Dict(
            long streamConnectionId, String displayUuid, Integer latencyMs,
            boolean includeTimestampInfo, boolean includeDisplayUuidAlias) {
        long connId = streamConnectionId != 0 ? streamConnectionId : 1L;
        Map<String, Object> stream110 = new LinkedHashMap<>();
        stream110.put("type", 110);
        stream110.put("streamConnectionID", connId);
        if (displayUuid != null && !displayUuid.trim().isEmpty()) {
            if (includeDisplayUuidAlias) {
                stream110.put("displayUUID", displayUuid.trim());
            }
            stream110.put("uuid", displayUuid.trim());
        }
        if (latencyMs != null && latencyMs > 0) {
            stream110.put("latencyMs", latencyMs);
        }
        if (includeTimestampInfo) {
            List<Map<String, String>> tsList = new ArrayList<>();
            String[] tsNames = new String[]{"SubSu", "BePxT", "AfPxT", "BefEn", "EmEnc"};
            for (String name : tsNames) {
                Map<String, String> m = new HashMap<>();
                m.put("name", name);
                tsList.add(m);
            }
            stream110.put("timestampInfo", tsList);
        }
        return stream110;
    }

    /**
     * Builds a CarPlay screen stream SETUP payload using the standard {@code streams} root array
     * with {@code type=110}, {@code latencyMs=50}, single {@code uuid}, and {@code timestampInfo}.
     */
    public static byte[] buildCarPlayScreenStreamBinaryPlist(long streamConnectionId, String displayUuid) {
        Map<String, Object> root = new LinkedHashMap<>();
        List<Map<String, Object>> streams = new ArrayList<>();
        streams.add(buildStream110Dict(streamConnectionId != 0 ? streamConnectionId : 1L, displayUuid, 50, true, false));
        root.put("streams", streams);
        return BinaryPlistWriter.write(root);
    }

    public static byte[] buildStandardStreamsBinaryPlist(long streamConnectionId, String displayUuid) {
        return buildStandardStreamsBinaryPlist(streamConnectionId, displayUuid, false);
    }

    public static byte[] buildStandardStreamsBinaryPlist(long streamConnectionId, String displayUuid, boolean includeTimestampInfo) {
        long connId = streamConnectionId != 0 ? streamConnectionId : 4882189185445544350L;
        Map<String, Object> root = new LinkedHashMap<>();
        Map<String, Object> stream110 = buildStream110Dict(connId, displayUuid, null, includeTimestampInfo);
        if (displayUuid != null && !displayUuid.trim().isEmpty()) {
            stream110.put("displayUUID", displayUuid.trim());
        }
        List<Map<String, Object>> streams = new ArrayList<>();
        streams.add(stream110);
        root.put("streams", streams);
        return BinaryPlistWriter.write(root);
    }

    public static byte[] buildSessionStreamsBinaryPlist(String sessionUuid, long streamConnectionId, String displayUuid) {
        long connId = streamConnectionId != 0 ? streamConnectionId : 4882189185445544350L;
        String uuid = sessionUuid != null && !sessionUuid.trim().isEmpty() ? sessionUuid.trim() : RtspRunState.CANONICAL_SESSION_UUID;
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("sessionUUID", uuid);
        Map<String, Object> stream110 = new LinkedHashMap<>();
        stream110.put("type", 110);
        stream110.put("streamConnectionID", connId);
        if (displayUuid != null && !displayUuid.trim().isEmpty()) {
            stream110.put("displayUUID", displayUuid.trim());
        }
        List<Map<String, Object>> streams = new ArrayList<>();
        streams.add(stream110);
        root.put("streams", streams);
        return BinaryPlistWriter.write(root);
    }

    public static byte[] buildMirroringStreamsBinaryPlist(long streamConnectionId) {
        return buildMirroringStreamsBinaryPlist(RtspRunState.CANONICAL_SESSION_UUID, streamConnectionId, "13997179-6b5c-4b0c-b182-4de0b4b3ff43");
    }

    public static byte[] buildMirroringStreamsBinaryPlist(String sessionUuid, long streamConnectionId) {
        return buildMirroringStreamsBinaryPlist(sessionUuid, streamConnectionId, "13997179-6b5c-4b0c-b182-4de0b4b3ff43");
    }

    public static byte[] buildMirroringStreamsBinaryPlist(String sessionUuid, long streamConnectionId, String displayUuid) {
        long connId = streamConnectionId != 0 ? streamConnectionId : 4882189185445544350L;
        String uuid = sessionUuid != null && !sessionUuid.trim().isEmpty() ? sessionUuid.trim() : RtspRunState.CANONICAL_SESSION_UUID;

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("sessionUUID", uuid);

        Map<String, Object> stream110 = new LinkedHashMap<>();
        stream110.put("type", 110);
        stream110.put("streamConnectionID", connId);
        if (displayUuid != null && !displayUuid.trim().isEmpty()) {
            stream110.put("displayUUID", displayUuid.trim());
        }

        List<Map<String, String>> tsList = new ArrayList<>();
        String[] tsNames = new String[]{"SubSu", "BePxT", "AfPxT", "BefEn", "EmEnc"};
        for (String name : tsNames) {
            Map<String, String> m = new HashMap<>();
            m.put("name", name);
            tsList.add(m);
        }
        stream110.put("timestampInfo", tsList);

        List<Map<String, Object>> streams = new ArrayList<>();
        streams.add(stream110);
        root.put("streams", streams);
        root.put("screenStreams", streams); // 宝马 MGU22 原厂商业盒子抓包实测记录：车机视频流响应键为 screenStreams

        return BinaryPlistWriter.write(root);
    }

    /**
     * 构建具备完整会话上下文与 screenStreams/streams 双键的视频流二进制 Plist。
     * 对标宝马 MGU22 实车第 32 轮实测：纯流描述缺少 isScreenMirroringSession/timingProtocol 等会话根字段时车机返回 400 Bad Request。
     * 此构建体既保留合法会话声明，又注入完整的 stream 110 屏幕流描述符。
     */
    public static byte[] buildMirroringStreamsBinaryPlist(String sessionUuid, String deviceId, int timingPort, long streamConnectionId, String displayUuid) {
        String uuid = sessionUuid != null && !sessionUuid.trim().isEmpty() ? sessionUuid.trim() : RtspRunState.CANONICAL_SESSION_UUID;
        String devId = deviceId != null && !deviceId.trim().isEmpty() ? deviceId.trim() : RtspRunState.DEFAULT_CONTROLLER_DEVICE_ID;
        int tPort = timingPort > 0 ? timingPort : 50003;
        long connId = streamConnectionId != 0 ? streamConnectionId : 4882189185445544350L;

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("timingProtocol", "NTP");
        root.put("sessionUUID", uuid);
        root.put("osName", "iPhone OS");
        root.put("osBuildVersion", "16A404");
        root.put("sourceVersion", "371.4.7");
        root.put("timingPort", tPort);
        root.put("isScreenMirroringSession", Boolean.TRUE);
        root.put("osVersion", "12.0.1");
        root.put("deviceID", devId);
        root.put("model", "iPhone9,1");
        root.put("name", "iPhone");
        root.put("macAddress", devId);

        Map<String, Object> stream110 = new LinkedHashMap<>();
        stream110.put("type", 110);
        stream110.put("streamConnectionID", connId);
        if (displayUuid != null && !displayUuid.trim().isEmpty()) {
            stream110.put("displayUUID", displayUuid.trim());
        }

        List<Map<String, String>> tsList = new ArrayList<>();
        String[] tsNames = new String[]{"SubSu", "BePxT", "AfPxT", "BefEn", "EmEnc"};
        for (String name : tsNames) {
            Map<String, String> m = new HashMap<>();
            m.put("name", name);
            tsList.add(m);
        }
        stream110.put("timestampInfo", tsList);

        List<Map<String, Object>> streams = new ArrayList<>();
        streams.add(stream110);
        root.put("streams", streams);
        root.put("screenStreams", streams); // 宝马 MGU22 原厂商业盒子抓包实测记录：车机视频流响应键为 screenStreams

        return BinaryPlistWriter.write(root);
    }

    public static byte[] buildMirroringCombinedPlist(String sessionUuid, String deviceId, int timingPort, long streamConnectionId) {
        String uuid = sessionUuid != null && !sessionUuid.trim().isEmpty() ? sessionUuid.trim() : RtspRunState.CANONICAL_SESSION_UUID;
        String devId = deviceId != null && !deviceId.trim().isEmpty() ? deviceId.trim() : RtspRunState.DEFAULT_CONTROLLER_DEVICE_ID;
        int tPort = timingPort > 0 ? timingPort : 50003;
        long connId = streamConnectionId != 0 ? streamConnectionId : 4882189185445544350L;
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n"
            + "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\r\n"
            + "<plist version=\"1.0\">\r\n"
            + "<dict>\r\n"
            + "\t<key>timingProtocol</key>\r\n\t<string>NTP</string>\r\n"
            + "\t<key>sessionUUID</key>\r\n\t<string>" + uuid + "</string>\r\n"
            + "\t<key>osName</key>\r\n\t<string>iPhone OS</string>\r\n"
            + "\t<key>osBuildVersion</key>\r\n\t<string>16A404</string>\r\n"
            + "\t<key>sourceVersion</key>\r\n\t<string>371.4.7</string>\r\n"
            + "\t<key>timingPort</key>\r\n\t<integer>" + tPort + "</integer>\r\n"
            + "\t<key>isScreenMirroringSession</key>\r\n\t<true/>\r\n"
            + "\t<key>osVersion</key>\r\n\t<string>12.0.1</string>\r\n"
            + "\t<key>deviceID</key>\r\n\t<string>" + devId + "</string>\r\n"
            + "\t<key>model</key>\r\n\t<string>iPhone9,1</string>\r\n"
            + "\t<key>name</key>\r\n\t<string>iPhone</string>\r\n"
            + "\t<key>streams</key>\r\n"
            + "\t<array>\r\n"
            + "\t\t<dict>\r\n"
            + "\t\t\t<key>type</key>\r\n\t\t\t<integer>110</integer>\r\n"
            + "\t\t\t<key>streamConnectionID</key>\r\n\t\t\t<integer>" + connId + "</integer>\r\n"
            + "\t\t</dict>\r\n"
            + "\t</array>\r\n"
            + "</dict>\r\n"
            + "</plist>\r\n";
        return xml.getBytes(StandardCharsets.UTF_8);
    }

    public static byte[] buildMirroringSessionPlist(String sessionUuid, String deviceId) {
        String uuid = sessionUuid != null && !sessionUuid.trim().isEmpty() ? sessionUuid : RtspRunState.CANONICAL_SESSION_UUID;
        String devId = deviceId != null && !deviceId.trim().isEmpty() ? deviceId : "DC:0C:5C:B7:D6:DA";
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n"
            + "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\r\n"
            + "<plist version=\"1.0\">\r\n"
            + "<dict>\r\n"
            + "\t<key>timingProtocol</key>\r\n\t<string>NTP</string>\r\n"
            + "\t<key>sessionUUID</key>\r\n\t<string>" + uuid + "</string>\r\n"
            + "\t<key>osName</key>\r\n\t<string>iPhone OS</string>\r\n"
            + "\t<key>osBuildVersion</key>\r\n\t<string>16A404</string>\r\n"
            + "\t<key>sourceVersion</key>\r\n\t<string>371.4.7</string>\r\n"
            + "\t<key>timingPort</key>\r\n\t<integer>50003</integer>\r\n"
            + "\t<key>isScreenMirroringSession</key>\r\n\t<true/>\r\n"
            + "\t<key>osVersion</key>\r\n\t<string>12.0.1</string>\r\n"
            + "\t<key>deviceID</key>\r\n\t<string>" + devId + "</string>\r\n"
            + "\t<key>model</key>\r\n\t<string>iPhone9,1</string>\r\n"
            + "\t<key>name</key>\r\n\t<string>iPhone</string>\r\n"
            + "</dict>\r\n"
            + "</plist>\r\n";
        return xml.getBytes(StandardCharsets.UTF_8);
    }

    public static byte[] buildMirroringStreamsPlist(long streamConnectionId) {
        return buildMirroringStreamsPlist(RtspRunState.CANONICAL_SESSION_UUID, streamConnectionId);
    }

    public static byte[] buildMirroringStreamsPlist(String sessionUuid, long streamConnectionId) {
        long connId = streamConnectionId != 0 ? streamConnectionId : 4964383553955644435L;
        String uuid = sessionUuid != null && !sessionUuid.trim().isEmpty() ? sessionUuid.trim() : RtspRunState.CANONICAL_SESSION_UUID;
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n"
            + "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\r\n"
            + "<plist version=\"1.0\">\r\n"
            + "<dict>\r\n"
            + "\t<key>sessionUUID</key>\r\n\t<string>" + uuid + "</string>\r\n"
            + "\t<key>streams</key>\r\n"
            + "\t<array>\r\n"
            + "\t\t<dict>\r\n"
            + "\t\t\t<key>type</key>\r\n\t\t\t<integer>110</integer>\r\n"
            + "\t\t\t<key>streamConnectionID</key>\r\n\t\t\t<integer>" + connId + "</integer>\r\n"
            + "\t\t</dict>\r\n"
            + "\t</array>\r\n"
            + "</dict>\r\n"
            + "</plist>\r\n";
        return xml.getBytes(StandardCharsets.UTF_8);
    }

    public static byte[] buildModesChangedPlist(boolean takeScreen, boolean takeAudio) {
        return buildModesChangedPlist(takeScreen, takeAudio, false);
    }

    public static byte[] buildModesChangedPlist(boolean takeScreen, boolean takeAudio, boolean phoneCallActive) {
        return buildModesChangedPlist(takeScreen, takeAudio, phoneCallActive, false);
    }

    public static byte[] buildModesChangedPlist(
            boolean takeScreen, boolean takeAudio, boolean phoneCallActive, boolean turnByTurnActive) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("type", "modesChanged");

        Map<String, Object> params = new LinkedHashMap<>();

        List<Map<String, Object>> resources = new ArrayList<>();
        Map<String, Object> screenRes = new LinkedHashMap<>();
        screenRes.put("resourceID", 1L);
        screenRes.put("entity", takeScreen ? 1L : 2L);
        screenRes.put("permanentEntity", takeScreen ? 1L : 2L);
        resources.add(screenRes);

        Map<String, Object> audioRes = new LinkedHashMap<>();
        audioRes.put("resourceID", 2L);
        audioRes.put("entity", takeAudio ? 1L : 2L);
        audioRes.put("permanentEntity", takeAudio ? 1L : 2L);
        resources.add(audioRes);
        params.put("resources", resources);

        List<Map<String, Object>> appStates = new ArrayList<>();
        Map<String, Object> phoneCall = new LinkedHashMap<>();
        phoneCall.put("appStateID", 2L);
        phoneCall.put("entity", phoneCallActive ? 1L : 0L);
        appStates.add(phoneCall);

        Map<String, Object> turnByTurn = new LinkedHashMap<>();
        turnByTurn.put("appStateID", 3L);
        turnByTurn.put("entity", turnByTurnActive ? 1L : 0L);
        appStates.add(turnByTurn);

        Map<String, Object> speech = new LinkedHashMap<>();
        speech.put("appStateID", 1L);
        speech.put("entity", 0L);
        speech.put("speechMode", -1L);
        appStates.add(speech);
        params.put("appStates", appStates);

        root.put("params", params);
        return BinaryPlistWriter.write(root);
    }

    /** Builds a scoped {@code modesChanged} notification toggling only {@code turnByTurn (appStateID=3)}. */
    public static byte[] buildTurnByTurnModesChangedPlist(boolean turnByTurnActive) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("type", "modesChanged");
        Map<String, Object> params = new LinkedHashMap<>();
        Map<String, Object> turnByTurn = new LinkedHashMap<>();
        turnByTurn.put("appStateID", 3L);
        turnByTurn.put("entity", turnByTurnActive ? 1L : 0L);
        params.put("appStates", Collections.singletonList(turnByTurn));
        root.put("params", params);
        return BinaryPlistWriter.write(root);
    }

    /**
     * Builds an opt-in {@code changeModes} command requesting main screen ownership
     * ({@code resourceID=1, transferType=1 Take, transferPriority=500, takeConstraint=2 UserInitiated})
     * so head units staying on native OEM UI after RECORD can jump into CarPlay without sending
     * bare {@code requestUI} (which asks for OEM UI on BMW MGU).
     */
    public static byte[] buildChangeModesTakeScreenPlist() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("type", "changeModes");
        Map<String, Object> params = new LinkedHashMap<>();
        Map<String, Object> screenRes = new LinkedHashMap<>();
        screenRes.put("resourceID", 1L);
        screenRes.put("transferType", 1L);
        screenRes.put("transferPriority", 500L);
        screenRes.put("takeConstraint", 2L);
        params.put("resources", Collections.singletonList(screenRes));
        root.put("params", params);
        return BinaryPlistWriter.write(root);
    }

    public static byte[] buildChangeModesResponsePlist(boolean acceptScreen, boolean acceptAudio) {
        return buildChangeModesResponsePlist(
            acceptScreen ? 1L : 2L, acceptScreen ? 1L : 2L,
            acceptAudio ? 1L : 2L, acceptAudio ? 1L : 2L);
    }

    public static byte[] buildChangeModesResponsePlist(long screenEntity, long screenPermEntity, long audioEntity, long audioPermEntity) {
        return buildChangeModesResponsePlist(
            screenEntity, screenPermEntity, audioEntity, audioPermEntity, false, false);
    }

    public static byte[] buildChangeModesResponsePlist(
            long screenEntity,
            long screenPermEntity,
            long audioEntity,
            long audioPermEntity,
            boolean phoneCallActive,
            boolean turnByTurnActive) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("status", 0L);

        Map<String, Object> params = new LinkedHashMap<>();
        List<Map<String, Object>> resources = new ArrayList<>();
        Map<String, Object> screenRes = new LinkedHashMap<>();
        screenRes.put("resourceID", 1L);
        screenRes.put("entity", screenEntity);
        screenRes.put("permanentEntity", screenPermEntity);
        resources.add(screenRes);

        Map<String, Object> audioRes = new LinkedHashMap<>();
        audioRes.put("resourceID", 2L);
        audioRes.put("entity", audioEntity);
        audioRes.put("permanentEntity", audioPermEntity);
        resources.add(audioRes);
        params.put("resources", resources);

        List<Map<String, Object>> appStates = new ArrayList<>();
        Map<String, Object> phoneCall = new LinkedHashMap<>();
        phoneCall.put("appStateID", 2L);
        phoneCall.put("entity", phoneCallActive ? 1L : 0L);
        appStates.add(phoneCall);

        Map<String, Object> turnByTurn = new LinkedHashMap<>();
        turnByTurn.put("appStateID", 3L);
        turnByTurn.put("entity", turnByTurnActive ? 1L : 0L);
        appStates.add(turnByTurn);

        Map<String, Object> speech = new LinkedHashMap<>();
        speech.put("appStateID", 1L);
        speech.put("entity", 0L);
        speech.put("speechMode", -1L);
        appStates.add(speech);
        params.put("appStates", appStates);

        root.put("params", params);
        return BinaryPlistWriter.write(root);
    }

    public static byte[] buildChangeUIContextPlist(String url) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("type", "changeUIContext");
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("url", (url != null && !url.trim().isEmpty()) ? url.trim() : "mobilephone:");
        root.put("params", params);
        return BinaryPlistWriter.write(root);
    }

    /** Builds a stream-scoped TEARDOWN binary plist ({@code {"streams": [{"type": streamType}]}}). */
    public static byte[] buildStreamTeardownBinaryPlist(int streamType) {
        Map<String, Object> root = new LinkedHashMap<>();
        Map<String, Object> stream = new LinkedHashMap<>();
        stream.put("type", streamType);
        root.put("streams", Collections.singletonList(stream));
        return BinaryPlistWriter.write(root);
    }

    /** Builds a stream-scoped TEARDOWN binary plist for {@code MainHighAudio (type=102)}. */
    /** Builds a stream-scoped TEARDOWN binary plist for {@code MainHighAudio (type=102)}. */
    public static byte[] buildMainAudioTeardownPlist(long streamConnectionId) {
        return buildMainAudioTeardownPlist(CarPlayAudioStreamer.STREAM_TYPE_MAIN_HIGH_AUDIO, streamConnectionId);
    }

    /** Builds a stream-scoped TEARDOWN binary plist for the active main audio stream ({@code type=102} or {@code type=100}). */
    public static byte[] buildMainAudioTeardownPlist(int streamType, long streamConnectionId) {
        Map<String, Object> stream = new LinkedHashMap<>();
        stream.put("type", streamType > 0 ? streamType : CarPlayAudioStreamer.STREAM_TYPE_MAIN_HIGH_AUDIO);
        if (streamConnectionId > 0L) {
            stream.put("streamConnectionID", streamConnectionId);
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("streams", Collections.singletonList(stream));
        return BinaryPlistWriter.write(root);
    }

    /** Builds a {@code disableBluetooth} POST /command binary plist targeting the accessory's BT MAC. */
    public static byte[] buildDisableBluetoothPlist(String accessoryDeviceId) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("type", "disableBluetooth");
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("deviceID", accessoryDeviceId != null ? accessoryDeviceId.trim() : "");
        root.put("params", params);
        return BinaryPlistWriter.write(root);
    }

    /** Builds an AirPlay Data Stream SETUP binary plist for tunneled WLAN iAP2 ({@code type=130}). */
    public static byte[] buildIap2DataStreamSetupBinaryPlist(long seed, String streamUuid) {
        Map<String, Object> root = new LinkedHashMap<>();
        Map<String, Object> stream = new LinkedHashMap<>();
        stream.put("type", Integer.valueOf(130));
        stream.put("seed", Long.valueOf(seed > 0L ? seed : 130L));
        String uuid = (streamUuid != null && !streamUuid.trim().isEmpty())
            ? streamUuid.trim()
            : RtspRunState.CANONICAL_SESSION_UUID;
        stream.put("uuid", uuid);
        root.put("streams", Collections.singletonList(stream));
        return BinaryPlistWriter.write(root);
    }

    /** Builds a CarPlay {@code POST /command} {@code type=iAPSendMessage} binary plist carrying iAP2 bytes. */
    public static byte[] buildIapSendMessagePlist(byte[] data) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("type", "iAPSendMessage");
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("data", data != null ? data : new byte[0]);
        root.put("params", params);
        return BinaryPlistWriter.write(root);
    }

    /** Builds a CarPlay {@code POST /command} {@code type=hidSetInputMode} binary plist arming an accessory HID UUID. */
    public static byte[] buildHidSetInputModePlist(String uuid, long hidInputMode) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("type", "hidSetInputMode");
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("uuid", uuid != null ? uuid.trim() : "");
        params.put("hidInputMode", Long.valueOf(hidInputMode));
        root.put("params", params);
        return BinaryPlistWriter.write(root);
    }

    /**
     * Builds a secondary cluster-map {@code altScreen} SETUP payload ({@code type=111}) targeting
     * the secondary display UUID parsed from {@code /info}, matching HyperCar's minimal 3-key wire
     * format ({@code type}, {@code streamConnectionID}, {@code uuid}) without {@code latencyMs}.
     */
    public static byte[] buildCarPlayAltScreenStreamBinaryPlist(long streamConnectionId, String altDisplayUuid) {
        long connId = streamConnectionId != 0L ? streamConnectionId : 201L;
        Map<String, Object> root = new LinkedHashMap<>();
        Map<String, Object> stream111 = new LinkedHashMap<>();
        stream111.put("type", 111);
        stream111.put("streamConnectionID", connId);
        if (altDisplayUuid != null && !altDisplayUuid.trim().isEmpty()) {
            stream111.put("uuid", altDisplayUuid.trim());
        }
        root.put("streams", Collections.singletonList(stream111));
        return BinaryPlistWriter.write(root);
    }

    /**
     * Builds a CarPlay {@code POST /command} {@code type=suggestUI} payload using bare CarPlay URIs
     * (e.g. {@code maps:/car/instrumentcluster/map}) without appending screen UUID fragments.
     */
    public static byte[] buildSuggestUiCommandBinaryPlist(String url) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("type", "suggestUI");
        Map<String, Object> params = new LinkedHashMap<>();
        String cleanUrl = (url != null && !url.trim().isEmpty())
            ? url.trim()
            : "maps:/car/instrumentcluster/map";
        params.put("url", cleanUrl);
        root.put("params", params);
        return BinaryPlistWriter.write(root);
    }

    /**
     * Builds a CarPlay {@code POST /command} {@code type=suggestUI} payload carrying the
     * receiver-preferred {@code params.urls} array (matching MGU22/hypercar behavior).
     */
    public static byte[] buildSuggestUiUrlsCommandBinaryPlist(java.util.List<String> urls) {
        java.util.List<String> cleanUrls = new java.util.ArrayList<>();
        if (urls != null) {
            for (String u : urls) {
                if (u != null && !u.trim().isEmpty()) {
                    cleanUrls.add(u.trim());
                }
            }
        }
        if (cleanUrls.isEmpty()) {
            cleanUrls.add("maps:/car/instrumentcluster");
            cleanUrls.add("maps:/car/instrumentcluster/map");
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("type", "suggestUI");
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("urls", cleanUrls);
        root.put("params", params);
        return BinaryPlistWriter.write(root);
    }

    /** Builds a CarPlay {@code POST /command} {@code duckAudio} / {@code unduckAudio} binary plist. */
    public static byte[] buildDuckAudioCommandPlist(boolean duck, int durationMs) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("type", duck ? "duckAudio" : "unduckAudio");
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("durationMs", Integer.valueOf(Math.max(50, Math.min(2000, durationMs))));
        root.put("params", params);
        return BinaryPlistWriter.write(root);
    }

    /** Builds a binary plist payload {@code {"rate": rate}} for AirPlay {@code GETANCHOR}. */
    public static byte[] buildGetAnchorRatePlist(int rate) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("rate", (long) rate);
        return BinaryPlistWriter.write(root);
    }

    /** Builds a stream-scoped TEARDOWN binary plist for buffered main audio ({@code type=103}). */
    public static byte[] buildBufferedAudioTeardownBinaryPlist(long streamConnectionId) {
        Map<String, Object> root = new LinkedHashMap<>();
        Map<String, Object> stream = new LinkedHashMap<>();
        stream.put("type", 103L);
        if (streamConnectionId > 0L) {
            stream.put("streamConnectionID", streamConnectionId);
        }
        root.put("streams", Collections.singletonList(stream));
        return BinaryPlistWriter.write(root);
    }

    /** Builds a stream-scoped TEARDOWN binary plist for secondary {@code altScreen (type=111)}. */
    public static byte[] buildAltScreenTeardownBinaryPlist(long streamConnectionId) {
        return buildAltScreenTeardownBinaryPlist(null, streamConnectionId);
    }

    /**
     * Builds a stream-scoped TEARDOWN binary plist for secondary {@code altScreen (type=111)}
     * including the display {@code uuid} expected by BMW MGU22 / iDrive 8.5.
     */
    public static byte[] buildAltScreenTeardownBinaryPlist(String altDisplayUuid, long streamConnectionId) {
        Map<String, Object> root = new LinkedHashMap<>();
        Map<String, Object> stream = new LinkedHashMap<>();
        stream.put("type", 111);
        if (altDisplayUuid != null && !altDisplayUuid.trim().isEmpty()) {
            stream.put("uuid", altDisplayUuid.trim());
        }
        if (streamConnectionId > 0L) {
            stream.put("streamConnectionID", streamConnectionId);
        }
        root.put("streams", Collections.singletonList(stream));
        return BinaryPlistWriter.write(root);
    }

}
