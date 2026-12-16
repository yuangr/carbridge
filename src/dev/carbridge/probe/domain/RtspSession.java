// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * Executes the initial RTSP capabilities negotiation (OPTIONS + GET /info) with the vehicle head unit.
 * Decoupled from transport; operates over any InputStream and OutputStream.
 * Orchestrates the pairing, session SETUP, stream SETUP and hold-loop probes.
 */
public final class RtspSession {

    public static String run(InputStream in, OutputStream out, BooleanSupplier canceled, ProbeSession.Log log) throws IOException {
        return run(in, out, "172.16.222.97", 7000, "172.16.222.105", canceled, log);
    }

    public static String run(InputStream in, OutputStream out, String targetHost, int port, String localIp, BooleanSupplier canceled, ProbeSession.Log log) throws IOException {
        return run(in, out, targetHost, port, localIp, canceled, log, null);
    }

    /**
     * Runs the negotiation with an optional platform video frame source.
     *
     * <p>When {@code videoSource} is null the stream probes fall back to the pure-Java synthetic
     * H.264 generator, preserving the original behavior. When non-null (for example an Android
     * MediaCodec encoder), the stream probes prefer it and still fall back per keyframe if it
     * produces no output.
     */
    public static String run(InputStream in, OutputStream out, String targetHost, int port, String localIp, BooleanSupplier canceled, ProbeSession.Log log, VideoFrameSource videoSource) throws IOException {
        return run(in, out, targetHost, port, localIp, canceled, log, videoSource, true, false);
    }

    /**
     * Runs the negotiation with explicit control over RECORD retry and pre-RECORD stream SETUP ordering.
     */
    public static String run(InputStream in, OutputStream out, String targetHost, int port, String localIp, BooleanSupplier canceled, ProbeSession.Log log, VideoFrameSource videoSource, boolean allowRecordRetry, boolean preRecordStreamSetup) throws IOException {
        return run(in, out, targetHost, port, localIp, canceled, log, videoSource, allowRecordRetry, preRecordStreamSetup, true, false);
    }

    /**
     * Runs the negotiation with explicit control over RECORD retry, pre-RECORD stream SETUP, HAP encryption,
     * and CarPlay vs mirroring session SETUP payload formatting.
     */
    public static String run(InputStream in, OutputStream out, String targetHost, int port, String localIp, BooleanSupplier canceled, ProbeSession.Log log, VideoFrameSource videoSource, boolean allowRecordRetry, boolean preRecordStreamSetup, boolean allowHapEncryption, boolean useCarPlaySessionSetup) throws IOException {
        return run(in, out, targetHost, port, localIp, canceled, log, videoSource,
            allowRecordRetry, preRecordStreamSetup, allowHapEncryption, !allowHapEncryption, useCarPlaySessionSetup, null);
    }

    /**
     * Runs the negotiation with explicit control over HAP encryption, skipping /pair-setup,
     * CarPlay vs mirroring SETUP payload, and optional socket timeout adjustments.
     */
    public static String run(InputStream in, OutputStream out, String targetHost, int port, String localIp, BooleanSupplier canceled, ProbeSession.Log log, VideoFrameSource videoSource, boolean allowRecordRetry, boolean preRecordStreamSetup, boolean allowHapEncryption, boolean skipPairSetup, boolean useCarPlaySessionSetup, java.util.function.IntConsumer soTimeoutSetter) throws IOException {
        return run(in, out, targetHost, port, localIp, canceled, log, videoSource,
            allowRecordRetry, preRecordStreamSetup, allowHapEncryption, skipPairSetup, useCarPlaySessionSetup, soTimeoutSetter, null);
    }

    /**
     * Runs the negotiation with optional persistent HAP pairing store ({@code pairingStore}):
     * when non-null, prioritizes stored /pair-verify or full non-transient /pair-setup M1-M6 -> /pair-verify.
     */
    public static String run(InputStream in, OutputStream out, String targetHost, int port, String localIp, BooleanSupplier canceled, ProbeSession.Log log, VideoFrameSource videoSource, boolean allowRecordRetry, boolean preRecordStreamSetup, boolean allowHapEncryption, boolean skipPairSetup, boolean useCarPlaySessionSetup, java.util.function.IntConsumer soTimeoutSetter, HapPairingStore pairingStore) throws IOException {
        return run(in, out, targetHost, port, localIp, canceled, log, videoSource,
            allowRecordRetry, preRecordStreamSetup, allowHapEncryption, skipPairSetup, useCarPlaySessionSetup, soTimeoutSetter, pairingStore, null);
    }

    /**
     * Runs the negotiation with optional persistent HAP pairing store and dynamic {@link VideoFrameSource.Factory}
     * so GET /info negotiated display dimensions (e.g. 2736x800 in viewAreas mode) resize the H.264 encoder cleanly.
     */
    public static String run(InputStream in, OutputStream out, String targetHost, int port, String localIp, BooleanSupplier canceled, ProbeSession.Log log, VideoFrameSource videoSource, boolean allowRecordRetry, boolean preRecordStreamSetup, boolean allowHapEncryption, boolean skipPairSetup, boolean useCarPlaySessionSetup, java.util.function.IntConsumer soTimeoutSetter, HapPairingStore pairingStore, VideoFrameSource.Factory videoSourceFactory) throws IOException {
        return run(in, out, targetHost, port, localIp, canceled, log, videoSource,
            allowRecordRetry, preRecordStreamSetup, allowHapEncryption, skipPairSetup, useCarPlaySessionSetup,
            soTimeoutSetter, pairingStore, videoSourceFactory, false, null);
    }

    /**
     * Runs the negotiation with explicit control over baseline single-display fallback and an optional
     * post-session-SETUP callback (e.g. re-announcing mDNS/Bonjour services right after SETUP / 200 OK).
     */
    public static String run(InputStream in, OutputStream out, String targetHost, int port, String localIp, BooleanSupplier canceled, ProbeSession.Log log, VideoFrameSource videoSource, boolean allowRecordRetry, boolean preRecordStreamSetup, boolean allowHapEncryption, boolean skipPairSetup, boolean useCarPlaySessionSetup, java.util.function.IntConsumer soTimeoutSetter, HapPairingStore pairingStore, VideoFrameSource.Factory videoSourceFactory, boolean forceBaselineSingleDisplay, Runnable onSessionSetupSuccess) throws IOException {
        return run(in, out, targetHost, port, localIp, canceled, log, videoSource,
            allowRecordRetry, preRecordStreamSetup, allowHapEncryption, skipPairSetup, useCarPlaySessionSetup,
            soTimeoutSetter, pairingStore, videoSourceFactory, forceBaselineSingleDisplay, false, onSessionSetupSuccess);
    }

    /**
     * Runs the negotiation with explicit control over baseline single-display fallback, deferring post-RECORD
     * Track 1 Stream SETUP until an eventPort notification arrives, and a post-session-SETUP callback.
     */
    public static String run(InputStream in, OutputStream out, String targetHost, int port, String localIp, BooleanSupplier canceled, ProbeSession.Log log, VideoFrameSource videoSource, boolean allowRecordRetry, boolean preRecordStreamSetup, boolean allowHapEncryption, boolean skipPairSetup, boolean useCarPlaySessionSetup, java.util.function.IntConsumer soTimeoutSetter, HapPairingStore pairingStore, VideoFrameSource.Factory videoSourceFactory, boolean forceBaselineSingleDisplay, boolean deferStreamSetupUntilEvent, Runnable onSessionSetupSuccess) throws IOException {
        return run(in, out, targetHost, port, localIp, canceled, log, videoSource,
            allowRecordRetry, preRecordStreamSetup, allowHapEncryption, skipPairSetup, useCarPlaySessionSetup,
            soTimeoutSetter, pairingStore, videoSourceFactory, forceBaselineSingleDisplay, deferStreamSetupUntilEvent,
            onSessionSetupSuccess, null);
    }

    /**
     * Runs the negotiation with an optional normalized controller Bluetooth MAC / device ID override
     * so SETUP, RECORD, and Stream SETUP match the NSD/mDNS controller advertisement.
     */
    public static String run(InputStream in, OutputStream out, String targetHost, int port, String localIp, BooleanSupplier canceled, ProbeSession.Log log, VideoFrameSource videoSource, boolean allowRecordRetry, boolean preRecordStreamSetup, boolean allowHapEncryption, boolean skipPairSetup, boolean useCarPlaySessionSetup, java.util.function.IntConsumer soTimeoutSetter, HapPairingStore pairingStore, VideoFrameSource.Factory videoSourceFactory, boolean forceBaselineSingleDisplay, boolean deferStreamSetupUntilEvent, Runnable onSessionSetupSuccess, String controllerDeviceId) throws IOException {
        return run(in, out, targetHost, port, localIp, canceled, log, videoSource,
            allowRecordRetry, preRecordStreamSetup, allowHapEncryption, skipPairSetup, useCarPlaySessionSetup,
            soTimeoutSetter, pairingStore, videoSourceFactory, forceBaselineSingleDisplay, deferStreamSetupUntilEvent,
            onSessionSetupSuccess, controllerDeviceId, null);
    }

    /**
     * Runs the negotiation with an optional HID report consumer invoked on decoded touch/hardkey reports.
     */
    public static String run(InputStream in, OutputStream out, String targetHost, int port, String localIp, BooleanSupplier canceled, ProbeSession.Log log, VideoFrameSource videoSource, boolean allowRecordRetry, boolean preRecordStreamSetup, boolean allowHapEncryption, boolean skipPairSetup, boolean useCarPlaySessionSetup, java.util.function.IntConsumer soTimeoutSetter, HapPairingStore pairingStore, VideoFrameSource.Factory videoSourceFactory, boolean forceBaselineSingleDisplay, boolean deferStreamSetupUntilEvent, Runnable onSessionSetupSuccess, String controllerDeviceId, java.util.function.Consumer<CarPlayHidDecoder.DecodedReport> hidEventListener) throws IOException {
        return run(in, out, targetHost, port, localIp, canceled, log, videoSource,
            allowRecordRetry, preRecordStreamSetup, allowHapEncryption, skipPairSetup, useCarPlaySessionSetup,
            soTimeoutSetter, pairingStore, videoSourceFactory, forceBaselineSingleDisplay, deferStreamSetupUntilEvent,
            onSessionSetupSuccess, controllerDeviceId, hidEventListener, null);
    }

    /**
     * Runs the negotiation with an optional HID report consumer and an optional CarPlay
     * {@link AudioFrameSource.Factory} for {@code MainHighAudio (type=102)} Wi-Fi streaming.
     */
    public static String run(InputStream in, OutputStream out, String targetHost, int port, String localIp, BooleanSupplier canceled, ProbeSession.Log log, VideoFrameSource videoSource, boolean allowRecordRetry, boolean preRecordStreamSetup, boolean allowHapEncryption, boolean skipPairSetup, boolean useCarPlaySessionSetup, java.util.function.IntConsumer soTimeoutSetter, HapPairingStore pairingStore, VideoFrameSource.Factory videoSourceFactory, boolean forceBaselineSingleDisplay, boolean deferStreamSetupUntilEvent, Runnable onSessionSetupSuccess, String controllerDeviceId, java.util.function.Consumer<CarPlayHidDecoder.DecodedReport> hidEventListener, AudioFrameSource.Factory audioSourceFactory) throws IOException {
        if (canceled.getAsBoolean()) return "CANCELED";

        // Step 1: Send RTSP OPTIONS
        byte[] optionsReq = RtspMessage.options(1);
        out.write(optionsReq);
        out.flush();
        log.event("RTSP_OPTIONS_SENT", "cseq=1 target=* user_agent=" + RtspMessage.USER_AGENT);

        if (canceled.getAsBoolean()) return "CANCELED";

        // Step 2: Read OPTIONS response
        RtspMessage.Response optionsRsp = RtspMessage.readResponse(in);
        log.event("RTSP_OPTIONS_RESPONSE", "status=" + optionsRsp.statusCode + " " + optionsRsp.statusMessage
            + " cseq=" + optionsRsp.getCSeq() + " public=" + (optionsRsp.getPublicMethods() != null ? optionsRsp.getPublicMethods() : "none"));

        if (optionsRsp.statusCode != 200) {
            log.event("RTSP_OPTIONS_FAILED", "status_code=" + optionsRsp.statusCode);
            return "RTSP_OPTIONS_REJECTED";
        }

        if (canceled.getAsBoolean()) return "CANCELED";

        int cseq = 2;

        // Step 3: Pairing matrix (or persistent M1-M6 + /pair-verify) + MFi /auth-setup
        PairingProbe.Result pairRes = PairingProbe.executeWithResult(
            in, out, canceled, log, targetHost, port, cseq, allowHapEncryption, skipPairSetup, soTimeoutSetter, pairingStore);
        if (pairRes.canceled) return "CANCELED";
        if (pairRes.hapControlFailed) return "RTSP_HAP_HANDSHAKE_FAILED";
        if (pairRes.plainAuthFailedAfterPairSetup) return "RTSP_PAIR_AUTH_FAILED";
        cseq = pairRes.cseq;
        InputStream activeIn = pairRes.controlIn;
        OutputStream activeOut = pairRes.controlOut;

        if (canceled.getAsBoolean()) return "CANCELED";

        RtspRunState st = new RtspRunState();
        st.hidEventListener = hidEventListener;
        st.sessionUuid = RtspRunState.CANONICAL_SESSION_UUID;
        st.deviceId = RtspRunState.resolveControllerDeviceId(controllerDeviceId);
        if (pairingStore != null) {
            HapPairingStore.Credential cred = pairingStore.load();
            if (cred != null && cred.clientPairingId != null && !cred.clientPairingId.trim().isEmpty()) {
                st.clientPairingId = cred.clientPairingId.trim();
            }
        }
        st.targetHost = targetHost;
        st.localIp = localIp;
        st.forceBaselineSingleDisplay = forceBaselineSingleDisplay;
        st.deferStreamSetupUntilEvent = deferStreamSetupUntilEvent;
        st.onSessionSetupSuccess = onSessionSetupSuccess;
        st.soTimeoutSetter = soTimeoutSetter;
        st.supportsSocketTimeout = (soTimeoutSetter != null) && !(in instanceof PipedInputStream) && !(in instanceof ByteArrayInputStream);
        st.hapSharedKey = pairRes.hapSharedKey;
        st.hapControlActive = pairRes.hapControlActive;
        st.pairVerifySucceeded = pairRes.pairVerifySucceeded;
        st.useCarPlaySessionSetup = useCarPlaySessionSetup;
        st.videoSource = videoSource;
        st.videoSourceFactory = videoSourceFactory;
        st.audioSourceFactory = audioSourceFactory;
        st.altVideoSourceFactory = StreamSetupProbe.getAltVideoSourceFactory();
        st.navAudioSourceFactory = StreamSetupProbe.getNavAudioSourceFactory();
        if (videoSource != null && videoSource.width() > 0 && videoSource.height() > 0) {
            st.activeDisplayWidth = videoSource.width();
            st.activeDisplayHeight = videoSource.height();
        }
        st.videoStream = new VideoStreamSelector(
            videoSource,
            st.activeDisplayWidth,
            st.activeDisplayHeight,
            log);
        log.event("VIDEO_STREAM_SELECTOR", "本会话码流策略: " + st.videoStream.describe()
            + "；单一码流，不逐帧混用合成帧 (hapControlActive=" + st.hapControlActive
            + ", pairVerify=" + st.pairVerifySucceeded
            + ", useCarPlaySessionSetup=" + st.useCarPlaySessionSetup + ")");
        NtpTimingResponder ntp = new NtpTimingResponder();
        st.ntpResponder = ntp;

        try {
            // Step 4: SETUP Multi-Candidate Matrix (AirPlay 2 Two-Stage Screen Mirroring / CarPlay)
            int localTimingPort = ntp.start(log, targetHost, 6020, localIp);

            SessionSetupProbe.Result setupResult =
                SessionSetupProbe.execute(activeIn, activeOut, canceled, log, st, targetHost, port, localTimingPort, cseq);
            if (setupResult == null) return "CANCELED";
            if (st.controlClosed.get()) {
                return "RTSP_CONTROL_CLOSED";
            }
            cseq = setupResult.cseq;

            if (setupResult.setupRsp != null && setupResult.setupRsp.statusCode == 200) {
                return StreamSetupProbe.execute(activeIn, activeOut, canceled, log, st, targetHost, port, localTimingPort, cseq,
                    setupResult.setupRsp, setupResult.matchedCandidate, setupResult.negotiatedDataPort,
                    setupResult.configuredAlivePort, allowRecordRetry, preRecordStreamSetup).status;
            }

        // Fallback probe via HTTP/1.1
        if (canceled.getAsBoolean()) return "CANCELED";
        log.event("RTSP_HTTP_INFO_PROBE", "SETUP候选均未返回200，探测 HTTP/1.1 /info 端口特征");
        try {
            byte[] httpInfoReq = RtspMessage.getHttpInfo(targetHost, port);
            activeOut.write(httpInfoReq);
            activeOut.flush();
            log.event("HTTP_GET_INFO_SENT", "target=/info proto=HTTP/1.1");
            RtspMessage.Response httpInfoRsp = RtspMessage.readResponse(activeIn);
            log.event("HTTP_GET_INFO_RESPONSE", "status=" + httpInfoRsp.statusCode + " " + httpInfoRsp.statusMessage
                + " len=" + httpInfoRsp.getContentLength());
            if (httpInfoRsp.statusCode == 200 && httpInfoRsp.body.length > 0) {
                InfoDescriptorParser.parseInfoBody(httpInfoRsp.body, log);
                return "RTSP_HANDSHAKE_COMPLETE";
            }
        } catch (Exception e) {
            log.event("HTTP_GET_INFO_FAILED", "exception=" + e.getClass().getSimpleName());
        }

            return "RTSP_SETUP_REJECTED";
        } finally {
            if (st.sessionUuid != null && st.targetHost != null && !st.controlClosed.get()) {
                try {
                    int tdCSeq = ++st.lastCSeq;
                    byte[] tdReq = RtspMessage.teardown(tdCSeq, st.targetHost, st.sessionUuid, st.userAgent);
                    activeOut.write(tdReq);
                    activeOut.flush();
                    log.event("RTSP_TEARDOWN_SENT", "会话退出：已向车机下发标准 TEARDOWN 释放推流资源 (cseq=" + tdCSeq + " uuid=" + st.sessionUuid + ")");
                } catch (Exception ignored) {}
            }
            ntp.stop();
            if (st.aliveSocket != null) {
                try { st.aliveSocket.close(); } catch (Exception ignored) {}
            }
            if (st.keepAliveUdpSocket != null) {
                try { st.keepAliveUdpSocket.close(); } catch (Exception ignored) {}
            }
            if (st.eventSocket != null) {
                try { st.eventSocket.close(); } catch (Exception ignored) {}
            }
            java.net.DatagramSocket vUdp = st.activeVideoUdp.get();
            if (vUdp != null) {
                try { vUdp.close(); } catch (Exception ignored) {}
            }
            java.net.Socket vTcp = st.activeVideoTcp.get();
            if (vTcp != null) {
                try { vTcp.close(); } catch (Exception ignored) {}
            }
            java.net.Socket iapTcp = st.activeIap2TunnelTcp.getAndSet(null);
            if (iapTcp != null) {
                try { iapTcp.close(); } catch (Exception ignored) {}
            }
            st.audioPumpStop.set(true);
            java.net.Socket aTcp = st.activeAudioTcp.getAndSet(null);
            if (aTcp != null) {
                try { aTcp.close(); } catch (Exception ignored) {}
            }
            java.net.DatagramSocket aUdp = st.activeAudioUdp.getAndSet(null);
            if (aUdp != null) {
                try { aUdp.close(); } catch (Exception ignored) {}
            }
            java.net.DatagramSocket aCtrlUdp = st.activeAudioControlUdp.getAndSet(null);
            if (aCtrlUdp != null) {
                try { aCtrlUdp.close(); } catch (Exception ignored) {}
            }
            if (st.audioSource != null) {
                try { st.audioSource.release(); } catch (Exception ignored) {}
            }
            if (st.videoSource != null && st.videoSource != videoSource) {
                try { st.videoSource.release(); } catch (Exception ignored) {}
            }
            st.altScreenStopRequested.set(true);
            st.altScreenActive.set(false);
            st.activeAltVideoCipher.set(null);
            java.net.Socket altTcp = st.activeAltVideoTcp.getAndSet(null);
            if (altTcp != null) {
                try { altTcp.close(); } catch (Exception ignored) {}
            }
            if (st.altVideoSource != null) {
                try { st.altVideoSource.release(); } catch (Exception ignored) {}
                st.altVideoSource = null;
            }
            st.navAudioPumpStop.set(true);
            st.navAudioActive = false;
            java.net.Socket navTcp = st.activeNavAudioTcp.getAndSet(null);
            if (navTcp != null) {
                try { navTcp.close(); } catch (Exception ignored) {}
            }
            java.net.DatagramSocket navUdp = st.activeNavAudioUdp.getAndSet(null);
            if (navUdp != null) {
                try { navUdp.close(); } catch (Exception ignored) {}
            }
            java.net.DatagramSocket navCtrlUdp = st.activeNavAudioControlUdp.getAndSet(null);
            if (navCtrlUdp != null) {
                try { navCtrlUdp.close(); } catch (Exception ignored) {}
            }
            if (st.navAudioSource != null) {
                try { st.navAudioSource.release(); } catch (Exception ignored) {}
                st.navAudioSource = null;
            }
        }
    }

    public static java.net.Socket connectVideoTcp(String host, int port, ProbeSession.Log log) {
        try {
            java.net.Socket s = new java.net.Socket();
            s.connect(new java.net.InetSocketAddress(host, port), 2000);
            s.setTcpNoDelay(true);
            if (log != null) {
                log.event("VIDEO_TCP_CONNECTED_POST_SETUP", "已成功建立车机视频流 TCP 数据通道: " + host + ":" + port);
            }
            return s;
        } catch (Exception e) {
            if (log != null) {
                log.event("VIDEO_TCP_CONNECT_FAIL_POST_SETUP", "exception=" + e.getClass().getSimpleName());
            }
            return null;
        }
    }

    static Long extractDataPortFromPlist(Map<String, Object> dict) {
        return InfoDescriptorParser.extractDataPortFromPlist(dict);
    }

    private RtspSession() {}
}
