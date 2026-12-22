// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * First-stage SETUP candidate matrix for the AirPlay 2 screen mirroring session,
 * including event channel wiring. Split from RtspSession without behavior changes.
 */
final class SessionSetupProbe {

    /** Result of the first-stage SETUP matrix. */
    static final class Result {
        final RtspMessage.Response setupRsp;
        final SetupCandidate matchedCandidate;
        final Long negotiatedDataPort;
        final long configuredAlivePort;
        final int cseq;
        Result(RtspMessage.Response setupRsp, SetupCandidate matchedCandidate, Long negotiatedDataPort, long configuredAlivePort, int cseq) {
            this.setupRsp = setupRsp;
            this.matchedCandidate = matchedCandidate;
            this.negotiatedDataPort = negotiatedDataPort;
            this.configuredAlivePort = configuredAlivePort;
            this.cseq = cseq;
        }
    }

    /** Runs the first-stage SETUP candidate matrix; returns null when the run was canceled. */
    static Result execute(InputStream in, OutputStream out, BooleanSupplier canceled, ProbeSession.Log log,
                          RtspRunState st, String targetHost, int port, int localTimingPort, int startCSeq) throws IOException {
    int cseq = startCSeq;
    long configuredAlivePort = 5020L;
    final java.util.concurrent.atomic.AtomicInteger activeVideoPort = st.activeVideoPort;
    final java.util.concurrent.atomic.AtomicBoolean streamSetupSuccess = st.streamSetupSuccess;
    String sessionUuid = (st.sessionUuid != null && !st.sessionUuid.trim().isEmpty())
        ? st.sessionUuid.trim()
        : RtspRunState.CANONICAL_SESSION_UUID;
    st.sessionUuid = sessionUuid;
    String primaryDevId = (st.deviceId != null && !st.deviceId.trim().isEmpty())
        ? st.deviceId.trim()
        : RtspRunState.DEFAULT_CONTROLLER_DEVICE_ID;
    st.deviceId = primaryDevId;
    byte[] combinedBinaryId1 = RtspMessage.buildMirroringCombinedBinaryPlist(sessionUuid, primaryDevId, localTimingPort, 1L, "13997179-6b5c-4b0c-b182-4de0b4b3ff43", false);
byte[] combinedBinaryDualId1 = RtspMessage.buildMirroringCombinedBinaryPlist(sessionUuid, primaryDevId, localTimingPort, 1L, "13997179-6b5c-4b0c-b182-4de0b4b3ff43", true);
byte[] combinedBinaryId64 = RtspMessage.buildMirroringCombinedBinaryPlist(sessionUuid, primaryDevId, localTimingPort, 4882189185445544350L, "13997179-6b5c-4b0c-b182-4de0b4b3ff43", false);
byte[] sessionOnlyBinary = st.useCarPlaySessionSetup
    ? RtspMessage.buildCarPlaySessionBinaryPlist(sessionUuid, primaryDevId, localTimingPort)
    : RtspMessage.buildMirroringSessionBinaryPlist(sessionUuid, primaryDevId, localTimingPort);

byte[] sessionOnlyBinaryPhone = st.useCarPlaySessionSetup
    ? RtspMessage.buildCarPlaySessionBinaryPlist(sessionUuid, "E0:42:6D:B0:13:AE", localTimingPort)
    : RtspMessage.buildMirroringSessionBinaryPlist(sessionUuid, "E0:42:6D:B0:13:AE", localTimingPort);
String sessionCand1Desc = st.useCarPlaySessionSetup ? "CarPlay-Session-Binary-Root-NoPort" : "AirPlay2-Session-Binary-Root-NoPort";
String sessionCand2Desc = st.useCarPlaySessionSetup ? "CarPlay-Session-PhoneMAC-Root-NoPort" : "AirPlay2-Session-PhoneMAC-Root-NoPort";
byte[] combinedBinaryPhone = RtspMessage.buildMirroringCombinedBinaryPlist(sessionUuid, "E0:42:6D:B0:13:AE", localTimingPort, 1L, "13997179-6b5c-4b0c-b182-4de0b4b3ff43", false);

java.util.List<SetupCandidate> candidateList = new java.util.ArrayList<>();
boolean wantHevcCandidate = st.useCarPlaySessionSetup && st.hapControlActive && RtspRunState.preferHevcEnabled;
boolean allowModernFeatures = st.useCarPlaySessionSetup && st.hapControlActive
    && (!st.forceBaselineSingleDisplay || RtspRunState.clusterMapAltScreenEnabled);
if (allowModernFeatures) {
    if (wantHevcCandidate) {
        java.util.List<String> modernHevcFeatures = java.util.Arrays.asList("viewAreas", "uiContext", "focusTransfer", "altScreen", "hevc");
        byte[] modernHevcBody = RtspMessage.buildCarPlaySessionModernBinaryPlist(
            sessionUuid, primaryDevId, localTimingPort, modernHevcFeatures);
        candidateList.add(new SetupCandidate("", null, "application/x-apple-binary-plist", modernHevcBody, "CarPlay-Session-ModernHevc-Root-NoPort", true, 0, combinedBinaryId1, "", "AirPlay/566.25.21"));
    }
    java.util.List<String> requestedFeatures = java.util.Arrays.asList("viewAreas", "uiContext", "focusTransfer", "altScreen");
    byte[] modernFeaturesBody = RtspMessage.buildCarPlaySessionModernBinaryPlist(
        sessionUuid, primaryDevId, localTimingPort, requestedFeatures);
    byte[] modernNoFeaturesBody = RtspMessage.buildCarPlaySessionModernBinaryPlist(
        sessionUuid, primaryDevId, localTimingPort, null);
    // In HAP AEAD-authenticated sessions, probe modern iOS 15.5 / 566.25.21 + features first (467B, physically verified in v0.1.104).
    // In BMW MGU-48, declaring canonical features [viewAreas, uiContext, focusTransfer, altScreen] allows BMW to negotiate
    // enabledFeatures=[viewAreas, uiContext, focusTransfer, altScreen] and multi-display viewAreas (2736x800@60fps).
    candidateList.add(new SetupCandidate("", null, "application/x-apple-binary-plist", modernFeaturesBody, "CarPlay-Session-ModernFeatures-Root-NoPort", true, 0, combinedBinaryId1, "", "AirPlay/566.25.21"));
    candidateList.add(new SetupCandidate("", null, "application/x-apple-binary-plist", modernNoFeaturesBody, "CarPlay-Session-Modern-Root-NoPort", true, 0, combinedBinaryId1, "", "AirPlay/566.25.21"));
}
if (wantHevcCandidate && !allowModernFeatures) {
    byte[] sessionHevcBinary = RtspMessage.buildCarPlaySessionBinaryPlist(
        sessionUuid, primaryDevId, localTimingPort, java.util.Collections.singletonList("hevc"));
    candidateList.add(new SetupCandidate("", null, "application/x-apple-binary-plist", sessionHevcBinary, "CarPlay-Session-Hevc-Root-NoPort", true, 0, combinedBinaryId1, ""));
}
// 1. AirPlay 2 / CarPlay 纯会话分步 SETUP 候选 (获取 eventPort/timingPort/alivePort/enabledFeatures)
candidateList.add(new SetupCandidate("", null, "application/x-apple-binary-plist", sessionOnlyBinary, sessionCand1Desc, true, 0, combinedBinaryId1, ""));
// 2. 采用本机蓝牙 MAC 的纯会话级 SETUP
candidateList.add(new SetupCandidate("", null, "application/x-apple-binary-plist", sessionOnlyBinaryPhone, sessionCand2Desc, true, 0, combinedBinaryId1, ""));
// 3. 标准 AirPlay 2 Combined 一阶段全协商：携带 stream 110 (id=1L, displayUUID)，根 URL 无端口
candidateList.add(new SetupCandidate("", null, "application/x-apple-binary-plist", combinedBinaryId1, "AirPlay2-Combined-PureStreams-Id1-NoPort", true, 0, combinedBinaryId1, ""));
// 4. AirPlay 2 Combined 兼容双键协商：同时声明 streams 与 screenStreams (id=1L)
candidateList.add(new SetupCandidate("", null, "application/x-apple-binary-plist", combinedBinaryDualId1, "AirPlay2-Combined-DualKeys-Id1-NoPort", true, 0, combinedBinaryDualId1, ""));
// 5. AirPlay 2 Combined 64-bit 序号协商 (id=4882189185445544350L)
candidateList.add(new SetupCandidate("", null, "application/x-apple-binary-plist", combinedBinaryId64, "AirPlay2-Combined-PureStreams-Id64-NoPort", true, 0, combinedBinaryId64, ""));

SetupCandidate[] candidates = candidateList.toArray(new SetupCandidate[0]);

RtspMessage.Response setupRsp = null;
SetupCandidate matchedCandidate = null;
Long negotiatedDataPort = null;

for (SetupCandidate sc : candidates) {
    if (canceled.getAsBoolean()) return null;
    try {
        int reqCSeq = cseq++;
        String candDevId = (sc.desc != null && sc.desc.contains("PhoneMAC")) ? "E0:42:6D:B0:13:AE" : primaryDevId;
        byte[] setupReq = sc.standardAirPlayHeaders
            ? RtspMessage.setupAirPlay2Binary(reqCSeq, targetHost, sc.targetPort, sc.track, null, sc.body, candDevId, sessionUuid, null, sc.userAgentOverride)
            : RtspMessage.setup(reqCSeq, targetHost, sc.targetPort, sc.track, sc.transport, null, candDevId, sessionUuid, sc.contentType, sc.body);
        out.write(setupReq);
        out.flush();
        log.event("RTSP_SETUP_SENT", "cseq=" + reqCSeq + " track=" + (sc.track == null || sc.track.isEmpty() ? "/" : sc.track) + " profile=" + sc.desc
            + (sc.transport != null ? " transport=" + sc.transport : " body_len=" + (sc.body != null ? sc.body.length : 0)));

        setupRsp = RtspMessage.readResponse(in);
        log.event("RTSP_SETUP_RESPONSE", "status=" + setupRsp.statusCode + " " + setupRsp.statusMessage
            + " cseq=" + setupRsp.getCSeq() + " transport=" + (setupRsp.getTransport() != null ? setupRsp.getTransport() : "none")
            + " session=" + (setupRsp.getSession() != null ? setupRsp.getSession() : "none"));

        if (setupRsp.statusCode == 200) {
            matchedCandidate = sc;
            st.userAgent = (sc.userAgentOverride != null && !sc.userAgentOverride.trim().isEmpty())
                ? sc.userAgentOverride.trim()
                : RtspMessage.USER_AGENT;
            log.event("RTSP_SETUP_SUCCESS", "宝马车机已响应 200 OK！profile=" + sc.desc
                + " track=" + (sc.track == null || sc.track.isEmpty() ? "/" : sc.track)
                + " ua=" + st.userAgent
                + " session=" + (setupRsp.getSession() != null ? setupRsp.getSession() : "none")
                + " server_transport=" + (setupRsp.getTransport() != null ? setupRsp.getTransport() : "none"));

            if (setupRsp.body != null && setupRsp.body.length > 0) {
                if (setupRsp.body.length >= 8 && setupRsp.body[0] == 'b' && setupRsp.body[1] == 'p' && setupRsp.body[2] == 'l' && setupRsp.body[3] == 'i' && setupRsp.body[4] == 's' && setupRsp.body[5] == 't') {
                    Map<String, Object> respDict = BinaryPlistReader.parseRootDict(setupRsp.body);
                    if (respDict != null) {
                        Long eventPort = BinaryPlistReader.getLong(respDict, "eventPort");
                        Long timingPort = BinaryPlistReader.getLong(respDict, "timingPort");
                        if (timingPort != null && timingPort > 0 && st.ntpResponder != null) {
                            st.ntpResponder.setPeerTimingEndpoint(targetHost, timingPort.intValue());
                        }
                        Long alivePort = BinaryPlistReader.getLong(respDict, "keepAlivePort");
                        String keepAliveSource = "keepAlivePort";
                        if (alivePort == null || alivePort <= 0) {
                            alivePort = BinaryPlistReader.getLong(respDict, "alivePort");
                            keepAliveSource = (alivePort != null && alivePort > 0) ? "alivePort" : "default_5020";
                        }
                        if (alivePort != null && alivePort > 0) {
                            configuredAlivePort = alivePort;
                            st.explicitKeepAlivePort = true;
                            st.negotiatedKeepAlivePort = alivePort.intValue();
                            st.keepAlivePortSource = keepAliveSource;
                        } else {
                            st.explicitKeepAlivePort = false;
                            st.negotiatedKeepAlivePort = (int) configuredAlivePort;
                            st.keepAlivePortSource = "default_5020";
                        }
                        Object features = respDict.get("enabledFeatures");
                        boolean hevcEchoed = false;
                        boolean altScreenEchoed = false;
                        boolean uiContextEchoed = false;
                        if (features instanceof List) {
                            List<?> featList = (List<?>) features;
                            st.modernCarPlayFeaturesEnabled = !featList.isEmpty();
                            for (Object fObj : featList) {
                                if (fObj == null) continue;
                                String fStr = String.valueOf(fObj).trim();
                                if ("hevc".equalsIgnoreCase(fStr)) {
                                    hevcEchoed = true;
                                } else if ("altScreen".equalsIgnoreCase(fStr)) {
                                    altScreenEchoed = true;
                                } else if ("uiContext".equalsIgnoreCase(fStr)) {
                                    uiContextEchoed = true;
                                }
                            }
                        } else {
                            st.modernCarPlayFeaturesEnabled = false;
                        }
                        st.hevcFeatureNegotiated = hevcEchoed && (sc.desc != null && sc.desc.contains("Hevc"));
                        st.altScreenFeatureNegotiated = altScreenEchoed;
                        st.uiContextFeatureNegotiated = uiContextEchoed;

                        // 从第一阶段 SETUP 响应解析数据推流端口 (支持 Combined 一阶段协商)
                        Long dataPort = InfoDescriptorParser.extractDataPortFromPlist(respDict);
                        if (dataPort != null && dataPort > 0) {
                            negotiatedDataPort = dataPort;
                            activeVideoPort.set(dataPort.intValue());
                            streamSetupSuccess.set(true);
                            log.event("RTSP_SETUP_DATA_PORT", "第一阶段 SETUP 响应已分配视频推流端口: dataPort=" + dataPort + " (Combined 一阶段流就绪)");
                        }

                        if (negotiatedDataPort == null) {
                            String tr = setupRsp.getTransport();
                            if (tr != null) {
                                int spIdx = tr.indexOf("server_port=");
                                if (spIdx >= 0) {
                                    int dash = tr.indexOf('-', spIdx);
                                    int semi = tr.indexOf(';', spIdx);
                                    int end = dash >= 0 ? dash : (semi >= 0 ? semi : tr.length());
                                    try {
                                        negotiatedDataPort = Long.parseLong(tr.substring(spIdx + 12, end).trim());
                                        activeVideoPort.set(negotiatedDataPort.intValue());
                                        streamSetupSuccess.set(true);
                                        log.event("RTSP_SETUP_DATA_PORT", "从第一阶段 Transport 头提取到车机视频端口: " + negotiatedDataPort);
                                    } catch (Exception ignored) {}
                                }
                            }
                        }

                        log.event("RTSP_SETUP_CHANNELS", "eventPort=" + (eventPort != null ? eventPort : "none")
                            + " timingPort=" + (timingPort != null ? timingPort : "none")
                            + " alivePort=" + (alivePort != null ? alivePort : "none") + " (effAlivePort=" + configuredAlivePort
                            + ", source=" + st.keepAlivePortSource
                            + (alivePort == null ? "，车机未下发该端口，此值为内置默认" : "") + ")"
                            + " dataPort=" + (negotiatedDataPort != null ? negotiatedDataPort : "none")
                            + " enabledFeatures=" + (features != null ? features.toString() : "none"));
                        log.event("RTSP_SETUP_BODY_KEYS", "会话 SETUP 响应键集合: " + respDict.keySet() + " body_len=" + setupRsp.body.length);

                        if (eventPort != null && eventPort > 0) {
                            try {
                                java.net.Socket evSock = new java.net.Socket();
                                java.net.InetAddress bindAddr = RtspRunState.parseNonLoopbackIpv4(st.localIp);
                                if (bindAddr != null) {
                                    try {
                                        evSock.bind(new java.net.InetSocketAddress(bindAddr, 0));
                                    } catch (Exception bindErr) {
                                        try { evSock.close(); } catch (Exception ignored) {}
                                        evSock = new java.net.Socket();
                                    }
                                }
                                st.eventSocket = evSock;
                                try { st.eventSocket.setTcpNoDelay(true); } catch (Exception ignored) {}
                                try { st.eventSocket.setTrafficClass(0xB8); } catch (Exception ignored) {}
                                st.eventSocket.connect(new java.net.InetSocketAddress(targetHost, eventPort.intValue()), 1000);
                                st.eventSocket.setSoTimeout(0);
                                log.event("RTSP_EVENT_CLIENT_CONNECTED", "已连通车机事件通道 eventPort=" + eventPort);

                                EventChannelListener.start(st.eventSocket, targetHost, st, log);
                            } catch (Exception e) {
                                log.event("RTSP_EVENT_CLIENT_WARN", "eventPort=" + eventPort + " exception=" + e.getClass().getSimpleName());
                            }
                        }
                    }
                }
            }
            if (st.onSessionSetupSuccess != null) {
                try {
                    st.onSessionSetupSuccess.run();
                } catch (Throwable ignored) {}
            }
            break;
        } else {
            log.event("RTSP_SETUP_CANDIDATE_NEXT", "profile=" + sc.desc + " status=" + setupRsp.statusCode + "；尝试下一候选参数");
        }
    } catch (java.net.SocketTimeoutException e) {
        log.event("RTSP_SETUP_CANDIDATE_TIMEOUT", "profile=" + sc.desc + " exception=" + e.getClass().getSimpleName() + "；尝试下一候选参数");
    } catch (Exception e) {
        if (e instanceof HapStreamCipher.HapProtocolException || RtspMessage.isConnectionClosed(e)) {
            st.controlClosed.set(true);
            log.event("RTSP_SETUP_CONTROL_ABORT", "profile=" + sc.desc + " 控制通道中断: exception="
                + e.getClass().getSimpleName());
            break;
        }
        log.event("RTSP_SETUP_CANDIDATE_ERROR", "profile=" + sc.desc + " exception=" + e.getClass().getSimpleName() + "；尝试下一候选参数");
    }
    }

    return new Result(setupRsp, matchedCandidate, negotiatedDataPort, configuredAlivePort, cseq);
    }

    static final class SetupCandidate {
        final String track;
        final String transport;
        final String contentType;
        final byte[] body;
        final String desc;
        final boolean standardAirPlayHeaders;
        final int targetPort;
        final byte[] secondStepBody;
        final String secondStepTrack;
        final String userAgentOverride;

        SetupCandidate(String track, String transport, String desc) {
            this(track, transport, null, null, desc, false, 7000, null, null, null);
        }

        SetupCandidate(String track, String transport, String contentType, byte[] body, String desc) {
            this(track, transport, contentType, body, desc, false, 7000, null, null, null);
        }

        SetupCandidate(String track, String transport, String contentType, byte[] body, String desc, boolean standardAirPlayHeaders, int targetPort) {
            this(track, transport, contentType, body, desc, standardAirPlayHeaders, targetPort, null, null, null);
        }

        SetupCandidate(String track, String transport, String contentType, byte[] body, String desc, boolean standardAirPlayHeaders, int targetPort, byte[] secondStepBody, String secondStepTrack) {
            this(track, transport, contentType, body, desc, standardAirPlayHeaders, targetPort, secondStepBody, secondStepTrack, null);
        }

        SetupCandidate(String track, String transport, String contentType, byte[] body, String desc, boolean standardAirPlayHeaders, int targetPort, byte[] secondStepBody, String secondStepTrack, String userAgentOverride) {
            this.track = track;
            this.transport = transport;
            this.contentType = contentType;
            this.body = body;
            this.desc = desc;
            this.standardAirPlayHeaders = standardAirPlayHeaders;
            this.targetPort = targetPort;
            this.secondStepBody = secondStepBody;
            this.secondStepTrack = secondStepTrack;
            this.userAgentOverride = userAgentOverride;
        }
    }
}
