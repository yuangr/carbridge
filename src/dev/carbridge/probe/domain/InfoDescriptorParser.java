// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * Parses Apple /info descriptors (binary plist and XML plist), extracts the data port from
 * SETUP plists and masks device identifiers. Split from RtspSession without behavior changes.
 */
public final class InfoDescriptorParser {

    /** Known BMW MGU instrument-cluster {@code type=111} display UUID (preferred target). */
    public static final String BMW_IC_UUID = "dd44b566-fa53-4893-b573-b6344b262958";
    /** Known BMW MGU Stage {@code type=111} display UUID (not the instrument-cluster map surface). */
    public static final String BMW_STAGE_UUID = "513c7fee-d270-4ee2-8c85-514d425899e4";

    /** Negotiated secondary CarPlay altScreen / instrument cluster display geometry from GET /info. */
    public static final class AltDisplayDescriptor {
        public final String uuid;
        public final int widthPixels;
        public final int heightPixels;
        public final int maxFps;
        public final int safeAreaWidth;
        public final int safeAreaHeight;
        public final int safeAreaOriginX;
        public final int safeAreaOriginY;

        public AltDisplayDescriptor(
                String uuid,
                int widthPixels,
                int heightPixels,
                int maxFps,
                int safeAreaWidth,
                int safeAreaHeight,
                int safeAreaOriginX,
                int safeAreaOriginY) {
            this.uuid = uuid;
            this.widthPixels = widthPixels;
            this.heightPixels = heightPixels;
            this.maxFps = maxFps;
            this.safeAreaWidth = safeAreaWidth;
            this.safeAreaHeight = safeAreaHeight;
            this.safeAreaOriginX = safeAreaOriginX;
            this.safeAreaOriginY = safeAreaOriginY;
        }
    }

    /** Negotiated primary CarPlay display geometry extracted from GET /info. */
    public static final class DisplayDescriptor {
        public final String uuid;
        public final int widthPixels;
        public final int heightPixels;
        public final int maxFps;
        public final int safeAreaWidth;
        public final int safeAreaHeight;
        public final int safeAreaOriginX;
        public final int safeAreaOriginY;
        public final String bluetoothId;
        public final java.util.List<CarPlayHidDecoder.HidDeviceInfo> hidDevices;
        public final boolean supportsMainHighAudioAac48k;
        public final boolean nightMode;
        public final AltDisplayDescriptor altDisplay;
        public final boolean supportsNavAudioType101;
        public final long navAudioOutputFormats;
        public final String headunitModel;
        public final String headunitManufacturer;
        public final String sourceVersion;
        public final CarPlayMicProtocol.MicStreamSpec micStreamSpec;
        public final CarPlayTelephonyProtocol.TelephonyStreamSpec telephonyStreamSpec;
        public final boolean keepAliveSendStatsAsBody;

        public DisplayDescriptor(
                String uuid,
                int widthPixels,
                int heightPixels,
                int maxFps,
                int safeAreaWidth,
                int safeAreaHeight,
                int safeAreaOriginX,
                int safeAreaOriginY) {
            this(uuid, widthPixels, heightPixels, maxFps, safeAreaWidth, safeAreaHeight, safeAreaOriginX, safeAreaOriginY, null, java.util.Collections.emptyList(), false);
        }

        public DisplayDescriptor(
                String uuid,
                int widthPixels,
                int heightPixels,
                int maxFps,
                int safeAreaWidth,
                int safeAreaHeight,
                int safeAreaOriginX,
                int safeAreaOriginY,
                String bluetoothId) {
            this(uuid, widthPixels, heightPixels, maxFps, safeAreaWidth, safeAreaHeight, safeAreaOriginX, safeAreaOriginY, bluetoothId, java.util.Collections.emptyList(), false);
        }

        public DisplayDescriptor(
                String uuid,
                int widthPixels,
                int heightPixels,
                int maxFps,
                int safeAreaWidth,
                int safeAreaHeight,
                int safeAreaOriginX,
                int safeAreaOriginY,
                String bluetoothId,
                java.util.List<CarPlayHidDecoder.HidDeviceInfo> hidDevices) {
            this(uuid, widthPixels, heightPixels, maxFps, safeAreaWidth, safeAreaHeight, safeAreaOriginX, safeAreaOriginY, bluetoothId, hidDevices, false);
        }

        public DisplayDescriptor(
                String uuid,
                int widthPixels,
                int heightPixels,
                int maxFps,
                int safeAreaWidth,
                int safeAreaHeight,
                int safeAreaOriginX,
                int safeAreaOriginY,
                String bluetoothId,
                java.util.List<CarPlayHidDecoder.HidDeviceInfo> hidDevices,
                boolean supportsMainHighAudioAac48k) {
            this(uuid, widthPixels, heightPixels, maxFps, safeAreaWidth, safeAreaHeight,
                safeAreaOriginX, safeAreaOriginY, bluetoothId, hidDevices, supportsMainHighAudioAac48k, true);
        }

        public DisplayDescriptor(
                String uuid,
                int widthPixels,
                int heightPixels,
                int maxFps,
                int safeAreaWidth,
                int safeAreaHeight,
                int safeAreaOriginX,
                int safeAreaOriginY,
                String bluetoothId,
                java.util.List<CarPlayHidDecoder.HidDeviceInfo> hidDevices,
                boolean supportsMainHighAudioAac48k,
                boolean nightMode) {
            this(uuid, widthPixels, heightPixels, maxFps, safeAreaWidth, safeAreaHeight,
                safeAreaOriginX, safeAreaOriginY, bluetoothId, hidDevices, supportsMainHighAudioAac48k,
                nightMode, null, false, 0L, null, null, null);
        }

        public DisplayDescriptor(
                String uuid,
                int widthPixels,
                int heightPixels,
                int maxFps,
                int safeAreaWidth,
                int safeAreaHeight,
                int safeAreaOriginX,
                int safeAreaOriginY,
                String bluetoothId,
                java.util.List<CarPlayHidDecoder.HidDeviceInfo> hidDevices,
                boolean supportsMainHighAudioAac48k,
                boolean nightMode,
                AltDisplayDescriptor altDisplay,
                boolean supportsNavAudioType101,
                long navAudioOutputFormats,
                String headunitModel,
                String headunitManufacturer,
                String sourceVersion) {
            this(uuid, widthPixels, heightPixels, maxFps, safeAreaWidth, safeAreaHeight,
                safeAreaOriginX, safeAreaOriginY, bluetoothId, hidDevices, supportsMainHighAudioAac48k,
                nightMode, altDisplay, supportsNavAudioType101, navAudioOutputFormats,
                headunitModel, headunitManufacturer, sourceVersion, null);
        }

        public DisplayDescriptor(
                String uuid,
                int widthPixels,
                int heightPixels,
                int maxFps,
                int safeAreaWidth,
                int safeAreaHeight,
                int safeAreaOriginX,
                int safeAreaOriginY,
                String bluetoothId,
                java.util.List<CarPlayHidDecoder.HidDeviceInfo> hidDevices,
                boolean supportsMainHighAudioAac48k,
                boolean nightMode,
                AltDisplayDescriptor altDisplay,
                boolean supportsNavAudioType101,
                long navAudioOutputFormats,
                String headunitModel,
                String headunitManufacturer,
                String sourceVersion,
                CarPlayMicProtocol.MicStreamSpec micStreamSpec) {
            this(uuid, widthPixels, heightPixels, maxFps, safeAreaWidth, safeAreaHeight,
                safeAreaOriginX, safeAreaOriginY, bluetoothId, hidDevices, supportsMainHighAudioAac48k,
                nightMode, altDisplay, supportsNavAudioType101, navAudioOutputFormats,
                headunitModel, headunitManufacturer, sourceVersion, micStreamSpec, null);
        }

        public DisplayDescriptor(
                String uuid,
                int widthPixels,
                int heightPixels,
                int maxFps,
                int safeAreaWidth,
                int safeAreaHeight,
                int safeAreaOriginX,
                int safeAreaOriginY,
                String bluetoothId,
                java.util.List<CarPlayHidDecoder.HidDeviceInfo> hidDevices,
                boolean supportsMainHighAudioAac48k,
                boolean nightMode,
                AltDisplayDescriptor altDisplay,
                boolean supportsNavAudioType101,
                long navAudioOutputFormats,
                String headunitModel,
                String headunitManufacturer,
                String sourceVersion,
                CarPlayMicProtocol.MicStreamSpec micStreamSpec,
                CarPlayTelephonyProtocol.TelephonyStreamSpec telephonyStreamSpec) {
            this(uuid, widthPixels, heightPixels, maxFps, safeAreaWidth, safeAreaHeight,
                safeAreaOriginX, safeAreaOriginY, bluetoothId, hidDevices, supportsMainHighAudioAac48k,
                nightMode, altDisplay, supportsNavAudioType101, navAudioOutputFormats,
                headunitModel, headunitManufacturer, sourceVersion, micStreamSpec, telephonyStreamSpec, true);
        }

        public DisplayDescriptor(
                String uuid,
                int widthPixels,
                int heightPixels,
                int maxFps,
                int safeAreaWidth,
                int safeAreaHeight,
                int safeAreaOriginX,
                int safeAreaOriginY,
                String bluetoothId,
                java.util.List<CarPlayHidDecoder.HidDeviceInfo> hidDevices,
                boolean supportsMainHighAudioAac48k,
                boolean nightMode,
                AltDisplayDescriptor altDisplay,
                boolean supportsNavAudioType101,
                long navAudioOutputFormats,
                String headunitModel,
                String headunitManufacturer,
                String sourceVersion,
                CarPlayMicProtocol.MicStreamSpec micStreamSpec,
                CarPlayTelephonyProtocol.TelephonyStreamSpec telephonyStreamSpec,
                boolean keepAliveSendStatsAsBody) {
            this.uuid = uuid;
            this.widthPixels = widthPixels;
            this.heightPixels = heightPixels;
            this.maxFps = maxFps;
            this.safeAreaWidth = safeAreaWidth;
            this.safeAreaHeight = safeAreaHeight;
            this.safeAreaOriginX = safeAreaOriginX;
            this.safeAreaOriginY = safeAreaOriginY;
            this.bluetoothId = bluetoothId;
            this.hidDevices = hidDevices != null
                ? java.util.Collections.unmodifiableList(new java.util.ArrayList<>(hidDevices))
                : java.util.Collections.emptyList();
            this.supportsMainHighAudioAac48k = supportsMainHighAudioAac48k;
            this.nightMode = nightMode;
            this.altDisplay = altDisplay;
            this.supportsNavAudioType101 = supportsNavAudioType101;
            this.navAudioOutputFormats = navAudioOutputFormats;
            this.headunitModel = headunitModel;
            this.headunitManufacturer = headunitManufacturer;
            this.sourceVersion = sourceVersion;
            this.micStreamSpec = micStreamSpec;
            this.telephonyStreamSpec = telephonyStreamSpec;
            this.keepAliveSendStatsAsBody = keepAliveSendStatsAsBody;
        }
    }

    public static String parseInfoBody(byte[] body, ProbeSession.Log log) {
        return parseDisplayInfo(body, log).uuid;
    }

    public static DisplayDescriptor parseDisplayInfo(byte[] body, ProbeSession.Log log) {
        String discoveredScreenUuid = null;
        int discoveredWidth = 0;
        int discoveredHeight = 0;
        int discoveredFps = 0;
        int safeW = 0;
        int safeH = 0;
        int safeX = 0;
        int safeY = 0;
        String discoveredBluetoothId = null;
        java.util.List<CarPlayHidDecoder.HidDeviceInfo> parsedHidDevices = java.util.Collections.emptyList();
        boolean supportsMainHighAudioAac48k = false;
        boolean parsedNightMode = true;
        AltDisplayDescriptor parsedAltDisplay = null;
        boolean supportsNavAudioType101 = false;
        long navAudioOutputFormats = 0L;
        CarPlayMicProtocol.MicStreamSpec parsedMicSpec = null;
        String parsedModel = null;
        String parsedManufacturer = null;
        String parsedSourceVersion = null;
        Map<String, Object> selectedDisplay = null;
        boolean selectedDisplayIsPrimary = false;
        if (body.length >= 8 && body[0] == 'b' && body[1] == 'p' && body[2] == 'l' && body[3] == 'i' && body[4] == 's' && body[5] == 't') {
            // Binary plist signature: bplist00
            Map<String, Object> dict = BinaryPlistReader.parseRootDict(body);
            if (dict != null) {
                String model = BinaryPlistReader.getString(dict, "model");
                String deviceId = BinaryPlistReader.getString(dict, "deviceID");
                if (deviceId == null) deviceId = BinaryPlistReader.getString(dict, "deviceid");
                Long features = BinaryPlistReader.getLong(dict, "features");
                String name = BinaryPlistReader.getString(dict, "name");
                String srcVersion = BinaryPlistReader.getString(dict, "sourceVersion");
                Long statusFlags = BinaryPlistReader.getLong(dict, "statusFlags");
                boolean hasPk = dict.containsKey("pk");
                boolean hasPi = dict.containsKey("pi");

                String manufacturer = BinaryPlistReader.getString(dict, "manufacturer");
                parsedModel = model;
                parsedManufacturer = manufacturer;
                parsedSourceVersion = srcVersion;

                log.event("AIRPLAY_PLIST_PARSED", "format=bplist model=" + (model != null ? model : "unknown")
                    + " mfr=" + (manufacturer != null ? manufacturer : "unknown")
                    + " device_id=" + (deviceId != null ? maskDeviceId(deviceId) : "unknown")
                    + " features=" + (features != null ? "0x" + Long.toHexString(features) : "unknown")
                    + " name=" + (name != null ? name : "unknown")
                    + " source_version=" + (srcVersion != null ? srcVersion : "unknown")
                    + " status_flags=" + (statusFlags != null ? "0x" + Long.toHexString(statusFlags) : "none")
                    + " has_pk=" + hasPk + " has_pi=" + hasPi);
                logExtendedInfoSummary(dict, log);

                Object displaysObj = dict.get("displays");
                if (displaysObj instanceof List) {
                    List<?> displays = (List<?>) displaysObj;
                    log.event("AIRPLAY_DISPLAYS_COUNT", "displays_count=" + displays.size());
                    for (int i = 0; i < displays.size(); i++) {
                        Object item = displays.get(i);
                        if (item instanceof Map) {
                            @SuppressWarnings("unchecked")
                            Map<String, Object> dispMap = (Map<String, Object>) item;
                            Long width = BinaryPlistReader.getLong(dispMap, "widthPixels");
                            if (width == null) width = BinaryPlistReader.getLong(dispMap, "width");
                            Long height = BinaryPlistReader.getLong(dispMap, "heightPixels");
                            if (height == null) height = BinaryPlistReader.getLong(dispMap, "height");
                            Long fps = BinaryPlistReader.getLong(dispMap, "maxFPS");
                            String type = BinaryPlistReader.getString(dispMap, "type");
                            Long typeNum = BinaryPlistReader.getLong(dispMap, "type");
                            String uuid = BinaryPlistReader.getString(dispMap, "uuid");
                            boolean isPrimaryCandidate = typeNum != null && typeNum == 110L
                                ? !selectedDisplayIsPrimary
                                : selectedDisplay == null;
                            if (isPrimaryCandidate) {
                                selectedDisplay = dispMap;
                                selectedDisplayIsPrimary = typeNum != null && typeNum == 110L;
                                discoveredScreenUuid = uuid != null && !uuid.trim().isEmpty() ? uuid.trim() : null;
                                discoveredWidth = discoveredHeight = discoveredFps = 0;
                                safeW = safeH = safeX = safeY = 0;
                            }
                            if (isPrimaryCandidate && width != null && height != null && width > 0 && height > 0) {
                                discoveredWidth = width.intValue();
                                discoveredHeight = height.intValue();
                                if (fps != null && fps > 0) discoveredFps = fps.intValue();
                                Object nestedVaForSize = dispMap.get("viewAreas");
                                if (nestedVaForSize instanceof List && !((List<?>) nestedVaForSize).isEmpty()) {
                                    Object firstVa = ((List<?>) nestedVaForSize).get(0);
                                    if (firstVa instanceof Map) {
                                        Object saObj = ((Map<?, ?>) firstVa).get("safeArea");
                                        if (saObj instanceof Map) {
                                            @SuppressWarnings("unchecked")
                                            Map<String, Object> saMap = (Map<String, Object>) saObj;
                                            Long sw = BinaryPlistReader.getLong(saMap, "widthPixels");
                                            Long sh = BinaryPlistReader.getLong(saMap, "heightPixels");
                                            Long sx = BinaryPlistReader.getLong(saMap, "originXPixels");
                                            Long sy = BinaryPlistReader.getLong(saMap, "originYPixels");
                                            if (sw != null && sw > 0) safeW = sw.intValue();
                                            if (sh != null && sh > 0) safeH = sh.intValue();
                                            if (sx != null && sx >= 0) safeX = sx.intValue();
                                            if (sy != null && sy >= 0) safeY = sy.intValue();
                                        }
                                    }
                                }
                            }
                            String inputDev = BinaryPlistReader.getString(dispMap, "primaryInputDevice");
                            Long dispFeat = BinaryPlistReader.getLong(dispMap, "features");
                            Object nestedVa = dispMap.get("viewAreas");
                            int nestedVaCount = (nestedVa instanceof List) ? ((List<?>) nestedVa).size() : 0;
                            log.event("AIRPLAY_DISPLAY_ITEM", "disp[" + i + "]: type=" + (type != null ? type : "unknown")
                                + " res=" + (width != null ? width : "?") + "x" + (height != null ? height : "?")
                                + (fps != null ? "@" + fps + "fps" : "")
                                + " input=" + (inputDev != null ? inputDev : "none")
                                + " features=" + (dispFeat != null ? "0x" + Long.toHexString(dispFeat) : "none")
                                + " viewAreas=" + nestedVaCount
                                + " uuid=" + (uuid != null ? uuid : "none")
                                + " keys=" + dispMap.keySet());
                            if (nestedVa instanceof List) {
                                logViewAreasList((List<?>) nestedVa, "disp[" + i + "].viewArea", log);
                            }
                            String trimmedUuid = uuid != null ? uuid.trim() : "";
                            boolean isBmwStage = !trimmedUuid.isEmpty() && BMW_STAGE_UUID.equalsIgnoreCase(trimmedUuid);
                            boolean isBmwIc = !trimmedUuid.isEmpty() && BMW_IC_UUID.equalsIgnoreCase(trimmedUuid);
                            boolean isAltCandidate = !isBmwStage && ((typeNum != null && typeNum == 111L)
                                || (!isPrimaryCandidate && parsedAltDisplay == null
                                    && !trimmedUuid.isEmpty()
                                    && !trimmedUuid.equals(discoveredScreenUuid)));
                            if (isAltCandidate && width != null && height != null && width > 0 && height > 0
                                    && (parsedAltDisplay == null || isBmwIc)) {
                                int aSafeW = 0;
                                int aSafeH = 0;
                                int aSafeX = 0;
                                int aSafeY = 0;
                                if (nestedVa instanceof List && !((List<?>) nestedVa).isEmpty()) {
                                    Object firstAltVa = ((List<?>) nestedVa).get(0);
                                    if (firstAltVa instanceof Map) {
                                        Object saObj = ((Map<?, ?>) firstAltVa).get("safeArea");
                                        if (saObj instanceof Map) {
                                            @SuppressWarnings("unchecked")
                                            Map<String, Object> saMap = (Map<String, Object>) saObj;
                                            Long sw = BinaryPlistReader.getLong(saMap, "widthPixels");
                                            Long sh = BinaryPlistReader.getLong(saMap, "heightPixels");
                                            Long sx = BinaryPlistReader.getLong(saMap, "originXPixels");
                                            Long sy = BinaryPlistReader.getLong(saMap, "originYPixels");
                                            if (sw != null && sw > 0) aSafeW = sw.intValue();
                                            if (sh != null && sh > 0) aSafeH = sh.intValue();
                                            if (sx != null && sx >= 0) aSafeX = sx.intValue();
                                            if (sy != null && sy >= 0) aSafeY = sy.intValue();
                                        }
                                    }
                                }
                                parsedAltDisplay = new AltDisplayDescriptor(
                                    uuid != null ? uuid.trim() : null,
                                    width.intValue(),
                                    height.intValue(),
                                    (fps != null && fps > 0) ? fps.intValue() : 30,
                                    aSafeW, aSafeH, aSafeX, aSafeY);
                            }
                        }
                    }
                }

                Object vaObj = dict.get("viewAreas");
                if (vaObj instanceof List) {
                    logViewAreasList((List<?>) vaObj, "viewArea", log);
                }

                Object btObj = dict.get("bluetoothIDs");
                if (btObj instanceof List) {
                    List<?> btList = (List<?>) btObj;
                    for (Object item : btList) {
                        if (item instanceof String) {
                            String candidate = ((String) item).trim();
                            if (!candidate.isEmpty()) {
                                discoveredBluetoothId = candidate;
                                break;
                            }
                        }
                    }
                    log.event("AIRPLAY_BT_IDS", "bluetoothIDs_count=" + btList.size());
                }

                Object hidObj = dict.get("hidDevices");
                if (hidObj instanceof List) {
                    List<?> hidList = (List<?>) hidObj;
                    java.util.List<CarPlayHidDecoder.HidDeviceInfo> parsed = new java.util.ArrayList<>(hidList.size());
                    for (int i = 0; i < hidList.size(); i++) {
                        Object item = hidList.get(i);
                        if (!(item instanceof Map)) continue;
                        @SuppressWarnings("unchecked")
                        Map<String, Object> hidMap = (Map<String, Object>) item;
                        String hidUuid = BinaryPlistReader.getString(hidMap, "uuid");
                        String hidName = BinaryPlistReader.getString(hidMap, "name");
                        String hidDispUuid = BinaryPlistReader.getString(hidMap, "displayUUID");
                        Long vid = BinaryPlistReader.getLong(hidMap, "hidVendorID");
                        Long pid = BinaryPlistReader.getLong(hidMap, "hidProductID");
                        Object descRaw = hidMap.get("hidDescriptor");
                        byte[] descBytes = (descRaw instanceof byte[]) ? (byte[]) descRaw : null;
                        CarPlayHidDecoder.HidDeviceInfo info = CarPlayHidDecoder.parseDevice(
                            hidUuid,
                            hidName,
                            hidDispUuid,
                            vid != null ? vid.intValue() : 0,
                            pid != null ? pid.intValue() : 0,
                            descBytes);
                        parsed.add(info);
                        log.event("AIRPLAY_HID_DEVICE", "hid[" + i + "]: " + info.summary());
                    }
                    parsedHidDevices = parsed;
                }
                supportsMainHighAudioAac48k = supportsMainHighAudioAac48k(dict);
                long[] nav101 = parseNavAudioType101Formats(dict);
                supportsNavAudioType101 = nav101[0] != 0L;
                navAudioOutputFormats = nav101[1];
                java.util.List<CarPlayMicProtocol.AudioFormatRow> audioRows = parseAudioFormatRows(dict);
                parsedMicSpec = CarPlayMicProtocol.selectMicStreamSpec(audioRows);
                CarPlayTelephonyProtocol.TelephonyStreamSpec parsedTelephonySpec =
                    CarPlayTelephonyProtocol.selectTelephonySpec(audioRows);
                Object nmObj = dict.get("nightMode");
                if (nmObj instanceof Boolean) {
                    parsedNightMode = ((Boolean) nmObj).booleanValue();
                } else if (nmObj instanceof Number) {
                    parsedNightMode = ((Number) nmObj).intValue() != 0;
                }
                Object kaStatsObj = dict.get("keepAliveSendStatsAsBody");
                boolean keepAliveStats = !(kaStatsObj instanceof Boolean && !((Boolean) kaStatsObj).booleanValue());
                return new DisplayDescriptor(discoveredScreenUuid, discoveredWidth, discoveredHeight, discoveredFps,
                    safeW, safeH, safeX, safeY, discoveredBluetoothId, parsedHidDevices, supportsMainHighAudioAac48k,
                    parsedNightMode, parsedAltDisplay, supportsNavAudioType101, navAudioOutputFormats,
                    parsedModel, parsedManufacturer, parsedSourceVersion, parsedMicSpec, parsedTelephonySpec,
                    keepAliveStats);
            } else {
                log.event("AIRPLAY_PLIST_PARSED", "format=bplist length=" + body.length + "；检测到苹果二进制 Plist 但结构异常");
            }
            return new DisplayDescriptor(discoveredScreenUuid, discoveredWidth, discoveredHeight, discoveredFps,
                safeW, safeH, safeX, safeY, discoveredBluetoothId, parsedHidDevices, supportsMainHighAudioAac48k,
                parsedNightMode, parsedAltDisplay, supportsNavAudioType101, navAudioOutputFormats,
                parsedModel, parsedManufacturer, parsedSourceVersion, parsedMicSpec, null);
        }

        String bodyText = new String(body, StandardCharsets.UTF_8);
        if (bodyText.contains("<plist") || bodyText.contains("<?xml")) {
            // XML Plist format
            String model = extractTagValue(bodyText, "model");
            String deviceId = extractTagValue(bodyText, "deviceid");
            String features = extractTagValue(bodyText, "features");
            String srcVersion = extractTagValue(bodyText, "sourceVersion");
            String uuid = extractTagValue(bodyText, "uuid");
            if (uuid != null && !uuid.trim().isEmpty()) {
                discoveredScreenUuid = uuid.trim();
            }
            log.event("AIRPLAY_PLIST_PARSED", "format=xml model=" + (model != null ? model : "unknown")
                + " device_id=" + (deviceId != null ? maskDeviceId(deviceId) : "unknown")
                + " features=" + (features != null ? features : "unknown")
                + " source_version=" + (srcVersion != null ? srcVersion : "unknown"));
        } else {
            log.event("AIRPLAY_RAW_BODY", "length=" + body.length + "；非标准 Plist 文本响应");
        }
        return new DisplayDescriptor(discoveredScreenUuid, discoveredWidth, discoveredHeight, discoveredFps,
            safeW, safeH, safeX, safeY, discoveredBluetoothId);
    }

    private static String extractTagValue(String xml, String key) {
        int keyIdx = xml.indexOf("<key>" + key + "</key>");
        if (keyIdx < 0) keyIdx = xml.indexOf("<key>" + key.toLowerCase(java.util.Locale.ROOT) + "</key>");
        if (keyIdx < 0) return null;
        int nextOpen = xml.indexOf("<string>", keyIdx);
        int nextInt = xml.indexOf("<integer>", keyIdx);
        if (nextOpen >= 0 && (nextInt < 0 || nextOpen < nextInt)) {
            int close = xml.indexOf("</string>", nextOpen);
            if (close > nextOpen) return xml.substring(nextOpen + 8, close).trim();
        } else if (nextInt >= 0) {
            int close = xml.indexOf("</integer>", nextInt);
            if (close > nextInt) return xml.substring(nextInt + 9, close).trim();
        }
        return null;
    }

    static Long extractDataPortFromPlist(Map<String, Object> dict) {
        if (dict == null) return null;
        Long dp = BinaryPlistReader.getLong(dict, "dataPort");
        if (dp != null && dp > 0) return dp;
        Object streamsObj = dict.get("streams");
        if (streamsObj == null) streamsObj = dict.get("screenStreams");
        if (streamsObj instanceof List) {
            List<?> sl = (List<?>) streamsObj;
            for (Object item : sl) {
                if (item instanceof Map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> sm = (Map<String, Object>) item;
                    Long stType = BinaryPlistReader.getLong(sm, "type");
                    Long p = BinaryPlistReader.getLong(sm, "dataPort");
                    if (p == null) p = BinaryPlistReader.getLong(sm, "serverPort");
                    if (p == null) p = BinaryPlistReader.getLong(sm, "port");
                    if (p != null && p > 0) {
                        if (stType == null || stType == 110) {
                            return p;
                        } else if (dp == null) {
                            dp = p;
                        }
                    }
                }
            }
        }
        return dp;
    }

    public static Long extractControlPortFromPlist(Map<String, Object> dict) {
        if (dict == null) return null;
        Long cp = BinaryPlistReader.getLong(dict, "controlPort");
        if (cp != null && cp > 0) return cp;
        Object streamsObj = dict.get("streams");
        if (streamsObj == null) streamsObj = dict.get("screenStreams");
        if (streamsObj instanceof List) {
            for (Object item : (List<?>) streamsObj) {
                if (item instanceof Map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> sm = (Map<String, Object>) item;
                    Long p = BinaryPlistReader.getLong(sm, "controlPort");
                    if (p != null && p > 0) return p;
                }
            }
        }
        return cp;
    }

    public static Long extractStreamConnectionIdFromPlist(Map<String, Object> dict) {
        if (dict == null) return null;
        Long cid = BinaryPlistReader.getLong(dict, "streamConnectionID");
        if (cid != null && cid > 0L) return cid;
        Object[] listCandidates = new Object[] {
            dict.get("streams"), dict.get("screenStreams"), dict.get("audioStreams")
        };
        for (Object streamsObj : listCandidates) {
            if (streamsObj instanceof List) {
                for (Object item : (List<?>) streamsObj) {
                    if (item instanceof Map) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> sm = (Map<String, Object>) item;
                        Long id = BinaryPlistReader.getLong(sm, "streamConnectionID");
                        if (id != null && id > 0L) return id;
                    }
                }
            }
        }
        return cid;
    }

    /**
     * Formats safe metadata for nested stream entries returned by Stream SETUP (no raw byte payloads).
     */
    public static String summarizeStreamSetupBody(Map<String, Object> streamDict) {
        if (streamDict == null || streamDict.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        appendStreamListSummary(sb, "streams", streamDict.get("streams"));
        appendStreamListSummary(sb, "screenStreams", streamDict.get("screenStreams"));
        appendStreamListSummary(sb, "audioStreams", streamDict.get("audioStreams"));
        return sb.toString();
    }

    private static void appendStreamListSummary(StringBuilder sb, String keyName, Object listObj) {
        if (!(listObj instanceof List)) return;
        List<?> list = (List<?>) listObj;
        for (int i = 0; i < list.size(); i++) {
            Object item = list.get(i);
            sb.append(' ').append(keyName).append('[').append(i).append("]=");
            if (!(item instanceof Map)) {
                sb.append(item != null ? item.getClass().getSimpleName() : "null");
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) item;
            java.util.List<String> keys = new java.util.ArrayList<>(m.keySet());
            java.util.Collections.sort(keys);
            sb.append('{');
            boolean first = true;
            for (String k : keys) {
                if (!first) sb.append(", ");
                first = false;
                Object v = m.get(k);
                sb.append(k).append('=');
                if (v instanceof Number || v instanceof Boolean || v instanceof String) {
                    sb.append(v);
                } else if (v instanceof byte[]) {
                    sb.append("<bytes:").append(((byte[]) v).length).append('>');
                } else if (v instanceof List) {
                    sb.append("<list:").append(((List<?>) v).size()).append('>');
                } else if (v instanceof Map) {
                    sb.append("<map:").append(((Map<?, ?>) v).size()).append('>');
                } else {
                    sb.append(v != null ? v.getClass().getSimpleName() : "null");
                }
            }
            sb.append('}');
        }
    }

    private static void logExtendedInfoSummary(Map<String, Object> dict, ProbeSession.Log log) {
        if (dict == null || log == null) return;
        java.util.List<String> keys = new java.util.ArrayList<>(dict.keySet());
        java.util.Collections.sort(keys);
        StringBuilder sb = new StringBuilder();
        sb.append("root_keys=").append(keys);
        appendBoolOrVal(sb, dict, "vv");
        appendBoolOrVal(sb, dict, "tx");
        appendBoolOrVal(sb, dict, "keepAliveLowPower");
        appendBoolOrVal(sb, dict, "keepAliveSendStatsAsBody");
        appendBoolOrVal(sb, dict, "limitedUI");
        appendBoolOrVal(sb, dict, "nightMode");
        appendBoolOrVal(sb, dict, "rightHandDrive");
        Object ext = dict.get("extendedFeatures");
        if (ext == null) ext = dict.get("extendedFeaturesIDs");
        if (ext != null) sb.append(" extendedFeatures=").append(ext);
        appendListCount(sb, dict, "hidDevices", "hid_count");
        appendListCount(sb, dict, "audioFormats", "audioFmt_count");
        appendListCount(sb, dict, "audioLatencies", "audioLat_count");
        appendListCount(sb, dict, "initialPermanentEntity", "initEntity_count");
        appendListCount(sb, dict, "appStates", "appStates_count");
        appendListCount(sb, dict, "resources", "resources_count");
        appendListCount(sb, dict, "initialModes", "initModes_count");
        appendModesSummary(sb, dict.get("modes"));
        appendTxtAirPlaySummary(sb, dict.get("txtAirPlay"));
        log.event("AIRPLAY_INFO_EXTRA", sb.toString());
        logAudioCapabilityDetails(dict, log);
    }

    /** Returns true if {@code /info} advertises {@code MainHighAudio (type=102)} with 48kHz AAC-LC ({@code 0x00800000}). */
    public static boolean supportsMainHighAudioAac48k(Map<String, Object> dict) {
        if (dict == null) return false;
        Object fmtObj = dict.get("audioFormats");
        if (!(fmtObj instanceof List)) return false;
        for (Object item : (List<?>) fmtObj) {
            if (!(item instanceof Map)) continue;
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) item;
            Long type = BinaryPlistReader.getLong(m, "type");
            Long outFmt = BinaryPlistReader.getLong(m, "audioOutputFormats");
            String audioType = BinaryPlistReader.getString(m, "audioType");
            boolean isMainHigh = (type != null && type.intValue() == CarPlayAudioStreamer.STREAM_TYPE_MAIN_HIGH_AUDIO)
                || "media".equals(audioType);
            if (isMainHigh && outFmt != null
                    && (outFmt.longValue() & CarPlayAudioStreamer.AUDIO_FORMAT_AAC_LC_48K_STEREO) != 0L) {
                return true;
            }
        }
        return false;
    }

    /** Returns {@code [supported (1/0), outputFormatBitmask]} for independent nav audio {@code type=101}. */
    public static long[] parseNavAudioType101Formats(Map<String, Object> dict) {
        if (dict == null) return new long[] { 0L, 0L };
        Object fmtObj = dict.get("audioFormats");
        if (fmtObj instanceof List) {
            for (Object item : (List<?>) fmtObj) {
                if (!(item instanceof Map)) continue;
                @SuppressWarnings("unchecked")
                Map<String, Object> m = (Map<String, Object>) item;
                Long type = BinaryPlistReader.getLong(m, "type");
                Long outFmt = BinaryPlistReader.getLong(m, "audioOutputFormats");
                if (type != null && type.intValue() == 101 && outFmt != null && outFmt.longValue() != 0L) {
                    return new long[] { 1L, outFmt.longValue() };
                }
            }
        }
        Object latObj = dict.get("audioLatencies");
        if (latObj instanceof List) {
            for (Object item : (List<?>) latObj) {
                if (!(item instanceof Map)) continue;
                @SuppressWarnings("unchecked")
                Map<String, Object> m = (Map<String, Object>) item;
                Long type = BinaryPlistReader.getLong(m, "type");
                if (type != null && type.intValue() == 101) {
                    return new long[] { 1L, 0x40000000L };
                }
            }
        }
        return new long[] { 0L, 0L };
    }

    private static java.util.List<CarPlayMicProtocol.AudioFormatRow> parseAudioFormatRows(Map<String, Object> dict) {
        if (dict == null) return java.util.Collections.emptyList();
        Object fmtObj = dict.get("audioFormats");
        if (!(fmtObj instanceof List)) return java.util.Collections.emptyList();
        List<?> fmts = (List<?>) fmtObj;
        java.util.List<CarPlayMicProtocol.AudioFormatRow> rows = new java.util.ArrayList<>(fmts.size());
        for (Object item : fmts) {
            if (!(item instanceof Map)) continue;
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) item;
            Long type = BinaryPlistReader.getLong(m, "type");
            if (type == null) continue;
            String audioType = BinaryPlistReader.getString(m, "audioType");
            Long inFmt = BinaryPlistReader.getLong(m, "audioInputFormats");
            Long outFmt = BinaryPlistReader.getLong(m, "audioOutputFormats");
            rows.add(new CarPlayMicProtocol.AudioFormatRow(
                type.intValue(),
                audioType,
                inFmt != null ? inFmt.longValue() : 0L,
                outFmt != null ? outFmt.longValue() : 0L));
        }
        return rows;
    }

    private static void logAudioCapabilityDetails(Map<String, Object> dict, ProbeSession.Log log) {
        Object fmtObj = dict.get("audioFormats");
        if (fmtObj instanceof List) {
            List<?> fmts = (List<?>) fmtObj;
            int limit = Math.min(fmts.size(), 12);
            for (int i = 0; i < limit; i++) {
                Object item = fmts.get(i);
                if (item instanceof Map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> m = (Map<String, Object>) item;
                    Long type = BinaryPlistReader.getLong(m, "type");
                    String audioType = BinaryPlistReader.getString(m, "audioType");
                    Long inFmt = BinaryPlistReader.getLong(m, "audioInputFormats");
                    Long outFmt = BinaryPlistReader.getLong(m, "audioOutputFormats");
                    log.event("AIRPLAY_AUDIO_FORMAT",
                        "idx=" + i
                        + " type=" + (type != null ? type : -1L)
                        + (audioType != null && !audioType.isEmpty() ? (" audioType=" + audioType) : "")
                        + " in=" + (inFmt != null ? ("0x" + Long.toHexString(inFmt)) : "none")
                        + " out=" + (outFmt != null ? ("0x" + Long.toHexString(outFmt)) : "none"));
                }
            }
        }
        Object latObj = dict.get("audioLatencies");
        if (latObj instanceof List) {
            List<?> lats = (List<?>) latObj;
            int limit = Math.min(lats.size(), 12);
            for (int i = 0; i < limit; i++) {
                Object item = lats.get(i);
                if (item instanceof Map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> m = (Map<String, Object>) item;
                    Long type = BinaryPlistReader.getLong(m, "type");
                    Object audioType = m.get("audioType");
                    Long inLat = BinaryPlistReader.getLong(m, "inputLatencyMicros");
                    Long outLat = BinaryPlistReader.getLong(m, "outputLatencyMicros");
                    log.event("AIRPLAY_AUDIO_LATENCY",
                        "idx=" + i
                        + " type=" + (type != null ? type : -1L)
                        + (audioType != null ? (" audioType=" + audioType) : "")
                        + " inUs=" + (inLat != null ? inLat : -1L)
                        + " outUs=" + (outLat != null ? outLat : -1L));
                }
            }
        }
    }

    private static void appendModesSummary(StringBuilder sb, Object modesObj) {
        if (modesObj instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) modesObj;
            java.util.List<String> keys = new java.util.ArrayList<>(m.keySet());
            java.util.Collections.sort(keys);
            sb.append(" modes_keys=").append(keys);
            for (String k : keys) {
                Object v = m.get(k);
                if (v instanceof Boolean || v instanceof Number || v instanceof String) {
                    sb.append(" modes.").append(k).append('=').append(v);
                } else if (v instanceof Map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> sub = (Map<String, Object>) v;
                    java.util.List<String> sk = new java.util.ArrayList<>(sub.keySet());
                    java.util.Collections.sort(sk);
                    sb.append(" modes.").append(k).append("_keys=").append(sk);
                } else if (v instanceof List) {
                    sb.append(" modes.").append(k).append("_count=").append(((List<?>) v).size());
                }
            }
        } else if (modesObj instanceof List) {
            sb.append(" modes_count=").append(((List<?>) modesObj).size());
        }
    }

    private static void appendTxtAirPlaySummary(StringBuilder sb, Object txtObj) {
        if (txtObj instanceof byte[]) {
            sb.append(" txtAirPlay_len=").append(((byte[]) txtObj).length);
        } else if (txtObj instanceof List) {
            sb.append(" txtAirPlay_count=").append(((List<?>) txtObj).size());
        } else if (txtObj instanceof String) {
            sb.append(" txtAirPlay_chars=").append(((String) txtObj).length());
        }
    }

    private static void appendBoolOrVal(StringBuilder sb, Map<String, Object> dict, String key) {
        if (!dict.containsKey(key)) return;
        Object val = dict.get(key);
        if (val instanceof Boolean || val instanceof Number || val instanceof String) {
            sb.append(' ').append(key).append('=').append(val);
        } else if (val != null) {
            sb.append(' ').append(key).append("=<").append(val.getClass().getSimpleName()).append('>');
        }
    }

    private static void appendListCount(StringBuilder sb, Map<String, Object> dict, String key, String label) {
        Object val = dict.get(key);
        if (val instanceof List) {
            sb.append(' ').append(label).append('=').append(((List<?>) val).size());
        }
    }

    private static void logViewAreasList(List<?> vaList, String prefix, ProbeSession.Log log) {
        for (int i = 0; i < vaList.size(); i++) {
            Object item = vaList.get(i);
            if (item instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> vaMap = (Map<String, Object>) item;
                Long w = BinaryPlistReader.getLong(vaMap, "widthPixels");
                Long h = BinaryPlistReader.getLong(vaMap, "heightPixels");
                Object focus = vaMap.get("viewAreaSupportsFocusTransfer");
                log.event("AIRPLAY_VIEW_AREA", prefix + "[" + i + "]: " + w + "x" + h
                    + (focus != null ? " focusTransfer=" + focus : "")
                    + " keys=" + vaMap.keySet());
            }
        }
    }

    /**
     * Summarizes a CarPlay {@code POST /feedback} response binary plist, extracting per-stream
     * receiver metrics from either {@code streams} (list of stream dicts, used by BMW MGU22) or
     * {@code statsDictionary} (map keyed by {@code streamConnectionID}, matching HyperCar
     * {@code video_feedback.rs}). Missing numeric fields stay omitted while explicit zeros are
     * preserved verbatim so vehicle logs can distinguish "receiver not decoding" vs "0 fps".
     */
    public static String summarizeFeedbackBody(byte[] body, long mainConnId, long altConnId) {
        if (body == null || body.length == 0) {
            return "state=empty_body";
        }
        if (body.length < 8 || body[0] != 'b' || body[1] != 'p') {
            return "state=non_bplist len=" + body.length;
        }
        Map<String, Object> root = BinaryPlistReader.parseRootDict(body);
        if (root == null || root.isEmpty()) {
            return "state=invalid_plist len=" + body.length;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("keys=").append(root.keySet());
        Object streamsObj = root.get("streams");
        if (streamsObj instanceof List) {
            List<?> list = (List<?>) streamsObj;
            sb.append(" streamsCount=").append(list.size());
            for (int i = 0; i < list.size() && i < 8; i++) {
                Object item = list.get(i);
                if (!(item instanceof Map)) continue;
                @SuppressWarnings("unchecked")
                Map<String, Object> m = (Map<String, Object>) item;
                sb.append(" s[").append(i).append("]={");
                appendFeedbackRow(sb, m, null, mainConnId, altConnId);
                sb.append('}');
            }
        }
        Object statsObj = root.get("statsDictionary");
        if (statsObj instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> statsMap = (Map<String, Object>) statsObj;
            sb.append(" statsCount=").append(statsMap.size());
            int idx = 0;
            for (Map.Entry<String, Object> entry : statsMap.entrySet()) {
                if (idx++ >= 8) break;
                if (!(entry.getValue() instanceof Map)) continue;
                @SuppressWarnings("unchecked")
                Map<String, Object> row = (Map<String, Object>) entry.getValue();
                sb.append(" stat[").append(entry.getKey()).append("]={");
                appendFeedbackRow(sb, row, entry.getKey(), mainConnId, altConnId);
                sb.append('}');
            }
        }
        return sb.toString();
    }

    private static void appendFeedbackRow(
            StringBuilder sb,
            Map<String, Object> row,
            String keyConnId,
            long mainConnId,
            long altConnId) {
        boolean first = true;
        Long connId = BinaryPlistReader.getLong(row, "streamConnectionID");
        if (connId == null && keyConnId != null) {
            try {
                connId = Long.valueOf(Long.parseLong(keyConnId.trim()));
            } catch (NumberFormatException ignored) {}
        }
        if (connId != null) {
            String role = (altConnId > 0L && connId.longValue() == altConnId) ? "alt"
                : ((mainConnId > 0L && connId.longValue() == mainConnId) ? "main" : "other");
            sb.append("conn=").append(connId).append('(').append(role).append(')');
            first = false;
        }
        String[] keys = new String[] {
            "type", "stty", "rfps", "ltnc", "uuid", "sr", "rt", "sr_c", "pkts", "lost", "dataPort"
        };
        for (String k : keys) {
            if (!row.containsKey(k)) continue;
            Object v = row.get(k);
            if (v instanceof Number || v instanceof Boolean || v instanceof String) {
                if (!first) sb.append(' ');
                sb.append(k).append('=');
                if (v instanceof Double || v instanceof Float) {
                    double d = ((Number) v).doubleValue();
                    sb.append(Double.isFinite(d) ? String.format(java.util.Locale.US, "%.2f", d) : "NaN");
                } else {
                    sb.append(v);
                }
                first = false;
            }
        }
        if (first) {
            sb.append("keys=").append(row.keySet());
        }
    }

    public static String maskDeviceId(String id) {
        if (id == null || id.isEmpty()) {
            return "none";
        }
        if (id.length() > 6) {
            return "**:**:**:" + id.substring(id.length() - 5);
        }
        return "***";
    }
}
