// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Pure Java encoder and state container for iAP2 Call State Updates
 * ({@code 0x4154 StartCallStateUpdates}, {@code 0x4155 CallStateUpdate},
 * {@code 0x4156 StopCallStateUpdates}).
 *
 * <p>Uses privacy-safe generic labels by default so phone numbers and contact names
 * are never emitted or logged over the AirPlay iAP2 tunnel.
 */
public final class Iap2CallStateHelper {

    public static final int MSG_START_CALL_STATE_UPDATES = 0x4154;
    public static final int MSG_CALL_STATE_UPDATE = 0x4155;
    public static final int MSG_STOP_CALL_STATE_UPDATES = 0x4156;

    public static final int STATUS_DISCONNECTED = 0;
    public static final int STATUS_SENDING = 1;
    public static final int STATUS_RINGING = 2;
    public static final int STATUS_CONNECTING = 3;
    public static final int STATUS_ACTIVE = 4;
    public static final int STATUS_HELD = 5;
    public static final int STATUS_DISCONNECTING = 6;

    public static final int DIRECTION_UNKNOWN = 0;
    public static final int DIRECTION_INCOMING = 1;
    public static final int DIRECTION_OUTGOING = 2;

    public static final int TLV_REMOTE_ID = 0x0000;
    public static final int TLV_DISPLAY_NAME = 0x0001;
    public static final int TLV_STATUS = 0x0002;
    public static final int TLV_DIRECTION = 0x0003;
    public static final int TLV_CALL_UUID = 0x0004;

    public static final String DEFAULT_REMOTE_ID = "CarBridge";
    public static final String DEFAULT_DISPLAY_NAME = "CarBridge 通话";
    private static final int MAX_UTF8_FIELD_BYTES = 64;

    private Iap2CallStateHelper() {}

    /** Immutable snapshot for one iAP2 {@code 0x4155 CallStateUpdate} frame. */
    public static final class CallStateSnapshot {
        public final String callUuid;
        public final String remoteId;
        public final String displayName;
        public final int status;
        public final int direction;

        public CallStateSnapshot(
                String callUuid,
                String remoteId,
                String displayName,
                int status,
                int direction) {
            String safeUuid = callUuid != null ? callUuid.trim() : "";
            String safeRemote = remoteId != null ? remoteId.trim() : "";
            String safeDisplay = displayName != null ? displayName.trim() : "";
            this.callUuid = safeUuid.isEmpty() ? "cb-call-0" : safeUuid;
            this.remoteId = safeRemote.isEmpty() ? DEFAULT_REMOTE_ID : safeRemote;
            this.displayName = safeDisplay.isEmpty() ? DEFAULT_DISPLAY_NAME : safeDisplay;
            this.status = clamp(status, STATUS_DISCONNECTED, STATUS_DISCONNECTING);
            this.direction = clamp(direction, DIRECTION_UNKNOWN, DIRECTION_OUTGOING);
        }

        public String fingerprint() {
            return callUuid + "|" + status + "|" + direction + "|" + remoteId + "|" + displayName;
        }
    }

    public static boolean isCallStateMessage(int msgId) {
        return msgId == MSG_START_CALL_STATE_UPDATES
            || msgId == MSG_CALL_STATE_UPDATE
            || msgId == MSG_STOP_CALL_STATE_UPDATES;
    }

    /**
     * Builds a bare iAP2 Control Session payload ({@code 40 40 [len] 41 55 ...}) for
     * {@code CallStateUpdate (0x4155)}. {@code Status (0x0002)} is always emitted as a
     * non-empty 1-byte u8 clamped to {@code [0, 6]}.
     */
    public static byte[] buildCallStateUpdateControlPayload(CallStateSnapshot snap) {
        CallStateSnapshot eff = snap != null
            ? snap
            : new CallStateSnapshot("cb-call-0", DEFAULT_REMOTE_ID, DEFAULT_DISPLAY_NAME,
                STATUS_DISCONNECTED, DIRECTION_UNKNOWN);
        ByteArrayOutputStream params = new ByteArrayOutputStream(160);
        writeUtf8Tlv(params, TLV_REMOTE_ID, eff.remoteId);
        writeUtf8Tlv(params, TLV_DISPLAY_NAME, eff.displayName);
        writeU8Tlv(params, TLV_STATUS, eff.status);
        writeU8Tlv(params, TLV_DIRECTION, eff.direction);
        writeUtf8Tlv(params, TLV_CALL_UUID, eff.callUuid);
        return wrapControlHeader(MSG_CALL_STATE_UPDATE, params.toByteArray());
    }

    private static int clamp(int value, int min, int max) {
        if (value < min) return min;
        if (value > max) return max;
        return value;
    }

    private static byte[] wrapControlHeader(int msgId, byte[] paramBytes) {
        int bodyLen = paramBytes != null ? paramBytes.length : 0;
        int totalLen = 6 + bodyLen;
        byte[] out = new byte[totalLen];
        out[0] = 0x40;
        out[1] = 0x40;
        out[2] = (byte) ((totalLen >>> 8) & 0xFF);
        out[3] = (byte) (totalLen & 0xFF);
        out[4] = (byte) ((msgId >>> 8) & 0xFF);
        out[5] = (byte) (msgId & 0xFF);
        if (bodyLen > 0) {
            System.arraycopy(paramBytes, 0, out, 6, bodyLen);
        }
        return out;
    }

    private static void writeTlv(ByteArrayOutputStream out, int paramId, byte[] value) {
        int valLen = value != null ? value.length : 0;
        int totalLen = 4 + valLen;
        out.write((totalLen >>> 8) & 0xFF);
        out.write(totalLen & 0xFF);
        out.write((paramId >>> 8) & 0xFF);
        out.write(paramId & 0xFF);
        if (valLen > 0) {
            out.write(value, 0, valLen);
        }
    }

    private static void writeU8Tlv(ByteArrayOutputStream out, int paramId, int val) {
        writeTlv(out, paramId, new byte[] { (byte) (val & 0xFF) });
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
}
