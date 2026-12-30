// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Pure Java RTSP message framing and parser for AirPlay / CarPlay media negotiation.
 * Strictly bounded: max header 8KB, max body 512KB, timeout enforced.
 * Methods here are thin delegating facades over RtspRequestBuilders, PairingRequestBuilders,
 * AirplayPlistBuilders and RtspResponseReader (split out without behavior changes).
 */
public final class RtspMessage {
    public static final String RTSP_VERSION = "RTSP/1.0";
    public static final String USER_AGENT = "AirPlay/371.4.7";
    public static final String DACP_ID = "D18733453E686899";
    public static final String ACTIVE_REMOTE = "252920595";
    public static final String CLIENT_INSTANCE = "D18733453E686899";
    public static final int MAX_HEADER_BYTES = 8192;
    public static final int MAX_BODY_BYTES = 524288;

    /**
     * Exact 70-byte Apple binary property list requesting the 'txtAirPlay' qualifier:
     * {'qualifier': ['txtAirPlay']}
     */
    public static final byte[] QUALIFIER_PLIST = new byte[] {
        (byte) 0x62, (byte) 0x70, (byte) 0x6c, (byte) 0x69, (byte) 0x73, (byte) 0x74, (byte) 0x30, (byte) 0x30,
        (byte) 0xd1, (byte) 0x01, (byte) 0x02, (byte) 0x59, (byte) 0x71, (byte) 0x75, (byte) 0x61, (byte) 0x6c,
        (byte) 0x69, (byte) 0x66, (byte) 0x69, (byte) 0x65, (byte) 0x72, (byte) 0xa1, (byte) 0x03, (byte) 0x5a,
        (byte) 0x74, (byte) 0x78, (byte) 0x74, (byte) 0x41, (byte) 0x69, (byte) 0x72, (byte) 0x50, (byte) 0x6c,
        (byte) 0x61, (byte) 0x79, (byte) 0x08, (byte) 0x0b, (byte) 0x15, (byte) 0x17, (byte) 0x00, (byte) 0x00,
        (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x01, (byte) 0x01, (byte) 0x00, (byte) 0x00,
        (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x04, (byte) 0x00, (byte) 0x00,
        (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x00,
        (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x22
    };

    public static byte[] options(int cseq) {
        return RtspRequestBuilders.options(cseq);
    }
    public static byte[] options(int cseq, String serverHost, String sessionUuid) {
        return RtspRequestBuilders.options(cseq, serverHost, sessionUuid);
    }
    public static byte[] options(int cseq, String serverHost, String sessionUuid, String userAgentOverride) {
        return RtspRequestBuilders.options(cseq, serverHost, sessionUuid, userAgentOverride);
    }
    public static byte[] getParameter(int cseq, String serverHost, String sessionUuid) {
        return RtspRequestBuilders.getParameter(cseq, serverHost, sessionUuid);
    }
    public static byte[] getParameter(int cseq, String serverHost, String sessionUuid, String userAgentOverride) {
        return RtspRequestBuilders.getParameter(cseq, serverHost, sessionUuid, userAgentOverride);
    }
    public static byte[] getInfo(int cseq) {
        return RtspRequestBuilders.getInfo(cseq);
    }
    public static byte[] getInfo(int cseq, String userAgentOverride) {
        return RtspRequestBuilders.getInfo(cseq, userAgentOverride);
    }
    public static byte[] getInfo(int cseq, byte[] body) {
        return RtspRequestBuilders.getInfo(cseq, body);
    }
    public static byte[] getInfo(int cseq, byte[] body, String userAgentOverride) {
        return RtspRequestBuilders.getInfo(cseq, body, userAgentOverride);
    }
    public static byte[] generateCurve25519PublicKey() {
        return PairingRequestBuilders.generateCurve25519PublicKey();
    }
    public static byte[] buildPairingRequest(String target, int cseq, String proto, int hkpVersion, String contentType, byte[] body) {
        return PairingRequestBuilders.buildPairingRequest(target, cseq, proto, hkpVersion, contentType, body);
    }
    public static byte[] pairPinStart(int cseq, String proto, int hkpVersion) {
        return PairingRequestBuilders.pairPinStart(cseq, proto, hkpVersion);
    }
    public static byte[] pairSetupHap(int cseq, String proto, int hkpVersion, byte[] body) {
        return PairingRequestBuilders.pairSetupHap(cseq, proto, hkpVersion, body);
    }
    public static byte[] pairVerifyHap(int cseq, String proto, int hkpVersion, byte[] body) {
        return PairingRequestBuilders.pairVerifyHap(cseq, proto, hkpVersion, body);
    }
    public static byte[] pairVerifyTlv8(int cseq, byte[] tlvBody) {
        return PairingRequestBuilders.pairVerifyTlv8(cseq, tlvBody);
    }
    public static byte[] pairSetupTlv8(int cseq, byte[] tlvBody) {
        return PairingRequestBuilders.pairSetupTlv8(cseq, tlvBody);
    }
    public static byte[] pairSetup(int cseq, byte[] body) {
        return PairingRequestBuilders.pairSetup(cseq, body);
    }
    public static byte[] pairVerify(int cseq, byte[] body) {
        return PairingRequestBuilders.pairVerify(cseq, body);
    }
    public static byte[] fpSetup(int cseq, byte[] body) {
        return PairingRequestBuilders.fpSetup(cseq, body);
    }
    public static byte[] authSetup(int cseq, byte[] clientCurve25519PubKey) {
        return PairingRequestBuilders.authSetup(cseq, clientCurve25519PubKey);
    }
    public static byte[] authSetupHttp(int cseq, String host, int port, byte[] clientCurve25519PubKey) {
        return PairingRequestBuilders.authSetupHttp(cseq, host, port, clientCurve25519PubKey);
    }
    public static byte[] announceVideo(int cseq, String serverHost, int serverPort, String localIp) {
        return RtspRequestBuilders.announceVideo(cseq, serverHost, serverPort, localIp);
    }
    public static byte[] announceVideo(int cseq, String serverHost, int serverPort, String streamPath, String localIp) {
        return RtspRequestBuilders.announceVideo(cseq, serverHost, serverPort, streamPath, localIp);
    }
    public static byte[] setup(int cseq, String serverHost, int serverPort, String track, String transport) {
        return RtspRequestBuilders.setup(cseq, serverHost, serverPort, track, transport);
    }
    public static byte[] setup(int cseq, String serverHost, int serverPort, String track, int clientRtpPort, int clientRtcpPort) {
        return RtspRequestBuilders.setup(cseq, serverHost, serverPort, track, clientRtpPort, clientRtcpPort);
    }
    public static byte[] setup(int cseq, String serverHost, int serverPort, String track, String transport, String contentType, byte[] body) {
        return RtspRequestBuilders.setup(cseq, serverHost, serverPort, track, transport, contentType, body);
    }
    public static byte[] setup(int cseq, String serverHost, int serverPort, String track, String transport, String sessionId, String contentType, byte[] body) {
        return RtspRequestBuilders.setup(cseq, serverHost, serverPort, track, transport, sessionId, contentType, body);
    }
    public static byte[] setup(int cseq, String serverHost, int serverPort, String track, String transport, String sessionId, String deviceId, String sessionUuid, String contentType, byte[] body) {
        return RtspRequestBuilders.setup(cseq, serverHost, serverPort, track, transport, sessionId, deviceId, sessionUuid, contentType, body);
    }
    public static byte[] setupAirPlay2Binary(int cseq, String serverHost, int serverPort, String track, byte[] bplistBody) {
        return RtspRequestBuilders.setupAirPlay2Binary(cseq, serverHost, serverPort, track, bplistBody);
    }
    public static byte[] setupAirPlay2Binary(int cseq, String serverHost, int serverPort, String track, byte[] bplistBody, String deviceId, String sessionUuid) {
        return RtspRequestBuilders.setupAirPlay2Binary(cseq, serverHost, serverPort, track, bplistBody, deviceId, sessionUuid);
    }
    public static byte[] setupAirPlay2Binary(int cseq, String serverHost, int serverPort, String track, byte[] bplistBody, String deviceId, String sessionUuid, String sessionId) {
        return RtspRequestBuilders.setupAirPlay2Binary(cseq, serverHost, serverPort, track, bplistBody, deviceId, sessionUuid, sessionId);
    }
    public static byte[] setupAirPlay2Binary(int cseq, String serverHost, int serverPort, String track, String transport, byte[] bplistBody, String deviceId, String sessionUuid, String sessionId) {
        return RtspRequestBuilders.setupAirPlay2Binary(cseq, serverHost, serverPort, track, transport, bplistBody, deviceId, sessionUuid, sessionId);
    }
    public static byte[] setupAirPlay2Binary(int cseq, String serverHost, int serverPort, String track, String transport, byte[] bplistBody, String deviceId, String sessionUuid, String sessionId, String userAgentOverride) {
        return RtspRequestBuilders.setupAirPlay2Binary(cseq, serverHost, serverPort, track, transport, bplistBody, deviceId, sessionUuid, sessionId, userAgentOverride);
    }
    public static byte[] setupAirPlay2StreamTrack(int cseq, String serverHost, int serverPort, String track, byte[] bplistBody) {
        return RtspRequestBuilders.setupAirPlay2StreamTrack(cseq, serverHost, serverPort, track, bplistBody);
    }
    public static byte[] setupAirPlay2Stream(int cseq, String serverHost, int serverPort, String track, String sessionUuid, byte[] bplistBody) {
        return RtspRequestBuilders.setupAirPlay2Stream(cseq, serverHost, serverPort, track, sessionUuid, bplistBody);
    }
    public static byte[] setupAirPlay2Stream(int cseq, String serverHost, int serverPort, String track, String sessionUuid, String transport, byte[] bplistBody) {
        return RtspRequestBuilders.setupAirPlay2Stream(cseq, serverHost, serverPort, track, sessionUuid, transport, bplistBody);
    }
    public static byte[] setupAirPlay2Stream(int cseq, String serverHost, int serverPort, String track, String sessionUuid, String transport, byte[] bplistBody, String userAgentOverride) {
        return RtspRequestBuilders.setupAirPlay2Stream(cseq, serverHost, serverPort, track, sessionUuid, transport, bplistBody, userAgentOverride);
    }
    public static byte[] buildPureScreenStreamsBinaryPlist(long streamConnectionId, String displayUuid) {
        return AirplayPlistBuilders.buildPureScreenStreamsBinaryPlist(streamConnectionId, displayUuid);
    }
    public static byte[] buildPureDualStreamsBinaryPlist(long streamConnectionId, String displayUuid) {
        return AirplayPlistBuilders.buildPureDualStreamsBinaryPlist(streamConnectionId, displayUuid);
    }
    public static byte[] buildNtpClientProbePacket() {
        return NtpTimingResponder.buildClientProbePacket();
    }
    public static byte[] buildMirroringCombinedBinaryPlist(String sessionUuid, String deviceId, int timingPort, long streamConnectionId) {
        return AirplayPlistBuilders.buildMirroringCombinedBinaryPlist(sessionUuid, deviceId, timingPort, streamConnectionId);
    }
    public static byte[] buildMirroringCombinedBinaryPlist(String sessionUuid, String deviceId, int timingPort, long streamConnectionId, String displayUuid) {
        return AirplayPlistBuilders.buildMirroringCombinedBinaryPlist(sessionUuid, deviceId, timingPort, streamConnectionId, displayUuid);
    }
    public static byte[] buildMirroringCombinedBinaryPlist(String sessionUuid, String deviceId, int timingPort, long streamConnectionId, String displayUuid, boolean dualKeys) {
        return AirplayPlistBuilders.buildMirroringCombinedBinaryPlist(sessionUuid, deviceId, timingPort, streamConnectionId, displayUuid, dualKeys);
    }
    public static byte[] buildMirroringScreenBinaryPlist(String sessionUuid, String deviceId, int timingPort, long streamConnectionId, String displayUuid) {
        return AirplayPlistBuilders.buildMirroringScreenBinaryPlist(sessionUuid, deviceId, timingPort, streamConnectionId, displayUuid);
    }
    public static byte[] buildMirroringSessionBinaryPlist(String sessionUuid, String deviceId, int timingPort) {
        return AirplayPlistBuilders.buildMirroringSessionBinaryPlist(sessionUuid, deviceId, timingPort);
    }
    public static byte[] buildCarPlaySessionBinaryPlist(String sessionUuid, String deviceId, int timingPort) {
        return AirplayPlistBuilders.buildCarPlaySessionBinaryPlist(sessionUuid, deviceId, timingPort);
    }
    public static byte[] buildCarPlaySessionBinaryPlist(String sessionUuid, String deviceId, int timingPort, List<String> features) {
        return AirplayPlistBuilders.buildCarPlaySessionBinaryPlist(sessionUuid, deviceId, timingPort, features);
    }
    public static byte[] buildCarPlaySessionModernBinaryPlist(String sessionUuid, String deviceId, int timingPort, List<String> enabledFeatures) {
        return AirplayPlistBuilders.buildCarPlaySessionModernBinaryPlist(sessionUuid, deviceId, timingPort, enabledFeatures);
    }
    public static byte[] buildCarPlayScreenStreamBinaryPlist(long streamConnectionId, String displayUuid) {
        return AirplayPlistBuilders.buildCarPlayScreenStreamBinaryPlist(streamConnectionId, displayUuid);
    }
    public static byte[] buildStandardStreamsBinaryPlist(long streamConnectionId, String displayUuid) {
        return AirplayPlistBuilders.buildStandardStreamsBinaryPlist(streamConnectionId, displayUuid);
    }
    public static byte[] buildStandardStreamsBinaryPlist(long streamConnectionId, String displayUuid, boolean includeTimestampInfo) {
        return AirplayPlistBuilders.buildStandardStreamsBinaryPlist(streamConnectionId, displayUuid, includeTimestampInfo);
    }
    public static byte[] buildSessionStreamsBinaryPlist(String sessionUuid, long streamConnectionId, String displayUuid) {
        return AirplayPlistBuilders.buildSessionStreamsBinaryPlist(sessionUuid, streamConnectionId, displayUuid);
    }
    public static byte[] buildMirroringStreamsBinaryPlist(long streamConnectionId) {
        return AirplayPlistBuilders.buildMirroringStreamsBinaryPlist(streamConnectionId);
    }
    public static byte[] buildMirroringStreamsBinaryPlist(String sessionUuid, long streamConnectionId) {
        return AirplayPlistBuilders.buildMirroringStreamsBinaryPlist(sessionUuid, streamConnectionId);
    }
    public static byte[] buildMirroringStreamsBinaryPlist(String sessionUuid, long streamConnectionId, String displayUuid) {
        return AirplayPlistBuilders.buildMirroringStreamsBinaryPlist(sessionUuid, streamConnectionId, displayUuid);
    }
    public static byte[] buildMirroringStreamsBinaryPlist(String sessionUuid, String deviceId, int timingPort, long streamConnectionId, String displayUuid) {
        return AirplayPlistBuilders.buildMirroringStreamsBinaryPlist(sessionUuid, deviceId, timingPort, streamConnectionId, displayUuid);
    }
    public static byte[] buildMirroringCombinedPlist(String sessionUuid, String deviceId, int timingPort, long streamConnectionId) {
        return AirplayPlistBuilders.buildMirroringCombinedPlist(sessionUuid, deviceId, timingPort, streamConnectionId);
    }
    public static byte[] buildMirroringSessionPlist(String sessionUuid, String deviceId) {
        return AirplayPlistBuilders.buildMirroringSessionPlist(sessionUuid, deviceId);
    }
    public static byte[] buildMirroringStreamsPlist(long streamConnectionId) {
        return AirplayPlistBuilders.buildMirroringStreamsPlist(streamConnectionId);
    }
    public static byte[] buildMirroringStreamsPlist(String sessionUuid, long streamConnectionId) {
        return AirplayPlistBuilders.buildMirroringStreamsPlist(sessionUuid, streamConnectionId);
    }
    public static byte[] recordAirPlay2(int cseq, String serverHost, int serverPort, String sessionUuid, String deviceId) {
        return RtspRequestBuilders.recordAirPlay2(cseq, serverHost, serverPort, sessionUuid, deviceId);
    }
    public static byte[] recordAirPlay2(int cseq, String serverHost, int serverPort, String track, String sessionUuid, String deviceId, String sessionId) {
        return RtspRequestBuilders.recordAirPlay2(cseq, serverHost, serverPort, track, sessionUuid, deviceId, sessionId);
    }
    public static byte[] recordAirPlay2(int cseq, String serverHost, int serverPort, String track, String sessionUuid, String deviceId, String sessionId, String userAgentOverride) {
        return RtspRequestBuilders.recordAirPlay2(cseq, serverHost, serverPort, track, sessionUuid, deviceId, sessionId, userAgentOverride);
    }
    public static byte[] record(int cseq, String serverHost, int serverPort, String session) {
        return RtspRequestBuilders.record(cseq, serverHost, serverPort, session);
    }
    public static byte[] record(int cseq, String serverHost, int serverPort, String track, String session) {
        return RtspRequestBuilders.record(cseq, serverHost, serverPort, track, session);
    }
    public static byte[] getHttpInfo(String serverHost, int serverPort) {
        return RtspRequestBuilders.getHttpInfo(serverHost, serverPort);
    }
    public static byte[] buildStreamTeardownBinaryPlist(int streamType) {
        return AirplayPlistBuilders.buildStreamTeardownBinaryPlist(streamType);
    }
    public static byte[] buildDisableBluetoothPlist(String accessoryDeviceId) {
        return AirplayPlistBuilders.buildDisableBluetoothPlist(accessoryDeviceId);
    }
    public static byte[] buildIap2DataStreamSetupBinaryPlist(long seed, String streamUuid) {
        return AirplayPlistBuilders.buildIap2DataStreamSetupBinaryPlist(seed, streamUuid);
    }
    public static byte[] buildIapSendMessagePlist(byte[] data) {
        return AirplayPlistBuilders.buildIapSendMessagePlist(data);
    }
    public static byte[] teardownStream(int cseq, String targetHost, String sessionUuid, byte[] bplistBody, String userAgentOverride) {
        return RtspRequestBuilders.teardownStream(cseq, targetHost, sessionUuid, bplistBody, userAgentOverride);
    }
    public static final class Response {
        public final int statusCode;
        public final String statusMessage;
        public final Map<String, String> headers;
        public final byte[] body;

        public Response(int statusCode, String statusMessage, Map<String, String> headers, byte[] body) {
            this.statusCode = statusCode;
            this.statusMessage = statusMessage != null ? statusMessage : "";
            this.headers = Collections.unmodifiableMap(new LinkedHashMap<>(headers));
            this.body = body != null ? body : new byte[0];
        }

        public String getHeader(String name) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                if (entry.getKey().equalsIgnoreCase(name)) return entry.getValue();
            }
            return null;
        }

        public int getCSeq() {
            String val = getHeader("CSeq");
            if (val == null) return -1;
            try { return Integer.parseInt(val.trim()); } catch (NumberFormatException e) { return -1; }
        }

        public int getContentLength() {
            String val = getHeader("Content-Length");
            if (val == null) return 0;
            try { return Integer.parseInt(val.trim()); } catch (NumberFormatException e) { return 0; }
        }

        public String getPublicMethods() {
            return getHeader("Public");
        }

        public String getContentType() {
            return getHeader("Content-Type");
        }

        public String getSession() {
            String s = getHeader("Session");
            if (s == null) return null;
            int semi = s.indexOf(';');
            return semi >= 0 ? s.substring(0, semi).trim() : s.trim();
        }

        public String getTransport() {
            return getHeader("Transport");
        }
    }

    public static Response readResponse(InputStream in) throws IOException {
        return RtspResponseReader.readResponse(in);
    }

    /**
     * True when a failure means the peer closed the RTSP connection instead of answering.
     *
     * <p>{@link RtspResponseReader} signals end-of-stream before the response headers, and a body
     * cut short, with {@link java.io.EOFException}. Round 48 kept writing into such a socket: eight
     * Stream SETUP candidates and a video burst all went to a connection the head unit had closed.
     */
    public static boolean isConnectionClosed(Throwable failure) {
        for (Throwable cursor = failure; cursor != null; cursor = cursor.getCause()) {
            if (cursor instanceof java.io.EOFException) return true;
        }
        return false;
    }
    public static byte[] postCommand(int cseq, String sessionUuid, byte[] bplistBody) {
        return RtspRequestBuilders.postCommand(cseq, sessionUuid, bplistBody);
    }
    public static byte[] postCommand(int cseq, String sessionUuid, byte[] bplistBody, String userAgentOverride) {
        return RtspRequestBuilders.postCommand(cseq, sessionUuid, bplistBody, userAgentOverride);
    }
    public static byte[] teardown(int cseq, String targetHost, String sessionUuid) {
        return RtspRequestBuilders.teardown(cseq, targetHost, sessionUuid);
    }
    public static byte[] teardown(int cseq, String targetHost, String sessionUuid, String userAgentOverride) {
        return RtspRequestBuilders.teardown(cseq, targetHost, sessionUuid, userAgentOverride);
    }
    public static byte[] postFeedback(int cseq, String sessionUuid) {
        return RtspRequestBuilders.postFeedback(cseq, sessionUuid);
    }
    public static byte[] postFeedback(int cseq, String sessionUuid, String userAgentOverride) {
        return RtspRequestBuilders.postFeedback(cseq, sessionUuid, userAgentOverride);
    }
    public static byte[] buildModesChangedPlist(boolean takeScreen, boolean takeAudio) {
        return AirplayPlistBuilders.buildModesChangedPlist(takeScreen, takeAudio);
    }
    public static byte[] buildModesChangedPlist(boolean takeScreen, boolean takeAudio, boolean phoneCallActive) {
        return AirplayPlistBuilders.buildModesChangedPlist(takeScreen, takeAudio, phoneCallActive);
    }
    public static byte[] buildModesChangedPlist(boolean takeScreen, boolean takeAudio, boolean phoneCallActive, boolean turnByTurnActive) {
        return AirplayPlistBuilders.buildModesChangedPlist(takeScreen, takeAudio, phoneCallActive, turnByTurnActive);
    }
    public static byte[] buildTurnByTurnModesChangedPlist(boolean turnByTurnActive) {
        return AirplayPlistBuilders.buildTurnByTurnModesChangedPlist(turnByTurnActive);
    }
    public static byte[] buildChangeModesTakeScreenPlist() {
        return AirplayPlistBuilders.buildChangeModesTakeScreenPlist();
    }
    public static byte[] buildMainAudioTeardownPlist(long streamConnectionId) {
        return AirplayPlistBuilders.buildMainAudioTeardownPlist(streamConnectionId);
    }
    public static byte[] buildMainAudioTeardownPlist(int streamType, long streamConnectionId) {
        return AirplayPlistBuilders.buildMainAudioTeardownPlist(streamType, streamConnectionId);
    }
    public static byte[] buildChangeModesResponsePlist(boolean acceptScreen, boolean acceptAudio) {
        return AirplayPlistBuilders.buildChangeModesResponsePlist(acceptScreen, acceptAudio);
    }
    public static byte[] buildChangeModesResponsePlist(long screenEntity, long screenPermEntity, long audioEntity, long audioPermEntity) {
        return AirplayPlistBuilders.buildChangeModesResponsePlist(screenEntity, screenPermEntity, audioEntity, audioPermEntity);
    }
    public static byte[] buildChangeModesResponsePlist(
            long screenEntity, long screenPermEntity, long audioEntity, long audioPermEntity,
            boolean phoneCallActive, boolean turnByTurnActive) {
        return AirplayPlistBuilders.buildChangeModesResponsePlist(
            screenEntity, screenPermEntity, audioEntity, audioPermEntity, phoneCallActive, turnByTurnActive);
    }
    public static byte[] buildChangeUIContextPlist(String url) {
        return AirplayPlistBuilders.buildChangeUIContextPlist(url);
    }
    public static byte[] buildHidSetInputModePlist(String uuid, long hidInputMode) {
        return AirplayPlistBuilders.buildHidSetInputModePlist(uuid, hidInputMode);
    }
    public static byte[] buildDuckAudioCommandPlist(boolean duck, int durationMs) {
        return AirplayPlistBuilders.buildDuckAudioCommandPlist(duck, durationMs);
    }
    public static byte[] buildCarPlayAltScreenStreamBinaryPlist(long streamConnectionId, String altDisplayUuid) {
        return AirplayPlistBuilders.buildCarPlayAltScreenStreamBinaryPlist(streamConnectionId, altDisplayUuid);
    }
    public static byte[] buildSuggestUiCommandBinaryPlist(String url) {
        return AirplayPlistBuilders.buildSuggestUiCommandBinaryPlist(url);
    }
    public static byte[] buildSuggestUiUrlsCommandBinaryPlist(java.util.List<String> urls) {
        return AirplayPlistBuilders.buildSuggestUiUrlsCommandBinaryPlist(urls);
    }
    public static byte[] buildPostSetupInfoQualifierPlist(boolean advertiseAltScreenUrls) {
        return AirplayPlistBuilders.buildPostSetupInfoQualifierPlist(advertiseAltScreenUrls);
    }
    public static byte[] buildPostSetupInfoQualifierPlist(
            boolean advertiseAltScreenUrls, boolean advertiseUiContextUrls) {
        return AirplayPlistBuilders.buildPostSetupInfoQualifierPlist(
            advertiseAltScreenUrls, advertiseUiContextUrls);
    }
    public static byte[] buildGetAnchorRequest(
            int cseq, String uri, String sessionUuid, String userAgent) {
        byte[] body = AirplayPlistBuilders.buildGetAnchorRatePlist(1);
        String ua = (userAgent != null && !userAgent.trim().isEmpty()) ? userAgent.trim() : "AirPlay/320.20";
        String targetUri = (uri != null && !uri.trim().isEmpty()) ? uri.trim() : "/";
        StringBuilder sb = new StringBuilder(256);
        sb.append("GETANCHOR ").append(targetUri).append(" RTSP/1.0\r\n");
        sb.append("CSeq: ").append(cseq).append("\r\n");
        sb.append("Content-Type: application/x-apple-binary-plist\r\n");
        sb.append("Content-Length: ").append(body.length).append("\r\n");
        if (sessionUuid != null && !sessionUuid.trim().isEmpty()) {
            sb.append("X-Apple-Session-ID: ").append(sessionUuid.trim()).append("\r\n");
        }
        sb.append("User-Agent: ").append(ua).append("\r\n\r\n");
        byte[] head = sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] out = new byte[head.length + body.length];
        System.arraycopy(head, 0, out, 0, head.length);
        System.arraycopy(body, 0, out, head.length, body.length);
        return out;
    }
    public static byte[] buildBufferedAudioTeardownBinaryPlist(long streamConnectionId) {
        return AirplayPlistBuilders.buildBufferedAudioTeardownBinaryPlist(streamConnectionId);
    }
    public static byte[] buildAltScreenTeardownBinaryPlist(long streamConnectionId) {
        return AirplayPlistBuilders.buildAltScreenTeardownBinaryPlist(streamConnectionId);
    }
    public static byte[] buildAltScreenTeardownBinaryPlist(String altDisplayUuid, long streamConnectionId) {
        return AirplayPlistBuilders.buildAltScreenTeardownBinaryPlist(altDisplayUuid, streamConnectionId);
    }
    private RtspMessage() {}
}
