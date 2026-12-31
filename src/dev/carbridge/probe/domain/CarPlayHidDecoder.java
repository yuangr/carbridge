// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Pure Java CarPlay HID descriptor parser and input report decoder.
 *
 * <p>Decodes {@code hidDevices} entries from {@code GET /info} (for example BMW MGU-48
 * {@code TouchInputDescriptor} and {@code HardKeyInputDescriptor}) and incoming
 * {@code hidSendReport} payloads on the RTSP event and control channels without importing
 * {@code android.*}.
 */
public final class CarPlayHidDecoder {

    public static final int MAX_HID_EVENT_LOGS = 160;
    public static final int MAX_HARDKEY_EVENT_LOGS = 60;
    public static final int MAX_RAW_HEX_BYTES = 12;
    public static final long MOVE_LOG_THROTTLE_MS = 120L;
    private static final int DEFAULT_TOUCH_MAX_X = 2736;
    private static final int DEFAULT_TOUCH_MAX_Y = 800;

    /** Parsed CarPlay HID peripheral descriptor metadata from {@code /info.hidDevices}. */
    public static final class HidDeviceInfo {
        public final String uuid;
        public final String name;
        public final String displayUuid;
        public final int vendorId;
        public final int productId;
        public final String kind;
        public final int maxX;
        public final int maxY;
        public final int descriptorLength;

        public HidDeviceInfo(
                String uuid,
                String name,
                String displayUuid,
                int vendorId,
                int productId,
                String kind,
                int maxX,
                int maxY,
                int descriptorLength) {
            this.uuid = uuid != null ? uuid : "";
            this.name = name != null ? name : "";
            this.displayUuid = displayUuid != null ? displayUuid : "";
            this.vendorId = vendorId;
            this.productId = productId;
            this.kind = kind != null ? kind : "unknown";
            this.maxX = maxX;
            this.maxY = maxY;
            this.descriptorLength = descriptorLength;
        }

        public String summary() {
            String safeUuid = uuid.isEmpty() ? "none" : uuid;
            String safeName = name.isEmpty() ? "unknown" : name;
            return String.format(Locale.ROOT,
                "uuid=%s kind=%s name=%s max=%dx%d vid=0x%04X pid=0x%04X desc_len=%d",
                safeUuid, kind, safeName, maxX, maxY, vendorId & 0xFFFF, productId & 0xFFFF, descriptorLength);
        }
    }

    /** Normalized decoded HID input report (touch digitizer, rotary/hardkey, or raw fallback). */
    public static final class DecodedReport {
        public final String uuid;
        public final String kind;
        public final int reportLength;
        public final boolean touchDown;
        public final int x;
        public final int y;
        public final int maxX;
        public final int maxY;
        public final float normX;
        public final float normY;
        public final boolean selectDown;
        public final boolean backDown;
        public final int buttonsMask;
        public final int tiltX;
        public final int tiltY;
        public final int wheelDelta;

        public DecodedReport(
                String uuid,
                String kind,
                int reportLength,
                boolean touchDown,
                int x,
                int y,
                int maxX,
                int maxY,
                float normX,
                float normY,
                boolean selectDown,
                boolean backDown,
                int buttonsMask,
                int tiltX,
                int tiltY,
                int wheelDelta) {
            this.uuid = uuid != null ? uuid : "";
            this.kind = kind != null ? kind : "raw";
            this.reportLength = reportLength;
            this.touchDown = touchDown;
            this.x = x;
            this.y = y;
            this.maxX = maxX;
            this.maxY = maxY;
            this.normX = normX;
            this.normY = normY;
            this.selectDown = selectDown;
            this.backDown = backDown;
            this.buttonsMask = buttonsMask;
            this.tiltX = tiltX;
            this.tiltY = tiltY;
            this.wheelDelta = wheelDelta;
        }

        public String summary() {
            String safeUuid = uuid.isEmpty() ? "none" : uuid;
            if ("touch".equals(kind)) {
                return String.format(Locale.ROOT,
                    "uuid=%s kind=touch down=%s x=%d y=%d max=%dx%d norm=%.3f,%.3f len=%d",
                    safeUuid, touchDown, x, y, maxX, maxY, normX, normY, reportLength);
            }
            if ("hardkey".equals(kind)) {
                return String.format(Locale.ROOT,
                    "uuid=%s kind=hardkey select=%s back=%s mask=0x%02X tilt=%d,%d wheel=%d len=%d",
                    safeUuid, selectDown, backDown, buttonsMask & 0xFF, tiltX, tiltY, wheelDelta, reportLength);
            }
            if ("telephony".equals(kind)) {
                return String.format(Locale.ROOT,
                    "uuid=%s kind=telephony mask=0x%02X len=%d",
                    safeUuid, buttonsMask & 0xFF, reportLength);
            }
            return String.format(Locale.ROOT,
                "uuid=%s kind=raw len=%d", safeUuid, reportLength);
        }
    }

    private final Map<String, HidDeviceInfo> devicesByUuid = new ConcurrentHashMap<>();
    private final Object stateLock = new Object();
    private long totalReports;
    private long touchReports;
    private long hardKeyReports;
    private long otherReports;
    private int loggedCount;
    private int hardKeyLoggedCount;
    private boolean firstHardKeyLogged;
    private boolean hasLastTouchState;
    private boolean lastTouchDown;
    private long lastTouchLogMs = Long.MIN_VALUE;
    private boolean hasLastHardKeyState;
    private int lastHardKeyMask;
    private long lastOtherLogMs = Long.MIN_VALUE;

    /**
     * Parses a USB HID report descriptor and classifies the device as {@code touch}, {@code hardkey},
     * or {@code unknown}, extracting X/Y logical maximums for touch digitizers.
     */
    public static HidDeviceInfo parseDevice(
            String uuid,
            String name,
            String displayUuid,
            int vendorId,
            int productId,
            byte[] descriptor) {
        int descLen = descriptor != null ? descriptor.length : 0;
        boolean digitizerTouch = false;
        boolean hardKeyController = false;
        boolean telephonyController = false;
        int usagePage = 0;
        int logicalMax = 0;
        int maxX = 0;
        int maxY = 0;
        List<int[]> pendingUsages = new ArrayList<>();

        if (descriptor != null && descriptor.length > 0) {
            int idx = 0;
            while (idx < descriptor.length) {
                int prefix = descriptor[idx] & 0xFF;
                idx++;
                if (prefix == 0xFE) {
                    // Long HID item: 1 byte dataSize + 1 byte longItemTag + dataSize bytes
                    if (idx + 2 > descriptor.length) break;
                    int longLen = descriptor[idx] & 0xFF;
                    idx += 2;
                    if (idx + longLen > descriptor.length) break;
                    idx += longLen;
                    continue;
                }
                int sizeCode = prefix & 0x03;
                int itemSize = (sizeCode == 3) ? 4 : sizeCode;
                if (idx + itemSize > descriptor.length) break;

                int val = readUnsignedLittleEndian(descriptor, idx, itemSize);
                int itemType = (prefix >> 2) & 0x03;
                int itemTag = (prefix >> 4) & 0x0F;
                idx += itemSize;

                if (itemType == 1) { // Global
                    if (itemTag == 0x0) { // Usage Page
                        usagePage = val;
                    } else if (itemTag == 0x2) { // Logical Maximum
                        logicalMax = val;
                    }
                } else if (itemType == 2) { // Local
                    if (itemTag == 0x0) { // Usage
                        pendingUsages.add(new int[] { usagePage, val });
                        if (usagePage == 0x0D && (val == 0x04 || val == 0x22)) {
                            digitizerTouch = true;
                        } else if (usagePage == 0x01 && val == 0x08) {
                            hardKeyController = true;
                        } else if (usagePage == Iap2MediaHidHelper.USAGE_PAGE_TELEPHONY) {
                            telephonyController = true;
                        }
                    }
                } else if (itemType == 0) { // Main
                    if (itemTag == 0x8) { // Input
                        for (int[] u : pendingUsages) {
                            if (u[0] == 0x01 && u[1] == 0x30 && logicalMax > 0) {
                                maxX = logicalMax;
                            } else if (u[0] == 0x01 && u[1] == 0x31 && logicalMax > 0) {
                                maxY = logicalMax;
                            } else if (u[0] == 0x09 || u[0] == 0x0C) {
                                hardKeyController = true;
                            }
                        }
                    }
                    pendingUsages.clear();
                }
            }
        }

        String safeName = name != null ? name.trim() : "";
        String lowerName = safeName.toLowerCase(Locale.ROOT);
        String kind;
        if (digitizerTouch) {
            kind = "touch";
        } else if (hardKeyController) {
            kind = "hardkey";
        } else if (telephonyController) {
            kind = "telephony";
        } else if (lowerName.contains("touch")) {
            kind = "touch";
        } else if (lowerName.contains("key") || lowerName.contains("knob") || lowerName.contains("dial")) {
            kind = "hardkey";
        } else {
            kind = "unknown";
        }

        int finalMaxX = "touch".equals(kind) ? (maxX > 0 ? maxX : DEFAULT_TOUCH_MAX_X) : 0;
        int finalMaxY = "touch".equals(kind) ? (maxY > 0 ? maxY : DEFAULT_TOUCH_MAX_Y) : 0;
        return new HidDeviceInfo(uuid, safeName, displayUuid, vendorId, productId, kind, finalMaxX, finalMaxY, descLen);
    }

    private static int readUnsignedLittleEndian(byte[] buf, int off, int len) {
        int val = 0;
        for (int i = 0; i < len; i++) {
            val |= (buf[off + i] & 0xFF) << (8 * i);
        }
        return val;
    }

    public void registerDevices(List<HidDeviceInfo> devices) {
        if (devices == null) return;
        for (HidDeviceInfo dev : devices) {
            if (dev != null && !dev.uuid.isEmpty()) {
                devicesByUuid.put(dev.uuid, dev);
            }
        }
    }

    public HidDeviceInfo getDevice(String uuid) {
        if (uuid == null) return null;
        return devicesByUuid.get(uuid);
    }

    /** Returns all registered HID devices matching {@code targetKind} (for example {@code "hardkey"}). */
    public List<HidDeviceInfo> getDevicesByKind(String targetKind) {
        if (targetKind == null) return Collections.emptyList();
        List<HidDeviceInfo> matches = new ArrayList<>();
        for (HidDeviceInfo dev : devicesByUuid.values()) {
            if (targetKind.equals(dev.kind)) {
                matches.add(dev);
            }
        }
        return matches;
    }

    /** Decodes a raw HID report using registered descriptor geometry, or safe fallback heuristics. */
    public DecodedReport decode(String uuid, byte[] report) {
        String safeUuid = uuid != null ? uuid : "";
        int len = report != null ? report.length : 0;
        if (report == null || len == 0) {
            return new DecodedReport(safeUuid, "raw", 0, false, 0, 0, 0, 0, 0f, 0f, false, false, 0, 0, 0, 0);
        }

        HidDeviceInfo dev = safeUuid.isEmpty() ? null : devicesByUuid.get(safeUuid);
        String devKind = dev != null ? dev.kind : "unknown";

        boolean treatAsTouch = "touch".equals(devKind)
            || ("unknown".equals(devKind) && len == 5 && (report[0] & 0xFE) == 0);
        if (treatAsTouch && len >= 5) {
            int maxX = (dev != null && dev.maxX > 0) ? dev.maxX : DEFAULT_TOUCH_MAX_X;
            int maxY = (dev != null && dev.maxY > 0) ? dev.maxY : DEFAULT_TOUCH_MAX_Y;
            boolean down = (report[0] & 0x01) != 0;
            int x = (report[1] & 0xFF) | ((report[2] & 0xFF) << 8);
            int y = (report[3] & 0xFF) | ((report[4] & 0xFF) << 8);
            float normX = clamp01(maxX > 0 ? (float) x / (float) maxX : 0f);
            float normY = clamp01(maxY > 0 ? (float) y / (float) maxY : 0f);
            return new DecodedReport(safeUuid, "touch", len, down, x, y, maxX, maxY, normX, normY,
                false, false, 0, 0, 0, 0);
        }

        boolean treatAsHardKey = "hardkey".equals(devKind);
        if (treatAsHardKey && len >= 4) {
            int buttonsMask = report[0] & 0xFF;
            boolean selectDown = (buttonsMask & 0x01) != 0;
            boolean backDown = (buttonsMask & 0x04) != 0;
            int tiltX = report[1];
            int tiltY = report[2];
            int wheelDelta = report[3];
            return new DecodedReport(safeUuid, "hardkey", len, false, 0, 0, 0, 0, 0f, 0f,
                selectDown, backDown, buttonsMask, tiltX, tiltY, wheelDelta);
        }

        if ("telephony".equals(devKind) && len >= 1) {
            int buttonsMask = report[0] & 0xFF;
            return new DecodedReport(safeUuid, "telephony", len, false, 0, 0, 0, 0, 0f, 0f,
                false, false, buttonsMask, 0, 0, 0);
        }

        return new DecodedReport(safeUuid, "raw", len, false, 0, 0, 0, 0, 0f, 0f,
            false, false, 0, 0, 0, 0);
    }

    /**
     * Decodes a report, emits {@code RTSP_HID_FIRST_REPORT} / rate-limited {@code RTSP_HID_REPORT},
     * and dispatches it to an optional consumer. Never throws on malformed input or listener errors.
     */
    public DecodedReport onReport(
            String pathTag,
            String uuid,
            byte[] report,
            long nowMs,
            ProbeSession.Log log,
            Consumer<DecodedReport> listener) {
        DecodedReport decoded = decode(uuid, report);
        boolean emitFirst;
        boolean emitFirstHardKey = false;
        boolean emitLog = false;
        synchronized (stateLock) {
            totalReports++;
            if ("touch".equals(decoded.kind)) {
                touchReports++;
            } else if ("hardkey".equals(decoded.kind)) {
                hardKeyReports++;
            } else {
                otherReports++;
            }
            emitFirst = (totalReports == 1L);

            if ("touch".equals(decoded.kind)) {
                if (loggedCount < MAX_HID_EVENT_LOGS) {
                    boolean edge = !hasLastTouchState || (decoded.touchDown != lastTouchDown);
                    boolean moveDue = decoded.touchDown && (nowMs - lastTouchLogMs >= MOVE_LOG_THROTTLE_MS);
                    if (edge || moveDue) {
                        emitLog = true;
                        hasLastTouchState = true;
                        lastTouchDown = decoded.touchDown;
                        lastTouchLogMs = nowMs;
                        loggedCount++;
                    }
                }
            } else if ("hardkey".equals(decoded.kind)) {
                if (!firstHardKeyLogged) {
                    firstHardKeyLogged = true;
                    emitFirstHardKey = true;
                }
                if (hardKeyLoggedCount < MAX_HARDKEY_EVENT_LOGS) {
                    boolean changed = !hasLastHardKeyState
                        || decoded.buttonsMask != lastHardKeyMask
                        || decoded.tiltX != 0
                        || decoded.tiltY != 0
                        || decoded.wheelDelta != 0;
                    if (changed) {
                        emitLog = true;
                        hasLastHardKeyState = true;
                        lastHardKeyMask = decoded.buttonsMask;
                        hardKeyLoggedCount++;
                    }
                }
            } else {
                if (!firstHardKeyLogged) {
                    firstHardKeyLogged = true;
                    emitFirstHardKey = true;
                }
                if (hardKeyLoggedCount < MAX_HARDKEY_EVENT_LOGS
                        && (lastOtherLogMs == Long.MIN_VALUE
                            || (nowMs - lastOtherLogMs >= MOVE_LOG_THROTTLE_MS))) {
                    emitLog = true;
                    lastOtherLogMs = nowMs;
                    hardKeyLoggedCount++;
                }
            }
        }

        String safePath = (pathTag != null && !pathTag.isEmpty()) ? pathTag : "unknown";
        String rawHexSuffix = "raw".equals(decoded.kind)
            ? (" hex=" + formatHexPrefix(report, MAX_RAW_HEX_BYTES))
            : "";
        if (log != null) {
            if (emitFirst) {
                log.event("RTSP_HID_FIRST_REPORT", "path=" + safePath + " " + decoded.summary() + rawHexSuffix);
            }
            if (emitFirstHardKey) {
                log.event("RTSP_HID_FIRST_HARDKEY", "path=" + safePath + " " + decoded.summary() + rawHexSuffix);
            }
            if (emitLog) {
                log.event("RTSP_HID_REPORT", "path=" + safePath + " " + decoded.summary() + rawHexSuffix);
            }
        }
        if (listener != null) {
            try {
                listener.accept(decoded);
            } catch (Throwable ignored) {}
        }
        return decoded;
    }

    public long getTotalReports() {
        synchronized (stateLock) {
            return totalReports;
        }
    }

    public long getTouchReports() {
        synchronized (stateLock) {
            return touchReports;
        }
    }

    public long getHardKeyReports() {
        synchronized (stateLock) {
            return hardKeyReports;
        }
    }

    public int getLoggedCount() {
        synchronized (stateLock) {
            return loggedCount;
        }
    }

    public String summaryStats() {
        synchronized (stateLock) {
            return String.format(Locale.ROOT,
                "devices=%d total=%d touch=%d hardkey=%d other=%d logged=%d hardkey_logged=%d",
                devicesByUuid.size(), totalReports, touchReports, hardKeyReports, otherReports,
                loggedCount, hardKeyLoggedCount);
        }
    }

    private static String formatHexPrefix(byte[] report, int maxBytes) {
        if (report == null || report.length == 0 || maxBytes <= 0) {
            return "none";
        }
        int limit = Math.min(report.length, maxBytes);
        StringBuilder sb = new StringBuilder(limit * 2 + 3);
        for (int i = 0; i < limit; i++) {
            int b = report[i] & 0xFF;
            if (b < 16) sb.append('0');
            sb.append(Integer.toHexString(b));
        }
        if (report.length > limit) {
            sb.append("...");
        }
        return sb.toString();
    }

    private static float clamp01(float v) {
        if (v < 0f) return 0f;
        if (v > 1f) return 1f;
        return v;
    }
}
