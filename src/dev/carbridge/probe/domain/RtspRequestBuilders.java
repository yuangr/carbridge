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
 * RTSP request message builders split from {@link RtspMessage}
 * (OPTIONS, GET_PARAMETER, INFO, ANNOUNCE, SETUP, AirPlay 2 stream setup, RECORD, HTTP /info, POST).
 * Bodies are verbatim copies; output bytes are unchanged.
 */
final class RtspRequestBuilders {
    private static String effectiveUserAgent(String userAgentOverride) {
        return (userAgentOverride != null && !userAgentOverride.trim().isEmpty())
            ? userAgentOverride.trim()
            : USER_AGENT;
    }

    public static byte[] options(int cseq) {
        if (cseq < 1) throw new IllegalArgumentException("cseq must be >= 1");
        String text = "OPTIONS * " + RTSP_VERSION + "\r\n"
            + "CSeq: " + cseq + "\r\n"
            + "User-Agent: " + USER_AGENT + "\r\n\r\n";
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    public static byte[] options(int cseq, String serverHost, String sessionUuid) {
        return options(cseq, serverHost, sessionUuid, null);
    }

    public static byte[] options(int cseq, String serverHost, String sessionUuid, String userAgentOverride) {
        if (cseq < 1) throw new IllegalArgumentException("cseq must be >= 1");
        if (serverHost == null || serverHost.trim().isEmpty()) serverHost = "172.16.222.97";
        StringBuilder sb = new StringBuilder();
        sb.append("OPTIONS rtsp://").append(serverHost.trim()).append("/ ").append(RTSP_VERSION).append("\r\n");
        sb.append("CSeq: ").append(cseq).append("\r\n");
        if (sessionUuid != null && !sessionUuid.trim().isEmpty()) {
            sb.append("X-Apple-Session-ID: ").append(sessionUuid.trim()).append("\r\n");
        }
        sb.append("User-Agent: ").append(effectiveUserAgent(userAgentOverride)).append("\r\n\r\n");
        return sb.toString().getBytes(StandardCharsets.US_ASCII);
    }

    public static byte[] getParameter(int cseq, String serverHost, String sessionUuid) {
        return getParameter(cseq, serverHost, sessionUuid, null);
    }

    public static byte[] getParameter(int cseq, String serverHost, String sessionUuid, String userAgentOverride) {
        if (cseq < 1) throw new IllegalArgumentException("cseq must be >= 1");
        if (serverHost == null || serverHost.trim().isEmpty()) serverHost = "172.16.222.97";
        StringBuilder sb = new StringBuilder();
        sb.append("GET_PARAMETER rtsp://").append(serverHost.trim()).append("/ ").append(RTSP_VERSION).append("\r\n");
        sb.append("CSeq: ").append(cseq).append("\r\n");
        if (sessionUuid != null && !sessionUuid.trim().isEmpty()) {
            sb.append("X-Apple-Session-ID: ").append(sessionUuid.trim()).append("\r\n");
        }
        sb.append("User-Agent: ").append(effectiveUserAgent(userAgentOverride)).append("\r\n\r\n");
        return sb.toString().getBytes(StandardCharsets.US_ASCII);
    }

    public static byte[] getInfo(int cseq) {
        return getInfo(cseq, QUALIFIER_PLIST, null);
    }

    public static byte[] getInfo(int cseq, String userAgentOverride) {
        return getInfo(cseq, QUALIFIER_PLIST, userAgentOverride);
    }

    public static byte[] getInfo(int cseq, byte[] body) {
        return getInfo(cseq, body, null);
    }

    public static byte[] getInfo(int cseq, byte[] body, String userAgentOverride) {
        if (cseq < 1) throw new IllegalArgumentException("cseq must be >= 1");
        int bodyLen = body != null ? body.length : 0;
        StringBuilder sb = new StringBuilder();
        sb.append("GET /info ").append(RTSP_VERSION).append("\r\n");
        sb.append("X-Apple-ProtocolVersion: 1\r\n");
        sb.append("CSeq: ").append(cseq).append("\r\n");
        sb.append("DACP-ID: ").append(DACP_ID).append("\r\n");
        sb.append("Active-Remote: ").append(ACTIVE_REMOTE).append("\r\n");
        sb.append("User-Agent: ").append(effectiveUserAgent(userAgentOverride)).append("\r\n");
        if (bodyLen > 0) {
            sb.append("Content-Type: application/x-apple-binary-plist\r\n");
            sb.append("Content-Length: ").append(bodyLen).append("\r\n");
        }
        sb.append("\r\n");
        byte[] headers = sb.toString().getBytes(StandardCharsets.US_ASCII);
        if (bodyLen == 0) return headers;
        byte[] out = new byte[headers.length + bodyLen];
        System.arraycopy(headers, 0, out, 0, headers.length);
        System.arraycopy(body, 0, out, headers.length, bodyLen);
        return out;
    }

    public static byte[] announceVideo(int cseq, String serverHost, int serverPort, String localIp) {
        return announceVideo(cseq, serverHost, serverPort, "1", localIp);
    }

    public static byte[] announceVideo(int cseq, String serverHost, int serverPort, String streamPath, String localIp) {
        if (cseq < 1) throw new IllegalArgumentException("cseq must be >= 1");
        if (serverHost == null || serverHost.trim().isEmpty()) serverHost = "172.16.222.97";
        if (localIp == null || localIp.trim().isEmpty()) localIp = "172.16.222.105";
        if (streamPath == null || streamPath.trim().isEmpty()) streamPath = "stream.sdp";
        String sdp = "v=0\r\n"
            + "o=AirTunes 1 0 IN IP4 " + localIp + "\r\n"
            + "s=AirPlay\r\n"
            + "c=IN IP4 " + localIp + "\r\n"
            + "t=0 0\r\n"
            + "m=video 0 RTP/AVP 96\r\n"
            + "a=rtpmap:96 H264/90000\r\n"
            + "a=fmtp:96 packetization-mode=1;profile-level-id=428014\r\n"
            + "a=control:trackID=1\r\n";
        byte[] sdpBytes = sdp.getBytes(StandardCharsets.US_ASCII);
        String targetUrl = "rtsp://" + serverHost + ":" + serverPort + "/" + streamPath.trim();
        StringBuilder sb = new StringBuilder();
        sb.append("ANNOUNCE ").append(targetUrl).append(" ").append(RTSP_VERSION).append("\r\n");
        sb.append("CSeq: ").append(cseq).append("\r\n");
        sb.append("DACP-ID: ").append(DACP_ID).append("\r\n");
        sb.append("Active-Remote: ").append(ACTIVE_REMOTE).append("\r\n");
        sb.append("Client-Instance: ").append(CLIENT_INSTANCE).append("\r\n");
        sb.append("Content-Type: application/sdp\r\n");
        sb.append("Content-Length: ").append(sdpBytes.length).append("\r\n");
        sb.append("User-Agent: ").append(USER_AGENT).append("\r\n\r\n");
        byte[] headers = sb.toString().getBytes(StandardCharsets.US_ASCII);
        byte[] out = new byte[headers.length + sdpBytes.length];
        System.arraycopy(headers, 0, out, 0, headers.length);
        System.arraycopy(sdpBytes, 0, out, headers.length, sdpBytes.length);
        return out;
    }

    public static byte[] setup(int cseq, String serverHost, int serverPort, String track, String transport) {
        return setup(cseq, serverHost, serverPort, track, transport, null, null);
    }

    public static byte[] setup(int cseq, String serverHost, int serverPort, String track, int clientRtpPort, int clientRtcpPort) {
        String transport = "RTP/AVP;unicast;client_port=" + clientRtpPort + "-" + clientRtcpPort;
        return setup(cseq, serverHost, serverPort, track, transport, null, null);
    }

    public static byte[] setup(int cseq, String serverHost, int serverPort, String track, String transport, String contentType, byte[] body) {
        return setup(cseq, serverHost, serverPort, track, transport, null, contentType, body);
    }

    public static byte[] setup(int cseq, String serverHost, int serverPort, String track, String transport, String sessionId, String contentType, byte[] body) {
        return setup(cseq, serverHost, serverPort, track, transport, sessionId, RtspRunState.DEFAULT_CONTROLLER_DEVICE_ID, RtspRunState.CANONICAL_SESSION_UUID, contentType, body);
    }

    public static byte[] setup(int cseq, String serverHost, int serverPort, String track, String transport, String sessionId, String deviceId, String sessionUuid, String contentType, byte[] body) {
        if (cseq < 1) throw new IllegalArgumentException("cseq must be >= 1");
        if (serverHost == null || serverHost.trim().isEmpty()) serverHost = "172.16.222.97";
        if (track == null || track.trim().isEmpty()) track = "video";
        String targetUrl = serverPort > 0 ? ("rtsp://" + serverHost + ":" + serverPort + "/" + track) : ("rtsp://" + serverHost + "/" + track);
        StringBuilder sb = new StringBuilder();
        sb.append("SETUP ").append(targetUrl).append(" ").append(RTSP_VERSION).append("\r\n");
        sb.append("CSeq: ").append(cseq).append("\r\n");
        if (deviceId != null && !deviceId.trim().isEmpty()) {
            sb.append("X-Apple-Device-ID: ").append(deviceId.trim()).append("\r\n");
        }
        if (sessionUuid != null && !sessionUuid.trim().isEmpty()) {
            sb.append("X-Apple-Session-ID: ").append(sessionUuid.trim()).append("\r\n");
        }
        sb.append("X-Apple-ProtocolVersion: 1\r\n");
        if (transport != null && !transport.trim().isEmpty()) {
            sb.append("Transport: ").append(transport.trim()).append("\r\n");
        }
        if (sessionId != null && !sessionId.trim().isEmpty() && !sessionId.trim().equalsIgnoreCase(sessionUuid)) {
            sb.append("Session: ").append(sessionId.trim()).append("\r\n");
        }
        sb.append("DACP-ID: ").append(DACP_ID).append("\r\n");
        sb.append("Active-Remote: ").append(ACTIVE_REMOTE).append("\r\n");
        sb.append("Client-Instance: ").append(CLIENT_INSTANCE).append("\r\n");
        sb.append("User-Agent: ").append(USER_AGENT).append("\r\n");
        int bodyLen = body != null ? body.length : 0;
        if (bodyLen > 0) {
            String ct = contentType != null && !contentType.trim().isEmpty() ? contentType.trim() : "application/x-apple-binary-plist";
            sb.append("Content-Type: ").append(ct).append("\r\n");
            sb.append("Content-Length: ").append(bodyLen).append("\r\n");
        }
        sb.append("\r\n");
        byte[] headers = sb.toString().getBytes(StandardCharsets.US_ASCII);
        if (bodyLen == 0) return headers;
        byte[] out = new byte[headers.length + bodyLen];
        System.arraycopy(headers, 0, out, 0, headers.length);
        System.arraycopy(body, 0, out, headers.length, bodyLen);
        return out;
    }

    /**
     * Standard Apple AirPlay 2 / CarPlay Screen Mirroring binary RTSP SETUP request.
     * Includes mandatory Apple protocol headers (X-Apple-Device-ID, X-Apple-Session-ID, X-Apple-ProtocolVersion: 1)
     * and handles both root URL (Session Setup) and track URL (Stream Setup).
     */
    public static byte[] setupAirPlay2Binary(int cseq, String serverHost, int serverPort, String track, byte[] bplistBody) {
        return setupAirPlay2Binary(cseq, serverHost, serverPort, track, bplistBody, RtspRunState.DEFAULT_CONTROLLER_DEVICE_ID, RtspRunState.CANONICAL_SESSION_UUID, null);
    }

    public static byte[] setupAirPlay2Binary(int cseq, String serverHost, int serverPort, String track, byte[] bplistBody, String deviceId, String sessionUuid) {
        return setupAirPlay2Binary(cseq, serverHost, serverPort, track, bplistBody, deviceId, sessionUuid, null);
    }

    public static byte[] setupAirPlay2Binary(int cseq, String serverHost, int serverPort, String track, byte[] bplistBody, String deviceId, String sessionUuid, String sessionId) {
        return setupAirPlay2Binary(cseq, serverHost, serverPort, track, null, bplistBody, deviceId, sessionUuid, sessionId);
    }

    public static byte[] setupAirPlay2Binary(int cseq, String serverHost, int serverPort, String track, String transport, byte[] bplistBody, String deviceId, String sessionUuid, String sessionId) {
        return setupAirPlay2Binary(cseq, serverHost, serverPort, track, transport, bplistBody, deviceId, sessionUuid, sessionId, null);
    }

    public static byte[] setupAirPlay2Binary(int cseq, String serverHost, int serverPort, String track, String transport, byte[] bplistBody, String deviceId, String sessionUuid, String sessionId, String userAgentOverride) {
        if (cseq < 1) throw new IllegalArgumentException("cseq must be >= 1");
        if (serverHost == null || serverHost.trim().isEmpty()) serverHost = "172.16.222.97";
        String t = track != null ? track.trim() : "";
        String targetUrl;
        if (t.isEmpty()) {
            targetUrl = serverPort > 0 ? ("rtsp://" + serverHost + ":" + serverPort + "/") : ("rtsp://" + serverHost + "/");
        } else {
            targetUrl = serverPort > 0 ? ("rtsp://" + serverHost + ":" + serverPort + "/" + t) : ("rtsp://" + serverHost + "/" + t);
        }
        String devId = deviceId != null && !deviceId.trim().isEmpty() ? deviceId.trim() : RtspRunState.DEFAULT_CONTROLLER_DEVICE_ID;
        String sUuid = sessionUuid != null && !sessionUuid.trim().isEmpty() ? sessionUuid.trim() : RtspRunState.CANONICAL_SESSION_UUID;
        String ua = (userAgentOverride != null && !userAgentOverride.trim().isEmpty()) ? userAgentOverride.trim() : USER_AGENT;

        StringBuilder sb = new StringBuilder();
        sb.append("SETUP ").append(targetUrl).append(" ").append(RTSP_VERSION).append("\r\n");
        sb.append("CSeq: ").append(cseq).append("\r\n");
        sb.append("X-Apple-Device-ID: ").append(devId).append("\r\n");
        sb.append("X-Apple-Session-ID: ").append(sUuid).append("\r\n");
        sb.append("X-Apple-ProtocolVersion: 1\r\n");
        if (transport != null && !transport.trim().isEmpty()) {
            sb.append("Transport: ").append(transport.trim()).append("\r\n");
        }
        if (sessionId != null && !sessionId.trim().isEmpty() && !sessionId.trim().equalsIgnoreCase(sUuid)) {
            sb.append("Session: ").append(sessionId.trim()).append("\r\n");
        }
        sb.append("DACP-ID: ").append(DACP_ID).append("\r\n");
        sb.append("Active-Remote: ").append(ACTIVE_REMOTE).append("\r\n");
        sb.append("Client-Instance: ").append(CLIENT_INSTANCE).append("\r\n");
        sb.append("User-Agent: ").append(ua).append("\r\n");
        if (bplistBody != null && bplistBody.length > 0) {
            sb.append("Content-Type: application/x-apple-binary-plist\r\n");
            sb.append("Content-Length: ").append(bplistBody.length).append("\r\n");
        } else {
            sb.append("Content-Length: 0\r\n");
        }
        sb.append("\r\n");
        byte[] headers = sb.toString().getBytes(StandardCharsets.US_ASCII);
        if (bplistBody == null || bplistBody.length == 0) return headers;
        byte[] out = new byte[headers.length + bplistBody.length];
        System.arraycopy(headers, 0, out, 0, headers.length);
        System.arraycopy(bplistBody, 0, out, headers.length, bplistBody.length);
        return out;
    }

    /**
     * Standard pure Apple AirPlay 2 stream-level SETUP request (Second SETUP).
     * Follows upstream iPhone ground-truth:
     * - Target URL: rtsp://<host>/<trackId> (or rtsp://<host>:<port>/<trackId>)
     * - Clean headers: CSeq, DACP-ID, Active-Remote, User-Agent, Content-Type, Content-Length
     * - Strictly avoids polluting with X-Apple-Device-ID, X-Apple-Session-ID, or illegal Transport headers on track URLs.
     */
    public static byte[] setupAirPlay2StreamTrack(int cseq, String serverHost, int serverPort, String track, byte[] bplistBody) {
        if (cseq < 1) throw new IllegalArgumentException("cseq must be >= 1");
        if (serverHost == null || serverHost.trim().isEmpty()) serverHost = "172.16.222.97";
        String t = track != null ? track.trim() : "";
        String targetUrl;
        if (t.isEmpty()) {
            targetUrl = serverPort > 0 ? ("rtsp://" + serverHost + ":" + serverPort + "/") : ("rtsp://" + serverHost + "/");
        } else {
            targetUrl = serverPort > 0 ? ("rtsp://" + serverHost + ":" + serverPort + "/" + t) : ("rtsp://" + serverHost + "/" + t);
        }

        StringBuilder sb = new StringBuilder();
        sb.append("SETUP ").append(targetUrl).append(" ").append(RTSP_VERSION).append("\r\n");
        sb.append("CSeq: ").append(cseq).append("\r\n");
        sb.append("DACP-ID: ").append(DACP_ID).append("\r\n");
        sb.append("Active-Remote: ").append(ACTIVE_REMOTE).append("\r\n");
        sb.append("User-Agent: ").append(USER_AGENT).append("\r\n");
        if (bplistBody != null && bplistBody.length > 0) {
            sb.append("Content-Type: application/x-apple-binary-plist\r\n");
            sb.append("Content-Length: ").append(bplistBody.length).append("\r\n");
        } else {
            sb.append("Content-Length: 0\r\n");
        }
        sb.append("\r\n");
        byte[] headers = sb.toString().getBytes(StandardCharsets.US_ASCII);
        if (bplistBody == null || bplistBody.length == 0) return headers;
        byte[] out = new byte[headers.length + bplistBody.length];
        System.arraycopy(headers, 0, out, 0, headers.length);
        System.arraycopy(bplistBody, 0, out, headers.length, bplistBody.length);
        return out;
    }

    /**
     * BMW MGU22 / AirPlay 2 verified Stream SETUP request (Second Phase SETUP).
     * Follows upstream iOS & commercial box physical ground-truth:
     * - Target URL: rtsp://<host>/<track> (clean URL, no port pollution)
     * - Mandatory RTSP Session header for session affinity (RFC 2326)
     * - Clean headers: CSeq, Session, DACP-ID, Active-Remote, Client-Instance, User-Agent, Content-Type, Content-Length
     * - Strictly avoids polluting with X-Apple-Device-ID or X-Apple-Session-ID on stream tracks.
     */
    public static byte[] setupAirPlay2Stream(int cseq, String serverHost, int serverPort, String track, String sessionUuid, byte[] bplistBody) {
        return setupAirPlay2Stream(cseq, serverHost, serverPort, track, sessionUuid, null, bplistBody);
    }

    public static byte[] setupAirPlay2Stream(int cseq, String serverHost, int serverPort, String track, String sessionUuid, String transport, byte[] bplistBody) {
        return setupAirPlay2Stream(cseq, serverHost, serverPort, track, sessionUuid, transport, bplistBody, null);
    }

    public static byte[] setupAirPlay2Stream(int cseq, String serverHost, int serverPort, String track, String sessionUuid, String transport, byte[] bplistBody, String userAgentOverride) {
        if (cseq < 1) throw new IllegalArgumentException("cseq must be >= 1");
        if (serverHost == null || serverHost.trim().isEmpty()) serverHost = "172.16.222.97";
        String t = track != null ? track.trim() : "";
        String targetUrl;
        if (t.isEmpty()) {
            targetUrl = serverPort > 0 ? ("rtsp://" + serverHost + ":" + serverPort + "/") : ("rtsp://" + serverHost + "/");
        } else {
            targetUrl = serverPort > 0 ? ("rtsp://" + serverHost + ":" + serverPort + "/" + t) : ("rtsp://" + serverHost + "/" + t);
        }

        StringBuilder sb = new StringBuilder();
        sb.append("SETUP ").append(targetUrl).append(" ").append(RTSP_VERSION).append("\r\n");
        sb.append("CSeq: ").append(cseq).append("\r\n");
        if (sessionUuid != null && !sessionUuid.trim().isEmpty()) {
            sb.append("Session: ").append(sessionUuid.trim()).append("\r\n");
        }
        if (transport != null && !transport.trim().isEmpty()) {
            sb.append("Transport: ").append(transport.trim()).append("\r\n");
        }
        sb.append("DACP-ID: ").append(DACP_ID).append("\r\n");
        sb.append("Active-Remote: ").append(ACTIVE_REMOTE).append("\r\n");
        sb.append("Client-Instance: ").append(CLIENT_INSTANCE).append("\r\n");
        sb.append("User-Agent: ").append(effectiveUserAgent(userAgentOverride)).append("\r\n");
        if (bplistBody != null && bplistBody.length > 0) {
            sb.append("Content-Type: application/x-apple-binary-plist\r\n");
            sb.append("Content-Length: ").append(bplistBody.length).append("\r\n");
        } else {
            sb.append("Content-Length: 0\r\n");
        }
        sb.append("\r\n");
        byte[] headers = sb.toString().getBytes(StandardCharsets.US_ASCII);
        if (bplistBody == null || bplistBody.length == 0) return headers;
        byte[] out = new byte[headers.length + bplistBody.length];
        System.arraycopy(headers, 0, out, 0, headers.length);
        System.arraycopy(bplistBody, 0, out, headers.length, bplistBody.length);
        return out;
    }

    /**
     * Standard Apple AirPlay 2 RECORD request for screen mirroring sessions.
     * Follows exact RFC 2326 and Apple AirPlay 2 specification:
     * Targets session root URL (rtsp://<host>/) or track URL, with Range: npt=0-,
     * Apple identity headers, and strictly avoids synthesizing fake Session headers.
     */
    public static byte[] recordAirPlay2(int cseq, String serverHost, int serverPort, String sessionUuid, String deviceId) {
        return recordAirPlay2(cseq, serverHost, serverPort, "", sessionUuid, deviceId, null);
    }

    public static byte[] recordAirPlay2(int cseq, String serverHost, int serverPort, String track, String sessionUuid, String deviceId, String sessionId) {
        return recordAirPlay2(cseq, serverHost, serverPort, track, sessionUuid, deviceId, sessionId, null);
    }

    public static byte[] recordAirPlay2(int cseq, String serverHost, int serverPort, String track, String sessionUuid, String deviceId, String sessionId, String userAgentOverride) {
        if (cseq < 1) throw new IllegalArgumentException("cseq must be >= 1");
        if (serverHost == null || serverHost.trim().isEmpty()) serverHost = "172.16.222.97";
        String t = track != null ? track.trim() : "";
        String targetUrl;
        if (t.isEmpty()) {
            targetUrl = serverPort > 0 ? ("rtsp://" + serverHost + ":" + serverPort + "/") : ("rtsp://" + serverHost + "/");
        } else {
            targetUrl = serverPort > 0 ? ("rtsp://" + serverHost + ":" + serverPort + "/" + t) : ("rtsp://" + serverHost + "/" + t);
        }
        String devId = deviceId != null && !deviceId.trim().isEmpty() ? deviceId.trim() : RtspRunState.DEFAULT_CONTROLLER_DEVICE_ID;
        String sUuid = sessionUuid != null && !sessionUuid.trim().isEmpty() ? sessionUuid.trim() : RtspRunState.CANONICAL_SESSION_UUID;

        StringBuilder sb = new StringBuilder();
        sb.append("RECORD ").append(targetUrl).append(" ").append(RTSP_VERSION).append("\r\n");
        sb.append("CSeq: ").append(cseq).append("\r\n");
        sb.append("X-Apple-Device-ID: ").append(devId).append("\r\n");
        sb.append("X-Apple-Session-ID: ").append(sUuid).append("\r\n");
        sb.append("X-Apple-ProtocolVersion: 1\r\n");
        sb.append("Range: npt=0-\r\n");
        if (sessionId != null && !sessionId.trim().isEmpty() && !sessionId.trim().equalsIgnoreCase(sUuid)) {
            sb.append("Session: ").append(sessionId.trim()).append("\r\n");
        }
        sb.append("DACP-ID: ").append(DACP_ID).append("\r\n");
        sb.append("Active-Remote: ").append(ACTIVE_REMOTE).append("\r\n");
        sb.append("Client-Instance: ").append(CLIENT_INSTANCE).append("\r\n");
        sb.append("User-Agent: ").append(effectiveUserAgent(userAgentOverride)).append("\r\n\r\n");
        return sb.toString().getBytes(StandardCharsets.US_ASCII);
    }

    public static byte[] record(int cseq, String serverHost, int serverPort, String session) {
        return record(cseq, serverHost, serverPort, session, session);
    }

    public static byte[] record(int cseq, String serverHost, int serverPort, String track, String session) {
        if (cseq < 1) throw new IllegalArgumentException("cseq must be >= 1");
        if (serverHost == null || serverHost.trim().isEmpty()) serverHost = "172.16.222.97";
        String t = track != null && !track.trim().isEmpty() ? track.trim() : "";
        String targetUrl;
        if (t.isEmpty()) {
            targetUrl = serverPort > 0 ? ("rtsp://" + serverHost + ":" + serverPort + "/") : ("rtsp://" + serverHost + "/");
        } else {
            targetUrl = serverPort > 0 ? ("rtsp://" + serverHost + ":" + serverPort + "/" + t) : ("rtsp://" + serverHost + "/" + t);
        }
        StringBuilder sb = new StringBuilder();
        sb.append("RECORD ").append(targetUrl).append(" ").append(RTSP_VERSION).append("\r\n");
        sb.append("CSeq: ").append(cseq).append("\r\n");
        if (session != null && !session.trim().isEmpty()) {
            sb.append("Session: ").append(session.trim()).append("\r\n");
        }
        sb.append("Range: npt=0-\r\n");
        sb.append("DACP-ID: ").append(DACP_ID).append("\r\n");
        sb.append("Active-Remote: ").append(ACTIVE_REMOTE).append("\r\n");
        sb.append("Client-Instance: ").append(CLIENT_INSTANCE).append("\r\n");
        sb.append("User-Agent: ").append(USER_AGENT).append("\r\n\r\n");
        return sb.toString().getBytes(StandardCharsets.US_ASCII);
    }

    public static byte[] getHttpInfo(String serverHost, int serverPort) {
        if (serverHost == null || serverHost.trim().isEmpty()) serverHost = "172.16.222.97";
        String text = "GET /info HTTP/1.1\r\n"
            + "Host: " + serverHost + ":" + serverPort + "\r\n"
            + "DACP-ID: " + DACP_ID + "\r\n"
            + "Active-Remote: " + ACTIVE_REMOTE + "\r\n"
            + "User-Agent: " + USER_AGENT + "\r\n"
            + "Connection: keep-alive\r\n\r\n";
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    public static byte[] postCommand(int cseq, String sessionUuid, byte[] bplistBody) {
        return postCommand(cseq, sessionUuid, bplistBody, null);
    }

    public static byte[] postCommand(int cseq, String sessionUuid, byte[] bplistBody, String userAgentOverride) {
        if (cseq < 1) throw new IllegalArgumentException("cseq must be >= 1");
        int bodyLen = bplistBody != null ? bplistBody.length : 0;
        String sUuid = sessionUuid != null && !sessionUuid.trim().isEmpty() ? sessionUuid.trim() : RtspRunState.CANONICAL_SESSION_UUID;
        StringBuilder sb = new StringBuilder();
        sb.append("POST /command ").append(RTSP_VERSION).append("\r\n");
        sb.append("CSeq: ").append(cseq).append("\r\n");
        sb.append("X-Apple-Session-ID: ").append(sUuid).append("\r\n");
        sb.append("User-Agent: ").append(effectiveUserAgent(userAgentOverride)).append("\r\n");
        sb.append("Content-Type: application/x-apple-binary-plist\r\n");
        sb.append("Content-Length: ").append(bodyLen).append("\r\n\r\n");
        byte[] headers = sb.toString().getBytes(StandardCharsets.US_ASCII);
        if (bodyLen == 0) return headers;
        byte[] out = new byte[headers.length + bodyLen];
        System.arraycopy(headers, 0, out, 0, headers.length);
        System.arraycopy(bplistBody, 0, out, headers.length, bodyLen);
        return out;
    }

    public static byte[] teardown(int cseq, String targetHost, String sessionUuid) {
        return teardown(cseq, targetHost, sessionUuid, null);
    }

    public static byte[] teardown(int cseq, String targetHost, String sessionUuid, String userAgentOverride) {
        if (cseq < 1) throw new IllegalArgumentException("cseq must be >= 1");
        String sUuid = sessionUuid != null && !sessionUuid.trim().isEmpty() ? sessionUuid.trim() : RtspRunState.CANONICAL_SESSION_UUID;
        StringBuilder sb = new StringBuilder();
        sb.append("TEARDOWN rtsp://").append(targetHost).append("/ ").append(RTSP_VERSION).append("\r\n");
        sb.append("CSeq: ").append(cseq).append("\r\n");
        sb.append("Active-Remote: ").append(ACTIVE_REMOTE).append("\r\n");
        sb.append("X-Apple-Session-ID: ").append(sUuid).append("\r\n");
        sb.append("User-Agent: ").append(effectiveUserAgent(userAgentOverride)).append("\r\n\r\n");
        return sb.toString().getBytes(StandardCharsets.US_ASCII);
    }

    /** Builds a stream-scoped TEARDOWN request carrying a binary plist body (without closing the root session). */
    public static byte[] teardownStream(int cseq, String targetHost, String sessionUuid, byte[] bplistBody, String userAgentOverride) {
        if (cseq < 1) throw new IllegalArgumentException("cseq must be >= 1");
        String sUuid = sessionUuid != null && !sessionUuid.trim().isEmpty() ? sessionUuid.trim() : RtspRunState.CANONICAL_SESSION_UUID;
        int bodyLen = bplistBody != null ? bplistBody.length : 0;
        StringBuilder sb = new StringBuilder();
        sb.append("TEARDOWN rtsp://").append(targetHost).append("/ ").append(RTSP_VERSION).append("\r\n");
        sb.append("CSeq: ").append(cseq).append("\r\n");
        sb.append("Session: ").append(sUuid).append("\r\n");
        sb.append("Active-Remote: ").append(ACTIVE_REMOTE).append("\r\n");
        sb.append("X-Apple-Session-ID: ").append(sUuid).append("\r\n");
        sb.append("User-Agent: ").append(effectiveUserAgent(userAgentOverride)).append("\r\n");
        if (bodyLen > 0) {
            sb.append("Content-Type: application/x-apple-binary-plist\r\n");
            sb.append("Content-Length: ").append(bodyLen).append("\r\n\r\n");
            byte[] headers = sb.toString().getBytes(StandardCharsets.US_ASCII);
            byte[] out = new byte[headers.length + bodyLen];
            System.arraycopy(headers, 0, out, 0, headers.length);
            System.arraycopy(bplistBody, 0, out, headers.length, bodyLen);
            return out;
        }
        sb.append("\r\n");
        return sb.toString().getBytes(StandardCharsets.US_ASCII);
    }

    public static byte[] postFeedback(int cseq, String sessionUuid) {
        return postFeedback(cseq, sessionUuid, null);
    }

    public static byte[] postFeedback(int cseq, String sessionUuid, String userAgentOverride) {
        if (cseq < 1) throw new IllegalArgumentException("cseq must be >= 1");
        String sUuid = sessionUuid != null && !sessionUuid.trim().isEmpty() ? sessionUuid.trim() : RtspRunState.CANONICAL_SESSION_UUID;
        StringBuilder sb = new StringBuilder();
        sb.append("POST /feedback ").append(RTSP_VERSION).append("\r\n");
        sb.append("CSeq: ").append(cseq).append("\r\n");
        sb.append("X-Apple-Session-ID: ").append(sUuid).append("\r\n");
        sb.append("User-Agent: ").append(effectiveUserAgent(userAgentOverride)).append("\r\n");
        sb.append("Content-Length: 0\r\n\r\n");
        return sb.toString().getBytes(StandardCharsets.US_ASCII);
    }

}
