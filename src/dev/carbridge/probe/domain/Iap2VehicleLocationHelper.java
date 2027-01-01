// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Pure-Java iAP2 Vehicle Location &amp; Wheel Speed helper ({@code 0xFFFA StartLocationInformation},
 * {@code 0xFFFB LocationInformation}, {@code 0xFFFC StopLocationInformation}).
 *
 * <p>Supports GGA (selector 1), RMC (selector 2), and Apple/BMW {@code $PASCD} wheel-speed + gear
 * sentences (selector 4). Raw NMEA strings and geographic coordinates are kept strictly in memory
 * and are NEVER emitted by {@link LocationSession#sanitizedSummary()} or {@link Object#toString()}.
 */
public final class Iap2VehicleLocationHelper {

    public static final int MSG_START_LOCATION_INFORMATION = 0xFFFA;
    public static final int MSG_LOCATION_INFORMATION = 0xFFFB;
    public static final int MSG_STOP_LOCATION_INFORMATION = 0xFFFC;

    public static final int IDENT_PARAM_LOCATION_COMPONENT = 22;
    public static final int COMPONENT_FLAG_GGA = 17;
    public static final int COMPONENT_FLAG_RMC = 18;
    public static final int COMPONENT_FLAG_PASCD = 20;

    public static final int SELECTOR_GGA = 1;
    public static final int SELECTOR_RMC = 2;
    public static final int SELECTOR_PASCD = 4;

    public static final int MASK_GGA = 1 << 0;
    public static final int MASK_RMC = 1 << 1;
    public static final int MASK_PASCD = 1 << 2;

    private static final int MAX_BODY_BYTES = 4096;
    private static final int MAX_PARAM_BYTES = 1024;
    private static final int MAX_SENTENCE_LEN = 160;
    private static final int MAX_WHEEL_SAMPLES = 32;
    private static final long FIX_LIFETIME_MS = 10_000L;
    private static final long SPEED_LIFETIME_MS = 5_000L;

    private Iap2VehicleLocationHelper() {}

    /** Builds an iAP2 {@code 0xFFFA StartLocationInformation} Control Session payload for {@code selectorMask}. */
    public static byte[] buildStartLocationControlPayload(int selectorMask) {
        int effective = selectorMask & (MASK_GGA | MASK_RMC | MASK_PASCD);
        if (effective == 0) {
            return null;
        }
        ByteArrayOutputStream params = new ByteArrayOutputStream(16);
        if ((effective & MASK_GGA) != 0) {
            writeEmptyTlv(params, SELECTOR_GGA);
        }
        if ((effective & MASK_RMC) != 0) {
            writeEmptyTlv(params, SELECTOR_RMC);
        }
        if ((effective & MASK_PASCD) != 0) {
            writeEmptyTlv(params, SELECTOR_PASCD);
        }
        return wrapControlPayload(MSG_START_LOCATION_INFORMATION, params.toByteArray());
    }

    /** Builds an iAP2 {@code 0xFFFC StopLocationInformation} Control Session payload. */
    public static byte[] buildStopLocationControlPayload() {
        return wrapControlPayload(MSG_STOP_LOCATION_INFORMATION, new byte[0]);
    }

    /** Formats a human-readable, sanitized selector list such as {@code "[1,2,4]"}. */
    public static String describeSelectorMask(int mask) {
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        if ((mask & MASK_GGA) != 0) {
            sb.append(SELECTOR_GGA);
            first = false;
        }
        if ((mask & MASK_RMC) != 0) {
            if (!first) sb.append(',');
            sb.append(SELECTOR_RMC);
            first = false;
        }
        if ((mask & MASK_PASCD) != 0) {
            if (!first) sb.append(',');
            sb.append(SELECTOR_PASCD);
        }
        sb.append(']');
        return sb.toString();
    }

    /**
     * Extracts {@code LocationInformationComponent} (TLV 22) NMEA selector flags (17=GGA, 18=RMC,
     * 20=PASCD) from a complete {@code 0x1D01 IdentificationInformation} control message.
     */
    public static int parseLocationSelectorMaskFromIdentification(byte[] data, int offset, int size) {
        if (data == null || offset < 0 || size < 6 || offset > data.length - size) {
            return 0;
        }
        if ((data[offset] & 0xFF) != 0x40 || (data[offset + 1] & 0xFF) != 0x40) {
            return 0;
        }
        int msgId = ((data[offset + 4] & 0xFF) << 8) | (data[offset + 5] & 0xFF);
        if (msgId != 0x1D01) {
            return 0;
        }
        int declared = ((data[offset + 2] & 0xFF) << 8) | (data[offset + 3] & 0xFF);
        int limit = offset + Math.min(size, declared);
        int pos = offset + 6;
        int mask = 0;
        while (pos + 4 <= limit) {
            int tlvLen = ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
            int tlvId = ((data[pos + 2] & 0xFF) << 8) | (data[pos + 3] & 0xFF);
            if (tlvLen < 4 || pos + tlvLen > limit) {
                break;
            }
            if (tlvId == IDENT_PARAM_LOCATION_COMPONENT) {
                mask |= parseLocationComponentSubTlvs(data, pos + 4, tlvLen - 4);
            }
            pos += tlvLen;
        }
        return mask;
    }

    public static int parseLocationComponentSubTlvs(byte[] data, int offset, int size) {
        if (data == null || offset < 0 || size < 4 || offset > data.length - size) {
            return 0;
        }
        int end = offset + size;
        int pos = offset;
        int mask = 0;
        while (pos + 4 <= end) {
            int subLen = ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
            int subId = ((data[pos + 2] & 0xFF) << 8) | (data[pos + 3] & 0xFF);
            if (subLen < 4 || pos + subLen > end) {
                break;
            }
            if (subLen == 4) {
                if (subId == COMPONENT_FLAG_GGA) mask |= MASK_GGA;
                else if (subId == COMPONENT_FLAG_RMC) mask |= MASK_RMC;
                else if (subId == COMPONENT_FLAG_PASCD) mask |= MASK_PASCD;
            }
            pos += subLen;
        }
        return mask;
    }

    /** Immutable in-memory snapshot; {@link #toString()} intentionally omits coordinates. */
    public static final class VehicleLocationSnapshot {
        public final boolean hasFix;
        public final double latitudeDeg;
        public final double longitudeDeg;
        public final double altitudeM;
        public final boolean hasAltitude;
        public final double gnssSpeedMps;
        public final boolean hasGnssSpeed;
        public final double bearingDeg;
        public final boolean hasBearing;
        public final int fixQuality;
        public final int satellitesUsed;
        public final double hdop;
        public final boolean hasHdop;
        public final long fixReceivedAtMs;

        public final boolean hasWheelSpeed;
        public final double wheelSpeedMps;
        public final char gear;
        public final long wheelReceivedAtMs;

        VehicleLocationSnapshot(
                boolean hasFix, double latitudeDeg, double longitudeDeg,
                double altitudeM, boolean hasAltitude,
                double gnssSpeedMps, boolean hasGnssSpeed,
                double bearingDeg, boolean hasBearing,
                int fixQuality, int satellitesUsed,
                double hdop, boolean hasHdop, long fixReceivedAtMs,
                boolean hasWheelSpeed, double wheelSpeedMps, char gear, long wheelReceivedAtMs) {
            this.hasFix = hasFix;
            this.latitudeDeg = latitudeDeg;
            this.longitudeDeg = longitudeDeg;
            this.altitudeM = altitudeM;
            this.hasAltitude = hasAltitude;
            this.gnssSpeedMps = gnssSpeedMps;
            this.hasGnssSpeed = hasGnssSpeed;
            this.bearingDeg = bearingDeg;
            this.hasBearing = hasBearing;
            this.fixQuality = fixQuality;
            this.satellitesUsed = satellitesUsed;
            this.hdop = hdop;
            this.hasHdop = hasHdop;
            this.fixReceivedAtMs = fixReceivedAtMs;
            this.hasWheelSpeed = hasWheelSpeed;
            this.wheelSpeedMps = wheelSpeedMps;
            this.gear = gear;
            this.wheelReceivedAtMs = wheelReceivedAtMs;
        }

        @Override
        public String toString() {
            return "VehicleLocationSnapshot(hasFix=" + hasFix
                + ",fixQ=" + fixQuality
                + ",sats=" + satellitesUsed
                + ",hasWheel=" + hasWheelSpeed
                + ",gear=" + gear + ")";
        }
    }

    /** Stateful per-session {@code 0xFFFB} NMEA &amp; {@code $PASCD} receiver. */
    public static final class LocationSession {
        private int requestedMask = 0;
        private long rxFrames = 0L;
        private long ggaCount = 0L;
        private long rmcCount = 0L;
        private long pascdCount = 0L;
        private long checksumRejected = 0L;

        private boolean hasFix = false;
        private double latDeg = 0.0;
        private double lonDeg = 0.0;
        private double altitudeM = 0.0;
        private boolean hasAltitude = false;
        private double gnssSpeedMps = 0.0;
        private boolean hasGnssSpeed = false;
        private double bearingDeg = 0.0;
        private boolean hasBearing = false;
        private int fixQuality = 0;
        private int satellitesUsed = 0;
        private double hdop = 0.0;
        private boolean hasHdop = false;
        private long fixReceivedAtMs = 0L;

        private boolean hasWheelSpeed = false;
        private double wheelSpeedMps = 0.0;
        private char gear = '?';
        private long wheelReceivedAtMs = 0L;

        public synchronized void setRequestedMask(int mask) {
            this.requestedMask = mask & (MASK_GGA | MASK_RMC | MASK_PASCD);
        }

        public synchronized int getRequestedMask() {
            return requestedMask;
        }

        public synchronized void reset() {
            requestedMask = 0;
            rxFrames = 0L;
            ggaCount = 0L;
            rmcCount = 0L;
            pascdCount = 0L;
            checksumRejected = 0L;
            clearFix();
            clearWheelSpeed();
        }

        public synchronized boolean onLocationInformation(byte[] data, int offset, int size, long nowMs) {
            if (data == null || offset < 0 || size < 6 || offset > data.length - size) {
                return false;
            }
            if ((data[offset] & 0xFF) != 0x40 || (data[offset + 1] & 0xFF) != 0x40) {
                return false;
            }
            int msgId = ((data[offset + 4] & 0xFF) << 8) | (data[offset + 5] & 0xFF);
            if (msgId != MSG_LOCATION_INFORMATION) {
                return false;
            }
            int declared = ((data[offset + 2] & 0xFF) << 8) | (data[offset + 3] & 0xFF);
            int bodyLen = Math.min(size, declared) - 6;
            if (bodyLen <= 0 || bodyLen > MAX_BODY_BYTES) {
                return false;
            }
            rxFrames++;
            int pos = offset + 6;
            int end = pos + bodyLen;
            boolean parsedAny = false;
            while (pos + 4 <= end) {
                int tlvLen = ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
                int tlvId = ((data[pos + 2] & 0xFF) << 8) | (data[pos + 3] & 0xFF);
                if (tlvLen < 4 || pos + tlvLen > end) {
                    break;
                }
                int valLen = tlvLen - 4;
                if (tlvId == 0 && valLen >= 2 && valLen <= MAX_PARAM_BYTES && data[pos + 4 + valLen - 1] == 0) {
                    int textLen = valLen - 1;
                    if (isPrintableAsciiNmea(data, pos + 4, textLen)) {
                        String block = new String(data, pos + 4, textLen, StandardCharsets.US_ASCII);
                        String[] lines = block.split("\\r?\\n");
                        for (String line : lines) {
                            if (receiveSentence(line.trim(), nowMs)) {
                                parsedAny = true;
                            }
                        }
                    }
                }
                pos += tlvLen;
            }
            return parsedAny;
        }

        public synchronized void expire(long nowMs) {
            if (hasFix && (nowMs - fixReceivedAtMs) >= FIX_LIFETIME_MS) {
                clearFix();
            }
            if (hasWheelSpeed && (nowMs - wheelReceivedAtMs) >= SPEED_LIFETIME_MS) {
                clearWheelSpeed();
            }
        }

        public synchronized VehicleLocationSnapshot snapshot() {
            return new VehicleLocationSnapshot(
                hasFix, latDeg, lonDeg,
                altitudeM, hasAltitude,
                gnssSpeedMps, hasGnssSpeed,
                bearingDeg, hasBearing,
                fixQuality, satellitesUsed,
                hdop, hasHdop, fixReceivedAtMs,
                hasWheelSpeed, wheelSpeedMps, gear, wheelReceivedAtMs);
        }

        public synchronized long getRxFrames() { return rxFrames; }
        public synchronized long getGgaCount() { return ggaCount; }
        public synchronized long getRmcCount() { return rmcCount; }
        public synchronized long getPascdCount() { return pascdCount; }
        public synchronized long getChecksumRejected() { return checksumRejected; }

        /** Sanitized telemetry summary: NEVER contains latitude, longitude, or raw NMEA text. */
        public synchronized String sanitizedSummary() {
            String hdopStr = hasHdop ? String.format(Locale.ROOT, "%.1f", hdop) : "na";
            String wheelKmh = hasWheelSpeed ? String.format(Locale.ROOT, "%.1f", wheelSpeedMps * 3.6) : "na";
            String gnssKmh = hasGnssSpeed ? String.format(Locale.ROOT, "%.1f", gnssSpeedMps * 3.6) : "na";
            return String.format(Locale.ROOT,
                "rx=%d gga=%d rmc=%d pascd=%d bad_cs=%d fix=%s q=%d sats=%d hdop=%s gnss_kmh=%s wheel=%s wheel_kmh=%s gear=%c",
                rxFrames, ggaCount, rmcCount, pascdCount, checksumRejected,
                hasFix, fixQuality, satellitesUsed, hdopStr, gnssKmh,
                hasWheelSpeed, wheelKmh, gear);
        }

        private boolean receiveSentence(String sentence, long nowMs) {
            if (sentence == null || sentence.length() < 9 || sentence.charAt(0) != '$') {
                return false;
            }
            boolean wheelSentence = sentence.startsWith("$PASCD,");
            int limit = wheelSentence ? (MAX_PARAM_BYTES - 1) : MAX_SENTENCE_LEN;
            if (sentence.length() > limit) {
                return false;
            }
            int star = sentence.lastIndexOf('*');
            if (star != sentence.length() - 3) {
                checksumRejected++;
                return false;
            }
            int hi = Character.digit(sentence.charAt(star + 1), 16);
            int lo = Character.digit(sentence.charAt(star + 2), 16);
            if (hi < 0 || lo < 0) {
                checksumRejected++;
                return false;
            }
            int expected = (hi << 4) | lo;
            int xor = 0;
            for (int i = 1; i < star; i++) {
                xor ^= (sentence.charAt(i) & 0xFF);
            }
            if (xor != expected) {
                checksumRejected++;
                return false;
            }
            String payload = sentence.substring(1, star);
            String[] fields = payload.split(",", -1);
            if (wheelSentence) {
                return parsePascd(fields, nowMs);
            }
            if (fields.length < 10) {
                return false;
            }
            String header = fields[0];
            if (header.length() != 5 || !isSupportedTalker(header.substring(0, 2))) {
                return false;
            }
            String kind = header.substring(2);
            if ("GGA".equals(kind)) {
                return parseGga(fields, nowMs);
            }
            if ("RMC".equals(kind)) {
                return parseRmc(fields, nowMs);
            }
            return false;
        }

        private boolean parseGga(String[] fields, long nowMs) {
            int q = parseNonNegInt(fields[6], -1);
            if (q < 0 || q > 6) {
                return false;
            }
            ggaCount++;
            if (q == 0) {
                clearFix();
                return true;
            }
            Double lat = parseCoordinate(fields[2], fields[3], 2, "N", "S", 90);
            Double lon = parseCoordinate(fields[4], fields[5], 3, "E", "W", 180);
            if (lat == null || lon == null) {
                return false;
            }
            hasFix = true;
            latDeg = lat;
            lonDeg = lon;
            fixQuality = q;
            int sats = parseNonNegInt(fields[7], -1);
            if (sats >= 0 && sats <= 128) {
                satellitesUsed = sats;
            }
            Double parsedHdop = parseFiniteDouble(fields[8]);
            if (parsedHdop != null && parsedHdop >= 0.0 && parsedHdop <= 100.0) {
                hdop = parsedHdop;
                hasHdop = true;
            }
            if (fields.length > 10 && "M".equals(fields[10])) {
                Double alt = parseFiniteDouble(fields[9]);
                if (alt != null) {
                    altitudeM = alt;
                    hasAltitude = true;
                }
            }
            fixReceivedAtMs = nowMs;
            return true;
        }

        private boolean parseRmc(String[] fields, long nowMs) {
            String status = fields[2];
            if (!"A".equals(status) && !"V".equals(status)) {
                return false;
            }
            rmcCount++;
            if ("V".equals(status)) {
                clearFix();
                return true;
            }
            if (fields.length > 12) {
                String mode = fields[12];
                if ("N".equals(mode) || "S".equals(mode) || "M".equals(mode)) {
                    clearFix();
                    return true;
                }
            }
            Double lat = parseCoordinate(fields[3], fields[4], 2, "N", "S", 90);
            Double lon = parseCoordinate(fields[5], fields[6], 3, "E", "W", 180);
            if (lat == null || lon == null) {
                return false;
            }
            hasFix = true;
            latDeg = lat;
            lonDeg = lon;
            if (fixQuality == 0) {
                fixQuality = 1;
            }
            Double knots = parseFiniteDouble(fields[7]);
            if (knots != null && knots >= 0.0) {
                gnssSpeedMps = knots * (1852.0 / 3600.0);
                hasGnssSpeed = true;
            }
            Double course = parseFiniteDouble(fields[8]);
            if (course != null && course >= 0.0 && course < 360.0) {
                bearingDeg = course;
                hasBearing = true;
            }
            fixReceivedAtMs = nowMs;
            return true;
        }

        private boolean parsePascd(String[] fields, long nowMs) {
            if (fields.length < 8 || !"C".equals(fields[2]) || !"0".equals(fields[4])) {
                return false;
            }
            if (fields[3].length() != 1) {
                return false;
            }
            char parsedGear = fields[3].charAt(0);
            if (parsedGear != 'P' && parsedGear != 'R' && parsedGear != 'N' && parsedGear != 'D') {
                return false;
            }
            Double monoSec = parseFiniteDouble(fields[1]);
            if (monoSec == null || monoSec < 0.0) {
                return false;
            }
            int count = parseNonNegInt(fields[5], -1);
            if (count < 1 || count > MAX_WHEEL_SAMPLES || fields.length != 6 + count * 2) {
                return false;
            }
            double lastOffset = 0.0;
            double lastSpeed = 0.0;
            for (int i = 0; i < count; i++) {
                Double off = parseFiniteDouble(fields[6 + i * 2]);
                Double spd = parseFiniteDouble(fields[7 + i * 2]);
                if (off == null || spd == null || off < lastOffset || spd < 0.0) {
                    return false;
                }
                lastOffset = off;
                lastSpeed = spd;
            }
            pascdCount++;
            hasWheelSpeed = true;
            wheelSpeedMps = lastSpeed;
            gear = parsedGear;
            wheelReceivedAtMs = nowMs;
            return true;
        }

        private void clearFix() {
            hasFix = false;
            latDeg = 0.0;
            lonDeg = 0.0;
            altitudeM = 0.0;
            hasAltitude = false;
            gnssSpeedMps = 0.0;
            hasGnssSpeed = false;
            bearingDeg = 0.0;
            hasBearing = false;
            fixQuality = 0;
            satellitesUsed = 0;
            hdop = 0.0;
            hasHdop = false;
            fixReceivedAtMs = 0L;
        }

        private void clearWheelSpeed() {
            hasWheelSpeed = false;
            wheelSpeedMps = 0.0;
            gear = '?';
            wheelReceivedAtMs = 0L;
        }
    }

    private static boolean isSupportedTalker(String talker) {
        return "GP".equals(talker) || "GN".equals(talker) || "GA".equals(talker)
            || "GB".equals(talker) || "BD".equals(talker) || "GL".equals(talker) || "GQ".equals(talker);
    }

    private static boolean isPrintableAsciiNmea(byte[] data, int offset, int len) {
        for (int i = 0; i < len; i++) {
            int b = data[offset + i] & 0xFF;
            if ((b < 32 || b > 126) && b != 10 && b != 13) {
                return false;
            }
        }
        return true;
    }

    private static int parseNonNegInt(String s, int fallback) {
        if (s == null || s.isEmpty()) {
            return fallback;
        }
        try {
            int val = Integer.parseInt(s);
            return val >= 0 ? val : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static Double parseFiniteDouble(String s) {
        if (s == null || s.isEmpty()) {
            return null;
        }
        try {
            double v = Double.parseDouble(s);
            return Double.isFinite(v) ? v : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static Double parseCoordinate(String value, String hemi, int degDigits, String pos, String neg, int maxDeg) {
        if (value == null || value.isEmpty() || hemi == null) {
            return null;
        }
        int dot = value.indexOf('.');
        String whole = dot >= 0 ? value.substring(0, dot) : value;
        if (whole.length() != degDigits + 2) {
            return null;
        }
        for (int i = 0; i < whole.length(); i++) {
            char ch = whole.charAt(i);
            if (ch < '0' || ch > '9') return null;
        }
        if (dot >= 0) {
            for (int i = dot + 1; i < value.length(); i++) {
                char ch = value.charAt(i);
                if (ch < '0' || ch > '9') return null;
            }
        }
        int degrees = Integer.parseInt(whole.substring(0, degDigits));
        Double minutes = parseFiniteDouble(value.substring(degDigits));
        if (minutes == null || minutes < 0.0 || minutes >= 60.0) {
            return null;
        }
        if (degrees > maxDeg || (degrees == maxDeg && minutes > 0.0)) {
            return null;
        }
        double coord = degrees + (minutes / 60.0);
        if (pos.equals(hemi)) {
            return coord;
        }
        if (neg.equals(hemi)) {
            return -coord;
        }
        return null;
    }

    private static void writeEmptyTlv(ByteArrayOutputStream out, int paramId) {
        out.write(0x00);
        out.write(0x04);
        out.write((paramId >>> 8) & 0xFF);
        out.write(paramId & 0xFF);
    }

    private static byte[] wrapControlPayload(int msgId, byte[] paramBytes) {
        int totalLen = 6 + (paramBytes != null ? paramBytes.length : 0);
        byte[] out = new byte[totalLen];
        out[0] = 0x40;
        out[1] = 0x40;
        out[2] = (byte) ((totalLen >>> 8) & 0xFF);
        out[3] = (byte) (totalLen & 0xFF);
        out[4] = (byte) ((msgId >>> 8) & 0xFF);
        out[5] = (byte) (msgId & 0xFF);
        if (paramBytes != null && paramBytes.length > 0) {
            System.arraycopy(paramBytes, 0, out, 6, paramBytes.length);
        }
        return out;
    }

    /** Immutable fused vehicle fix ready for optional Android mock-location injection. */
    public static final class FusedLocationFix {
        public final double latitudeDeg;
        public final double longitudeDeg;
        public final double altitudeM;
        public final boolean hasAltitude;
        public final float speedMps;
        public final boolean hasSpeed;
        public final boolean speedFromWheel;
        public final float bearingDeg;
        public final boolean hasBearing;
        public final float accuracyM;
        public final int fixQuality;
        public final int satellitesUsed;
        public final char gear;
        public final long fixAgeMs;

        FusedLocationFix(
                double latitudeDeg, double longitudeDeg,
                double altitudeM, boolean hasAltitude,
                float speedMps, boolean hasSpeed, boolean speedFromWheel,
                float bearingDeg, boolean hasBearing,
                float accuracyM, int fixQuality, int satellitesUsed, char gear, long fixAgeMs) {
            this.latitudeDeg = latitudeDeg;
            this.longitudeDeg = longitudeDeg;
            this.altitudeM = altitudeM;
            this.hasAltitude = hasAltitude;
            this.speedMps = speedMps;
            this.hasSpeed = hasSpeed;
            this.speedFromWheel = speedFromWheel;
            this.bearingDeg = bearingDeg;
            this.hasBearing = hasBearing;
            this.accuracyM = accuracyM;
            this.fixQuality = fixQuality;
            this.satellitesUsed = satellitesUsed;
            this.gear = gear;
            this.fixAgeMs = fixAgeMs;
        }

        @Override
        public String toString() {
            return String.format(Locale.ROOT,
                "FusedLocationFix(q=%d acc=%.1fm spd=%s(wheel=%s) brg=%s gear=%c age=%dms)",
                fixQuality, accuracyM,
                hasSpeed ? String.format(Locale.ROOT, "%.1fkmh", speedMps * 3.6f) : "na",
                speedFromWheel,
                hasBearing ? String.format(Locale.ROOT, "%.0fdeg", bearingDeg) : "na",
                gear, fixAgeMs);
        }
    }

    /**
     * Pure-Java fusion policy turning raw {@link VehicleLocationSnapshot} updates into injectable
     * navigation fixes tailored to BMW iDrive 8.5 behavior:
     * <ul>
     *   <li>Rejects stale fixes older than {@value #MAX_FIX_AGE_MS} ms.</li>
     *   <li>Prefers fresh {@code $PASCD} wheel speed over RMC GNSS speed (BMW often sends {@code rmc=0}).</li>
     *   <li>Maps GGA {@code q=6} dead-reckoning fixes to conservative accuracy ({@code >= 12m}).</li>
     *   <li>Synthesizes bearing from consecutive moving GGA fixes when RMC bearing is absent.</li>
     * </ul>
     */
    public static final class VehicleLocationFuser {
        public static final long MAX_FIX_AGE_MS = 3_000L;
        public static final long MAX_WHEEL_AGE_MS = 3_000L;
        public static final double MIN_BEARING_DISTANCE_M = 2.0;
        public static final double MIN_BEARING_SPEED_MPS = 0.5;
        public static final double HIGH_SPEED_LEAD_SEC = 0.18;
        public static final double MIN_LEAD_SPEED_MPS = 5.0;
        private static final double BEARING_EMA_ALPHA = 0.65;
        private static final double BEARING_SMOOTH_MIN_SPEED_MPS = 3.0;
        private static final double BEARING_SMOOTH_MAX_DELTA_DEG = 45.0;

        private boolean hasAnchor = false;
        private double anchorLatDeg = 0.0;
        private double anchorLonDeg = 0.0;
        private boolean hasLastBearing = false;
        private float lastBearingDeg = 0.0f;

        public synchronized void reset() {
            hasAnchor = false;
            anchorLatDeg = 0.0;
            anchorLonDeg = 0.0;
            hasLastBearing = false;
            lastBearingDeg = 0.0f;
        }

        public synchronized FusedLocationFix fuse(VehicleLocationSnapshot snap, long nowMs) {
            if (snap == null || !snap.hasFix) {
                return null;
            }
            if (snap.fixReceivedAtMs <= 0L || nowMs < snap.fixReceivedAtMs) {
                return null;
            }
            long fixAgeMs = nowMs - snap.fixReceivedAtMs;
            if (fixAgeMs > MAX_FIX_AGE_MS) {
                return null;
            }
            if (!Double.isFinite(snap.latitudeDeg) || !Double.isFinite(snap.longitudeDeg)
                    || Math.abs(snap.latitudeDeg) > 90.0 || Math.abs(snap.longitudeDeg) > 180.0) {
                return null;
            }

            boolean wheelFresh = snap.hasWheelSpeed
                && snap.wheelReceivedAtMs > 0L
                && nowMs >= snap.wheelReceivedAtMs
                && (nowMs - snap.wheelReceivedAtMs) <= MAX_WHEEL_AGE_MS
                && Double.isFinite(snap.wheelSpeedMps)
                && snap.wheelSpeedMps >= 0.0;

            boolean hasSpeed = false;
            boolean speedFromWheel = false;
            float speedMps = 0.0f;
            if (wheelFresh) {
                hasSpeed = true;
                speedFromWheel = true;
                speedMps = (float) snap.wheelSpeedMps;
            } else if (snap.hasGnssSpeed && Double.isFinite(snap.gnssSpeedMps) && snap.gnssSpeedMps >= 0.0) {
                hasSpeed = true;
                speedMps = (float) snap.gnssSpeedMps;
            }

            boolean hasBearing = false;
            float bearingDeg = 0.0f;
            if (snap.hasBearing && Double.isFinite(snap.bearingDeg)
                    && snap.bearingDeg >= 0.0 && snap.bearingDeg < 360.0) {
                hasBearing = true;
                bearingDeg = (float) snap.bearingDeg;
                hasLastBearing = true;
                lastBearingDeg = bearingDeg;
            } else {
                if (hasAnchor) {
                    double distM = haversineMeters(anchorLatDeg, anchorLonDeg, snap.latitudeDeg, snap.longitudeDeg);
                    boolean moving = !hasSpeed || speedMps >= MIN_BEARING_SPEED_MPS;
                    if (distM >= MIN_BEARING_DISTANCE_M && moving) {
                        float computed = (float) initialBearingDegrees(
                            anchorLatDeg, anchorLonDeg, snap.latitudeDeg, snap.longitudeDeg);
                        if (hasLastBearing && hasSpeed && speedMps >= BEARING_SMOOTH_MIN_SPEED_MPS) {
                            double delta = ((computed - lastBearingDeg + 540.0) % 360.0) - 180.0;
                            if (Math.abs(delta) < BEARING_SMOOTH_MAX_DELTA_DEG) {
                                computed = (float) ((lastBearingDeg + BEARING_EMA_ALPHA * delta + 360.0) % 360.0);
                            }
                        }
                        hasLastBearing = true;
                        lastBearingDeg = computed;
                        anchorLatDeg = snap.latitudeDeg;
                        anchorLonDeg = snap.longitudeDeg;
                    }
                } else {
                    hasAnchor = true;
                    anchorLatDeg = snap.latitudeDeg;
                    anchorLonDeg = snap.longitudeDeg;
                }
                if (hasLastBearing) {
                    hasBearing = true;
                    bearingDeg = lastBearingDeg;
                }
            }

            float accuracyM;
            if (snap.fixQuality == 6) {
                double base = snap.hasHdop ? Math.max(12.0, snap.hdop * 5.0) : 12.0;
                accuracyM = (float) Math.min(50.0, base);
            } else if (snap.hasHdop && snap.hdop > 0.0) {
                accuracyM = (float) Math.max(3.0, Math.min(50.0, snap.hdop * 4.0));
            } else {
                accuracyM = 8.0f;
            }

            double outLat = snap.latitudeDeg;
            double outLon = snap.longitudeDeg;
            if (speedFromWheel && speedMps >= MIN_LEAD_SPEED_MPS && hasBearing) {
                double leadDistM = speedMps * HIGH_SPEED_LEAD_SEC;
                double brgRad = Math.toRadians(bearingDeg);
                double latRad = Math.toRadians(outLat);
                double dLatDeg = Math.toDegrees((leadDistM * Math.cos(brgRad)) / 6_371_000.0);
                double cosLat = Math.max(0.01, Math.cos(latRad));
                double dLonDeg = Math.toDegrees((leadDistM * Math.sin(brgRad)) / (6_371_000.0 * cosLat));
                outLat = Math.max(-90.0, Math.min(90.0, outLat + dLatDeg));
                outLon = Math.max(-180.0, Math.min(180.0, outLon + dLonDeg));
            }

            return new FusedLocationFix(
                outLat, outLon,
                snap.altitudeM, snap.hasAltitude,
                speedMps, hasSpeed, speedFromWheel,
                bearingDeg, hasBearing,
                accuracyM, snap.fixQuality, snap.satellitesUsed, snap.gear, fixAgeMs);
        }
    }

    public static final long DR_MAX_HOLD_MS = 45_000L;
    public static final float PARKED_DR_SPEED_THRESHOLD_MPS = 0.25f;

    /**
     * Returns {@code true} when pure dead-reckoning ({@code fixQuality == 6}) vehicle GNSS fixes
     * should be paused in favor of native phone GNSS: immediately while parked still in
     * {@code P}, or after {@link #DR_MAX_HOLD_MS} continuously in {@code q=6} while driving.
     */
    public static boolean shouldPauseDrInjection(
            int fixQuality,
            char gear,
            boolean hasSpeed,
            float speedMps,
            long consecutiveDrSinceMs,
            long nowMs) {
        if (fixQuality != 6) {
            return false;
        }
        boolean parkedStill = (gear == 'P' || gear == 'p')
            && (!hasSpeed || speedMps <= PARKED_DR_SPEED_THRESHOLD_MPS);
        if (parkedStill) {
            return true;
        }
        return consecutiveDrSinceMs > 0L
            && nowMs >= consecutiveDrSinceMs
            && (nowMs - consecutiveDrSinceMs) >= DR_MAX_HOLD_MS;
    }

    /** Coordinate datum detected for incoming vehicle iAP2 {@code $GPGGA}/{@code $GPRMC} fixes. */
    public enum GnssDatumMode {
        AUTO_PENDING,
        WGS84,
        GCJ02_TO_WGS84
    }

    /** Sanitized calibration outcome (never logs coordinates in {@link #toString()}). */
    public static final class DatumCalibrationDecision {
        public final GnssDatumMode mode;
        public final double outputLatDeg;
        public final double outputLonDeg;
        public final double rawDeltaM;
        public final double convertedDeltaM;
        public final boolean rejected;
        public final boolean justLocked;

        DatumCalibrationDecision(
                GnssDatumMode mode,
                double outputLatDeg,
                double outputLonDeg,
                double rawDeltaM,
                double convertedDeltaM,
                boolean rejected,
                boolean justLocked) {
            this.mode = mode;
            this.outputLatDeg = outputLatDeg;
            this.outputLonDeg = outputLonDeg;
            this.rawDeltaM = rawDeltaM;
            this.convertedDeltaM = convertedDeltaM;
            this.rejected = rejected;
            this.justLocked = justLocked;
        }

        @Override
        public String toString() {
            return String.format(Locale.ROOT,
                "DatumCalibrationDecision(mode=%s rawDeltaM=%.0f convDeltaM=%.0f rejected=%s locked=%s)",
                mode, rawDeltaM, convertedDeltaM, rejected, justLocked);
        }
    }

    /**
     * Pure-Java auto-calibrator comparing vehicle iAP2 GNSS coordinates against a native Android
     * WGS-84 reference fix before overriding {@code GPS_PROVIDER}:
     * <ul>
     *   <li>Detects China-spec head units emitting GCJ-02 coordinates in {@code $GPGGA} (which
     *       would otherwise suffer a ~300–600m double-offset in Amap) and converts them back to
     *       WGS-84 cleanly.</li>
     *   <li>Keeps WGS-84 head units untouched.</li>
     *   <li>Rejects grossly drifted/stale car fixes (&gt;=250m from a fresh phone GPS fix in both
     *       WGS-84 and GCJ-02) rather than corrupting phone navigation.</li>
     * </ul>
     */
    public static final class VehicleGnssDatumCalibrator {
        public static final double GCJ_MIN_RAW_DELTA_M = 120.0;
        public static final double GROSS_DRIFT_REJECT_M = 250.0;

        private GnssDatumMode lockedMode = GnssDatumMode.AUTO_PENDING;
        private boolean provisionalFromCache = false;

        public synchronized void reset() {
            lockedMode = GnssDatumMode.AUTO_PENDING;
            provisionalFromCache = false;
        }

        public synchronized void primeCachedMode(GnssDatumMode cachedMode) {
            if (lockedMode == GnssDatumMode.AUTO_PENDING
                    && (cachedMode == GnssDatumMode.WGS84 || cachedMode == GnssDatumMode.GCJ02_TO_WGS84)) {
                lockedMode = cachedMode;
                provisionalFromCache = true;
            }
        }

        public synchronized boolean isProvisional() {
            return provisionalFromCache;
        }

        public synchronized GnssDatumMode getMode() {
            return lockedMode;
        }

        public synchronized DatumCalibrationDecision evaluate(
                double carLat,
                double carLon,
                boolean hasRef,
                double refLat,
                double refLon,
                float refAccM,
                long refAgeMs) {
            double rawDeltaM = -1.0;
            double convDeltaM = -1.0;
            boolean inChina = isInChinaMainland(carLat, carLon);
            double[] wgsFromGcj = inChina ? gcj02ToWgs84(carLat, carLon) : new double[] { carLat, carLon };
            boolean justLocked = false;

            if (hasRef && Double.isFinite(refLat) && Double.isFinite(refLon)
                    && refAccM >= 0.0f && refAccM <= 120.0f
                    && refAgeMs >= 0L && refAgeMs <= 180_000L) {
                rawDeltaM = haversineMeters(refLat, refLon, carLat, carLon);
                convDeltaM = inChina
                    ? haversineMeters(refLat, refLon, wgsFromGcj[0], wgsFromGcj[1])
                    : rawDeltaM;

                if (lockedMode == GnssDatumMode.AUTO_PENDING || provisionalFromCache) {
                    double matchLimit = Math.max(85.0, refAccM * 1.15);
                    if (inChina && rawDeltaM >= GCJ_MIN_RAW_DELTA_M
                            && convDeltaM <= matchLimit
                            && convDeltaM < rawDeltaM * 0.40) {
                        lockedMode = GnssDatumMode.GCJ02_TO_WGS84;
                        provisionalFromCache = false;
                        justLocked = true;
                    } else if (rawDeltaM <= Math.max(100.0, refAccM * 1.15)
                            && (!inChina || rawDeltaM < convDeltaM * 0.65)) {
                        lockedMode = GnssDatumMode.WGS84;
                        provisionalFromCache = false;
                        justLocked = true;
                    } else if (refAgeMs <= 20_000L && refAccM <= 40.0f
                            && rawDeltaM >= GROSS_DRIFT_REJECT_M
                            && convDeltaM >= GROSS_DRIFT_REJECT_M) {
                        lockedMode = GnssDatumMode.AUTO_PENDING;
                        provisionalFromCache = false;
                        return new DatumCalibrationDecision(
                            lockedMode, carLat, carLon, rawDeltaM, convDeltaM, true, false);
                    }
                }
            }

            if (lockedMode == GnssDatumMode.GCJ02_TO_WGS84) {
                return new DatumCalibrationDecision(
                    lockedMode, wgsFromGcj[0], wgsFromGcj[1], rawDeltaM, convDeltaM, false, justLocked);
            }
            if (lockedMode == GnssDatumMode.AUTO_PENDING && inChina) {
                return new DatumCalibrationDecision(
                    lockedMode, carLat, carLon, rawDeltaM, convDeltaM, true, false);
            }
            return new DatumCalibrationDecision(
                lockedMode, carLat, carLon, rawDeltaM, convDeltaM, false, justLocked);
        }
    }

    /** Returns {@code true} if coordinates lie within Mainland China GCJ-02 bounding box. */
    public static boolean isInChinaMainland(double latDeg, double lonDeg) {
        return lonDeg >= 72.004 && lonDeg <= 137.8347 && latDeg >= 0.8293 && latDeg <= 55.8271;
    }

    /** Converts WGS-84 coordinates to GCJ-02 (unchanged outside Mainland China). */
    public static double[] wgs84ToGcj02(double wgsLat, double wgsLon) {
        if (!isInChinaMainland(wgsLat, wgsLon)) {
            return new double[] { wgsLat, wgsLon };
        }
        double[] d = gcjDelta(wgsLat, wgsLon);
        return new double[] { wgsLat + d[0], wgsLon + d[1] };
    }

    /**
     * Converts GCJ-02 coordinates back to WGS-84 via 3-step fixed-point iteration (&lt;0.01m error),
     * unchanged outside Mainland China.
     */
    public static double[] gcj02ToWgs84(double gcjLat, double gcjLon) {
        if (!isInChinaMainland(gcjLat, gcjLon)) {
            return new double[] { gcjLat, gcjLon };
        }
        double wgsLat = gcjLat;
        double wgsLon = gcjLon;
        for (int i = 0; i < 3; i++) {
            double[] est = wgs84ToGcj02(wgsLat, wgsLon);
            wgsLat += (gcjLat - est[0]);
            wgsLon += (gcjLon - est[1]);
        }
        return new double[] { wgsLat, wgsLon };
    }

    private static double[] gcjDelta(double lat, double lon) {
        final double a = 6378245.0;
        final double ee = 0.00669342162296594323;
        double dLat = transformGcjLat(lon - 105.0, lat - 35.0);
        double dLon = transformGcjLon(lon - 105.0, lat - 35.0);
        double radLat = lat / 180.0 * Math.PI;
        double magic = Math.sin(radLat);
        magic = 1.0 - ee * magic * magic;
        double sqrtMagic = Math.sqrt(magic);
        dLat = (dLat * 180.0) / ((a * (1.0 - ee)) / (magic * sqrtMagic) * Math.PI);
        dLon = (dLon * 180.0) / (a / sqrtMagic * Math.cos(radLat) * Math.PI);
        return new double[] { dLat, dLon };
    }

    private static double transformGcjLat(double x, double y) {
        double ret = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * Math.sqrt(Math.abs(x));
        ret += (20.0 * Math.sin(6.0 * x * Math.PI) + 20.0 * Math.sin(2.0 * x * Math.PI)) * 2.0 / 3.0;
        ret += (20.0 * Math.sin(y * Math.PI) + 40.0 * Math.sin(y / 3.0 * Math.PI)) * 2.0 / 3.0;
        ret += (160.0 * Math.sin(y / 12.0 * Math.PI) + 320.0 * Math.sin(y * Math.PI / 30.0)) * 2.0 / 3.0;
        return ret;
    }

    private static double transformGcjLon(double x, double y) {
        double ret = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * Math.sqrt(Math.abs(x));
        ret += (20.0 * Math.sin(6.0 * x * Math.PI) + 20.0 * Math.sin(2.0 * x * Math.PI)) * 2.0 / 3.0;
        ret += (20.0 * Math.sin(x * Math.PI) + 40.0 * Math.sin(x / 3.0 * Math.PI)) * 2.0 / 3.0;
        ret += (150.0 * Math.sin(x / 12.0 * Math.PI) + 300.0 * Math.sin(x / 30.0 * Math.PI)) * 2.0 / 3.0;
        return ret;
    }

    static double haversineMeters(double lat1Deg, double lon1Deg, double lat2Deg, double lon2Deg) {
        double r = 6_371_000.0;
        double dLat = Math.toRadians(lat2Deg - lat1Deg);
        double dLon = Math.toRadians(lon2Deg - lon1Deg);
        double a = Math.sin(dLat / 2.0) * Math.sin(dLat / 2.0)
            + Math.cos(Math.toRadians(lat1Deg)) * Math.cos(Math.toRadians(lat2Deg))
            * Math.sin(dLon / 2.0) * Math.sin(dLon / 2.0);
        double c = 2.0 * Math.atan2(Math.sqrt(a), Math.sqrt(Math.max(0.0, 1.0 - a)));
        return r * c;
    }

    static double initialBearingDegrees(double lat1Deg, double lon1Deg, double lat2Deg, double lon2Deg) {
        double lat1 = Math.toRadians(lat1Deg);
        double lat2 = Math.toRadians(lat2Deg);
        double dLon = Math.toRadians(lon2Deg - lon1Deg);
        double y = Math.sin(dLon) * Math.cos(lat2);
        double x = Math.cos(lat1) * Math.sin(lat2)
            - Math.sin(lat1) * Math.cos(lat2) * Math.cos(dLon);
        double deg = Math.toDegrees(Math.atan2(y, x));
        return (deg + 360.0) % 360.0;
    }
}
