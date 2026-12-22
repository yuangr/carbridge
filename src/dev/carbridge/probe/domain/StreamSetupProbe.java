// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * Post-RECORD stream SETUP and persistent hold loop (keyframe injection, keep-alive pings,
 * event-driven renegotiation). Split from RtspSession; returns the terminal status String.
 */
public final class StreamSetupProbe {

    public static final long ACTIVE_HOLD_DURATION_MS = 24L * 3600_000L;
    /** WMM QoS DSCP CS4 (0x80) for CarPlay primary/alt H.264/HEVC video & media audio streams. */
    public static final int QOS_DSCP_CS4 = 0x80;
    /** WMM QoS DSCP EF (0xC0) for low-latency timing, audio control, and independent nav voice. */
    public static final int QOS_DSCP_EF = 0xC0;
    private static volatile boolean skipDisableBluetooth = false;
    private static volatile boolean carPlayWifiAudioEnabled = true;
    private static volatile java.util.function.Consumer<Boolean> nightModeListener;
    private static volatile java.util.function.Consumer<Iap2MediaHidHelper.ConsumerAction> consumerKeyListener;
    private static volatile java.util.function.Consumer<Integer> voiceAssistListener;
    private static volatile java.util.function.Supplier<Iap2MediaHidHelper.NowPlayingInfo> nowPlayingSupplier;
    private static volatile java.util.function.Supplier<String> vfrTierSupplier;
    private static volatile java.util.function.Supplier<Iap2RouteGuidanceHelper.RouteGuidanceSnapshot> routeGuidanceSupplier;
    private static volatile VideoFrameSource.Factory altVideoSourceFactory;
    private static volatile AudioFrameSource.Factory navAudioSourceFactory;
    private static volatile ClusterSafeAreaListener clusterSafeAreaListener;
    private static volatile MainSafeAreaListener mainSafeAreaListener;
    private static volatile DisplaySizeNegotiatedListener displaySizeNegotiatedListener;
    private static volatile java.util.function.Consumer<Iap2VehicleLocationHelper.VehicleLocationSnapshot> vehicleLocationListener;
    private static volatile CarMicCaptureHandler carMicCaptureHandler;
    private static volatile RtspRunState activeMicSessionState;
    private static volatile ProbeSession.Log activeMicSessionLog;
    private static volatile boolean lastKnownPrimaryIsMapApp = false;

    /** Receives {@code type=111} safe-area geometry and {@code showUI} display flags without Android imports. */
    public interface ClusterSafeAreaListener {
        void onClusterConfig(int safeX, int safeY, int safeW, int safeH, boolean showEta);
    }

    /** Receives {@code type=110} main screen safe-area geometry without Android imports. */
    public interface MainSafeAreaListener {
        void onMainSafeArea(int safeX, int safeY, int safeW, int safeH);
    }

    /** Receives negotiated primary display dimensions for reuse on subsequent reconnects. */
    public interface DisplaySizeNegotiatedListener {
        void onDisplaySizeNegotiated(int widthPixels, int heightPixels);
    }

    /** Handles head-unit microphone RTP decryption and ASR dispatch without Android imports in {@code domain}. */
    public interface CarMicCaptureHandler {
        boolean startCapture(
                java.net.DatagramSocket udpSock,
                CarPlayMicProtocol.MicStreamSpec spec,
                byte[] inputKey32,
                String peerHost,
                int peerPort,
                java.util.concurrent.atomic.AtomicBoolean activeFlag,
                java.util.function.BooleanSupplier canceled,
                Runnable onFinished,
                ProbeSession.Log log);
    }

    /** Registers a callback receiving secondary cluster safeArea and {@code showUI} flags. */
    public static void setClusterSafeAreaListener(ClusterSafeAreaListener listener) {
        clusterSafeAreaListener = listener;
    }

    /** Registers a callback receiving negotiated main screen {@code safeArea} bounds. */
    public static void setMainSafeAreaListener(MainSafeAreaListener listener) {
        mainSafeAreaListener = listener;
    }

    /** Registers a callback receiving negotiated main screen width/height pixels. */
    public static void setDisplaySizeNegotiatedListener(DisplaySizeNegotiatedListener listener) {
        displaySizeNegotiatedListener = listener;
    }

    /** Registers a callback receiving parsed {@code 0xFFFB} vehicle GNSS / wheel-speed snapshots. */
    public static void setVehicleLocationListener(
            java.util.function.Consumer<Iap2VehicleLocationHelper.VehicleLocationSnapshot> listener) {
        vehicleLocationListener = listener;
    }

    static void notifyVehicleLocation(Iap2VehicleLocationHelper.VehicleLocationSnapshot snapshot) {
        java.util.function.Consumer<Iap2VehicleLocationHelper.VehicleLocationSnapshot> listener = vehicleLocationListener;
        if (listener != null) {
            try {
                listener.accept(snapshot);
            } catch (Throwable ignored) {}
        }
    }

    /** Handles duplex telephony RTP audio ({@code type=100}) without Android imports in {@code domain}. */
    public interface CarTelephonyHandler {
        boolean startBridge(
                java.net.DatagramSocket udpSocket,
                java.net.DatagramSocket controlUdpSocket,
                CarPlayTelephonyProtocol.TelephonyStreamSpec spec,
                byte[] downlinkOutputKey,
                byte[] uplinkInputKey,
                String peerHost,
                int peerDataPort,
                int peerControlPort,
                java.util.concurrent.atomic.AtomicBoolean activeFlag,
                BooleanSupplier canceled,
                Runnable onStopped,
                ProbeSession.Log log);
    }

    /** Listener notified when the head unit's negotiated {@code type=100 telephony} spec changes. */
    public interface TelephonySpecListener {
        void onTelephonySpecChanged(CarPlayTelephonyProtocol.TelephonyStreamSpec spec);
    }

    /** Callback used to check/resume active media playback across in-session telephony handoffs. */
    public interface TelephonyMediaResumeHandler {
        boolean wasMediaPlayingRecently();
        void scheduleResumeAfterTelephony(ProbeSession.Log log);
    }

    private static volatile CarTelephonyHandler carTelephonyHandler;
    private static volatile TelephonySpecListener telephonySpecListener;
    private static volatile TelephonyMediaResumeHandler telephonyMediaResumeHandler;

    /** Registers the Android-layer duplex telephony bridge handler. */
    public static void setCarTelephonyHandler(CarTelephonyHandler handler) {
        carTelephonyHandler = handler;
    }

    /** Registers the Android-layer post-telephony media playback resume handler. */
    public static void setTelephonyMediaResumeHandler(TelephonyMediaResumeHandler handler) {
        telephonyMediaResumeHandler = handler;
    }

    /** Registers a listener notified when the active session's telephony stream spec changes. */
    public static void setTelephonySpecListener(TelephonySpecListener listener) {
        telephonySpecListener = listener;
    }

    /** Returns whether the active session has a usable negotiated {@code type=100 telephony} spec. */
    public static boolean hasTelephonyStreamSpec() {
        RtspRunState st = activeMicSessionState;
        return st != null
            && st.telephonyStreamSpec != null
            && st.pairVerifySucceeded
            && st.hapSharedKey != null
            && st.hapSharedKey.length >= 32
            && !st.controlClosed.get();
    }

    /** Returns whether a {@code type=100 telephony} stream is currently active. */
    public static boolean isTelephonyActive() {
        RtspRunState st = activeMicSessionState;
        return st != null && st.telephonyActive.get();
    }

    /** Returns the active session's negotiated {@code type=100 telephony} spec, or {@code null}. */
    public static CarPlayTelephonyProtocol.TelephonyStreamSpec getActiveTelephonyStreamSpec() {
        RtspRunState st = activeMicSessionState;
        return st != null ? st.telephonyStreamSpec : null;
    }

    /** Returns a compact non-PII reason explaining why telephony call start cannot queue right now. */
    public static String describeTelephonyStartBlockReason() {
        RtspRunState st = activeMicSessionState;
        if (st == null) return "no_active_session";
        if (!RtspRunState.telephonyCallBridgeEnabled && !RtspRunState.voipCallBridgeEnabled) return "pref_disabled";
        if (st.telephonyStreamSpec == null) return "no_telephony_spec";
        if (!st.pairVerifySucceeded) return "pair_verify_incomplete";
        if (st.hapSharedKey == null || st.hapSharedKey.length < 32) return "no_hap_key";
        if (st.controlClosed.get()) return "control_closed";
        if (carTelephonyHandler == null) return "no_handler";
        return "ready";
    }

    /** Queues CarPlay {@code type=100 telephony} stream setup when a cellular call becomes active. */
    public static boolean requestTelephonyCallStart() {
        RtspRunState st = activeMicSessionState;
        ProbeSession.Log log = activeMicSessionLog;
        if (st == null || (!RtspRunState.telephonyCallBridgeEnabled && !RtspRunState.voipCallBridgeEnabled)
                || st.telephonyStreamSpec == null
                || !st.pairVerifySucceeded
                || st.hapSharedKey == null || st.hapSharedKey.length < 32
                || st.controlClosed.get()
                || carTelephonyHandler == null) {
            return false;
        }
        if (st.telephonyActive.get()) {
            return true;
        }
        st.telephonyTeardownPending.set(false);
        st.telephonySetupRequested.set(true);
        if (log != null) {
            log.event("RTSP_TELEPHONY_TRIGGER_QUEUED", st.telephonyStreamSpec.summary());
        }
        return true;
    }

    /** Stops and tears down any active CarPlay {@code type=100 telephony} stream. */
    public static void requestTelephonyCallEnd() {
        RtspRunState st = activeMicSessionState;
        if (st == null) return;
        st.telephonySetupRequested.set(false);
        if (st.telephonyActive.compareAndSet(true, false) || st.activeTelephonyConnId > 0L) {
            st.telephonyTeardownPending.set(true);
        }
    }

    /** Registers the Android-layer car microphone RTP receiver and ASR handler. */
    public static void setCarMicCaptureHandler(CarMicCaptureHandler handler) {
        carMicCaptureHandler = handler;
    }

    /**
     * Routes steering-wheel voice presses ({@code requestSiri} / HID {@code 0xCF}) through car
     * microphone uplink ({@code type=107} / {@code type=100}) when supported, else opens the phone
     * voice assistant directly.
     */
    public static void requestCarMicOrVoiceAssist(RtspRunState st, int siriAction, ProbeSession.Log log) {
        if (siriAction != 1 && siriAction != 2) return;
        boolean canAttemptMic = st != null
            && RtspRunState.carMicUplinkEnabled
            && st.micStreamSpec != null
            && st.pairVerifySucceeded
            && st.hapSharedKey != null
            && st.hapSharedKey.length >= 32
            && !st.controlClosed.get()
            && carMicCaptureHandler != null;
        if (!canAttemptMic) {
            notifyVoiceAssist(siriAction);
            return;
        }
        if (st.micCaptureActive.get()) {
            st.micCaptureActive.set(false);
            st.micTeardownPending.set(true);
            if (log != null) {
                log.event("RTSP_MIC_STOP_TOGGLED", "reason=voice_key_repress");
            }
            return;
        }
        st.micCaptureRequested.set(true);
        if (log != null) {
            log.event("RTSP_MIC_TRIGGER_QUEUED", st.micStreamSpec.summary());
        }
    }

    /** Registers a callback invoked when the head unit advertises daylight/night appearance mode. */
    public static void setNightModeListener(java.util.function.Consumer<Boolean> listener) {
        nightModeListener = listener;
    }

    /** Registers a callback invoked when CarPlay {@code requestSiri} triggers steering-wheel voice assist. */
    public static void setVoiceAssistListener(java.util.function.Consumer<Integer> listener) {
        voiceAssistListener = listener;
    }

    /** Notifies listeners of a CarPlay {@code requestSiri} steering-wheel voice-assistant trigger. */
    public static void notifyVoiceAssist(int siriAction) {
        if (siriAction != 1 && siriAction != 2) return;
        java.util.function.Consumer<Integer> listener = voiceAssistListener;
        if (listener != null) {
            try {
                listener.accept(Integer.valueOf(siriAction));
            } catch (Throwable ignored) {}
        }
    }

    /** Tracks whether a navigation map app is currently foregrounded on the CarPlay primary display. */
    public static void notifyPrimaryMapForeground(boolean isMap) {
        lastKnownPrimaryIsMapApp = isMap;
        RtspRunState st = activeMicSessionState;
        if (st == null) return;
        st.primaryIsMapApp.set(isMap);
        if (isMap && st.uiContextFeatureNegotiated) {
            st.pendingMapsUiContext.set(true);
        }
        if (isMap
                && st.altScreenClosedByPeer.get()
                && !st.altScreenActive.get()
                && !st.altScreenStopRequested.get()
                && st.altScreenReconnectNotBeforeMs.get() > 0L) {
            st.altScreenReconnectNotBeforeMs.set(System.currentTimeMillis());
        }
    }

    /**
     * Returns true only when an alt-screen cluster reopen can safely skip {@code suggestUI}:
     * both {@code suggestUI} and {@code showUI} were already completed for the current cluster
     * lifecycle on BMW IC. After a peer-initiated socket close ({@code closedByPeer}), both flags
     * are cleared so {@code suggestUI} is re-sent before reopening {@code type=111}.
     */
    public static boolean shouldSkipSuggestUiOnReopen(
            boolean isReopen,
            boolean suggestUiSent,
            boolean showUiReceived,
            String altDisplayUuid) {
        return isReopen
            && suggestUiSent
            && showUiReceived
            && InfoDescriptorParser.BMW_IC_UUID.equalsIgnoreCase(altDisplayUuid);
    }

    /**
     * Returns true when a peer-closed cluster stream is allowed to auto-reopen: only when the
     * primary screen is currently showing a map app, turn-by-turn navigation is active, or the
     * head unit has explicitly sent {@code showUI} for the cluster.
     */
    public static boolean shouldAutoReopenPeerClosedAltScreen(
            boolean primaryIsMapApp,
            boolean turnByTurnActive,
            boolean showUiReceived) {
        return primaryIsMapApp || turnByTurnActive || showUiReceived;
    }

    /**
     * Returns true when a cluster {@code forceKeyFrame} request should emit {@code VideoConfig (opcode=1)}
     * before the IDR frame: when no config has been sent yet, when {@code avcC} changed, or on the
     * first post-{@code showUI} refresh of a pre-warmed stream. Avoids sending duplicate identical
     * {@code VideoConfig} packets on freshly reopened streams right after initial {@code avcC + seq=0 IDR}.
     */
    public static boolean shouldSendAltScreenConfigOnKeyFrame(
            boolean configAlreadySent,
            boolean avccChanged,
            boolean idrSentAfterShowUi,
            boolean showUiNow) {
        if (!configAlreadySent || avccChanged) {
            return true;
        }
        return !idrSentAfterShowUi && showUiNow;
    }

    /**
     * Returns true when {@code altPump} should leave the secondary {@code type=111} TCP socket and
     * encoder open so {@code handleAltScreenTeardownRequest} closes them strictly after receiving
     * the head unit's stream-scoped {@code TEARDOWN} ACK.
     */
    public static boolean shouldHandoffAltSocketToTeardown(
            boolean teardownPending,
            boolean controlClosed,
            boolean pumpStop) {
        return teardownPending && !controlClosed && !pumpStop;
    }

    /**
     * Returns true when a {@code changeUIContext("maps:")} recovery command should be sent to
     * declare or restore foreground map ownership on the current main video connection
     * (matching HyperCar {@code report_foreground_map}).
     */
    public static boolean shouldRestoreMapsUiContext(
            boolean uiContextFeatureNegotiated,
            String lastSentUiContextUrl) {
        return shouldRestoreMapsUiContext(uiContextFeatureNegotiated, lastSentUiContextUrl, -1L, -1L);
    }

    /**
     * Overload scoped to {@code (lastSentUiContextMainConnId, currentMainConnId)} so a main-stream
     * reconnect or fresh foreground map entry re-reports {@code maps:} once without spamming.
     */
    public static boolean shouldRestoreMapsUiContext(
            boolean uiContextFeatureNegotiated,
            String lastSentUiContextUrl,
            long lastSentUiContextMainConnId,
            long currentMainConnId) {
        if (!uiContextFeatureNegotiated) {
            return false;
        }
        String trimmed = lastSentUiContextUrl != null ? lastSentUiContextUrl.trim() : "";
        if (trimmed.isEmpty()) {
            return currentMainConnId > 0L;
        }
        if (!"maps:".equalsIgnoreCase(trimmed)) {
            return true;
        }
        return currentMainConnId > 0L && lastSentUiContextMainConnId != currentMainConnId;
    }

    /**
     * Returns true when a {@code requestUI(url)} response should transmit {@code changeUIContext(url)}.
     * Suppresses immediate duplicate commands (for example {@code maps:} right after alt-screen
     * reopen already restored {@code maps:} on the same main stream connection).
     */
    public static boolean shouldSendRequestedUiContext(
            String targetUrl,
            String lastSentUiContextUrl,
            long lastSentUiContextMainConnId,
            long currentMainConnId) {
        if (targetUrl == null) {
            return false;
        }
        String trimmed = targetUrl.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        if (lastSentUiContextUrl != null
                && trimmed.equalsIgnoreCase(lastSentUiContextUrl.trim())
                && lastSentUiContextMainConnId == currentMainConnId) {
            return false;
        }
        return true;
    }

    /** Registers an optional secondary video encoder factory for experimental {@code type=111 altScreen}. */
    public static void setAltVideoSourceFactory(VideoFrameSource.Factory factory) {
        altVideoSourceFactory = factory;
    }

    public static VideoFrameSource.Factory getAltVideoSourceFactory() {
        return altVideoSourceFactory;
    }

    /** Notifies the active CarPlay RTSP loop when {@code type=101} nav speech starts/stops so it can send {@code duckAudio}/{@code unduckAudio}. */
    public static void notifyNavAudioSpeakingChanged(boolean speaking) {
        RtspRunState st = activeMicSessionState;
        if (st == null || st.controlClosed.get() || !st.navAudioActive || !st.navDuckSupported) {
            return;
        }
        st.navDuckRequest.set(speaking ? 1 : -1);
    }

    /** Registers an optional independent navigation audio capture factory for {@code type=101}. */
    public static void setNavAudioSourceFactory(AudioFrameSource.Factory factory) {
        navAudioSourceFactory = factory;
    }

    public static AudioFrameSource.Factory getNavAudioSourceFactory() {
        return navAudioSourceFactory;
    }

    /** Registers a callback invoked when iAP2 {@code 0x6802} decodes steering-wheel Consumer media keys. */
    public static void setConsumerKeyListener(java.util.function.Consumer<Iap2MediaHidHelper.ConsumerAction> listener) {
        consumerKeyListener = listener;
    }

    /** Dispatches an iAP2 steering-wheel Consumer media key to the registered Android controller. */
    public static void notifyConsumerKey(Iap2MediaHidHelper.ConsumerAction action) {
        if (action == null) return;
        if (action == Iap2MediaHidHelper.ConsumerAction.VOICE_ASSIST) {
            RtspRunState curSt = activeMicSessionState;
            if (curSt != null && RtspRunState.carMicUplinkEnabled
                    && curSt.micStreamSpec != null && carMicCaptureHandler != null) {
                requestCarMicOrVoiceAssist(curSt, 2, activeMicSessionLog);
                return;
            }
        }
        java.util.function.Consumer<Iap2MediaHidHelper.ConsumerAction> listener = consumerKeyListener;
        if (listener != null) {
            try {
                listener.accept(action);
            } catch (Throwable ignored) {}
        }
    }

    /** Registers a supplier providing lightweight Android Now Playing metadata for iAP2 {@code 0x5001}. */
    public static void setNowPlayingSupplier(java.util.function.Supplier<Iap2MediaHidHelper.NowPlayingInfo> supplier) {
        nowPlayingSupplier = supplier;
    }

    /** Registers a supplier reporting the active compositor VFR tier label (e.g. {@code CRUISE/30fps}). */
    public static void setVfrTierSupplier(java.util.function.Supplier<String> supplier) {
        vfrTierSupplier = supplier;
    }

    /** Queries the active compositor VFR tier label, or returns {@code unknown} when unset. */
    public static String queryVfrTierLabel() {
        java.util.function.Supplier<String> supplier = vfrTierSupplier;
        if (supplier == null) return "unknown";
        try {
            String label = supplier.get();
            return (label != null && !label.isEmpty()) ? label : "unknown";
        } catch (Throwable ignored) {
            return "unknown";
        }
    }

    /** Queries the registered Now Playing metadata supplier, or returns {@code null} when unset. */
    public static Iap2MediaHidHelper.NowPlayingInfo queryNowPlayingForIap2() {
        java.util.function.Supplier<Iap2MediaHidHelper.NowPlayingInfo> supplier = nowPlayingSupplier;
        if (supplier == null) return null;
        try {
            return supplier.get();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Registers a supplier providing normalized navigation guidance for iAP2 {@code 0x5201}/{@code 0x5202}. */
    public static void setRouteGuidanceSupplier(
            java.util.function.Supplier<Iap2RouteGuidanceHelper.RouteGuidanceSnapshot> supplier) {
        routeGuidanceSupplier = supplier;
    }

    /** Queries the registered RouteGuidance supplier, or returns {@code null} when unset. */
    public static Iap2RouteGuidanceHelper.RouteGuidanceSnapshot queryRouteGuidanceForIap2() {
        java.util.function.Supplier<Iap2RouteGuidanceHelper.RouteGuidanceSnapshot> supplier = routeGuidanceSupplier;
        if (supplier == null) return null;
        try {
            return supplier.get();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Notifies listeners of the head unit's current {@code nightMode} state. */
    public static void notifyNightMode(boolean nightMode) {
        java.util.function.Consumer<Boolean> listener = nightModeListener;
        if (listener != null) {
            try {
                listener.accept(nightMode);
            } catch (Throwable ignored) {}
        }
    }

    /** Controls whether {@code POST /command disableBluetooth} is skipped to keep car BT audio/HFP active. */
    public static void setSkipDisableBluetooth(boolean skip) {
        skipDisableBluetooth = skip;
    }

    public static boolean isSkipDisableBluetooth() {
        return skipDisableBluetooth;
    }

    /** Controls whether experimental CarPlay {@code MainHighAudio (type=102)} Wi-Fi streaming is attempted. */
    public static void setCarPlayWifiAudioEnabled(boolean enabled) {
        carPlayWifiAudioEnabled = enabled;
    }

    public static boolean isCarPlayWifiAudioEnabled() {
        return carPlayWifiAudioEnabled;
    }

    /** Terminal status plus whether GET /info reported success. */
    static final class Result {
        final String status;
        final boolean infoOk;
        Result(String status, boolean infoOk) {
            this.status = status;
            this.infoOk = infoOk;
        }
    }

    /** Runs post-RECORD stream SETUP and the persistent hold loop with default retry strategy. */
    static Result execute(InputStream in, OutputStream out, BooleanSupplier canceled, ProbeSession.Log log,
                          RtspRunState st, String targetHost, int port, int localTimingPort, int startCSeq,
                          RtspMessage.Response setupRsp, SessionSetupProbe.SetupCandidate matchedCandidate,
                          Long negotiatedDataPort, long configuredAlivePort) throws IOException {
        return execute(in, out, canceled, log, st, targetHost, port, localTimingPort, startCSeq,
            setupRsp, matchedCandidate, negotiatedDataPort, configuredAlivePort, true, false);
    }

    /** Runs stream SETUP / RECORD negotiation and the persistent hold loop. */
    static Result execute(InputStream in, OutputStream out, BooleanSupplier canceled, ProbeSession.Log log,
                          RtspRunState st, String targetHost, int port, int localTimingPort, int startCSeq,
                          RtspMessage.Response setupRsp, SessionSetupProbe.SetupCandidate matchedCandidate,
                          Long negotiatedDataPort, long configuredAlivePort,
                          boolean allowRecordRetry, boolean preRecordStreamSetup) throws IOException {
        int cseq = startCSeq;
        boolean infoOk = false;
        // 车机声明支持 GET_PARAMETER 但实际返回 501；首次探测后固定改用 OPTIONS 保活。
        boolean getParameterSupported = true;
        int optionsKeepAliveCount = 0;
        // 发送计数以本次推流会话为单位，避免跨会话累计。
        VideoSendStats.reset();
        final java.util.concurrent.atomic.AtomicReference<java.net.DatagramSocket> activeVideoUdp = st.activeVideoUdp;
        final java.util.concurrent.atomic.AtomicReference<java.net.Socket> activeVideoTcp = st.activeVideoTcp;
        final java.util.concurrent.atomic.AtomicInteger activeVideoPort = st.activeVideoPort;
        final java.util.concurrent.atomic.AtomicBoolean streamSetupSuccess = st.streamSetupSuccess;
        final java.util.concurrent.atomic.AtomicBoolean pendingModesChanged = st.pendingModesChanged;
        java.net.Socket eventSocket = st.eventSocket;

        if (setupRsp != null && setupRsp.statusCode == 200) {
        if (canceled.getAsBoolean()) return new Result("CANCELED", infoOk);
        final InputStream ctrlIn = (in instanceof HapStreamCipher.HapInputStream || in instanceof PushbackInputStream)
            ? in
            : new PushbackInputStream(in, 1);
        String rtpSessionId = setupRsp.getSession(); // null on BMW MGU22 (BMW uses X-Apple-Session-ID)
        String sessionUuid = (st.sessionUuid != null && !st.sessionUuid.trim().isEmpty())
            ? st.sessionUuid.trim()
            : RtspRunState.CANONICAL_SESSION_UUID;
        st.sessionUuid = sessionUuid;
        st.targetHost = targetHost;
        st.lastCSeq = cseq;
        String baseDevId = (st.deviceId != null && !st.deviceId.trim().isEmpty())
            ? st.deviceId.trim()
            : RtspRunState.DEFAULT_CONTROLLER_DEVICE_ID;
        String devId = (matchedCandidate != null && matchedCandidate.desc != null && matchedCandidate.desc.contains("PhoneMAC"))
            ? "E0:42:6D:B0:13:AE"
            : baseDevId;
        String activeDisplayUuid = "13997179-6b5c-4b0c-b182-4de0b4b3ff43"; // 宝马 MGU22 默认主屏 UUID
        st.deviceId = devId;
        st.activeDisplayUuid = activeDisplayUuid;

        // Step 5: 按照宝马原厂时序，会话级 SETUP 成功后立即发起 GET /info 索取屏幕与HID描述符
        try {
            int infoCSeq = cseq++;
            boolean advertiseAltUrls = st.hapControlActive && st.altScreenFeatureNegotiated && RtspRunState.clusterMapAltScreenEnabled;
            // Match HyperCar BMW ID8.5 / MGU22 authenticated session: advertise uiContextURLs
            // (maps:, mobilephone:, nowplaying:) when uiContext is negotiated so BMW's
            // AlternateDisplays::onUiContextOwnersUpdate tracks maps: ownership across switches.
            boolean advertiseUiCtxUrls = st.hapControlActive && st.uiContextFeatureNegotiated;
            byte[] infoBody = RtspMessage.buildPostSetupInfoQualifierPlist(advertiseAltUrls, advertiseUiCtxUrls);
            byte[] infoReq = RtspMessage.getInfo(infoCSeq, infoBody, st.userAgent);
            out.write(infoReq);
            out.flush();
            log.event("RTSP_GET_INFO_POST_SETUP_SENT", "cseq=" + infoCSeq
                + " target=/info (SETUP后拉取屏幕与触控能力, altScreenURLs=" + advertiseAltUrls
                + ", uiContextURLs=" + advertiseUiCtxUrls + ")");
            RtspMessage.Response infoRsp = RtspMessage.readResponse(ctrlIn);
            log.event("RTSP_GET_INFO_POST_SETUP_RESPONSE", "status=" + infoRsp.statusCode + " " + infoRsp.statusMessage
                + " cseq=" + infoRsp.getCSeq() + " len=" + infoRsp.getContentLength());
            if (infoRsp.statusCode == 200 && infoRsp.body.length > 0) {
                InfoDescriptorParser.DisplayDescriptor dispInfo = InfoDescriptorParser.parseDisplayInfo(infoRsp.body, log);
                st.supportsMainHighAudioAac48k = dispInfo.supportsMainHighAudioAac48k;
                st.supportsNavAudioType101 = dispInfo.supportsNavAudioType101;
                st.navAudioOutputFormats = dispInfo.navAudioOutputFormats;
                st.micStreamSpec = dispInfo.micStreamSpec;
                if (st.micStreamSpec != null) {
                    log.event("RTSP_MIC_CAPABILITY", st.micStreamSpec.summary());
                }
                st.telephonyStreamSpec = dispInfo.telephonyStreamSpec;
                if (st.telephonyStreamSpec != null) {
                    log.event("RTSP_TELEPHONY_CAPABILITY", st.telephonyStreamSpec.summary());
                }
                TelephonySpecListener specListener = telephonySpecListener;
                if (specListener != null) {
                    try { specListener.onTelephonySpecChanged(st.telephonyStreamSpec); } catch (Throwable ignored) {}
                }
                st.headunitModel = dispInfo.headunitModel;
                st.headunitManufacturer = dispInfo.headunitManufacturer;
                st.headunitSourceVersion = dispInfo.sourceVersion;
                st.keepAliveSendStatsAsBody = dispInfo.keepAliveSendStatsAsBody;
                if (dispInfo.altDisplay != null && dispInfo.altDisplay.uuid != null) {
                    st.altDisplayUuid = dispInfo.altDisplay.uuid;
                    st.altDisplayWidth = dispInfo.altDisplay.widthPixels;
                    st.altDisplayHeight = dispInfo.altDisplay.heightPixels;
                    st.altDisplayFps = dispInfo.altDisplay.maxFps;
                    st.altSafeAreaX = dispInfo.altDisplay.safeAreaOriginX;
                    st.altSafeAreaY = dispInfo.altDisplay.safeAreaOriginY;
                    st.altSafeAreaWidth = dispInfo.altDisplay.safeAreaWidth;
                    st.altSafeAreaHeight = dispInfo.altDisplay.safeAreaHeight;
                }
                HeadunitProfileRegistry.HeadunitProfile huProfile = HeadunitProfileRegistry.match(
                    dispInfo.headunitModel, dispInfo.headunitManufacturer, dispInfo.sourceVersion);
                HeadunitProfileRegistry.CapabilityAssessment huAssess = HeadunitProfileRegistry.assess(
                    huProfile,
                    RtspRunState.preferHevcEnabled,
                    dispInfo.supportsMainHighAudioAac48k,
                    dispInfo.supportsNavAudioType101,
                    dispInfo.altDisplay != null);
                log.event("HEADUNIT_PROFILE_MATCHED", huAssess.summary());
                notifyNightMode(dispInfo.nightMode);
                if (!dispInfo.hidDevices.isEmpty()) {
                    st.hidDecoder.registerDevices(dispInfo.hidDevices);
                }
                if (dispInfo.bluetoothId != null && !dispInfo.bluetoothId.trim().isEmpty()) {
                    st.accessoryBluetoothId = dispInfo.bluetoothId.trim();
                }
                if (dispInfo.uuid != null && !dispInfo.uuid.trim().isEmpty()) {
                    activeDisplayUuid = dispInfo.uuid.trim();
                    st.activeDisplayUuid = activeDisplayUuid;
                }
                if (dispInfo.widthPixels > 0 && dispInfo.heightPixels > 0) {
                    st.infoNegotiatedDisplay = true;
                    updateNegotiatedDisplayResolution(st, dispInfo, log);
                }
                infoOk = true;
            }
        } catch (Exception e) {
            log.event("RTSP_GET_INFO_POST_SETUP_EXCEPTION", "exception=" + e.getClass().getSimpleName());
        }

        if (canceled.getAsBoolean()) return new Result("CANCELED", infoOk);

        // 宝马 MGU22 解析 104KB 描述符后需平滑缓冲，等待 350ms 降低过快发送 RECORD 触发车机 500 的概率
        try {
            Thread.sleep(350);
        } catch (InterruptedException ignored) {}

        // 预先准备 Stream 110 SETUP 载荷 (严格使用纯 screenStreams 根结构，杜绝 streams 根键污染 Track 1)
        byte[] pureScreenStreamsBody1 = RtspMessage.buildPureScreenStreamsBinaryPlist(1L, activeDisplayUuid);
        byte[] combinedScreenStreamsBody1 = RtspMessage.buildMirroringScreenBinaryPlist(sessionUuid, devId, localTimingPort, 1L, activeDisplayUuid);

        // 若车机在 SETUP / 中明确下发了 keepAlivePort (UDP 会话看门狗，如 30s 超时)，立即启动 UDP 4 字节心跳并辅以轻量化 TCP 侦测；
        // 若未下发，则沿用内置默认 5020 的非阻塞后台 TCP 探测。
        if (st.explicitKeepAlivePort) {
            startKeepAliveUdpChannel(st, targetHost, st.negotiatedKeepAlivePort, log);
        }
        if (st.aliveSocket == null || st.aliveSocket.isClosed()) {
            final String aliveHost = targetHost;
            final String bindLocalIp = st.localIp;
            final int alivePortToTry = st.explicitKeepAlivePort ? st.negotiatedKeepAlivePort : (int) configuredAlivePort;
            final boolean isExplicitKa = st.explicitKeepAlivePort;
            Thread aliveThread = new Thread(() -> {
                java.net.Socket probe = new java.net.Socket();
                try {
                    java.net.InetAddress bindAddr = RtspRunState.parseNonLoopbackIpv4(bindLocalIp);
                    if (bindAddr != null) {
                        try {
                            probe.bind(new java.net.InetSocketAddress(bindAddr, 0));
                        } catch (Exception bindErr) {
                            try { probe.close(); } catch (Exception ignored) {}
                            probe = new java.net.Socket();
                        }
                    }
                    probe.connect(new java.net.InetSocketAddress(aliveHost, alivePortToTry), isExplicitKa ? 250 : 400);
                    st.aliveSocket = probe;
                    log.event("RTSP_ALIVE_CLIENT_CONNECTED", "已连通车机保活 TCP 端口 alivePort=" + alivePortToTry);
                } catch (Exception e) {
                    try { probe.close(); } catch (Exception ignored) {}
                    if (isExplicitKa) {
                        log.event("RTSP_ALIVE_TCP_PROBE_INFO", "车机下发 keepAlivePort=" + alivePortToTry
                            + " 未监听 TCP (" + e.getClass().getSimpleName() + ")；仅通过 UDP 发送 4 字节心跳");
                    } else {
                        log.event("RTSP_ALIVE_CLIENT_WARN", "直连车机保活端口 alivePort=" + alivePortToTry + " 失败 (class="
                            + e.getClass().getSimpleName() + ")；该端口在车机未下发时来自内置默认值，失败不影响 RTSP 通道保活");
                    }
                }
            }, "airplay-alive-client");
            aliveThread.setDaemon(true);
            aliveThread.start();
        }

        // Step 5.5 (可选前置探测): 在支持 RFC 2326 严格顺序的回退会话中，先执行 Track 1 Stream SETUP 再发起 RECORD
        boolean preRecordAttempted = false;
        if (preRecordStreamSetup && (negotiatedDataPort == null || negotiatedDataPort <= 0)) {
            preRecordAttempted = true;
            cseq = executeTrack1StreamSetup(
                ctrlIn, out, st, targetHost, sessionUuid, pureScreenStreamsBody1, log, cseq,
                "RTSP_SETUP_STREAM_PRERECORD",
                "(前置 RFC 2326 顺序: 在 RECORD 前执行 Track 1 Stream SETUP)",
                "Stream 110 前置 SETUP 200 OK profile=PureScreen-Track1-Id1 track=1 (即将发送 RECORD)",
                false, false);
            if (st.controlClosed.get()) {
                return new Result("RTSP_CONTROL_CLOSED", infoOk);
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException ignored) {}
        }

        // Step 6: 向根路径 rtsp://<host>/ 发送 RECORD；根据策略允许在 500 时退避 150ms 后单次重试，或保持单次发送避免二次状态跃迁
        boolean recordOk = false;
        String primaryTrack = (matchedCandidate != null && matchedCandidate.secondStepTrack != null && !matchedCandidate.secondStepTrack.isEmpty())
            ? matchedCandidate.secondStepTrack
            : "";
        int maxRecordAttempts = allowRecordRetry ? 2 : 1;
        for (int attempt = 1; attempt <= maxRecordAttempts; attempt++) {
            if (canceled.getAsBoolean()) return new Result("CANCELED", infoOk);
            String recTrack = (attempt == 1 && !primaryTrack.isEmpty()) ? primaryTrack : "";
            int recordCSeq = cseq++;
            st.lastCSeq = recordCSeq;
            byte[] recordReq = RtspMessage.recordAirPlay2(recordCSeq, targetHost, matchedCandidate != null ? matchedCandidate.targetPort : 0, recTrack, sessionUuid, devId, rtpSessionId, st.userAgent);
            try {
                out.write(recordReq);
                out.flush();
                log.event("RTSP_RECORD_SENT", "cseq=" + recordCSeq + " target=rtsp://" + targetHost + (recTrack.isEmpty() ? "/" : "/" + recTrack)
                    + " devId=" + InfoDescriptorParser.maskDeviceId(devId) + " uuid=" + sessionUuid + " range=npt=0- attempt=" + attempt + "/" + maxRecordAttempts);

                RtspMessage.Response recordRsp = RtspMessage.readResponse(ctrlIn);
                log.event("RTSP_RECORD_RESPONSE", "status=" + recordRsp.statusCode + " " + recordRsp.statusMessage
                    + " cseq=" + recordRsp.getCSeq() + " track=" + (recTrack.isEmpty() ? "/" : recTrack)
                    + " attempt=" + attempt + "/" + maxRecordAttempts);
                if (recordRsp.statusCode == 200) {
                    recordOk = true;
                    log.event("RTSP_RECORD_SUCCESS", "宝马车机已确认 RECORD 200 OK，track=" + (recTrack.isEmpty() ? "/" : recTrack)
                        + " attempt=" + attempt + "/" + maxRecordAttempts);
                    break;
                }
                log.event("RTSP_RECORD_WARN", "车机返回非200状态码: " + recordRsp.statusCode + " " + recordRsp.statusMessage
                    + " track=" + (recTrack.isEmpty() ? "/" : recTrack) + " attempt=" + attempt + "/" + maxRecordAttempts);
                if (attempt < maxRecordAttempts) {
                    try {
                        Thread.sleep(150);
                    } catch (InterruptedException ignored) {}
                }
            } catch (Exception recEx) {
                if (RtspMessage.isConnectionClosed(recEx)) {
                    st.controlClosed.set(true);
                    log.event("RTSP_CONTROL_CHANNEL_CLOSED", "车机已关闭 RTSP 控制连接（RECORD 阶段读取返回流结束）");
                    return new Result("RTSP_CONTROL_CLOSED", infoOk);
                }
                log.event("RTSP_RECORD_WARN", "exception=" + recEx.getClass().getSimpleName());
                break;
            }
        }

        if (canceled.getAsBoolean()) return new Result("CANCELED", infoOk);

        // 对标原厂商业盒子时序 (090459 L1622–L1642 / v0.1.85 实测真值): 在 RECORD 探测后等待 50ms 平滑缓冲
        // 等待 150ms 后记录事件通道与控制连接状态，以区分车机主动断链与 modesChanged 写入触发断链
        try {
            Thread.sleep(150);
        } catch (InterruptedException ignored) {}
        log.event("RTSP_POST_RECORD_STATE", "recordOk=" + recordOk
            + " preRecordStreamSetup=" + preRecordStreamSetup
            + " eventSocket=" + (eventSocket != null
                ? ("connected=" + eventSocket.isConnected() + ",closed=" + eventSocket.isClosed() + ",inShutdown=" + eventSocket.isInputShutdown())
                : "none"));

        pollControlInbound(ctrlIn, out, st, targetHost, log);
        if (st.controlClosed.get()) {
            log.event("RTSP_CONTROL_CHANNEL_SKIP", "控制连接已于 RECORD 阶段关闭：跳过后续 Stream SETUP 与推流保持");
            return new Result("RTSP_CONTROL_CLOSED", infoOk);
        }
        if (recordOk) {
            cseq = attemptDisableBluetoothHandoff(ctrlIn, out, st, sessionUuid, log, cseq);
            if (st.controlClosed.get()) {
                return new Result("RTSP_CONTROL_CLOSED", infoOk);
            }
        }
        cseq = drainPendingIap2Messages(ctrlIn, out, st, sessionUuid, log, cseq);
        if (st.controlClosed.get()) {
            return new Result("RTSP_CONTROL_CLOSED", infoOk);
        }

        // 对标原厂商业盒子物理基准 (085004 L1384-L1390 / 090459 L1622-L1659 Ground Truth):
        // 商业盒子在 RECORD 200 OK 后，从不在 7000 端口主动发送非请求的 POST /command modesChanged。
        // RFC 2326 规范推流态 (RECORDING) 下不可在主控制端口主动发送非请求指令，否则宝马 MGU22
        // 会判定非法状态跳转并立即切断 TCP (抛出 EOFException，实测在 v0.1.105~v0.1.109 均复现阻断)。
        // 商业盒子在 RECORD 200 OK 确认后立即执行 Track 1 Stream SETUP (SETUP rtsp://<host>/1)。
        // 屏幕控制权接管完全交由 5001 事件通道的 requestUI/changeModes 驱动 (由 handleModesChangedTransition 被动响应)。

        // Step 7: 若前置或 Combined 阶段尚未完成 Stream SETUP，则在 post-RECORD 执行 Track 1 Stream 110 SETUP，或在事件驱动模式下等待 eventPort 事件触发
        if (negotiatedDataPort != null && negotiatedDataPort > 0) {
            streamSetupSuccess.set(true);
            st.streamSetupSuccess.set(true);
            st.videoPortConfirmed.set(true);
            st.grantStreamSetupDone.set(true);
            activeVideoPort.set(negotiatedDataPort.intValue());
            log.event("RTSP_STREAM_SETUP_STEP2_SKIPPED", "视频推流通道已于前序阶段建立 (dataPort=" + activeVideoPort.get() + ")，跳过 post-RECORD 重复 SETUP 以符合 RFC 2326 状态机规范");
            connectVideoTcp(st, targetHost, activeVideoPort.get(), log);
        } else if (preRecordAttempted || st.grantStreamSetupDone.get()) {
            log.event("RTSP_STREAM_SETUP_STEP2_SKIPPED", "前置 Track 1 Stream SETUP 已于 RECORD 前执行 (videoPortConfirmed="
                + st.videoPortConfirmed.get() + ", activeVideoPort=" + activeVideoPort.get() + ")，跳过 post-RECORD 重复 SETUP");
            if (st.videoPortConfirmed.get()) {
                connectVideoTcp(st, targetHost, activeVideoPort.get(), log);
            }
        } else if (st.deferStreamSetupUntilEvent) {
            log.event("RTSP_STREAM_SETUP_DEFERRED_FOR_EVENT",
                "按原厂 CarPlay 时序在 RECORD 200 OK 后保持 7000 控制通道静默，等待 eventPort 事件触发后再执行 Track 1 Stream SETUP");
        } else {
            cseq = executeTrack1StreamSetup(
                ctrlIn, out, st, targetHost, sessionUuid, pureScreenStreamsBody1, log, cseq,
                "RTSP_SETUP_STREAM_STEP2",
                "(对标商业盒子与v0.1.85: 执行 Track 1 Stream SETUP 协商推流管道)",
                "Stream 110 SETUP 200 OK profile=PureScreen-Track1-Id1 track=1 (推流就绪)",
                false, true);
            if (!st.videoPortConfirmed.get() && !st.controlClosed.get()
                    && st.hapControlActive && st.modernCarPlayFeaturesEnabled && st.infoNegotiatedDisplay) {
                long connId = st.currentVideoStreamConnectionId();
                byte[] canonicalStep2 = RtspMessage.buildCarPlayScreenStreamBinaryPlist(connId, activeDisplayUuid);
                cseq = executeStreamSetupCandidate(
                    ctrlIn, out, st, targetHost, sessionUuid, st.deviceId,
                    "CarPlayScreenStream-Track1-Latency50-Id" + connId, "1", true, connId, canonicalStep2,
                    log, cseq, "RTSP_SETUP_STREAM_STEP2_MODERN",
                    "(现代 CarPlay viewAreas 会话: Step 7 优先发送标准单键 streams type=110 接收车机初始 forceKeyFrame)",
                    "Stream 110 SETUP 200 OK profile=CarPlayScreenStream-Track1-Latency50-Id" + connId + " track=1 (现代 CarPlay 推流就绪)",
                    false, true);
                if (!st.videoPortConfirmed.get() && !st.controlClosed.get()) {
                    byte[] pureDualStep2 = RtspMessage.buildPureDualStreamsBinaryPlist(connId, activeDisplayUuid);
                    cseq = executeStreamSetupCandidate(
                        ctrlIn, out, st, targetHost, sessionUuid, st.deviceId,
                        "PureDual-Track1-Id" + connId, "1", true, connId, pureDualStep2,
                        log, cseq, "RTSP_SETUP_STREAM_STEP2_MODERN",
                        "(现代 CarPlay viewAreas 会话: Step 7 回退探测 PureDual streams+screenStreams)",
                        "Stream 110 SETUP 200 OK profile=PureDual-Track1-Id" + connId + " track=1 (现代 CarPlay 推流就绪)",
                        false, true);
                }
            }
        }

        if (st.controlClosed.get()) {
            log.event("RTSP_CONTROL_CHANNEL_SKIP", "控制连接已关闭：跳过视频注入与推流保持，避免向失效套接字继续写入");
            return new Result("RTSP_CONTROL_CLOSED", infoOk);
        }

        // Step 8: 视频推流管道确认与持续保活 (严格区分车机确认的 dataPort 与内置回退常量 6030)
        int finalVideoPort = activeVideoPort.get();
        boolean portAssignedByVehicle = st.videoPortConfirmed.get();
        log.event("RTSP_VIDEO_PORT_SOURCE", portAssignedByVehicle
            ? "视频目标端口来源=车机 Stream SETUP 响应 dataPort=" + finalVideoPort
            : "视频目标端口来源=内置回退常量 " + finalVideoPort
                + "；本轮车机尚未在 Stream SETUP 响应中分配 dataPort (待车机授权后触发)");
        if (st.videoPortConfirmed.get()) {
            log.event("RTSP_STREAM_ESTABLISHED", "Stream 110 SETUP 已返回 dataPort；视频目标端口=" + finalVideoPort);
        } else {
            log.event("RTSP_SESSION_STANDBY_HOLD", "已进入 Standby 保持态；等待中控屏用户授权或点击进入...");
        }

        // 仅在车机已分配真实推流端口时建立视频 TCP 通道（已连通 TCP 时仅走 TCP，不再向同端口双写 UDP）
        if (st.videoPortConfirmed.get() || st.streamSetupSuccess.get()) {
            java.net.Socket tcpSock = connectVideoTcp(st, targetHost, finalVideoPort, log);

            try {
                java.net.InetAddress tAddr = java.net.InetAddress.getByName(targetHost);
                boolean firstUdpInit = (activeVideoUdp.get() == null);
                java.net.DatagramSocket burstUdp = selectFallbackUdpIfNoTcp(activeVideoUdp, tcpSock, st.localIp, log);
                VideoStreamCipher tcpCipher = (tcpSock != null) ? st.activeVideoCipher.get() : null;
                if (firstUdpInit && burstUdp != null) {
                    H264VideoStreamer.injectHeartbeat(burstUdp, tcpSock, tAddr, finalVideoPort, tcpCipher);
                    log.event("VIDEO_KEEPALIVE_STARTED", "已启动视频推流 UDP 数据通道初始心跳 target=" + targetHost + ":" + finalVideoPort
                        + " localPort=" + burstUdp.getLocalPort());
                }
                H264VideoStreamer.injectBurstKeyFramesFromSource(
                    burstUdp,
                    tcpSock,
                    tAddr,
                    finalVideoPort,
                    st.activeDisplayWidth,
                    st.activeDisplayHeight,
                    5,
                    st.videoStream,
                    log,
                    tcpCipher);
            } catch (Exception ex) {
                log.event("RTSP_KEYFRAME_INJECT_WARN", "exception=" + ex.getClass().getSimpleName());
            }
        }

        // 若在等待授权期间已收到车机 requestUI/changeModes 事件，立即在主 RTSP 通道重申接管主屏与协商视频流
        if (pendingModesChanged.compareAndSet(true, false) && eventSocket != null && eventSocket.isConnected()) {
            cseq = handleModesChangedTransition(ctrlIn, out, st, targetHost, sessionUuid,
                combinedScreenStreamsBody1, pureScreenStreamsBody1,
                activeVideoPort, activeVideoUdp, canceled, log, cseq);
            if (st.controlClosed.get()) {
                log.event("RTSP_CONTROL_CHANNEL_SKIP", "控制连接已关闭：跳过视频注入与推流保持，避免向失效套接字继续写入");
                return new Result("RTSP_CONTROL_CLOSED", infoOk);
            }
        }
        if (st.pendingEventStreamSetup.compareAndSet(true, false)
                && !st.controlClosed.get() && !st.videoPortConfirmed.get() && !st.grantStreamSetupDone.get()) {
            cseq = handleEventDrivenStreamSetup(ctrlIn, out, st, targetHost, sessionUuid,
                pureScreenStreamsBody1, activeVideoPort, activeVideoUdp, log, cseq);
            if (st.controlClosed.get()) {
                log.event("RTSP_CONTROL_CHANNEL_SKIP", "控制连接已关闭：跳过视频注入与推流保持，避免向失效套接字继续写入");
                return new Result("RTSP_CONTROL_CLOSED", infoOk);
            }
        }

        // 保持会话活跃并持续发送视频帧与保活心跳 (常驻推流态，最长保持 24 小时，仅在主动停止或车机断开时退出)
        log.event("RTSP_SESSION_ACTIVE_HOLD", "视频推流就绪，进入常驻保持推流态 (持续推送视频帧流与保活心跳，请在车机屏幕点击进入)...");
        if (st.explicitKeepAlivePort) {
            log.event("RTSP_KEEPALIVE_MODE", "已协商 UDP keepAlivePort=" + st.negotiatedKeepAlivePort
                + "，并发启用三重保活：UDP 4字节心跳 (2000ms) + TCP 7000 POST /feedback (2000ms) + 视频通道 KeepAliveWithBody");
        } else {
            log.event("RTSP_KEEPALIVE_MODE", "车机未明确指定 keepAlivePort，将使用 TCP 控制通道发送保活心跳");
        }
        long holdDuration = (eventSocket != null && eventSocket.isConnected()) ? ACTIVE_HOLD_DURATION_MS : 50L;
        long holdDeadline = System.currentTimeMillis() + holdDuration;
        long nextRtspKeepAlive = System.currentTimeMillis() + (st.explicitKeepAlivePort ? 2000L : 3000L);
        long nextKeepAliveUdp = System.currentTimeMillis() + 2000L;
        long nextHidSummaryMs = System.currentTimeMillis() + 30_000L;
        long nextNowPlayingPollMs = System.currentTimeMillis() + 500L;
        long nextRouteGuidancePollMs = System.currentTimeMillis() + 500L;
        long lastHidSummaryHardKeys = 0L;
        int udpKeepAliveSentCount = 0;
        final java.util.concurrent.atomic.AtomicBoolean grantScanStarted = new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicBoolean pumpStop = new java.util.concurrent.atomic.AtomicBoolean(false);
        Thread videoPumpThread = startVideoPumpThread(st, targetHost, pumpStop, canceled, log);
        st.primaryIsMapApp.set(lastKnownPrimaryIsMapApp);
        activeMicSessionState = st;
        activeMicSessionLog = log;
        try {
            while (System.currentTimeMillis() < holdDeadline && !canceled.getAsBoolean() && !st.controlClosed.get()) {
                pollControlInbound(ctrlIn, out, st, targetHost, log);
                if (st.controlClosed.get() || canceled.getAsBoolean()) {
                    break;
                }
                cseq = drainPendingIap2Messages(ctrlIn, out, st, sessionUuid, log, cseq);
                if (st.controlClosed.get() || canceled.getAsBoolean()) {
                    break;
                }
                long now = System.currentTimeMillis();

                // 先处理车机 take(1)/borrow(3) 触发的流级 TEARDOWN 与本地状态/TCP/编码器复位，保障后续重入建流洁净
                if (st.pendingStreamTeardown.compareAndSet(true, false) && !st.controlClosed.get()) {
                    cseq = handleStreamTeardown(ctrlIn, out, st, targetHost, sessionUuid, log, cseq);
                    if (st.controlClosed.get()) {
                        break;
                    }
                }

                // 检查是否有车机 requestUI/changeModes 触发的屏幕接管重申指令与视频流协商
                if (pendingModesChanged.compareAndSet(true, false) && eventSocket != null && eventSocket.isConnected()) {
                    cseq = handleModesChangedTransition(ctrlIn, out, st, targetHost, sessionUuid,
                        combinedScreenStreamsBody1, pureScreenStreamsBody1,
                        activeVideoPort, activeVideoUdp, canceled, log, cseq);
                    if (st.controlClosed.get()) {
                        break;
                    }
                    // 若尚未通过 Stream SETUP 确认端口且未建立视频 TCP，才在授权窗口异步扫描监听端口
                    java.net.Socket scanTcp = activeVideoTcp.get();
                    boolean tcpAlreadyOpen = scanTcp != null && scanTcp.isConnected() && !scanTcp.isClosed();
                    if ((!st.videoPortConfirmed.get() || !tcpAlreadyOpen) && grantScanStarted.compareAndSet(false, true)) {
                        startGrantPortScan(targetHost, log);
                    }
                }
                if (st.pendingEventStreamSetup.compareAndSet(true, false)
                        && !st.controlClosed.get() && !st.videoPortConfirmed.get() && !st.grantStreamSetupDone.get()) {
                    cseq = handleEventDrivenStreamSetup(ctrlIn, out, st, targetHost, sessionUuid,
                        pureScreenStreamsBody1, activeVideoPort, activeVideoUdp, log, cseq);
                    if (st.controlClosed.get()) {
                        break;
                    }
                    java.net.Socket scanTcp = activeVideoTcp.get();
                    boolean tcpAlreadyOpen = scanTcp != null && scanTcp.isConnected() && !scanTcp.isClosed();
                    if ((!st.videoPortConfirmed.get() || !tcpAlreadyOpen) && grantScanStarted.compareAndSet(false, true)) {
                        startGrantPortScan(targetHost, log);
                    }
                }
                if (st.videoPortConfirmed.get() && !st.controlClosed.get()) {
                    cseq = attemptArmHardKeyHidInputModes(ctrlIn, out, st, sessionUuid, log, cseq);
                    if (st.controlClosed.get()) {
                        break;
                    }
                    cseq = attemptSetupMainHighAudio(ctrlIn, out, st, targetHost, sessionUuid, canceled, log, cseq);
                    if (st.controlClosed.get()) {
                        break;
                    }
                    cseq = attemptSetupNavAudio(ctrlIn, out, st, targetHost, sessionUuid, canceled, log, cseq);
                    if (st.controlClosed.get()) {
                        break;
                    }
                    if (st.micCaptureRequested.compareAndSet(true, false)) {
                        cseq = handleCarMicSetupRequest(
                            ctrlIn, out, st, targetHost, sessionUuid, canceled, log, cseq);
                        if (st.controlClosed.get()) {
                            break;
                        }
                    }
                    int duckReq = st.navDuckRequest.getAndSet(0);
                    if (duckReq != 0) {
                        cseq = handleNavDuckAudioCommand(ctrlIn, out, st, sessionUuid, duckReq > 0, log, cseq);
                        if (st.controlClosed.get()) {
                            break;
                        }
                    }
                }
                if (!st.controlClosed.get()) {
                    if (st.micTeardownPending.compareAndSet(true, false)) {
                        cseq = handleCarMicTeardownRequest(ctrlIn, out, st, sessionUuid, log, cseq);
                        if (st.controlClosed.get()) {
                            break;
                        }
                    }
                    if (st.telephonySetupRequested.compareAndSet(true, false)) {
                        cseq = handleTelephonySetupRequest(
                            ctrlIn, out, st, targetHost, sessionUuid, canceled, log, cseq);
                        if (st.controlClosed.get()) {
                            break;
                        }
                    }
                    if (st.telephonyTeardownPending.compareAndSet(true, false)) {
                        cseq = handleTelephonyTeardownRequest(
                            ctrlIn, out, st, targetHost, sessionUuid, canceled, log, cseq);
                        if (st.controlClosed.get()) {
                            break;
                        }
                    }
                }
                if (!st.controlClosed.get()) {
                    if (st.pendingMapsUiContext.compareAndSet(true, false) && st.videoPortConfirmed.get()) {
                        cseq = sendRestoreMapsUiContextIfNeeded(
                            ctrlIn, out, st, sessionUuid, log, cseq, "primary_map_foreground");
                        if (st.controlClosed.get()) {
                            break;
                        }
                    } else if (st.uiContextFeatureNegotiated
                            && st.videoPortConfirmed.get()
                            && !st.screenBorrowed.get()
                            && (st.primaryIsMapApp.get() || st.turnByTurnActive.get())
                            && shouldRestoreMapsUiContext(
                                st.uiContextFeatureNegotiated,
                                st.lastSentUiContextUrl,
                                st.lastSentUiContextMainConnId,
                                st.videoStreamConnectionId)) {
                        cseq = sendRestoreMapsUiContextIfNeeded(
                            ctrlIn, out, st, sessionUuid, log, cseq, "active_map_sync");
                        if (st.controlClosed.get()) {
                            break;
                        }
                    }
                    if (st.altScreenTeardownPending.compareAndSet(true, false)) {
                        cseq = handleAltScreenTeardownRequest(
                            ctrlIn, out, st, targetHost, sessionUuid, log, cseq);
                        if (st.controlClosed.get()) {
                            break;
                        }
                    }
                    if (st.altScreenClosedByPeer.get()
                            && !st.altScreenActive.get()
                            && !st.altScreenStopRequested.get()
                            && st.videoPortConfirmed.get()
                            && !st.screenBorrowed.get()
                            && shouldAutoReopenPeerClosedAltScreen(
                                st.primaryIsMapApp.get(),
                                st.turnByTurnActive.get(),
                                st.altScreenShowUiReceived.get())) {
                        long notBeforeMs = st.altScreenReconnectNotBeforeMs.get();
                        if (notBeforeMs > 0L && System.currentTimeMillis() >= notBeforeMs
                                && st.altScreenClosedByPeer.compareAndSet(true, false)) {
                            st.altScreenReconnectNotBeforeMs.set(0L);
                            int attemptNo = st.altScreenReconnectAttempts.incrementAndGet();
                            st.altScreenReopenRequested.set(true);
                            log.event("RTSP_ALT_SCREEN_BACKOFF_REOPEN_QUEUED",
                                "仪表盘副屏异常断连退避到期，自动排队恢复 (attempt=" + attemptNo + ")");
                        }
                    }
                    cseq = attemptSetupAltScreenClusterMap(
                        ctrlIn, out, st, targetHost, sessionUuid, pumpStop, canceled, log, cseq);
                    if (st.controlClosed.get()) {
                        break;
                    }
                }
                long curHardKeyReports = st.hidDecoder.getHardKeyReports();
                if (st.hidDecoder.getTotalReports() > 0
                        && (now >= nextHidSummaryMs || curHardKeyReports > lastHidSummaryHardKeys)) {
                    lastHidSummaryHardKeys = curHardKeyReports;
                    nextHidSummaryMs = now + 30_000L;
                    log.event("RTSP_HID_SUMMARY", st.hidDecoder.summaryStats());
                }

                // 当车机已订阅 iAP2 NowPlaying (0x5000) 时，同步当前媒体曲目与播放状态 (0x5001) 至仪表盘/HUD 并激活方向盘切歌键
                Iap2OverAirPlayBridge npBridge = st.getExistingIap2Bridge();
                if (npBridge != null && npBridge.hasPendingFileTransfer()) {
                    if (npBridge.drainPendingFileTransfer(log)) {
                        cseq = drainPendingIap2Messages(ctrlIn, out, st, sessionUuid, log, cseq);
                        if (st.controlClosed.get() || canceled.getAsBoolean()) {
                            break;
                        }
                    }
                }
                if (npBridge != null && npBridge.isNowPlayingSubscribed()
                        && (npBridge.isNowPlayingInitialPending() || now >= nextNowPlayingPollMs)) {
                    Iap2MediaHidHelper.NowPlayingInfo npInfo = queryNowPlayingForIap2();
                    if (npInfo != null && npBridge.pushNowPlayingUpdate(npInfo, true, log)) {
                        cseq = drainPendingIap2Messages(ctrlIn, out, st, sessionUuid, log, cseq);
                        if (st.controlClosed.get() || canceled.getAsBoolean()) {
                            break;
                        }
                    }
                    nextNowPlayingPollMs = now + (npBridge.hasPendingFileTransfer() ? 60L : 1000L);
                }

                // 轮询高德导航状态以维护 turnByTurn 状态位与 iAP2 RouteGuidance (0x5200)；
                // 不在会话中发送缺失 resources 的部分 modesChanged，避免 BMW MGU-48 误判主音频已释放导致静音与音量键失效。
                boolean rgInitialDue = npBridge != null && npBridge.isRouteGuidanceSubscribed()
                    && npBridge.isRouteGuidanceInitialPending();
                if (rgInitialDue || now >= nextRouteGuidancePollMs) {
                    nextRouteGuidancePollMs = now + 500L;
                    Iap2RouteGuidanceHelper.RouteGuidanceSnapshot rgSnap = queryRouteGuidanceForIap2();
                    boolean navActiveNow = (rgSnap != null && rgSnap.isActiveRoute());
                    st.turnByTurnActive.set(navActiveNow);
                    if (st.grantStreamSetupDone.get() && !st.telephonyActive.get()
                            && !st.controlClosed.get() && navActiveNow != st.lastSentTurnByTurnMode) {
                        cseq = sendModesChangedForTurnByTurn(ctrlIn, out, st, sessionUuid, navActiveNow, log, cseq);
                        if (st.controlClosed.get() || canceled.getAsBoolean()) {
                            break;
                        }
                    }
                    if (npBridge != null && npBridge.isRouteGuidanceSubscribed()
                            && npBridge.pushRouteGuidanceUpdate(rgSnap, log)) {
                        cseq = drainPendingIap2Messages(ctrlIn, out, st, sessionUuid, log, cseq);
                        if (st.controlClosed.get() || canceled.getAsBoolean()) {
                            break;
                        }
                    }
                }

                // 若车机下发了 keepAlivePort，每 2000ms 发送 4 字节 UDP 心跳续命，防止 30s 看门狗超期断连
                if (now >= nextKeepAliveUdp) {
                    if (st.explicitKeepAlivePort && st.keepAliveUdpSocket != null && !st.keepAliveUdpSocket.isClosed()) {
                        try {
                            java.net.InetAddress kaAddr = java.net.InetAddress.getByName(targetHost);
                            byte[] ping = new byte[4];
                            java.net.DatagramPacket pkt = new java.net.DatagramPacket(ping, ping.length, kaAddr, st.negotiatedKeepAlivePort);
                            st.keepAliveUdpSocket.send(pkt);
                            udpKeepAliveSentCount++;
                            if (udpKeepAliveSentCount == 1 || udpKeepAliveSentCount % 10 == 0) {
                                log.event("RTSP_KEEPALIVE_UDP_SENT", "已发送 keepAlivePort UDP 心跳 target=" + targetHost
                                    + ":" + st.negotiatedKeepAlivePort + " count=" + udpKeepAliveSentCount);
                            }
                        } catch (Exception kaEx) {
                            log.event("RTSP_KEEPALIVE_UDP_WARN", "exception=" + kaEx.getClass().getSimpleName());
                        }
                    }
                    nextKeepAliveUdp = now + 2000L;
                }

                // 并发维系 TCP 7000 控制通道看门狗（与 UDP keepAlivePort 及视频信道 KeepAliveWithBody 独立并行）
                if (now >= nextRtspKeepAlive) {
                    try {
                        boolean handledByFeedback = false;
                        if (st.feedbackSupported) {
                            int fbCSeq = cseq++;
                            st.lastCSeq = fbCSeq;
                            byte[] fbReq = RtspMessage.postFeedback(fbCSeq, sessionUuid, st.userAgent);
                            out.write(fbReq);
                            out.flush();
                            RtspMessage.Response fbRsp = RtspMessage.readResponse(ctrlIn);
                            if (fbRsp.statusCode == 200) {
                                handledByFeedback = true;
                                st.feedbackKeepAliveCount++;
                                String fbSummary = InfoDescriptorParser.summarizeFeedbackBody(
                                    fbRsp.body, st.videoStreamConnectionId, st.altVideoStreamConnectionId);
                                boolean fbChanged = !fbSummary.equals(st.lastFeedbackStatsSummary);
                                if (fbChanged || (now - st.lastFeedbackStatsLogMs) >= 10_000L) {
                                    st.lastFeedbackStatsSummary = fbSummary;
                                    st.lastFeedbackStatsLogMs = now;
                                    log.event("RTSP_FEEDBACK_STATS",
                                        "cseq=" + fbRsp.getCSeq()
                                            + " body_len=" + (fbRsp.body != null ? fbRsp.body.length : 0)
                                            + " mainConnId=" + st.videoStreamConnectionId
                                            + " altConnId=" + st.altVideoStreamConnectionId
                                            + " altActive=" + st.altScreenActive.get()
                                            + " " + fbSummary);
                                }
                                if (st.feedbackKeepAliveCount == 1 || st.feedbackKeepAliveCount % 10 == 0) {
                                    String fbKeys = "empty";
                                    if (fbRsp.body != null && fbRsp.body.length >= 8 && fbRsp.body[0] == 'b' && fbRsp.body[1] == 'p') {
                                        Map<String, Object> fbMap = BinaryPlistReader.parseRootDict(fbRsp.body);
                                        if (fbMap != null) fbKeys = fbMap.keySet().toString();
                                    }
                                    log.event("RTSP_FEEDBACK_ACK", "POST /feedback 响应 200 OK cseq=" + fbRsp.getCSeq()
                                        + " body_len=" + (fbRsp.body != null ? fbRsp.body.length : 0)
                                        + " keys=" + fbKeys + " count=" + st.feedbackKeepAliveCount);
                                }
                            } else {
                                st.feedbackSupported = false;
                                log.event("RTSP_FEEDBACK_UNSUPPORTED", "POST /feedback 返回 status=" + fbRsp.statusCode
                                    + "，回退至 GET_PARAMETER / OPTIONS 保活");
                            }
                        }
                        if (!handledByFeedback && getParameterSupported) {
                            int pingCSeq = cseq++;
                            byte[] pingReq = RtspMessage.getParameter(pingCSeq, targetHost, sessionUuid, st.userAgent);
                            out.write(pingReq);
                            out.flush();
                            RtspMessage.Response pingRsp = RtspMessage.readResponse(ctrlIn);
                            if (pingRsp.statusCode == 200) {
                                log.event("RTSP_KEEPALIVE_ACK", "RTSP 控制通道保活成功 (GET_PARAMETER): status=200 OK cseq=" + pingRsp.getCSeq());
                            } else {
                                getParameterSupported = false;
                                log.event("RTSP_KEEPALIVE_FALLBACK", "GET_PARAMETER 保活返回 status=" + pingRsp.statusCode
                                    + "，回退发送 OPTIONS 保活；后续保活直接使用 OPTIONS");
                            }
                        }
                        if (!handledByFeedback && !getParameterSupported) {
                            int optCSeq = cseq++;
                            byte[] optReq = RtspMessage.options(optCSeq, targetHost, sessionUuid, st.userAgent);
                            out.write(optReq);
                            out.flush();
                            RtspMessage.Response optRsp = RtspMessage.readResponse(ctrlIn);
                            optionsKeepAliveCount++;
                            if (optionsKeepAliveCount == 1 || optionsKeepAliveCount % 10 == 0) {
                                log.event("RTSP_OPTIONS_ACK", "OPTIONS 保活响应: status=" + optRsp.statusCode + " cseq=" + optRsp.getCSeq()
                                    + "（OPTIONS 保活第 " + optionsKeepAliveCount + " 次，此后每 10 次记录一次）");
                            }
                        }
                    } catch (Exception ex) {
                        if (RtspMessage.isConnectionClosed(ex)) {
                            st.controlClosed.set(true);
                            log.event("RTSP_CONTROL_CHANNEL_CLOSED", "车机已关闭 RTSP 控制连接（保活读取返回流结束）；结束本轮推流");
                            break;
                        }
                        log.event("RTSP_KEEPALIVE_WARN", "exception=" + ex.getClass().getSimpleName());
                    }
                    nextRtspKeepAlive = now + (st.explicitKeepAlivePort ? 2000L : 3000L);
                }

                // 检测与车机连接是否断开
                if (eventSocket != null && eventSocket.isClosed()) {
                    log.event("RTSP_SESSION_DISCONNECTED", "车机端已主动关闭事件连接，推流结束");
                    break;
                }
                try { Thread.sleep(st.soTimeoutSetter == null ? 50L : 40L); } catch (InterruptedException ignored) {}
            }
        } finally {
            activeMicSessionState = null;
            activeMicSessionLog = null;
            st.micCaptureActive.set(false);
            st.micCaptureRequested.set(false);
            st.telephonyActive.set(false);
            st.telephonySetupRequested.set(false);
            st.telephonyTeardownPending.set(false);
            TelephonySpecListener endSpecListener = telephonySpecListener;
            if (endSpecListener != null) {
                try { endSpecListener.onTelephonySpecChanged(null); } catch (Throwable ignored) {}
            }
            pumpStop.set(true);
            videoPumpThread.interrupt();
            try {
                videoPumpThread.join(500);
            } catch (InterruptedException ignored) {}
            st.altScreenStopRequested.set(true);
            st.altScreenActive.set(false);
            st.activeAltVideoCipher.set(null);
            java.net.Socket leftoverAltSock = st.activeAltVideoTcp.getAndSet(null);
            if (leftoverAltSock != null) {
                try { leftoverAltSock.close(); } catch (Exception ignored) {}
            }
            VideoFrameSource leftoverAltSrc = st.altVideoSource;
            st.altVideoSource = null;
            if (leftoverAltSrc != null) {
                try { leftoverAltSrc.release(); } catch (Exception ignored) {}
            }
            if (st.hidDecoder.getTotalReports() > 0) {
                log.event("RTSP_HID_SUMMARY", st.hidDecoder.summaryStats());
            }
        }

        return new Result(resolveSessionStatus(st.controlClosed.get()), infoOk);
        }

        // Fallback: Check if GET /info succeeded earlier
        if (infoOk) {
            log.event("RTSP_INFO_ONLY_SUCCESS", "车机已成功协商 AirPlay 基础属性信息");
            return new Result("RTSP_HANDSHAKE_COMPLETE", infoOk);
        }

        return new Result("RTSP_SETUP_REJECTED", infoOk);
    }

    /**
     * Starts a daemon reader on the video UDP socket so any datagram the head unit sends back to our
     * source port becomes visible in the device log. The socket is also used for sending, which is
     * safe: {@link java.net.DatagramSocket} allows concurrent send and receive.
     *
     * <p>Only the datagram length and the peer address are logged, never payload bytes. Logging stops
     * after {@value #MAX_INBOUND_LOGS} packets to keep the report small.
     */

    private static int handleStreamTeardown(
            InputStream in, OutputStream out, RtspRunState st,
            String targetHost, String sessionUuid, ProbeSession.Log log, int cseq) {
        java.net.Socket oldTcp;
        boolean hadActiveStream;
        long nextConnId;
        synchronized (st) {
            hadActiveStream = st.activeVideoTcp.get() != null
                || st.videoPortConfirmed.get()
                || st.streamSetupSuccess.get()
                || st.grantStreamSetupDone.get();
            // Clear confirmed/streaming flags before clearing activeVideoTcp so videoPumpThread never
            // sees (videoPortConfirmed && activeVideoTcp == null) and sends spurious UDP during teardown.
            st.videoPortConfirmed.set(false);
            st.streamSetupSuccess.set(false);
            st.grantStreamSetupDone.set(false);
            st.grantStreamsMatrixTried.set(false);
            st.videoTcpRefused.set(false);
            st.fallbackUdpStreamActive.set(false);
            st.activeVideoCipher.set(null);
            oldTcp = st.activeVideoTcp.getAndSet(null);
            st.activeVideoPort.set(H264VideoStreamer.DEFAULT_VIDEO_PORT);
            if (st.videoStream != null) {
                st.videoStream.onStreamReset();
            }
            nextConnId = hadActiveStream
                ? st.advanceVideoStreamConnectionId()
                : st.currentVideoStreamConnectionId();
        }
        if (oldTcp != null) {
            try { oldTcp.close(); } catch (Exception ignored) {}
        }
        try {
            int tdCSeq = cseq++;
            st.lastCSeq = tdCSeq;
            byte[] tdBody = RtspMessage.buildStreamTeardownBinaryPlist(110);
            byte[] tdReq = RtspMessage.teardownStream(tdCSeq, targetHost, sessionUuid, tdBody, st.userAgent);
            out.write(tdReq);
            out.flush();
            log.event("RTSP_STREAM_TEARDOWN_SENT",
                "cseq=" + tdCSeq + " (take(1)/borrow(3) 后发送流级 TEARDOWN streams=[{type=110}] 并关闭旧 TCP 6030 准备重建)"
                    + " nextStreamConnId=" + nextConnId);
            RtspMessage.Response tdRsp = RtspMessage.readResponse(in);
            log.event("RTSP_STREAM_TEARDOWN_RESPONSE",
                "status=" + (tdRsp != null ? tdRsp.statusCode + " " + tdRsp.statusMessage : "null")
                    + " cseq=" + (tdRsp != null ? tdRsp.getCSeq() : -1));
        } catch (Exception ex) {
            if (RtspMessage.isConnectionClosed(ex)) {
                st.controlClosed.set(true);
                log.event("RTSP_CONTROL_CHANNEL_CLOSED", "车机已关闭 RTSP 控制连接（流级 TEARDOWN 读取返回流结束）");
            } else {
                log.event("RTSP_STREAM_TEARDOWN_WARN", "exception=" + ex.getClass().getSimpleName());
            }
        }
        return cseq;
    }

    private static int handleModesChangedTransition(InputStream in, OutputStream out, RtspRunState st,
                                                    String targetHost, String sessionUuid,
                                                    byte[] combinedScreenStreamsBody1, byte[] pureScreenStreamsBody1,
                                                    java.util.concurrent.atomic.AtomicInteger activeVideoPort,
                                                    java.util.concurrent.atomic.AtomicReference<java.net.DatagramSocket> activeVideoUdp,
                                                    BooleanSupplier canceled,
                                                    ProbeSession.Log log, int cseq) {
        boolean modesChangedOk = false;
        try {
            Iap2RouteGuidanceHelper.RouteGuidanceSnapshot rgSnap = queryRouteGuidanceForIap2();
            st.turnByTurnActive.set(rgSnap != null && rgSnap.isActiveRoute());
            int cmdCSeq = cseq++;
            boolean takeAudio = carPlayWifiAudioEnabled && st.supportsMainHighAudioAac48k && st.audioSourceFactory != null;
            boolean turnByTurnNow = st.turnByTurnActive.get();
            byte[] modesPlist = RtspMessage.buildModesChangedPlist(
                true, takeAudio, st.telephonyActive.get(), turnByTurnNow);
            byte[] modesCmd = RtspMessage.postCommand(cmdCSeq, sessionUuid, modesPlist, st.userAgent);
            out.write(modesCmd);
            out.flush();
            log.event("RTSP_MODES_CHANGED_SENT", "cseq=" + cmdCSeq
                + (takeAudio
                    ? " (响应 requestUI/changeModes，接管主屏与主音频: MainScreen=Controller, MainAudio=Controller)"
                    : " (响应 requestUI/changeModes，仅接管主屏，主音频保持车机控制: MainScreen=Controller, MainAudio=Accessory)")
                + " len=" + modesCmd.length);
            RtspMessage.Response cmdRsp = RtspMessage.readResponse(in);
            modesChangedOk = (cmdRsp != null && cmdRsp.statusCode == 200);
            if (modesChangedOk) {
                st.lastSentTurnByTurnMode = turnByTurnNow;
            }
            log.event("RTSP_MODES_CHANGED_RESPONSE", "status=" + cmdRsp.statusCode + " " + cmdRsp.statusMessage + " cseq=" + cmdRsp.getCSeq());
        } catch (Exception cmdEx) {
            if (RtspMessage.isConnectionClosed(cmdEx)) {
                st.controlClosed.set(true);
                log.event("RTSP_CONTROL_CHANNEL_CLOSED", "车机已关闭 RTSP 控制连接（重申 modesChanged 时读取返回流结束）");
                return cseq;
            }
            log.event("RTSP_MODES_CHANGED_WARN", "exception=" + cmdEx.getClass().getSimpleName());
        }

        // 实证对账（宝马原厂商业盒子抓包 085004 L1384-L1391 / 090459 L1657-L1659）：
        // 先补充 PureScreen-Track1-Id1；若在真实 requestUI/borrow 授权窗口仍返回 42B 空字典，
        // 则在 HAP AEAD 已鉴权会话上顺次探测含 "streams" (type=110) 的候选矩阵以定位真实 dataPort 分配与 32B Timing 唤醒。
        if (st.grantStreamSetupDone.compareAndSet(false, true)) {
            long connId = st.currentVideoStreamConnectionId();
            if (st.deferStreamSetupUntilEvent && st.hapControlActive) {
                cseq = executeStreamSetupCandidate(
                    in, out, st, targetHost, sessionUuid, st.deviceId,
                    "CarPlayScreenStream-Track1-Latency50-Id" + connId, "1", true, connId,
                    RtspMessage.buildCarPlayScreenStreamBinaryPlist(connId, st.activeDisplayUuid),
                    log, cseq, "RTSP_GRANT_STREAM_SETUP",
                    "(主屏接管 200 OK 后优先发起标准单键 CarPlayScreenStream Track 1 Stream SETUP)", null, true, true);
                if (!st.videoPortConfirmed.get() && !st.controlClosed.get()) {
                    cseq = executeStreamSetupCandidate(
                        in, out, st, targetHost, sessionUuid, st.deviceId,
                        "PureDual-Track1-Id" + connId, "1", true, connId,
                        RtspMessage.buildPureDualStreamsBinaryPlist(connId, st.activeDisplayUuid),
                        log, cseq, "RTSP_GRANT_STREAM_SETUP",
                        "(标准单键未返回 dataPort，回退探测 PureDual Track 1 Stream SETUP)", null, true, true);
                }
                if (st.controlClosed.get()) {
                    return cseq;
                }
            }
            if (!st.videoPortConfirmed.get()) {
                cseq = executeTrack1StreamSetup(
                    in, out, st, targetHost, sessionUuid, pureScreenStreamsBody1, log, cseq,
                    "RTSP_GRANT_STREAM_SETUP",
                    "(在接管主屏后发送 Track 1 Stream SETUP 协商推流端口与激活合成器切屏)",
                    null,
                    true, false);
                if (st.controlClosed.get()) {
                    return cseq;
                }
                if (st.screenGrantRequested.get()
                        && !st.videoPortConfirmed.get()
                        && st.grantStreamsMatrixTried.compareAndSet(false, true)) {
                    cseq = probeGrantStreamsMatrix(in, out, st, targetHost, sessionUuid, log, cseq);
                    if (st.controlClosed.get()) {
                        return cseq;
                    }
                }
            }
        } else {
            log.event("RTSP_GRANT_STREAM_SETUP_SKIP", "主屏接管 Stream SETUP 已于前序触发完成 (st.grantStreamSetupDone=true)，跳过重复 Stream SETUP 发送以保持流状态机连续性");
        }

        // 若车机在 requestUI 中指定了请求的 UI 路径，显式发送 changeUIContext 回应切换
        String targetUrl = st.requestedUiUrl.getAndSet(null);
        if (targetUrl != null && !targetUrl.trim().isEmpty() && !st.controlClosed.get()) {
            String trimmedUrl = targetUrl.trim();
            long curMainConnId = st.videoStreamConnectionId;
            if (!shouldSendRequestedUiContext(
                    trimmedUrl, st.lastSentUiContextUrl, st.lastSentUiContextMainConnId, curMainConnId)) {
                log.event("RTSP_CHANGE_UI_CONTEXT_SKIPPED",
                    "reason=already_active_same_conn url_len=" + trimmedUrl.length() + " connId=" + curMainConnId);
            } else {
                try {
                    int uiCSeq = cseq++;
                    byte[] uiPlist = AirplayPlistBuilders.buildChangeUIContextPlist(trimmedUrl);
                    byte[] uiCmd = RtspMessage.postCommand(uiCSeq, sessionUuid, uiPlist, st.userAgent);
                    out.write(uiCmd);
                    out.flush();
                    log.event("RTSP_CHANGE_UI_CONTEXT_SENT", "cseq=" + uiCSeq
                        + " (响应车机 requestUI 的非空 URL，长度=" + trimmedUrl.length() + ") len=" + uiCmd.length);
                    RtspMessage.Response uiRsp = RtspMessage.readResponse(in);
                    st.lastSentUiContextUrl = trimmedUrl;
                    st.lastSentUiContextMainConnId = curMainConnId;
                    if (uiRsp != null) {
                        log.event("RTSP_CHANGE_UI_CONTEXT_RESPONSE", "status=" + uiRsp.statusCode + " " + uiRsp.statusMessage + " cseq=" + uiRsp.getCSeq());
                    }
                } catch (Exception ex) {
                    if (RtspMessage.isConnectionClosed(ex)) {
                        st.controlClosed.set(true);
                        log.event("RTSP_CONTROL_CHANNEL_CLOSED", "车机已关闭 RTSP 控制连接（响应 requestUI changeUIContext 时读取返回流结束）");
                        return cseq;
                    }
                    log.event("RTSP_CHANGE_UI_CONTEXT_WARN", "exception=" + ex.getClass().getSimpleName());
                }
            }
        }

        // 仅在车机已分配真实 dataPort 时建链 TCP；已建立 TCP 时只通过 TCP 推流，不再同发超 MTU UDP 分片
        boolean confirmedPort = st.videoPortConfirmed.get() || st.streamSetupSuccess.get();
        if (confirmedPort || st.screenGrantRequested.get()) {
            try {
                java.net.InetAddress tAddr = java.net.InetAddress.getByName(targetHost);
                java.net.Socket tcpSock = st.activeVideoTcp.get();
                boolean openingFreshTcp = confirmedPort
                    && (tcpSock == null || !tcpSock.isConnected() || tcpSock.isClosed());
                if (openingFreshTcp && st.videoSource != null) {
                    // Flush stale pre-connect encoded buffers and request a fresh live IDR + GL
                    // repaint BEFORE publishing activeVideoTcp so seq=0 is current.
                    try { st.videoSource.prepareKeyFrameRefresh(); } catch (Throwable ignored) {}
                }
                if (confirmedPort) {
                    tcpSock = connectVideoTcp(st, targetHost, activeVideoPort.get(), log);
                } else if (st.fallbackUdpStreamActive.compareAndSet(false, true)) {
                    log.event("VIDEO_FALLBACK_UDP_STREAM_ENABLED",
                        "已收到 requestUI/borrow 切屏请求但 SETUP /1 暂未分配 dataPort (42B empty)；保持 grantStreamSetupDone=false 以待重协商，同时开启端口 "
                        + activeVideoPort.get() + " UDP 20fps 持续推流与心跳");
                }
                java.net.DatagramSocket transUdp = selectFallbackUdpIfNoTcp(activeVideoUdp, tcpSock, st.localIp, log);
                VideoStreamCipher tcpCipher = (tcpSock != null) ? st.activeVideoCipher.get() : null;
                int grantBurstCount = (tcpCipher != null && tcpCipher.matchesSocket(tcpSock)) ? 2 : 5;
                H264VideoStreamer.injectBurstKeyFramesFromSource(
                    transUdp,
                    tcpSock,
                    tAddr,
                    activeVideoPort.get(),
                    st.activeDisplayWidth,
                    st.activeDisplayHeight,
                    grantBurstCount,
                    st.videoStream,
                    log,
                    tcpCipher);
            } catch (Exception ex) {
                log.event("RTSP_KEYFRAME_INJECT_WARN", "exception=" + ex.getClass().getSimpleName());
            }
        }

        return cseq;
    }

    private static int drainPendingIap2Messages(
            InputStream in,
            OutputStream out,
            RtspRunState st,
            String sessionUuid,
            ProbeSession.Log log,
            int cseq) {
        if (st == null || st.controlClosed.get()) {
            return cseq;
        }
        for (int sent = 0; sent < 16 && !st.controlClosed.get(); sent++) {
            byte[] payload = st.pollPendingIap2Outbound();
            if (payload == null) {
                break;
            }
            int cmdCSeq = cseq++;
            st.lastCSeq = cmdCSeq;
            byte[] body = RtspMessage.buildIapSendMessagePlist(payload);
            byte[] req = RtspMessage.postCommand(cmdCSeq, sessionUuid, body, st.userAgent);
            try {
                out.write(req);
                out.flush();
                RtspMessage.Response rsp = RtspMessage.readResponse(in);
                int status = rsp != null ? rsp.statusCode : -1;
                DiagnosticLogPolicy.Iap2SendLogSampler.Decision sample =
                    st.iap2SendLogSampler.evaluate(payload, status);
                if (sample.shouldLog) {
                    String suffix = sample.sampled
                        ? (" sampled_count=" + sample.periodicCount + " suppressed=" + sample.suppressedTotal)
                        : "";
                    log.event("RTSP_IAP2_MSG_SENT", "cseq=" + cmdCSeq + " data_len=" + payload.length
                        + " " + Iap2OverAirPlayBridge.summarizeOutboundFrame(payload) + " status=" + status + suffix);
                }
            } catch (Exception ex) {
                if (RtspMessage.isConnectionClosed(ex)) {
                    st.controlClosed.set(true);
                    log.event("RTSP_CONTROL_CHANNEL_CLOSED", "车机已关闭 RTSP 控制连接（发送 iAPSendMessage 时读取返回流结束）");
                    return cseq;
                }
                log.event("RTSP_IAP2_MSG_SEND_WARN", "exception=" + ex.getClass().getSimpleName());
                break;
            }
        }
        return cseq;
    }

    /**
     * Executes Apple's {@code disableBluetooth} handoff once per session after {@code RECORD 200 OK}
     * without issuing unsupported {@code SETUP /1 (type=130)} requests on BMW MGU-48.
     */
    private static int attemptDisableBluetoothHandoff(
            InputStream in,
            OutputStream out,
            RtspRunState st,
            String sessionUuid,
            ProbeSession.Log log,
            int cseq) {
        if (st.controlClosed.get() || !st.hapControlActive) {
            return cseq;
        }
        String btId = st.accessoryBluetoothId;
        boolean hasBtId = btId != null && !btId.trim().isEmpty();
        if (!hasBtId) {
            return cseq;
        }
        if (skipDisableBluetooth) {
            if (st.postVideoHandoffAttempted.compareAndSet(false, true)) {
                log.event("RTSP_DISABLE_BLUETOOTH_SKIPPED",
                    "reason=preserve_bt_audio_hfp (保留车机蓝牙音频与免提通话通道)");
                if (st.onSessionSetupSuccess != null) {
                    try { st.onSessionSetupSuccess.run(); } catch (Exception ignored) {}
                }
            }
            return cseq;
        }
        if (!st.postVideoHandoffAttempted.compareAndSet(false, true)) {
            return cseq;
        }

        try {
            int btCSeq = cseq++;
            st.lastCSeq = btCSeq;
            byte[] btBody = RtspMessage.buildDisableBluetoothPlist(btId);
            byte[] btReq = RtspMessage.postCommand(btCSeq, sessionUuid, btBody, st.userAgent);
            out.write(btReq);
            out.flush();
            log.event("RTSP_DISABLE_BLUETOOTH_SENT",
                "cseq=" + btCSeq + " device_id=" + InfoDescriptorParser.maskDeviceId(btId));
            RtspMessage.Response btRsp = RtspMessage.readResponse(in);
            log.event("RTSP_DISABLE_BLUETOOTH_RESPONSE",
                "status=" + (btRsp != null ? btRsp.statusCode + " " + btRsp.statusMessage : "null")
                    + " cseq=" + (btRsp != null ? btRsp.getCSeq() : -1));
            if (st.onSessionSetupSuccess != null) {
                try { st.onSessionSetupSuccess.run(); } catch (Exception ignored) {}
            }
        } catch (Exception ex) {
            if (RtspMessage.isConnectionClosed(ex)) {
                st.controlClosed.set(true);
                log.event("RTSP_CONTROL_CHANNEL_CLOSED", "车机已关闭 RTSP 控制连接（disableBluetooth 后读取返回流结束）");
                return cseq;
            }
            log.event("RTSP_DISABLE_BLUETOOTH_WARN", "exception=" + ex.getClass().getSimpleName());
        }
        return cseq;
    }

    private static int attemptArmHardKeyHidInputModes(
            InputStream in,
            OutputStream out,
            RtspRunState st,
            String sessionUuid,
            ProbeSession.Log log,
            int cseq) {
        if (st == null || st.controlClosed.get() || !st.videoPortConfirmed.get()) {
            return cseq;
        }
        if (!st.hidHardKeyArmed.compareAndSet(false, true)) {
            return cseq;
        }
        java.util.List<CarPlayHidDecoder.HidDeviceInfo> hardKeys = st.hidDecoder.getDevicesByKind("hardkey");
        for (CarPlayHidDecoder.HidDeviceInfo dev : hardKeys) {
            if (dev.uuid == null || dev.uuid.isEmpty() || st.controlClosed.get()) {
                continue;
            }
            int cmdCSeq = cseq++;
            st.lastCSeq = cmdCSeq;
            byte[] body = RtspMessage.buildHidSetInputModePlist(dev.uuid, 0L);
            byte[] req = RtspMessage.postCommand(cmdCSeq, sessionUuid, body, st.userAgent);
            try {
                out.write(req);
                out.flush();
                log.event("RTSP_HID_SET_INPUT_MODE_SENT", "cseq=" + cmdCSeq + " uuid=" + dev.uuid + " mode=0");
                RtspMessage.Response rsp = RtspMessage.readResponse(in);
                log.event("RTSP_HID_SET_INPUT_MODE_RESPONSE",
                    "uuid=" + dev.uuid + " status=" + (rsp != null ? rsp.statusCode + " " + rsp.statusMessage : "null")
                        + " cseq=" + (rsp != null ? rsp.getCSeq() : -1));
            } catch (Exception ex) {
                if (RtspMessage.isConnectionClosed(ex)) {
                    st.controlClosed.set(true);
                    log.event("RTSP_CONTROL_CHANNEL_CLOSED", "车机已关闭 RTSP 控制连接（hidSetInputMode 后读取返回流结束）");
                    return cseq;
                }
                log.event("RTSP_HID_SET_INPUT_MODE_WARN", "uuid=" + dev.uuid + " exception=" + ex.getClass().getSimpleName());
            }
        }
        return cseq;
    }

    private static int attemptSetupMainHighAudio(
            InputStream in,
            OutputStream out,
            RtspRunState st,
            String targetHost,
            String sessionUuid,
            BooleanSupplier canceled,
            ProbeSession.Log log,
            int cseq) {
        return attemptSetupMainHighAudio(in, out, st, targetHost, sessionUuid, canceled, log, cseq, false);
    }

    private static int attemptSetupMainHighAudio(
            InputStream in,
            OutputStream out,
            RtspRunState st,
            String targetHost,
            String sessionUuid,
            BooleanSupplier canceled,
            ProbeSession.Log log,
            int cseq,
            boolean allowWithoutVideo) {
        if (st == null || st.controlClosed.get() || (!allowWithoutVideo && !st.videoPortConfirmed.get())
                || !carPlayWifiAudioEnabled || !st.supportsMainHighAudioAac48k || st.audioSourceFactory == null) {
            return cseq;
        }
        if (!st.audioSetupAttempted.compareAndSet(false, true)) {
            return cseq;
        }
        java.net.DatagramSocket audioControlUdp = null;
        boolean controlUdpHandedOff = false;
        try {
            java.net.InetAddress bindAddr = RtspRunState.parseNonLoopbackIpv4(st.localIp);
            try {
                audioControlUdp = (bindAddr != null)
                    ? new java.net.DatagramSocket(new java.net.InetSocketAddress(bindAddr, 0))
                    : new java.net.DatagramSocket();
            } catch (Exception bindCtrlErr) {
                if (audioControlUdp != null) {
                    try { audioControlUdp.close(); } catch (Exception ignored) {}
                }
                try {
                    audioControlUdp = new java.net.DatagramSocket();
                } catch (Exception ignoredFallback) {
                    audioControlUdp = null;
                }
            }
            if (audioControlUdp != null) {
                try { audioControlUdp.setTrafficClass(QOS_DSCP_EF); } catch (Exception ignored) {}
            }
            int localControlPort = (audioControlUdp != null) ? audioControlUdp.getLocalPort() : 0;

            byte[] fallbackRandomShk = new byte[32];
            new java.security.SecureRandom().nextBytes(fallbackRandomShk);
            long audioConnId = st.advanceVideoStreamConnectionId() + 100L;
            byte[] initialKey = CarPlayAudioStreamer.resolveAudioStreamKey(
                st.hapControlActive ? st.hapSharedKey : null, audioConnId, fallbackRandomShk);

            byte[] body = CarPlayAudioStreamer.buildMainHighAudioSetupPlist(audioConnId, initialKey, localControlPort);
            int audioCSeq = cseq++;
            st.lastCSeq = audioCSeq;
            byte[] req = RtspMessage.setupAirPlay2Stream(
                audioCSeq, targetHost, 0, "1", sessionUuid, null, body, st.userAgent);
            out.write(req);
            out.flush();
            log.event("RTSP_AUDIO_SETUP_SENT",
                "cseq=" + audioCSeq + " type=102 audioType=media audioFormat=0x800000 connId=" + audioConnId
                    + " localControlPort=" + localControlPort + " len=" + body.length);
            RtspMessage.Response rsp = RtspMessage.readResponse(in);
            int status = rsp != null ? rsp.statusCode : -1;
            int rspLen = (rsp != null && rsp.body != null) ? rsp.body.length : 0;
            log.event("RTSP_AUDIO_SETUP_RESPONSE",
                "status=" + status + " cseq=" + (rsp != null ? rsp.getCSeq() : -1) + " len=" + rspLen);

            if (status != 200 && localControlPort > 0 && !st.controlClosed.get()) {
                byte[] noCtrlBody = CarPlayAudioStreamer.buildMainHighAudioSetupPlist(audioConnId, initialKey, 0);
                int retryCSeq = cseq++;
                st.lastCSeq = retryCSeq;
                byte[] retryReq = RtspMessage.setupAirPlay2Stream(
                    retryCSeq, targetHost, 0, "1", sessionUuid, null, noCtrlBody, st.userAgent);
                out.write(retryReq);
                out.flush();
                log.event("RTSP_AUDIO_SETUP_SENT",
                    "cseq=" + retryCSeq + " type=102 audioType=media audioFormat=0x800000 connId=" + audioConnId
                        + " localControlPort=0 retry=no_ctrl_port len=" + noCtrlBody.length);
                rsp = RtspMessage.readResponse(in);
                status = rsp != null ? rsp.statusCode : -1;
                rspLen = (rsp != null && rsp.body != null) ? rsp.body.length : 0;
                log.event("RTSP_AUDIO_SETUP_RESPONSE",
                    "status=" + status + " cseq=" + (rsp != null ? rsp.getCSeq() : -1) + " len=" + rspLen);
            }

            if (rsp != null && status == 200 && rsp.body != null && rsp.body.length >= 8
                    && rsp.body[0] == 'b' && rsp.body[1] == 'p') {
                Map<String, Object> audioDict = BinaryPlistReader.parseRootDict(rsp.body);
                Long audioDataPort = audioDict != null ? InfoDescriptorParser.extractDataPortFromPlist(audioDict) : null;
                Long audioControlPort = audioDict != null ? InfoDescriptorParser.extractControlPortFromPlist(audioDict) : null;
                Long respConnId = audioDict != null ? InfoDescriptorParser.extractStreamConnectionIdFromPlist(audioDict) : null;
                long effectiveConnId = (respConnId != null && respConnId > 0L) ? respConnId.longValue() : audioConnId;
                byte[] effectiveKey = CarPlayAudioStreamer.resolveAudioStreamKey(
                    st.hapControlActive ? st.hapSharedKey : null, effectiveConnId, initialKey);
                String keySource = (st.hapControlActive && st.hapSharedKey != null && st.hapSharedKey.length >= 32)
                    ? ("hap_datastream_salt" + effectiveConnId) : "random_shk";

                if (audioDict != null) {
                    log.event("RTSP_AUDIO_SETUP_BODY_KEYS",
                        "keys=" + audioDict.keySet()
                            + " dataPort=" + (audioDataPort != null ? audioDataPort : "none")
                            + " controlPort=" + (audioControlPort != null ? audioControlPort : "none")
                            + " effConnId=" + effectiveConnId
                            + " keySource=" + keySource
                            + InfoDescriptorParser.summarizeStreamSetupBody(audioDict));
                }
                if (audioDataPort != null && audioDataPort > 0) {
                    AudioFrameSource source = st.audioSourceFactory.create(log);
                    if (source != null) {
                        boolean preferUdp = (audioControlPort != null && audioControlPort > 0);
                        boolean started = false;
                        if (!preferUdp) {
                            java.net.Socket audioSock = new java.net.Socket();
                            if (bindAddr != null) {
                                try {
                                    audioSock.bind(new java.net.InetSocketAddress(bindAddr, 0));
                                } catch (Exception bindErr) {
                                    try { audioSock.close(); } catch (Exception ignored) {}
                                    audioSock = new java.net.Socket();
                                }
                            }
                            try {
                                audioSock.setTcpNoDelay(true);
                                audioSock.setSendBufferSize(64 * 1024);
                                audioSock.connect(new java.net.InetSocketAddress(targetHost, audioDataPort.intValue()), 1500);
                                st.activeAudioTcp.set(audioSock);
                                st.activeMainAudioConnId = effectiveConnId;
                                st.audioSource = source;
                                st.audioPumpStop.set(false);
                                st.carPlayWifiAudioActive = true;
                                CarPlayAudioStreamer.startAudioPumpThread(
                                    audioSock, effectiveKey, source, st.audioPumpStop, canceled, log);
                                started = true;
                            } catch (Exception tcpErr) {
                                try { audioSock.close(); } catch (Exception ignored) {}
                                log.event("RTSP_AUDIO_TCP_FALLBACK_UDP",
                                    "port=" + audioDataPort + " class=" + tcpErr.getClass().getSimpleName());
                            }
                        }
                        if (!started) {
                            java.net.DatagramSocket audioUdp = null;
                            try {
                                audioUdp = (bindAddr != null)
                                    ? new java.net.DatagramSocket(new java.net.InetSocketAddress(bindAddr, 0))
                                    : new java.net.DatagramSocket();
                            } catch (Exception bindUdpErr) {
                                if (audioUdp != null) {
                                    try { audioUdp.close(); } catch (Exception ignored) {}
                                }
                                audioUdp = new java.net.DatagramSocket();
                            }
                            try { audioUdp.setSendBufferSize(64 * 1024); } catch (Exception ignored) {}
                            try { audioUdp.setTrafficClass(QOS_DSCP_CS4); } catch (Exception ignored) {}
                            java.net.InetAddress dstAddr = java.net.InetAddress.getByName(targetHost);
                            st.activeAudioUdp.set(audioUdp);
                            st.activeMainAudioConnId = effectiveConnId;
                            if (audioControlUdp != null) {
                                st.activeAudioControlUdp.set(audioControlUdp);
                                controlUdpHandedOff = true;
                            }
                            st.audioSource = source;
                            st.audioPumpStop.set(false);
                            st.carPlayWifiAudioActive = true;
                            int remoteCtrlPort = (audioControlPort != null && audioControlPort > 0)
                                ? audioControlPort.intValue() : 0;
                            CarPlayAudioStreamer.RetransmitCache retransmitCache =
                                new CarPlayAudioStreamer.RetransmitCache();
                            if (audioControlUdp != null && remoteCtrlPort > 0) {
                                startAudioControlRxListener(
                                    audioControlUdp, retransmitCache, st.audioPumpStop, canceled, log);
                            }
                            CarPlayAudioStreamer.startAudioUdpPumpThread(
                                audioUdp, dstAddr, audioDataPort.intValue(), effectiveKey, source,
                                st.audioPumpStop, canceled, log,
                                audioControlUdp, remoteCtrlPort,
                                CarPlayAudioStreamer.DEFAULT_AUDIO_LATENCY_SAMPLES, keySource,
                                retransmitCache);
                        }
                    } else {
                        log.event("RTSP_AUDIO_SETUP_WARN", "reason=audio_source_unavailable dataPort=" + audioDataPort);
                    }
                } else {
                    log.event("RTSP_AUDIO_SETUP_WARN", "reason=no_data_port status=200");
                }
            } else {
                log.event("RTSP_AUDIO_SETUP_WARN", "reason=non_200_or_empty status=" + status + " len=" + rspLen);
            }
        } catch (Exception ex) {
            if (RtspMessage.isConnectionClosed(ex)) {
                st.controlClosed.set(true);
                log.event("RTSP_CONTROL_CHANNEL_CLOSED", "车机已关闭 RTSP 控制连接（Audio Stream SETUP 时读取返回流结束）");
                return cseq;
            }
            log.event("RTSP_AUDIO_SETUP_WARN", "exception=" + ex.getClass().getSimpleName());
        } finally {
            if (!controlUdpHandedOff && audioControlUdp != null) {
                try { audioControlUdp.close(); } catch (Exception ignored) {}
            }
        }
        return cseq;
    }

    /**
     * Attempts experimental secondary cluster-map streaming ({@code altScreen / type=111})
     * when explicitly enabled by the user and supported by the head unit's {@code /info} + {@code enabledFeatures}.
     */
    private static int handleCarMicSetupRequest(
            InputStream in,
            OutputStream out,
            RtspRunState st,
            String targetHost,
            String sessionUuid,
            BooleanSupplier canceled,
            ProbeSession.Log log,
            int cseq) {
        CarPlayMicProtocol.MicStreamSpec spec = st != null ? st.micStreamSpec : null;
        CarMicCaptureHandler handler = carMicCaptureHandler;
        if (st == null || spec == null || handler == null || st.controlClosed.get()
                || !st.pairVerifySucceeded || st.hapSharedKey == null || st.hapSharedKey.length < 32) {
            notifyVoiceAssist(2);
            return cseq;
        }
        java.net.DatagramSocket udpSock = null;
        boolean sockHandedOff = false;
        try {
            java.net.InetAddress bindAddr = RtspRunState.parseNonLoopbackIpv4(st.localIp);
            try {
                udpSock = (bindAddr != null)
                    ? new java.net.DatagramSocket(new java.net.InetSocketAddress(bindAddr, 0))
                    : new java.net.DatagramSocket();
            } catch (Exception bindErr) {
                if (udpSock != null) {
                    try { udpSock.close(); } catch (Exception ignored) {}
                }
                udpSock = new java.net.DatagramSocket();
            }
            int localPort = udpSock.getLocalPort();
            long micConnId = st.advanceVideoStreamConnectionId() + 400L;
            byte[] body = CarPlayMicProtocol.buildMicSetupPlist(spec, micConnId, localPort, 0);
            int setupCSeq = cseq++;
            st.lastCSeq = setupCSeq;
            byte[] setupReq = RtspMessage.setupAirPlay2Stream(
                setupCSeq, targetHost, 0, "1", sessionUuid, null, body, st.userAgent);
            out.write(setupReq);
            out.flush();
            log.event("RTSP_MIC_SETUP_SENT",
                "cseq=" + setupCSeq + " " + spec.summary() + " connId=" + micConnId + " localPort=" + localPort);

            RtspMessage.Response rsp = RtspMessage.readResponse(in);
            int status = rsp != null ? rsp.statusCode : -1;
            int rspLen = (rsp != null && rsp.body != null) ? rsp.body.length : 0;
            log.event("RTSP_MIC_SETUP_RESPONSE",
                "status=" + status + " cseq=" + (rsp != null ? rsp.getCSeq() : -1) + " len=" + rspLen);

            if (rsp != null && status == 200) {
                int peerPort = 0;
                long effConnId = micConnId;
                int streamStatus = 0;
                if (rsp.body != null && rsp.body.length >= 8 && rsp.body[0] == 'b' && rsp.body[1] == 'p') {
                    Map<String, Object> micDict = BinaryPlistReader.parseRootDict(rsp.body);
                    Long dp = micDict != null ? InfoDescriptorParser.extractDataPortFromPlist(micDict) : null;
                    Long cid = micDict != null ? InfoDescriptorParser.extractStreamConnectionIdFromPlist(micDict) : null;
                    if (dp != null && dp > 0L) peerPort = dp.intValue();
                    if (cid != null && cid > 0L) effConnId = cid.longValue();
                    if (micDict != null && micDict.get("streams") instanceof java.util.List) {
                        java.util.List<?> sl = (java.util.List<?>) micDict.get("streams");
                        if (!sl.isEmpty() && sl.get(0) instanceof Map) {
                            Object stObj = ((Map<?, ?>) sl.get(0)).get("status");
                            if (stObj instanceof Number) streamStatus = ((Number) stObj).intValue();
                        }
                    }
                }
                if (streamStatus != 0) {
                    log.event("RTSP_MIC_SETUP_FALLBACK", "reason=stream_status_" + streamStatus);
                    notifyVoiceAssist(2);
                    return cseq;
                }
                byte[] inputKey = CarPlayMicProtocol.deriveInputKey(st.hapSharedKey, effConnId);
                st.activeMicStreamType = spec.streamType;
                st.activeMicConnId = effConnId;
                st.micTeardownPending.set(false);
                st.micCaptureActive.set(true);
                sockHandedOff = handler.startCapture(
                    udpSock,
                    spec,
                    inputKey,
                    targetHost,
                    peerPort,
                    st.micCaptureActive,
                    () -> st.controlClosed.get() || (canceled != null && canceled.getAsBoolean()),
                    () -> {
                        st.micCaptureActive.set(false);
                        st.micTeardownPending.set(true);
                    },
                    log);
                if (!sockHandedOff) {
                    st.micCaptureActive.set(false);
                    st.micTeardownPending.set(true);
                    log.event("RTSP_MIC_SETUP_FALLBACK", "reason=handler_rejected");
                    notifyVoiceAssist(2);
                }
            } else {
                log.event("RTSP_MIC_SETUP_FALLBACK", "reason=http_status_" + status);
                notifyVoiceAssist(2);
            }
        } catch (Exception ex) {
            if (RtspMessage.isConnectionClosed(ex)) {
                st.controlClosed.set(true);
                log.event("RTSP_CONTROL_CHANNEL_CLOSED", "车机已关闭 RTSP 控制连接（麦克风 SETUP 读取返回流结束）");
                return cseq;
            }
            log.event("RTSP_MIC_SETUP_FALLBACK", "exception=" + ex.getClass().getSimpleName());
            notifyVoiceAssist(2);
        } finally {
            if (!sockHandedOff && udpSock != null) {
                try { udpSock.close(); } catch (Exception ignored) {}
            }
        }
        return cseq;
    }

    private static int handleCarMicTeardownRequest(
            InputStream in,
            OutputStream out,
            RtspRunState st,
            String sessionUuid,
            ProbeSession.Log log,
            int cseq) {
        if (st == null || st.controlClosed.get() || st.activeMicConnId <= 0L) {
            return cseq;
        }
        int sType = st.activeMicStreamType > 0
            ? st.activeMicStreamType
            : CarPlayMicProtocol.STREAM_TYPE_SHARED_MAIN_AUDIO;
        long connId = st.activeMicConnId;
        st.activeMicStreamType = 0;
        st.activeMicConnId = 0L;
        st.micCaptureActive.set(false);
        try {
            int tdCSeq = cseq++;
            st.lastCSeq = tdCSeq;
            byte[] tdBody = CarPlayMicProtocol.buildMicTeardownPlist(sType, connId);
            byte[] tdReq = RtspMessage.teardownStream(tdCSeq, st.targetHost, sessionUuid, tdBody, st.userAgent);
            out.write(tdReq);
            out.flush();
            RtspMessage.Response tdRsp = RtspMessage.readResponse(in);
            log.event("RTSP_MIC_TEARDOWN",
                "type=" + sType + " connId=" + connId
                    + " status=" + (tdRsp != null ? tdRsp.statusCode : -1));
        } catch (Exception ex) {
            if (RtspMessage.isConnectionClosed(ex)) {
                st.controlClosed.set(true);
                return cseq;
            }
            log.event("RTSP_MIC_TEARDOWN_WARN", "exception=" + ex.getClass().getSimpleName());
        }
        return cseq;
    }

    private static int teardownMainHighAudioForTelephony(
            InputStream in,
            OutputStream out,
            RtspRunState st,
            String sessionUuid,
            ProbeSession.Log log,
            int cseq) {
        if (st == null) return cseq;
        boolean hadMainAudio = st.carPlayWifiAudioActive
            || st.activeMainAudioConnId > 0L
            || st.activeAudioUdp.get() != null
            || st.activeAudioTcp.get() != null;
        if (!hadMainAudio) {
            return cseq;
        }
        long connId = st.activeMainAudioConnId;
        st.activeMainAudioConnId = 0L;
        st.carPlayWifiAudioActive = false;
        st.resumeMainAudioAfterTelephony = true;
        st.audioPumpStop.set(true);
        java.net.DatagramSocket oldUdp = st.activeAudioUdp.getAndSet(null);
        if (oldUdp != null) {
            try { oldUdp.close(); } catch (Exception ignored) {}
        }
        java.net.DatagramSocket oldCtrlUdp = st.activeAudioControlUdp.getAndSet(null);
        if (oldCtrlUdp != null) {
            try { oldCtrlUdp.close(); } catch (Exception ignored) {}
        }
        java.net.Socket oldTcp = st.activeAudioTcp.getAndSet(null);
        if (oldTcp != null) {
            try { oldTcp.close(); } catch (Exception ignored) {}
        }
        AudioFrameSource oldSrc = st.audioSource;
        st.audioSource = null;
        TelephonyMediaResumeHandler resumeHandler = telephonyMediaResumeHandler;
        st.resumeMediaPlaybackAfterTelephony = (resumeHandler != null && resumeHandler.wasMediaPlayingRecently());
        if (oldSrc != null) {
            try { oldSrc.releaseForTelephonyHandoff(); } catch (Exception ignored) {}
        }
        if (st.controlClosed.get()) {
            return cseq;
        }
        try {
            int tdCSeq = cseq++;
            st.lastCSeq = tdCSeq;
            byte[] tdBody = AirplayPlistBuilders.buildMainAudioTeardownPlist(connId);
            byte[] tdReq = RtspMessage.teardownStream(tdCSeq, st.targetHost, sessionUuid, tdBody, st.userAgent);
            out.write(tdReq);
            out.flush();
            RtspMessage.Response tdRsp = RtspMessage.readResponse(in);
            log.event("RTSP_AUDIO_PAUSED_FOR_TELEPHONY",
                "type=102 connId=" + connId + " status=" + (tdRsp != null ? tdRsp.statusCode : -1));
        } catch (Exception ex) {
            if (RtspMessage.isConnectionClosed(ex)) {
                st.controlClosed.set(true);
                return cseq;
            }
            log.event("RTSP_AUDIO_PAUSED_FOR_TELEPHONY_WARN",
                "connId=" + connId + " exception=" + ex.getClass().getSimpleName());
        }
        return cseq;
    }

    private static int sendModesChangedForTurnByTurn(
            InputStream in,
            OutputStream out,
            RtspRunState st,
            String sessionUuid,
            boolean turnByTurnActive,
            ProbeSession.Log log,
            int cseq) {
        if (st == null || st.controlClosed.get() || !st.grantStreamSetupDone.get() || st.telephonyActive.get()) {
            return cseq;
        }
        try {
            int cmdCSeq = cseq++;
            st.lastCSeq = cmdCSeq;
            boolean takeScreen = st.videoPortConfirmed.get() && !st.screenBorrowed.get();
            boolean takeAudio = st.carPlayWifiAudioActive;
            // Always send FULL modesChanged including resources so BMW MGU libNmeCarPlay.so does
            // not zero omitted screen/audio ownership fields.
            byte[] body = RtspMessage.buildModesChangedPlist(takeScreen, takeAudio, false, turnByTurnActive);
            byte[] req = RtspMessage.postCommand(cmdCSeq, sessionUuid, body, st.userAgent);
            out.write(req);
            out.flush();
            RtspMessage.Response rsp = RtspMessage.readResponse(in);
            int status = rsp != null ? rsp.statusCode : -1;
            if (status == 200) {
                st.lastSentTurnByTurnMode = turnByTurnActive;
            }
            log.event("RTSP_TURN_BY_TURN_MODES_CHANGED",
                "turnByTurn=" + turnByTurnActive
                    + " takeScreen=" + takeScreen
                    + " takeAudio=" + takeAudio
                    + " cseq=" + cmdCSeq
                    + " status=" + status);
        } catch (Exception ex) {
            if (RtspMessage.isConnectionClosed(ex)) {
                st.controlClosed.set(true);
                return cseq;
            }
            log.event("RTSP_TURN_BY_TURN_MODES_CHANGED_WARN",
                "turnByTurn=" + turnByTurnActive + " exception=" + ex.getClass().getSimpleName());
        }
        return cseq;
    }

    private static int sendModesChangedForTelephony(
            InputStream in,
            OutputStream out,
            RtspRunState st,
            String sessionUuid,
            boolean phoneCallActive,
            ProbeSession.Log log,
            int cseq) {
        if (st == null || st.controlClosed.get()) return cseq;
        try {
            int cmdCSeq = cseq++;
            st.lastCSeq = cmdCSeq;
            boolean turnByTurnNow = st.turnByTurnActive.get();
            byte[] body = RtspMessage.buildModesChangedPlist(true, true, phoneCallActive, turnByTurnNow);
            byte[] req = RtspMessage.postCommand(cmdCSeq, sessionUuid, body, st.userAgent);
            out.write(req);
            out.flush();
            RtspMessage.Response rsp = RtspMessage.readResponse(in);
            if (rsp != null && rsp.statusCode == 200) {
                st.lastSentTurnByTurnMode = turnByTurnNow;
            }
            log.event("RTSP_TELEPHONY_MODES_CHANGED",
                "phoneCall=" + (phoneCallActive ? "controller" : "idle")
                    + " cseq=" + cmdCSeq
                    + " status=" + (rsp != null ? rsp.statusCode : -1));
        } catch (Exception ex) {
            if (RtspMessage.isConnectionClosed(ex)) {
                st.controlClosed.set(true);
                return cseq;
            }
            log.event("RTSP_TELEPHONY_MODES_CHANGED_WARN",
                "phoneCall=" + phoneCallActive + " exception=" + ex.getClass().getSimpleName());
        }
        return cseq;
    }

    private static int restoreMainHighAudioAfterTelephony(
            InputStream in,
            OutputStream out,
            RtspRunState st,
            String targetHost,
            String sessionUuid,
            BooleanSupplier canceled,
            ProbeSession.Log log,
            int cseq) {
        if (st == null || st.controlClosed.get() || !st.resumeMainAudioAfterTelephony) {
            return cseq;
        }
        st.resumeMainAudioAfterTelephony = false;
        st.audioSetupAttempted.set(false);
        log.event("RTSP_AUDIO_RESTORE_AFTER_TELEPHONY",
            "reestablishing type=102 MainHighAudio videoConfirmed=" + st.videoPortConfirmed.get());
        cseq = attemptSetupMainHighAudio(in, out, st, targetHost, sessionUuid, canceled, log, cseq, true);
        if (st.carPlayWifiAudioActive && st.resumeMediaPlaybackAfterTelephony) {
            st.resumeMediaPlaybackAfterTelephony = false;
            TelephonyMediaResumeHandler resumeHandler = telephonyMediaResumeHandler;
            if (resumeHandler != null) {
                resumeHandler.scheduleResumeAfterTelephony(log);
            }
        }
        return cseq;
    }

    private static int handleTelephonySetupRequest(
            InputStream in,
            OutputStream out,
            RtspRunState st,
            String targetHost,
            String sessionUuid,
            BooleanSupplier canceled,
            ProbeSession.Log log,
            int cseq) {
        CarPlayTelephonyProtocol.TelephonyStreamSpec spec = st != null ? st.telephonyStreamSpec : null;
        CarTelephonyHandler handler = carTelephonyHandler;
        if (st == null || spec == null || handler == null || st.controlClosed.get()
                || !st.pairVerifySucceeded || st.hapSharedKey == null || st.hapSharedKey.length < 32) {
            return cseq;
        }
        // If a prior type=100 stream (e.g. VoIP preempted by PSTN) is still active, tear it down
        // first so the head unit does not retain a stale telephony stream.
        if (st.activeTelephonyConnId > 0L) {
            long prevConnId = st.activeTelephonyConnId;
            st.activeTelephonyConnId = 0L;
            st.telephonyActive.set(false);
            try {
                int tdCSeq = cseq++;
                st.lastCSeq = tdCSeq;
                byte[] tdBody = CarPlayTelephonyProtocol.buildTelephonyTeardownPlist(prevConnId);
                byte[] tdReq = RtspMessage.teardownStream(tdCSeq, st.targetHost, sessionUuid, tdBody, st.userAgent);
                out.write(tdReq);
                out.flush();
                RtspMessage.Response tdRsp = RtspMessage.readResponse(in);
                log.event("RTSP_TELEPHONY_PREEMPT_TEARDOWN",
                    "type=100 prevConnId=" + prevConnId + " status=" + (tdRsp != null ? tdRsp.statusCode : -1));
            } catch (Exception ex) {
                if (RtspMessage.isConnectionClosed(ex)) {
                    st.controlClosed.set(true);
                    return cseq;
                }
                log.event("RTSP_TELEPHONY_PREEMPT_TEARDOWN_WARN", "exception=" + ex.getClass().getSimpleName());
            }
            if (st.controlClosed.get()) {
                return cseq;
            }
        }
        // BMW MGU shares UDP dataPort 6000 across MainHighAudio (type=102) and telephony (type=100).
        // Pause & tear down type=102 first to prevent dual-key packet collisions on port 6000,
        // and declare phoneCall=Controller via modesChanged before SETUP type=100.
        cseq = teardownMainHighAudioForTelephony(in, out, st, sessionUuid, log, cseq);
        if (st.controlClosed.get()) {
            return cseq;
        }
        cseq = sendModesChangedForTelephony(in, out, st, sessionUuid, true, log, cseq);
        if (st.controlClosed.get()) {
            return cseq;
        }

        java.net.DatagramSocket udpSock = null;
        java.net.DatagramSocket controlUdpSock = null;
        boolean sockHandedOff = false;
        boolean controlSockHandedOff = false;
        boolean needRestoreMainAudio = false;
        long setupConfirmedConnId = 0L;
        try {
            java.net.InetAddress bindAddr = RtspRunState.parseNonLoopbackIpv4(st.localIp);
            try {
                udpSock = (bindAddr != null)
                    ? new java.net.DatagramSocket(new java.net.InetSocketAddress(bindAddr, 0))
                    : new java.net.DatagramSocket();
            } catch (Exception bindErr) {
                if (udpSock != null) {
                    try { udpSock.close(); } catch (Exception ignored) {}
                }
                udpSock = new java.net.DatagramSocket();
            }
            try { udpSock.setTrafficClass(QOS_DSCP_EF); } catch (Exception ignored) {}
            try {
                controlUdpSock = (bindAddr != null)
                    ? new java.net.DatagramSocket(new java.net.InetSocketAddress(bindAddr, 0))
                    : new java.net.DatagramSocket();
            } catch (Exception bindCtrlErr) {
                if (controlUdpSock != null) {
                    try { controlUdpSock.close(); } catch (Exception ignored) {}
                }
                try {
                    controlUdpSock = new java.net.DatagramSocket();
                } catch (Exception ignoredFallback) {
                    controlUdpSock = null;
                }
            }
            if (controlUdpSock != null) {
                try { controlUdpSock.setTrafficClass(QOS_DSCP_EF); } catch (Exception ignored) {}
            }
            int localPort = udpSock.getLocalPort();
            int localControlPort = controlUdpSock != null ? controlUdpSock.getLocalPort() : 0;
            long telConnId = st.advanceVideoStreamConnectionId() + CarPlayTelephonyProtocol.DEFAULT_CONN_ID_OFFSET;
            byte[] body = CarPlayTelephonyProtocol.buildTelephonySetupPlist(spec, telConnId, localPort, localControlPort);
            int setupCSeq = cseq++;
            st.lastCSeq = setupCSeq;
            byte[] setupReq = RtspMessage.setupAirPlay2Stream(
                setupCSeq, targetHost, 0, "1", sessionUuid, null, body, st.userAgent);
            out.write(setupReq);
            out.flush();
            log.event("RTSP_TELEPHONY_SETUP_SENT",
                "cseq=" + setupCSeq + " " + spec.summary() + " connId=" + telConnId
                    + " localPort=" + localPort + " localControlPort=" + localControlPort);

            RtspMessage.Response rsp = RtspMessage.readResponse(in);
            int status = rsp != null ? rsp.statusCode : -1;
            int rspLen = (rsp != null && rsp.body != null) ? rsp.body.length : 0;
            log.event("RTSP_TELEPHONY_SETUP_RESPONSE",
                "status=" + status + " cseq=" + (rsp != null ? rsp.getCSeq() : -1) + " len=" + rspLen);

            if (status != 200 && localControlPort > 0 && !st.controlClosed.get()) {
                byte[] noCtrlBody = CarPlayTelephonyProtocol.buildTelephonySetupPlist(spec, telConnId, localPort, 0);
                int retryCSeq = cseq++;
                st.lastCSeq = retryCSeq;
                byte[] retryReq = RtspMessage.setupAirPlay2Stream(
                    retryCSeq, targetHost, 0, "1", sessionUuid, null, noCtrlBody, st.userAgent);
                out.write(retryReq);
                out.flush();
                log.event("RTSP_TELEPHONY_SETUP_SENT",
                    "cseq=" + retryCSeq + " " + spec.summary() + " connId=" + telConnId
                        + " localPort=" + localPort + " localControlPort=0 retry=no_ctrl_port");
                rsp = RtspMessage.readResponse(in);
                status = rsp != null ? rsp.statusCode : -1;
                rspLen = (rsp != null && rsp.body != null) ? rsp.body.length : 0;
                log.event("RTSP_TELEPHONY_SETUP_RESPONSE",
                    "status=" + status + " cseq=" + (rsp != null ? rsp.getCSeq() : -1) + " len=" + rspLen);
            }

            if (rsp != null && status == 200) {
                int peerPort = 0;
                int peerControlPort = 0;
                long effConnId = telConnId;
                int streamStatus = 0;
                if (rsp.body != null && rsp.body.length >= 8 && rsp.body[0] == 'b' && rsp.body[1] == 'p') {
                    Map<String, Object> telDict = BinaryPlistReader.parseRootDict(rsp.body);
                    Long dp = telDict != null ? InfoDescriptorParser.extractDataPortFromPlist(telDict) : null;
                    Long cp = telDict != null ? InfoDescriptorParser.extractControlPortFromPlist(telDict) : null;
                    Long cid = telDict != null ? InfoDescriptorParser.extractStreamConnectionIdFromPlist(telDict) : null;
                    if (dp != null && dp > 0L) peerPort = dp.intValue();
                    if (cp != null && cp > 0L) peerControlPort = cp.intValue();
                    if (cid != null && cid > 0L) effConnId = cid.longValue();
                    if (telDict != null && telDict.get("streams") instanceof java.util.List) {
                        java.util.List<?> sl = (java.util.List<?>) telDict.get("streams");
                        if (!sl.isEmpty() && sl.get(0) instanceof Map) {
                            Object stObj = ((Map<?, ?>) sl.get(0)).get("status");
                            if (stObj instanceof Number) streamStatus = ((Number) stObj).intValue();
                        }
                    }
                    if (telDict != null) {
                        log.event("RTSP_TELEPHONY_SETUP_BODY_KEYS",
                            "keys=" + telDict.keySet()
                                + " dataPort=" + peerPort
                                + " controlPort=" + peerControlPort
                                + " effConnId=" + effConnId
                                + " streamStatus=" + streamStatus
                                + InfoDescriptorParser.summarizeStreamSetupBody(telDict));
                    }
                }
                if (streamStatus != 0 || peerPort <= 0) {
                    log.event("RTSP_TELEPHONY_SETUP_FALLBACK",
                        "reason=stream_status_" + streamStatus + "_port_" + peerPort + " fallback=hfp");
                    needRestoreMainAudio = true;
                    return cseq;
                }
                setupConfirmedConnId = effConnId;
                byte[] outKey = CarPlayTelephonyProtocol.deriveDownlinkOutputKey(st.hapSharedKey, effConnId);
                byte[] inKey = CarPlayTelephonyProtocol.deriveUplinkInputKey(st.hapSharedKey, effConnId);
                st.activeTelephonyConnId = effConnId;
                st.telephonyTeardownPending.set(false);
                st.telephonyActive.set(true);
                sockHandedOff = handler.startBridge(
                    udpSock,
                    controlUdpSock,
                    spec,
                    outKey,
                    inKey,
                    targetHost,
                    peerPort,
                    peerControlPort,
                    st.telephonyActive,
                    () -> st.controlClosed.get() || (canceled != null && canceled.getAsBoolean()),
                    () -> {
                        st.telephonyActive.set(false);
                        st.telephonyTeardownPending.set(true);
                    },
                    log);
                if (sockHandedOff) {
                    controlSockHandedOff = (controlUdpSock != null);
                } else {
                    st.telephonyActive.set(false);
                    st.telephonyTeardownPending.set(true);
                    log.event("RTSP_TELEPHONY_SETUP_FALLBACK", "reason=handler_rejected fallback=hfp");
                }
            } else {
                log.event("RTSP_TELEPHONY_SETUP_FALLBACK", "reason=http_status_" + status + " fallback=hfp");
                needRestoreMainAudio = true;
            }
        } catch (Exception ex) {
            if (RtspMessage.isConnectionClosed(ex)) {
                st.controlClosed.set(true);
                log.event("RTSP_CONTROL_CHANNEL_CLOSED", "车机已关闭 RTSP 控制连接（通话音频 SETUP 读取返回流结束）");
                return cseq;
            }
            log.event("RTSP_TELEPHONY_SETUP_FALLBACK", "exception=" + ex.getClass().getSimpleName() + " fallback=hfp");
            needRestoreMainAudio = true;
        } finally {
            if (!sockHandedOff && udpSock != null) {
                try { udpSock.close(); } catch (Exception ignored) {}
            }
            if (!controlSockHandedOff && controlUdpSock != null) {
                try { controlUdpSock.close(); } catch (Exception ignored) {}
            }
            if (needRestoreMainAudio && !st.controlClosed.get()) {
                if (setupConfirmedConnId > 0L) {
                    st.activeTelephonyConnId = setupConfirmedConnId;
                    cseq = handleTelephonyTeardownRequest(in, out, st, targetHost, sessionUuid, canceled, log, cseq);
                } else {
                    cseq = sendModesChangedForTelephony(in, out, st, sessionUuid, false, log, cseq);
                    cseq = restoreMainHighAudioAfterTelephony(in, out, st, targetHost, sessionUuid, canceled, log, cseq);
                }
            }
        }
        return cseq;
    }

    private static int handleTelephonyTeardownRequest(
            InputStream in,
            OutputStream out,
            RtspRunState st,
            String targetHost,
            String sessionUuid,
            BooleanSupplier canceled,
            ProbeSession.Log log,
            int cseq) {
        if (st == null || st.controlClosed.get()) {
            return cseq;
        }
        long connId = st.activeTelephonyConnId;
        st.activeTelephonyConnId = 0L;
        st.telephonyActive.set(false);
        if (connId <= 0L && !st.resumeMainAudioAfterTelephony) {
            return cseq;
        }
        if (connId > 0L) {
            try {
                int tdCSeq = cseq++;
                st.lastCSeq = tdCSeq;
                byte[] tdBody = CarPlayTelephonyProtocol.buildTelephonyTeardownPlist(connId);
                byte[] tdReq = RtspMessage.teardownStream(tdCSeq, st.targetHost, sessionUuid, tdBody, st.userAgent);
                out.write(tdReq);
                out.flush();
                RtspMessage.Response tdRsp = RtspMessage.readResponse(in);
                log.event("RTSP_TELEPHONY_TEARDOWN",
                    "type=100 connId=" + connId + " status=" + (tdRsp != null ? tdRsp.statusCode : -1));
            } catch (Exception ex) {
                if (RtspMessage.isConnectionClosed(ex)) {
                    st.controlClosed.set(true);
                    return cseq;
                }
                log.event("RTSP_TELEPHONY_TEARDOWN_WARN", "exception=" + ex.getClass().getSimpleName());
            }
        }
        cseq = sendModesChangedForTelephony(in, out, st, sessionUuid, false, log, cseq);
        if (!st.controlClosed.get()) {
            cseq = restoreMainHighAudioAfterTelephony(in, out, st, targetHost, sessionUuid, canceled, log, cseq);
        }
        return cseq;
    }

    static void notifyClusterShowUi(RtspRunState st) {
        if (st == null) return;
        ClusterSafeAreaListener listener = clusterSafeAreaListener;
        if (listener == null) return;
        ClusterMapLayout.ShowUiOptions opts = st.altShowUiOptions != null
            ? st.altShowUiOptions : ClusterMapLayout.ShowUiOptions.DEFAULT;
        try {
            listener.onClusterConfig(
                st.altSafeAreaX, st.altSafeAreaY,
                st.altSafeAreaWidth, st.altSafeAreaHeight,
                opts.showEta);
        } catch (Throwable ignored) {}
    }

    private static int sendRestoreMapsUiContextIfNeeded(
            InputStream in,
            OutputStream out,
            RtspRunState st,
            String sessionUuid,
            ProbeSession.Log log,
            int cseq,
            String reason) {
        long curMainConnId = st != null ? st.videoStreamConnectionId : -1L;
        if (st == null || st.controlClosed.get()
                || !shouldRestoreMapsUiContext(
                    st.uiContextFeatureNegotiated, st.lastSentUiContextUrl,
                    st.lastSentUiContextMainConnId, curMainConnId)) {
            return cseq;
        }
        try {
            int uiCSeq = cseq++;
            st.lastCSeq = uiCSeq;
            byte[] uiPlist = AirplayPlistBuilders.buildChangeUIContextPlist("maps:");
            byte[] uiCmd = RtspMessage.postCommand(uiCSeq, sessionUuid, uiPlist, st.userAgent);
            out.write(uiCmd);
            out.flush();
            log.event("RTSP_CHANGE_UI_CONTEXT_SENT", "cseq=" + uiCSeq
                + " (恢复 maps 上下文 reason=" + reason + " mainConnId=" + curMainConnId + "，URL，长度=5) len=" + uiCmd.length);
            RtspMessage.Response uiRsp = RtspMessage.readResponse(in);
            st.lastSentUiContextUrl = "maps:";
            st.lastSentUiContextMainConnId = curMainConnId;
            if (uiRsp != null) {
                log.event("RTSP_CHANGE_UI_CONTEXT_RESPONSE",
                    "status=" + uiRsp.statusCode + " " + uiRsp.statusMessage + " cseq=" + uiRsp.getCSeq());
            }
        } catch (Exception ex) {
            if (RtspMessage.isConnectionClosed(ex)) {
                st.controlClosed.set(true);
                log.event("RTSP_CONTROL_CHANNEL_CLOSED", "车机已关闭 RTSP 控制连接（恢复 maps changeUIContext 时读取返回流结束）");
            } else {
                log.event("RTSP_CHANGE_UI_CONTEXT_WARN", "exception=" + ex.getClass().getSimpleName());
            }
        }
        return cseq;
    }

    private static int handleAltScreenTeardownRequest(
            InputStream in,
            OutputStream out,
            RtspRunState st,
            String targetHost,
            String sessionUuid,
            ProbeSession.Log log,
            int cseq) {
        if (st == null || st.controlClosed.get()) {
            return cseq;
        }
        st.altScreenPaused.set(false);
        st.altScreenStopRequested.set(true);
        st.altScreenActive.set(false);
        st.activeAltVideoCipher.set(null);
        final java.net.Socket oldSock = st.activeAltVideoTcp.getAndSet(null);
        final VideoFrameSource oldSrc = st.altVideoSource;
        st.altVideoSource = null;
        java.util.concurrent.CountDownLatch exitLatch = st.activeAltPumpExitLatch.getAndSet(null);
        if (exitLatch != null) {
            try {
                exitLatch.await(250L, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
        if (!st.altScreenReopenRequested.get()) {
            st.altScreenShowUiReceived.set(false);
        }
        // Keep altScreenSetupAttempted=true so cluster stays quiet after stopUI until
        // BMW sends a fresh showUI (which sets altScreenReopenRequested=true).
        st.altScreenSetupAttempted.set(true);
        try {
            int tdCSeq = cseq++;
            st.lastCSeq = tdCSeq;
            byte[] tdBody = RtspMessage.buildAltScreenTeardownBinaryPlist(st.altDisplayUuid, 0L);
            byte[] tdReq = RtspMessage.teardownStream(tdCSeq, targetHost, sessionUuid, tdBody, st.userAgent);
            out.write(tdReq);
            out.flush();
            log.event("RTSP_ALT_SCREEN_TEARDOWN_SENT",
                "cseq=" + tdCSeq + " type=111 uuid=" + st.altDisplayUuid);
            RtspMessage.Response tdRsp = RtspMessage.readResponse(in);
            int tdBodyLen = (tdRsp != null && tdRsp.body != null) ? tdRsp.body.length : 0;
            String tdKeys = "none";
            if (tdRsp != null && tdRsp.body != null && tdRsp.body.length >= 8
                    && tdRsp.body[0] == 'b' && tdRsp.body[1] == 'p') {
                Map<String, Object> tdDict = BinaryPlistReader.parseRootDict(tdRsp.body);
                if (tdDict != null && !tdDict.isEmpty()) {
                    tdKeys = tdDict.keySet().toString();
                }
            }
            log.event("RTSP_ALT_SCREEN_TEARDOWN_RESPONSE",
                "status=" + (tdRsp != null ? tdRsp.statusCode + " " + tdRsp.statusMessage : "null")
                    + " cseq=" + (tdRsp != null ? tdRsp.getCSeq() : -1)
                    + " bodyLen=" + tdBodyLen
                    + " keys=" + tdKeys);
        } catch (Exception ex) {
            if (RtspMessage.isConnectionClosed(ex)) {
                st.controlClosed.set(true);
                log.event("RTSP_CONTROL_CHANNEL_CLOSED", "车机已关闭 RTSP 控制连接（副屏 TEARDOWN 读取返回流结束）");
            } else {
                log.event("RTSP_ALT_SCREEN_TEARDOWN_WARN", "exception=" + ex.getClass().getSimpleName());
            }
        } finally {
            // Close the alt-screen TCP socket and encoder only AFTER TEARDOWN completes so
            // BMW MGU does not treat an early TCP FIN/EOF as a protocol drop before TEARDOWN ACK.
            if (oldSock != null) {
                try { oldSock.close(); } catch (Exception ignored) {}
            }
            if (oldSrc != null) {
                try { oldSrc.release(); } catch (Exception ignored) {}
            }
            log.event("RTSP_ALT_SCREEN_SOCKET_CLOSED_POST_TEARDOWN",
                "closedSock=" + (oldSock != null) + " closedSrc=" + (oldSrc != null));
        }
        return cseq;
    }

    /**
     * Returns true when cluster altScreen (type=111) setup or reopen may run: either when the
     * primary CarPlay video stream is active, or when the head unit explicitly requests the
     * instrument cluster map via {@code showUI} / reopen while the center screen is taken/borrowed.
     */
    public static boolean shouldAttemptAltScreenSetup(
            boolean videoPortConfirmed, boolean showUiReceived, boolean reopenRequested) {
        return videoPortConfirmed || showUiReceived || reopenRequested;
    }

    /**
     * Returns true when an inbound cluster {@code forceKeyFrame} request should trigger an immediate
     * SPS/PPS + IDR refresh. Always bypasses the 150ms burst throttle for the first post-{@code showUI}
     * IDR so a pre-{@code showUI} warmup IDR never causes BMW's post-{@code showUI} keyframe request
     * to be dropped.
     */
    public static boolean shouldAllowAltScreenKeyFrame(
            boolean idrSentAfterShowUi, boolean showUiReceived, long elapsedSinceLastIdrMs) {
        if (!idrSentAfterShowUi && showUiReceived) {
            return true;
        }
        return elapsedSinceLastIdrMs >= 150L;
    }

    private static int attemptSetupAltScreenClusterMap(
            InputStream in,
            OutputStream out,
            RtspRunState st,
            String targetHost,
            String sessionUuid,
            final java.util.concurrent.atomic.AtomicBoolean pumpStop,
            final BooleanSupplier canceled,
            final ProbeSession.Log log,
            int cseq) {
        if (st == null || st.controlClosed.get()
                || !shouldAttemptAltScreenSetup(
                    st.videoPortConfirmed.get(),
                    st.altScreenShowUiReceived.get(),
                    st.altScreenReopenRequested.get())
                || !RtspRunState.clusterMapAltScreenEnabled || !st.altScreenFeatureNegotiated
                || st.altDisplayUuid == null || st.altDisplayUuid.trim().isEmpty()) {
            return cseq;
        }
        boolean isReopen = st.altScreenReopenRequested.compareAndSet(true, false) && !st.altScreenActive.get();
        if (isReopen) {
            st.altScreenSetupAttempted.set(false);
        }
        if (!st.altScreenSetupAttempted.compareAndSet(false, true)) {
            return cseq;
        }
        VideoFrameSource preWarmedSrc = null;
        try {
            if (isReopen && shouldAutoReopenPeerClosedAltScreen(
                    st.primaryIsMapApp.get(),
                    st.turnByTurnActive.get(),
                    st.altScreenShowUiReceived.get())) {
                cseq = sendRestoreMapsUiContextIfNeeded(
                    in, out, st, sessionUuid, log, cseq, "alt_screen_reopen");
                if (st.controlClosed.get() || (canceled != null && canceled.getAsBoolean())) {
                    return cseq;
                }
            }
            boolean skipSuggestOnReopen = shouldSkipSuggestUiOnReopen(
                isReopen,
                st.altScreenSuggestUiSent.get(),
                st.altScreenShowUiReceived.get(),
                st.altDisplayUuid);
            if (skipSuggestOnReopen) {
                log.event("RTSP_SUGGEST_UI_SKIPPED", "reason=reopen_after_show_ui");
            } else {
                int suiCSeq = cseq++;
                st.lastCSeq = suiCSeq;
                java.util.List<String> suggestUrls = InfoDescriptorParser.BMW_IC_UUID.equalsIgnoreCase(st.altDisplayUuid)
                    ? java.util.Arrays.asList("maps:/car/instrumentcluster", "maps:/car/instrumentcluster/map")
                    : java.util.Collections.singletonList("maps:/car/instrumentcluster/map");
                byte[] suiBody = RtspMessage.buildSuggestUiUrlsCommandBinaryPlist(suggestUrls);
                byte[] suiReq = RtspMessage.postCommand(suiCSeq, sessionUuid, suiBody, st.userAgent);
                out.write(suiReq);
                out.flush();
                log.event("RTSP_SUGGEST_UI_SENT", "cseq=" + suiCSeq + " urls=" + suggestUrls);
                RtspMessage.Response suiRsp = RtspMessage.readResponse(in);
                int suiStatus = suiRsp != null ? suiRsp.statusCode : -1;
                if (suiStatus == 200) {
                    st.altScreenSuggestUiSent.set(true);
                }
                log.event("RTSP_SUGGEST_UI_RESPONSE",
                    "status=" + suiStatus
                        + " cseq=" + (suiRsp != null ? suiRsp.getCSeq() : -1));
            }

            if (st.controlClosed.get() || (canceled != null && canceled.getAsBoolean())) {
                return cseq;
            }

            int preAltW = st.altDisplayWidth > 0 ? st.altDisplayWidth : 800;
            int preAltH = st.altDisplayHeight > 0 ? st.altDisplayHeight : 480;
            ClusterSafeAreaListener preCsListener = clusterSafeAreaListener;
            if (preCsListener != null) {
                ClusterMapLayout.ShowUiOptions opts = st.altShowUiOptions != null
                    ? st.altShowUiOptions : ClusterMapLayout.ShowUiOptions.DEFAULT;
                try {
                    preCsListener.onClusterConfig(
                        st.altSafeAreaX, st.altSafeAreaY,
                        st.altSafeAreaWidth, st.altSafeAreaHeight,
                        opts.showEta);
                } catch (Throwable ignored) {}
            }
            // Match HyperCar cluster_screen.rs: warm up the cluster encoder and sample its first
            // real IDR BEFORE issuing SETUP type=111 so TCP connects and writes avcC + IDR
            // immediately after BMW's 200 OK without waiting for encoder startup.
            long warmStartMs = System.currentTimeMillis();
            if (st.altVideoSourceFactory != null) {
                try {
                    VideoFrameSource candidate = st.altVideoSourceFactory.create(preAltW, preAltH, false);
                    if (candidate != null && !"mediacodec:none".equals(candidate.describe())) {
                        preWarmedSrc = candidate;
                        try {
                            // codecConfig() waits for SPS/PPS output format and leaves the first
                            // IDR buffered in pendingFirstAccessUnit without consuming it.
                            byte[] warmAvcc = candidate.codecConfig();
                            log.event("RTSP_ALT_SCREEN_PREWARM",
                                "reopen=" + isReopen
                                    + " avccLen=" + (warmAvcc != null ? warmAvcc.length : 0)
                                    + " elapsedMs=" + (System.currentTimeMillis() - warmStartMs));
                        } catch (Throwable ignored) {}
                    } else if (candidate != null) {
                        candidate.release();
                    }
                } catch (Throwable ignored) {}
            }

            long altConnId = st.advanceVideoStreamConnectionId() + 200L;
            st.altVideoStreamConnectionId = altConnId;
            byte[] body = RtspMessage.buildCarPlayAltScreenStreamBinaryPlist(altConnId, st.altDisplayUuid);
            int setupCSeq = cseq++;
            st.lastCSeq = setupCSeq;
            byte[] setupReq = RtspMessage.setupAirPlay2Stream(
                setupCSeq, targetHost, 0, "1", sessionUuid, null, body, st.userAgent);
            out.write(setupReq);
            out.flush();
            log.event("RTSP_ALT_SCREEN_SETUP_SENT",
                "cseq=" + setupCSeq + " type=111 connId=" + altConnId
                    + " uuid=" + st.altDisplayUuid + " len=" + body.length + " reopen=" + isReopen);
            RtspMessage.Response rsp = RtspMessage.readResponse(in);
            int status = rsp != null ? rsp.statusCode : -1;
            int rspLen = (rsp != null && rsp.body != null) ? rsp.body.length : 0;
            log.event("RTSP_ALT_SCREEN_SETUP_RESPONSE",
                "status=" + status + " cseq=" + (rsp != null ? rsp.getCSeq() : -1) + " len=" + rspLen);

            // If BMW still held a prior type=111 allocation (e.g. rapid Media->Map switch), send a
            // stream-scoped TEARDOWN type=111 and retry SETUP once immediately to avoid black screen.
            if (status == 400 && !st.controlClosed.get() && (canceled == null || !canceled.getAsBoolean())) {
                int tdCSeq = cseq++;
                st.lastCSeq = tdCSeq;
                byte[] tdBody = RtspMessage.buildAltScreenTeardownBinaryPlist(st.altDisplayUuid, 0L);
                byte[] tdReq = RtspMessage.teardownStream(tdCSeq, targetHost, sessionUuid, tdBody, st.userAgent);
                out.write(tdReq);
                out.flush();
                log.event("RTSP_ALT_SCREEN_TEARDOWN_SENT",
                    "cseq=" + tdCSeq + " type=111 uuid=" + st.altDisplayUuid + " reason=setup_400_recovery");
                RtspMessage.Response tdRsp = RtspMessage.readResponse(in);
                log.event("RTSP_ALT_SCREEN_TEARDOWN_RESPONSE",
                    "status=" + (tdRsp != null ? tdRsp.statusCode + " " + tdRsp.statusMessage : "null")
                        + " cseq=" + (tdRsp != null ? tdRsp.getCSeq() : -1));
                if (!st.controlClosed.get() && (canceled == null || !canceled.getAsBoolean())) {
                    altConnId = st.advanceVideoStreamConnectionId() + 200L;
                    st.altVideoStreamConnectionId = altConnId;
                    body = RtspMessage.buildCarPlayAltScreenStreamBinaryPlist(altConnId, st.altDisplayUuid);
                    setupCSeq = cseq++;
                    st.lastCSeq = setupCSeq;
                    setupReq = RtspMessage.setupAirPlay2Stream(
                        setupCSeq, targetHost, 0, "1", sessionUuid, null, body, st.userAgent);
                    out.write(setupReq);
                    out.flush();
                    log.event("RTSP_ALT_SCREEN_SETUP_SENT",
                        "cseq=" + setupCSeq + " type=111 connId=" + altConnId
                            + " uuid=" + st.altDisplayUuid + " len=" + body.length + " retry=1");
                    rsp = RtspMessage.readResponse(in);
                    status = rsp != null ? rsp.statusCode : -1;
                    rspLen = (rsp != null && rsp.body != null) ? rsp.body.length : 0;
                    log.event("RTSP_ALT_SCREEN_SETUP_RESPONSE",
                        "status=" + status + " cseq=" + (rsp != null ? rsp.getCSeq() : -1)
                            + " len=" + rspLen + " retry=1");
                }
            }

            if (rsp != null && status == 200 && rsp.body != null && rsp.body.length >= 8
                    && rsp.body[0] == 'b' && rsp.body[1] == 'p') {
                Map<String, Object> altDict = BinaryPlistReader.parseRootDict(rsp.body);
                Long altPort = altDict != null ? InfoDescriptorParser.extractDataPortFromPlist(altDict) : null;
                Long respConnId = altDict != null ? InfoDescriptorParser.extractStreamConnectionIdFromPlist(altDict) : null;
                long effConnId = (respConnId != null && respConnId > 0L) ? respConnId.longValue() : altConnId;
                if (altPort != null && altPort > 0) {
                    int port = altPort.intValue();
                    int altW = st.altDisplayWidth > 0 ? st.altDisplayWidth : 800;
                    int altH = st.altDisplayHeight > 0 ? st.altDisplayHeight : 480;
                    int altFps = Math.max(15, Math.min(30, st.altDisplayFps > 0 ? st.altDisplayFps : 30));

                    VideoFrameSource altSrc = preWarmedSrc;
                    preWarmedSrc = null;

                    java.net.Socket altSock = null;
                    VideoStreamCipher altCipher = null;
                    try {
                        altSock = new java.net.Socket();
                        java.net.InetAddress bindAddr = RtspRunState.parseNonLoopbackIpv4(st.localIp);
                        if (bindAddr != null) {
                            try {
                                altSock.bind(new java.net.InetSocketAddress(bindAddr, 0));
                            } catch (Exception bindErr) {
                                try { altSock.close(); } catch (Exception ignored) {}
                                altSock = new java.net.Socket();
                            }
                        }
                        altSock.setTcpNoDelay(true);
                        altSock.setSendBufferSize(256 * 1024);
                        try { altSock.setTrafficClass(QOS_DSCP_CS4); } catch (Exception ignored) {}
                        altSock.connect(new java.net.InetSocketAddress(targetHost, port), 1500);

                        if (st.pairVerifySucceeded && st.hapSharedKey != null && st.hapSharedKey.length >= 32) {
                            altCipher = VideoStreamCipher.forPairVerify(altSock, st.hapSharedKey, effConnId);
                            altCipher.setDefaultLog(log);
                        }
                    } catch (Exception connEx) {
                        if (altSock != null) {
                            try { altSock.close(); } catch (Exception ignored) {}
                        }
                        if (altSrc != null) {
                            try { altSrc.release(); } catch (Exception ignored) {}
                        }
                        throw connEx;
                    }
                    final java.util.concurrent.CountDownLatch pumpExitLatch =
                        new java.util.concurrent.CountDownLatch(1);
                    st.activeAltVideoPort.set(port);
                    st.activeAltVideoCipher.set(altCipher);
                    st.activeAltVideoTcp.set(altSock);
                    st.altVideoSource = altSrc;
                    st.activeAltPumpExitLatch.set(pumpExitLatch);
                    st.altScreenStopRequested.set(false);
                    st.altScreenPaused.set(false);
                    st.altScreenIdrResetRequested.set(false);
                    st.altScreenActive.set(true);

                    final java.net.Socket fSock = altSock;
                    final VideoStreamCipher fCipher = altCipher;
                    final VideoFrameSource fSrc = altSrc;
                    final VideoStreamSelector altSelector = new VideoStreamSelector(fSrc, altW, altH, log);
                    final java.net.InetAddress tAddr = java.net.InetAddress.getByName(targetHost);
                    String altBodySummary = altDict != null ? InfoDescriptorParser.summarizeStreamSetupBody(altDict) : "";
                    log.event("RTSP_ALT_SCREEN_STARTED", "port=" + port + " size=" + altW + "x" + altH
                        + " fps=" + altFps + " reqConnId=" + altConnId
                        + " respConnId=" + (respConnId != null ? respConnId : -1L)
                        + " effConnId=" + effConnId
                        + (altDict != null ? (" keys=" + altDict.keySet()) : "")
                        + (!altBodySummary.isEmpty() ? (" " + altBodySummary) : "")
                        + " source=" + altSelector.describe());

                    Thread altPump = new Thread(() -> {
                        try {
                            long waitShowUiDeadline = System.currentTimeMillis() + 500L;
                            while (!st.altScreenShowUiReceived.get()
                                    && !st.altScreenStopRequested.get()
                                    && !pumpStop.get()
                                    && !st.controlClosed.get()
                                    && (canceled == null || !canceled.getAsBoolean())
                                    && System.currentTimeMillis() < waitShowUiDeadline) {
                                try { Thread.sleep(25L); } catch (InterruptedException ignored) { break; }
                            }
                            ClusterSafeAreaListener postShowListener = clusterSafeAreaListener;
                            if (postShowListener != null) {
                                ClusterMapLayout.ShowUiOptions opts = st.altShowUiOptions != null
                                    ? st.altShowUiOptions : ClusterMapLayout.ShowUiOptions.DEFAULT;
                                try {
                                    postShowListener.onClusterConfig(
                                        st.altSafeAreaX, st.altSafeAreaY,
                                        st.altSafeAreaWidth, st.altSafeAreaHeight,
                                        opts.showEta);
                                } catch (Throwable ignored) {}
                            }
                            boolean hadShowUiAtInitial = st.altScreenShowUiReceived.get();
                            boolean initialCfgOk = H264VideoStreamer.injectCodecConfigFromSource(
                                null, fSock, tAddr, port, altW, altH, altSelector, log, fCipher);
                            byte[] initAvcc = altSelector.codecConfig();
                            byte[] lastSentAltAvcc = (initAvcc != null && initAvcc.length > 0) ? initAvcc.clone() : null;
                            if (initAvcc != null && initAvcc.length > 0) {
                                log.event("RTSP_ALT_SCREEN_AVCC_HEX",
                                    "connId=" + effConnId + " len=" + initAvcc.length
                                        + " hex=" + H264VideoStreamer.hexBytes(initAvcc, 64));
                            }
                            // Match hypercar type=111 wire format by default: strip inline SPS/PPS (NAL 7/8)
                            // from encrypted VideoFrame packets (diagnostic A/B toggle via altScreenStripSpsPps).
                            final boolean stripSpsPps = RtspRunState.altScreenStripSpsPps;
                            final boolean useStatsKa = st.keepAliveSendStatsAsBody;
                            final int kaOpLog = useStatsKa ? 5 : 2;
                            int initialIdrSent = H264VideoStreamer.injectKeyFrameFromSource(
                                null, fSock, tAddr, port, altW, altH, altSelector, log, fCipher, stripSpsPps);
                            boolean idrSentAfterShowUi = false;
                            // When showUI arrived before initial SETUP (reopen after Media->Map switch)
                            // and we just delivered a fresh avcC + seq=0 IDR, consume the pre-SETUP
                            // forceKeyFrame so we do not immediately replay a duplicate VideoConfig +
                            // identical cached IDR 150ms later (which caused BMW MGU-48 cluster black screen).
                            if (hadShowUiAtInitial && initialCfgOk && initialIdrSent > 0) {
                                st.altScreenKeyFrameRequested.set(false);
                                idrSentAfterShowUi = true;
                                hadShowUiAtInitial = false;
                            }
                            long lastClusterIdrSentMs = System.currentTimeMillis();
                            long nextKeepAliveMs = lastClusterIdrSentMs + 1000L;
                            long nextAltStatsLogMs = lastClusterIdrSentMs + 30_000L;
                            long altFramesSent = initialIdrSent > 0 ? 1L : 0L;
                            long altKaSent = 0L;
                            long altIdrRefreshes = 0L;
                            int altIdlePolls = 0;
                            boolean altFirstQueuedLogged = false;
                            long pollIntervalMs = Math.max(12L, Math.min(20L, 500L / altFps));
                            while (!st.altScreenStopRequested.get()
                                    && !pumpStop.get()
                                    && !st.controlClosed.get()
                                    && (canceled == null || !canceled.getAsBoolean())
                                    && !fSock.isClosed()) {
                                long altFramesBeforeLoop = altFramesSent;
                                long nowLoopMs = System.currentTimeMillis();
                                if (st.altScreenIdrResetRequested.compareAndSet(true, false)) {
                                    idrSentAfterShowUi = false;
                                    hadShowUiAtInitial = false;
                                }
                                if (nowLoopMs >= nextKeepAliveMs) {
                                    boolean canSendEncryptedKa = fCipher != null && fCipher.matchesSocket(fSock);
                                    if (!canSendEncryptedKa || fCipher.hasSentCodecConfig()) {
                                        if (useStatsKa) {
                                            H264VideoStreamer.injectStatsHeartbeat(
                                                null, fSock, tAddr, port, canSendEncryptedKa ? fCipher : null);
                                        } else {
                                            H264VideoStreamer.injectHeartbeat(
                                                null, fSock, tAddr, port, canSendEncryptedKa ? fCipher : null);
                                        }
                                        altKaSent++;
                                    }
                                    nextKeepAliveMs = nowLoopMs + 1000L;
                                }
                                if (st.altScreenPaused.get()) {
                                    // Drain stale queued encoder frames silently while paused on stopUI
                                    // so resuming on showUI starts cleanly with a fresh VideoConfig + IDR.
                                    for (int drain = 0; drain < 4; drain++) {
                                        java.util.List<byte[]> dropped = altSelector.pollQueuedNalUnits();
                                        if (dropped == null || dropped.isEmpty()) {
                                            break;
                                        }
                                    }
                                    try { Thread.sleep(50L); } catch (InterruptedException ignored) { break; }
                                    continue;
                                }
                                if (st.altScreenKeyFrameRequested.get()) {
                                    long nowIdrMs = System.currentTimeMillis();
                                    boolean showUiNow = st.altScreenShowUiReceived.get();
                                    long elapsedSinceLast = nowIdrMs - lastClusterIdrSentMs;
                                    boolean readyToSend = (elapsedSinceLast >= 150L)
                                        || (!hadShowUiAtInitial && shouldAllowAltScreenKeyFrame(
                                            idrSentAfterShowUi, showUiNow, elapsedSinceLast));
                                    if (readyToSend && st.altScreenKeyFrameRequested.compareAndSet(true, false)) {
                                        if (fSrc != null) {
                                            // Keep firstKeyFrameDelivered=true so pollQueuedNalUnits() drains
                                            // freshly encoded IDR frames immediately instead of returning empty.
                                            try { fSrc.requestKeyFrame(); } catch (Throwable ignored) {}
                                        }
                                        byte[] curAvcc = altSelector.codecConfig();
                                        boolean avccChanged = curAvcc != null && curAvcc.length > 0
                                            && !java.util.Arrays.equals(lastSentAltAvcc, curAvcc);
                                        boolean configAlreadySent = (fCipher != null && fCipher.matchesSocket(fSock))
                                            ? fCipher.hasSentCodecConfig()
                                            : initialCfgOk;
                                        boolean sendCfg = shouldSendAltScreenConfigOnKeyFrame(
                                            configAlreadySent, avccChanged, idrSentAfterShowUi, showUiNow);
                                        boolean cfgRefreshed = false;
                                        if (sendCfg) {
                                            if (fCipher != null && fCipher.matchesSocket(fSock) && fCipher.hasSentCodecConfig()) {
                                                cfgRefreshed = H264VideoStreamer.injectCodecConfigRefresh(
                                                    fSock, port, altW, altH, altSelector, log, fCipher);
                                            } else {
                                                cfgRefreshed = H264VideoStreamer.injectCodecConfigFromSource(
                                                    null, fSock, tAddr, port, altW, altH, altSelector, log, fCipher);
                                            }
                                            if (cfgRefreshed && curAvcc != null && curAvcc.length > 0) {
                                                lastSentAltAvcc = curAvcc.clone();
                                            }
                                        }
                                        int idrSent = 0;
                                        for (int attempt = 0; attempt < 8 && idrSent <= 0; attempt++) {
                                            if (attempt > 0) {
                                                try { Thread.sleep(15L); } catch (InterruptedException ignored) { break; }
                                            }
                                            idrSent = H264VideoStreamer.injectQueuedFrameFromSource(
                                                null, fSock, tAddr, port, altW, altH, altSelector, log, fCipher, stripSpsPps);
                                        }
                                        if (idrSent <= 0) {
                                            idrSent = H264VideoStreamer.injectKeyFrameFromSource(
                                                null, fSock, tAddr, port, altW, altH, altSelector, log, fCipher, stripSpsPps);
                                        }
                                        if (idrSent > 0) {
                                            altFramesSent++;
                                            altIdrRefreshes++;
                                        }
                                        lastClusterIdrSentMs = System.currentTimeMillis();
                                        if (showUiNow) {
                                            idrSentAfterShowUi = true;
                                            hadShowUiAtInitial = false;
                                        }
                                        log.event("RTSP_ALT_SCREEN_IDR_REFRESHED",
                                            "afterShowUi=" + showUiNow + " cfgRefreshed=" + cfgRefreshed + " idrSent=" + idrSent);
                                    }
                                }
                                for (int burst = 0; burst < 3; burst++) {
                                    int sent = H264VideoStreamer.injectQueuedFrameFromSource(
                                        null, fSock, tAddr, port, altW, altH, altSelector,
                                        altFirstQueuedLogged ? null : log, fCipher, stripSpsPps);
                                    if (sent <= 0) {
                                        break;
                                    }
                                    altFramesSent++;
                                    if (altFramesSent == 5) {
                                        st.altScreenReconnectAttempts.set(0);
                                    }
                                    altFirstQueuedLogged = true;
                                }
                                if (nowLoopMs >= nextAltStatsLogMs) {
                                    nextAltStatsLogMs = nowLoopMs + 30_000L;
                                    log.event("VIDEO_ALT_SCREEN_PUMPING",
                                        "connId=" + effConnId + " port=" + port
                                            + " kaOp=" + kaOpLog + " stripSpsPps=" + stripSpsPps
                                            + " turnByTurn=" + st.turnByTurnActive.get()
                                            + " initCfg=" + initialCfgOk + " initIdr=" + initialIdrSent
                                            + " sentFrames=" + altFramesSent
                                            + " kaSent=" + altKaSent
                                            + " idrRefresh=" + altIdrRefreshes
                                            + " sockClosed=" + fSock.isClosed()
                                            + " cipherSeq=" + (fCipher != null ? fCipher.getFrameCounter() : -1L));
                                }
                                if (altFramesSent > altFramesBeforeLoop || st.altScreenKeyFrameRequested.get()) {
                                    altIdlePolls = 0;
                                } else {
                                    altIdlePolls++;
                                }
                                long sleepMs = (altIdlePolls >= 10) ? 50L : pollIntervalMs;
                                try { Thread.sleep(sleepMs); } catch (InterruptedException ignored) { break; }
                            }
                            boolean exitHandoffToTeardown = shouldHandoffAltSocketToTeardown(
                                st.altScreenTeardownPending.get() || st.altScreenStopRequested.get(),
                                st.controlClosed.get(),
                                pumpStop.get());
                            log.event("VIDEO_ALT_SCREEN_PUMP_EXIT",
                                "connId=" + effConnId + " port=" + port
                                    + " kaOp=" + kaOpLog + " stripSpsPps=" + stripSpsPps
                                    + " turnByTurn=" + st.turnByTurnActive.get()
                                    + " stopReq=" + st.altScreenStopRequested.get()
                                    + " handoffTeardown=" + exitHandoffToTeardown
                                    + " sockClosed=" + fSock.isClosed()
                                    + " ctrlClosed=" + st.controlClosed.get()
                                    + " sentFrames=" + altFramesSent
                                    + " kaSent=" + altKaSent
                                    + " idrRefresh=" + altIdrRefreshes
                                    + " cipherSeq=" + (fCipher != null ? fCipher.getFrameCounter() : -1L));
                        } catch (Throwable t) {
                            log.event("RTSP_ALT_SCREEN_PUMP_WARN", "class=" + t.getClass().getSimpleName());
                        } finally {
                            boolean handoffToTeardown = shouldHandoffAltSocketToTeardown(
                                st.altScreenTeardownPending.get() || st.altScreenStopRequested.get(),
                                st.controlClosed.get(),
                                pumpStop.get());
                            if (!handoffToTeardown) {
                                boolean closedByPeer = fSock.isClosed()
                                    && !st.altScreenStopRequested.get()
                                    && !st.altScreenPaused.get()
                                    && !st.controlClosed.get()
                                    && !pumpStop.get();
                                boolean owned = st.activeAltVideoTcp.compareAndSet(fSock, null);
                                if (owned) {
                                    if (closedByPeer) {
                                        st.altScreenClosedByPeer.set(true);
                                        st.altScreenSuggestUiSent.set(false);
                                        st.altScreenShowUiReceived.set(false);
                                        long delayMs = DaemonRecoveryPolicy.computeAltScreenReconnectDelayMs(
                                            st.altScreenReconnectAttempts.get());
                                        st.altScreenReconnectNotBeforeMs.set(
                                            delayMs >= 0L ? (System.currentTimeMillis() + delayMs) : 0L);
                                    }
                                    st.altScreenActive.set(false);
                                    st.activeAltVideoCipher.set(null);
                                    if (st.altVideoSource == fSrc) {
                                        st.altVideoSource = null;
                                    }
                                    try { fSock.close(); } catch (Exception ignored) {}
                                    if (fSrc != null) {
                                        try { fSrc.release(); } catch (Exception ignored) {}
                                    }
                                }
                            }
                            st.activeAltPumpExitLatch.compareAndSet(pumpExitLatch, null);
                            pumpExitLatch.countDown();
                        }
                    }, "CarPlay-AltScreen-Pump");
                    altPump.setDaemon(true);
                    altPump.start();
                } else {
                    log.event("RTSP_ALT_SCREEN_WARN", "reason=no_data_port status=200");
                }
            }
        } catch (Exception ex) {
            if (RtspMessage.isConnectionClosed(ex)) {
                st.controlClosed.set(true);
                log.event("RTSP_CONTROL_CHANNEL_CLOSED", "车机已关闭 RTSP 控制连接（altScreen SETUP 时读取返回流结束）");
                return cseq;
            }
            log.event("RTSP_ALT_SCREEN_WARN", "exception=" + ex.getClass().getSimpleName());
        } finally {
            if (preWarmedSrc != null) {
                try { preWarmedSrc.release(); } catch (Throwable ignored) {}
            }
        }
        return cseq;
    }

    private static int handleNavDuckAudioCommand(
            InputStream in,
            OutputStream out,
            RtspRunState st,
            String sessionUuid,
            boolean duck,
            ProbeSession.Log log,
            int cseq) {
        if (st == null || st.controlClosed.get() || !st.navAudioActive) {
            return cseq;
        }
        if (duck) {
            if (!st.navDuckSupported || st.navDuckCurrentlyDucked || st.telephonyActive.get()) {
                return cseq;
            }
        } else if (!st.navDuckCurrentlyDucked) {
            return cseq;
        }
        try {
            int cmdCSeq = cseq++;
            st.lastCSeq = cmdCSeq;
            byte[] body = RtspMessage.buildDuckAudioCommandPlist(duck, duck ? 300 : 500);
            byte[] req = RtspMessage.postCommand(cmdCSeq, sessionUuid, body, st.userAgent);
            out.write(req);
            out.flush();
            RtspMessage.Response rsp = RtspMessage.readResponse(in);
            int status = rsp != null ? rsp.statusCode : -1;
            if (log != null) {
                log.event("RTSP_NAV_DUCK_AUDIO",
                    "action=" + (duck ? "duck" : "unduck") + " cseq=" + cmdCSeq + " status=" + status);
            }
            if (duck) {
                if (status == 200) {
                    st.navDuckCurrentlyDucked = true;
                } else if (status > 0) {
                    st.navDuckSupported = false;
                }
            } else {
                st.navDuckCurrentlyDucked = false;
            }
        } catch (Exception ex) {
            if (RtspMessage.isConnectionClosed(ex)) {
                st.controlClosed.set(true);
                return cseq;
            }
            if (!duck) {
                st.navDuckCurrentlyDucked = false;
            }
            if (log != null) {
                log.event("RTSP_NAV_DUCK_AUDIO_WARN",
                    "action=" + (duck ? "duck" : "unduck") + " exception=" + ex.getClass().getSimpleName());
            }
        }
        return cseq;
    }

    /**
     * Attempts experimental independent navigation audio setup ({@code type=101}) when explicitly
     * enabled and supported by {@code /info}, leaving {@code MainHighAudio (type=102)} untouched.
     */
    private static int attemptSetupNavAudio(
            InputStream in,
            OutputStream out,
            RtspRunState st,
            String targetHost,
            String sessionUuid,
            BooleanSupplier canceled,
            ProbeSession.Log log,
            int cseq) {
        if (st == null || st.controlClosed.get() || !st.videoPortConfirmed.get()
                || !RtspRunState.independentNavAudioEnabled || !st.supportsNavAudioType101
                || st.navAudioSourceFactory == null) {
            return cseq;
        }
        if (!st.navAudioSetupAttempted.compareAndSet(false, true)) {
            return cseq;
        }
        CarPlayAudioStreamer.NavAudioFormatSpec navSpec =
            CarPlayAudioStreamer.resolveNavAudioSpec(st.navAudioOutputFormats);
        if (navSpec == null) {
            log.event("RTSP_NAV_AUDIO_UNAVAILABLE",
                "reason=unsupported_format_mask mask=0x" + Long.toHexString(st.navAudioOutputFormats));
            return cseq;
        }
        AudioFrameSource navSource = null;
        java.net.DatagramSocket navCtrlUdp = null;
        java.net.DatagramSocket navUdp = null;
        boolean handedOff = false;
        try {
            navSource = st.navAudioSourceFactory.create(log, navSpec.formatMask);
            if (navSource == null) {
                log.event("RTSP_NAV_AUDIO_UNAVAILABLE", "reason=nav_capture_unavailable");
                return cseq;
            }
            java.net.InetAddress bindAddr = RtspRunState.parseNonLoopbackIpv4(st.localIp);
            int localNavCtrlPort = 0;
            try {
                navCtrlUdp = (bindAddr != null)
                    ? new java.net.DatagramSocket(new java.net.InetSocketAddress(bindAddr, 0))
                    : new java.net.DatagramSocket();
                localNavCtrlPort = navCtrlUdp.getLocalPort();
            } catch (Exception bindCtrlErr) {
                if (navCtrlUdp != null) {
                    try { navCtrlUdp.close(); } catch (Exception ignored) {}
                    navCtrlUdp = null;
                }
                localNavCtrlPort = 0;
            }
            byte[] fallbackRandomShk = new byte[32];
            new java.security.SecureRandom().nextBytes(fallbackRandomShk);
            long navConnId = st.advanceVideoStreamConnectionId() + 150L;
            byte[] initialKey = CarPlayAudioStreamer.resolveAudioStreamKey(
                st.hapControlActive ? st.hapSharedKey : null, navConnId, fallbackRandomShk);
            byte[] body = CarPlayAudioStreamer.buildNavAudioSetupPlist(
                navConnId, initialKey, navSpec.formatMask, localNavCtrlPort);
            int navCSeq = cseq++;
            st.lastCSeq = navCSeq;
            byte[] req = RtspMessage.setupAirPlay2Stream(
                navCSeq, targetHost, 0, "1", sessionUuid, null, body, st.userAgent);
            out.write(req);
            out.flush();
            log.event("RTSP_NAV_AUDIO_SETUP_SENT",
                "cseq=" + navCSeq + " type=101 audioType=default " + navSpec.summary()
                    + " connId=" + navConnId + " localControlPort=" + localNavCtrlPort + " len=" + body.length);
            RtspMessage.Response rsp = RtspMessage.readResponse(in);
            int status = rsp != null ? rsp.statusCode : -1;
            log.event("RTSP_NAV_AUDIO_SETUP_RESPONSE",
                "status=" + status + " cseq=" + (rsp != null ? rsp.getCSeq() : -1));
            if (rsp != null && status != 200 && localNavCtrlPort > 0) {
                if (navCtrlUdp != null) {
                    try { navCtrlUdp.close(); } catch (Exception ignored) {}
                    navCtrlUdp = null;
                }
                localNavCtrlPort = 0;
                byte[] retryBody = CarPlayAudioStreamer.buildNavAudioSetupPlist(
                    navConnId, initialKey, navSpec.formatMask, 0);
                int retryCSeq = cseq++;
                st.lastCSeq = retryCSeq;
                byte[] retryReq = RtspMessage.setupAirPlay2Stream(
                    retryCSeq, targetHost, 0, "1", sessionUuid, null, retryBody, st.userAgent);
                out.write(retryReq);
                out.flush();
                log.event("RTSP_NAV_AUDIO_SETUP_SENT",
                    "cseq=" + retryCSeq + " type=101 audioType=default " + navSpec.summary()
                        + " connId=" + navConnId + " localControlPort=0 retry=no_ctrl_port len=" + retryBody.length);
                rsp = RtspMessage.readResponse(in);
                status = rsp != null ? rsp.statusCode : -1;
                log.event("RTSP_NAV_AUDIO_SETUP_RESPONSE",
                    "status=" + status + " cseq=" + (rsp != null ? rsp.getCSeq() : -1));
            }
            if (rsp != null && status == 200 && rsp.body != null && rsp.body.length >= 8
                    && rsp.body[0] == 'b' && rsp.body[1] == 'p') {
                Map<String, Object> navDict = BinaryPlistReader.parseRootDict(rsp.body);
                Long dataPort = navDict != null ? InfoDescriptorParser.extractDataPortFromPlist(navDict) : null;
                Long controlPort = navDict != null ? InfoDescriptorParser.extractControlPortFromPlist(navDict) : null;
                Long respConnId = navDict != null ? InfoDescriptorParser.extractStreamConnectionIdFromPlist(navDict) : null;
                long effConnId = (respConnId != null && respConnId > 0L) ? respConnId.longValue() : navConnId;
                byte[] effKey = CarPlayAudioStreamer.resolveAudioStreamKey(
                    st.hapControlActive ? st.hapSharedKey : null, effConnId, initialKey);
                if (navDict != null) {
                    log.event("RTSP_NAV_AUDIO_SETUP_BODY_KEYS",
                        "keys=" + navDict.keySet()
                            + " dataPort=" + (dataPort != null ? dataPort : "none")
                            + " controlPort=" + (controlPort != null ? controlPort : "none")
                            + " effConnId=" + effConnId
                            + " format=" + navSpec.codecLabel()
                            + InfoDescriptorParser.summarizeStreamSetupBody(navDict));
                }
                if (dataPort != null && dataPort > 0) {
                    try {
                        navUdp = (bindAddr != null)
                            ? new java.net.DatagramSocket(new java.net.InetSocketAddress(bindAddr, 0))
                            : new java.net.DatagramSocket();
                    } catch (Exception bindUdpErr) {
                        navUdp = new java.net.DatagramSocket();
                    }
                    try { navUdp.setSendBufferSize(64 * 1024); } catch (Exception ignored) {}
                    try { navUdp.setTrafficClass(QOS_DSCP_EF); } catch (Exception ignored) {}
                    int remoteNavCtrlPort = (controlPort != null && controlPort > 0) ? controlPort.intValue() : 0;
                    CarPlayAudioStreamer.RetransmitCache navRetxCache = new CarPlayAudioStreamer.RetransmitCache();
                    java.net.DatagramSocket activeCtrl = null;
                    if (remoteNavCtrlPort > 0 && navCtrlUdp != null) {
                        activeCtrl = navCtrlUdp;
                        st.activeNavAudioControlUdp.set(activeCtrl);
                        startAudioControlRxListener(activeCtrl, navRetxCache, st.navAudioPumpStop, canceled, log);
                    } else if (navCtrlUdp != null) {
                        try { navCtrlUdp.close(); } catch (Exception ignored) {}
                        navCtrlUdp = null;
                    }
                    st.activeNavAudioUdp.set(navUdp);
                    st.navAudioSource = navSource;
                    st.navAudioPumpStop.set(false);
                    st.navAudioActive = true;
                    handedOff = true;
                    CarPlayAudioStreamer.startAudioUdpPumpThread(
                        navUdp, java.net.InetAddress.getByName(targetHost), dataPort.intValue(),
                        effKey, navSource, st.navAudioPumpStop, canceled, log,
                        activeCtrl, remoteNavCtrlPort, CarPlayAudioStreamer.DEFAULT_NAV_AUDIO_LATENCY_SAMPLES,
                        "nav_type101_udp", navRetxCache);
                    return cseq;
                }
            }
        } catch (Exception ex) {
            if (RtspMessage.isConnectionClosed(ex)) {
                st.controlClosed.set(true);
                log.event("RTSP_CONTROL_CHANNEL_CLOSED", "车机已关闭 RTSP 控制连接（Nav Audio SETUP 时读取返回流结束）");
                return cseq;
            }
            log.event("RTSP_NAV_AUDIO_WARN", "exception=" + ex.getClass().getSimpleName());
        } finally {
            if (!handedOff) {
                if (navSource != null) {
                    try { navSource.release(); } catch (Exception ignored) {}
                }
                if (navCtrlUdp != null) {
                    try { navCtrlUdp.close(); } catch (Exception ignored) {}
                }
                if (navUdp != null) {
                    try { navUdp.close(); } catch (Exception ignored) {}
                }
            }
        }
        return cseq;
    }

    private static void startAudioControlRxListener(
            final java.net.DatagramSocket ctrlSock,
            final CarPlayAudioStreamer.RetransmitCache retransmitCache,
            final java.util.concurrent.atomic.AtomicBoolean stopFlag,
            final BooleanSupplier canceled,
            final ProbeSession.Log log) {
        Thread t = new Thread(() -> {
            byte[] buf = new byte[256];
            int logged = 0;
            int retransLogged = 0;
            long windowSecStartMs = System.currentTimeMillis();
            int repliesInSec = 0;
            int missRepliesInSec = 0;
            try {
                ctrlSock.setSoTimeout(1000);
            } catch (Exception ignored) {}
            while (!stopFlag.get()
                    && (canceled == null || !canceled.getAsBoolean())
                    && !ctrlSock.isClosed()) {
                try {
                    java.net.DatagramPacket pkt = new java.net.DatagramPacket(buf, buf.length);
                    ctrlSock.receive(pkt);
                    int[] retxReq = (retransmitCache != null)
                        ? CarPlayAudioStreamer.parseRetransmitRequest(pkt.getData(), pkt.getLength()) : null;
                    if (retxReq != null && pkt.getAddress() != null && pkt.getPort() > 0) {
                        long nowMs = System.currentTimeMillis();
                        if ((nowMs - windowSecStartMs) >= 1000L) {
                            windowSecStartMs = nowMs;
                            repliesInSec = 0;
                            missRepliesInSec = 0;
                        }
                        int firstSeq = retxReq[0];
                        int count = Math.min(retxReq[1], 16);
                        int sentCount = 0;
                        int missCount = 0;
                        for (int k = 0; k < count && repliesInSec < 32; k++) {
                            int targetSeq = (firstSeq + k) & 0xFFFF;
                            byte[] cached = retransmitCache.get(targetSeq);
                            byte[] resp = CarPlayAudioStreamer.buildRetransmitResponsePacket(cached);
                            if (resp != null) {
                                ctrlSock.send(new java.net.DatagramPacket(
                                    resp, resp.length, pkt.getAddress(), pkt.getPort()));
                                sentCount++;
                                repliesInSec++;
                            } else if (missRepliesInSec < 8) {
                                byte[] missResp = CarPlayAudioStreamer.buildRetransmitMissPacket(targetSeq);
                                ctrlSock.send(new java.net.DatagramPacket(
                                    missResp, missResp.length, pkt.getAddress(), pkt.getPort()));
                                missCount++;
                                missRepliesInSec++;
                                repliesInSec++;
                            }
                        }
                        if (log != null && retransLogged < 20) {
                            retransLogged++;
                            log.event("AUDIO_RETRANSMIT_SENT",
                                "reqSeq=" + firstSeq + " reqCount=" + count + " sent=" + sentCount + " miss=" + missCount);
                        }
                    } else if (logged < 10 && log != null) {
                        logged++;
                        int n = Math.min(pkt.getLength(), 12);
                        StringBuilder hex = new StringBuilder(n * 2);
                        byte[] data = pkt.getData();
                        for (int i = 0; i < n; i++) {
                            int v = data[i] & 0xFF;
                            hex.append(Character.forDigit((v >>> 4) & 0xF, 16));
                            hex.append(Character.forDigit(v & 0xF, 16));
                        }
                        String from = pkt.getAddress() != null ? pkt.getAddress().getHostAddress() : "unknown";
                        log.event("AUDIO_CONTROL_RX",
                            "from=" + from + ":" + pkt.getPort() + " len=" + pkt.getLength() + " hdr=" + hex);
                    }
                } catch (java.net.SocketTimeoutException ignored) {
                } catch (Exception e) {
                    break;
                }
            }
        }, "CarPlay-Audio-Control-Rx");
        t.setDaemon(true);
        t.start();
    }

    private static int handleEventDrivenStreamSetup(
            InputStream in, OutputStream out, RtspRunState st,
            String targetHost, String sessionUuid, byte[] pureScreenStreamsBody1,
            java.util.concurrent.atomic.AtomicInteger activeVideoPort,
            java.util.concurrent.atomic.AtomicReference<java.net.DatagramSocket> activeVideoUdp,
            ProbeSession.Log log, int cseq) {
        if (st.hapControlActive) {
            String dispUuid = st.activeDisplayUuid;
            long connId = st.currentVideoStreamConnectionId();
            cseq = executeStreamSetupCandidate(
                in, out, st, targetHost, sessionUuid, st.deviceId,
                "CarPlayScreenStream-Track1-Latency50-Id" + connId, "1", true, connId,
                RtspMessage.buildCarPlayScreenStreamBinaryPlist(connId, dispUuid),
                log, cseq, "RTSP_EVENT_DRIVEN_STREAM_SETUP",
                "(响应 5001 事件优先发起标准单键 CarPlayScreenStream Track 1 Stream SETUP)", null, true, true);
            if (!st.videoPortConfirmed.get() && !st.controlClosed.get()) {
                cseq = executeStreamSetupCandidate(
                    in, out, st, targetHost, sessionUuid, st.deviceId,
                    "PureDual-Track1-Id" + connId, "1", true, connId,
                    RtspMessage.buildPureDualStreamsBinaryPlist(connId, dispUuid),
                    log, cseq, "RTSP_EVENT_DRIVEN_STREAM_SETUP",
                    "(响应 5001 事件回退探测 PureDual Track 1 Stream SETUP)", null, true, true);
            }
            if (!st.videoPortConfirmed.get() && !st.controlClosed.get()) {
                cseq = executeTrack1StreamSetup(
                    in, out, st, targetHost, sessionUuid, pureScreenStreamsBody1, log, cseq,
                    "RTSP_EVENT_DRIVEN_STREAM_SETUP",
                    "(响应 5001 事件兜底 Track 1 PureScreen Stream SETUP)",
                    null,
                    false, true);
            }
        } else {
            cseq = executeTrack1StreamSetup(
                in, out, st, targetHost, sessionUuid, pureScreenStreamsBody1, log, cseq,
                "RTSP_EVENT_DRIVEN_STREAM_SETUP",
                "(响应 5001 事件触发 Track 1 Stream SETUP)",
                null,
                false, true);
        }
        if (!st.controlClosed.get() && (st.videoPortConfirmed.get() || st.streamSetupSuccess.get())) {
            try {
                java.net.InetAddress tAddr = java.net.InetAddress.getByName(targetHost);
                java.net.Socket tcpSock = st.activeVideoTcp.get();
                java.net.DatagramSocket transUdp = selectFallbackUdpIfNoTcp(activeVideoUdp, tcpSock, st.localIp, log);
                VideoStreamCipher tcpCipher = (tcpSock != null) ? st.activeVideoCipher.get() : null;
                int grantBurstCount = (tcpCipher != null && tcpCipher.matchesSocket(tcpSock)) ? 2 : 5;
                H264VideoStreamer.injectBurstKeyFramesFromSource(
                    transUdp,
                    tcpSock,
                    tAddr,
                    activeVideoPort.get(),
                    st.activeDisplayWidth,
                    st.activeDisplayHeight,
                    grantBurstCount,
                    st.videoStream,
                    log,
                    tcpCipher);
            } catch (Exception ex) {
                log.event("RTSP_KEYFRAME_INJECT_WARN", "exception=" + ex.getClass().getSimpleName());
            }
        }
        return cseq;
    }

    private static final class GrantStreamCandidate {
        final String desc;
        final String track;
        final boolean useSessionStreamBuilder;
        final long streamConnectionId;
        final byte[] body;

        GrantStreamCandidate(String desc, String track, boolean useSessionStreamBuilder, long streamConnectionId, byte[] body) {
            this.desc = desc;
            this.track = track;
            this.useSessionStreamBuilder = useSessionStreamBuilder;
            this.streamConnectionId = streamConnectionId;
            this.body = body;
        }
    }

    /**
     * Probes standard AirPlay/CarPlay "streams" (type=110) candidates once during an authentic
     * requestUI/borrow grant window when PureScreen-Track1-Id1 yields an empty 42B dictionary.
     */
    private static int probeGrantStreamsMatrix(
            InputStream in, OutputStream out, RtspRunState st,
            String targetHost, String sessionUuid, ProbeSession.Log log, int cseq) {
        String dispUuid = st.activeDisplayUuid;
        long connId = st.currentVideoStreamConnectionId();
        GrantStreamCandidate[] matrix = new GrantStreamCandidate[] {
            new GrantStreamCandidate("PureDual-Track1-Id" + connId, "1", true, connId,
                RtspMessage.buildPureDualStreamsBinaryPlist(connId, dispUuid)),
            new GrantStreamCandidate("StandardStreams-Track1-WithTs-Id" + connId, "1", true, connId,
                RtspMessage.buildStandardStreamsBinaryPlist(connId, dispUuid, true)),
            new GrantStreamCandidate("CarPlayScreenStream-Track1-Latency50-Id" + connId, "1", true, connId,
                RtspMessage.buildCarPlayScreenStreamBinaryPlist(connId, dispUuid))
        };
        log.event("RTSP_GRANT_STREAM_MATRIX_BEGIN",
            "PureScreen-Track1-Id1 返回 42B 空字典，在授权窗口解锁探测 " + matrix.length + " 组含 streams(type=110) 候选 (hapControlActive=" + st.hapControlActive + ")");
        for (GrantStreamCandidate cand : matrix) {
            if (st.videoPortConfirmed.get() || st.controlClosed.get()) {
                break;
            }
            cseq = executeStreamSetupCandidate(
                in, out, st, targetHost, sessionUuid, st.deviceId,
                cand.desc, cand.track, cand.useSessionStreamBuilder, cand.streamConnectionId, cand.body,
                log, cseq, "RTSP_GRANT_STREAM_SETUP",
                "(授权窗口补充 streams 矩阵探测)", null, true, false);
            if (!st.videoPortConfirmed.get() && !st.controlClosed.get()) {
                try {
                    Thread.sleep(25L);
                } catch (InterruptedException ignored) {}
            }
        }
        log.event("RTSP_GRANT_STREAM_MATRIX_COMPLETE",
            "授权窗口 streams 矩阵探测结束: videoPortConfirmed=" + st.videoPortConfirmed.get()
            + " activeVideoPort=" + st.activeVideoPort.get() + " controlClosed=" + st.controlClosed.get());
        return cseq;
    }

    /**
     * Executes Track 1 stream SETUP (PureScreen-Track1-Id1) and updates confirmed port state
     * only when the head unit returns a positive dataPort in the response bplist.
     */
    private static int executeTrack1StreamSetup(
            InputStream in, OutputStream out, RtspRunState st, String targetHost, String sessionUuid,
            byte[] pureScreenStreamsBody1, ProbeSession.Log log, int cseq,
            String phasePrefix, String sentDetail, String successDetail,
            boolean resetGrantFlagOnNon200, boolean connectAndWarmVideo) {
        long connId = st.currentVideoStreamConnectionId();
        byte[] body = (connId == 1L)
            ? pureScreenStreamsBody1
            : RtspMessage.buildPureScreenStreamsBinaryPlist(connId, st.activeDisplayUuid);
        return executeStreamSetupCandidate(
            in, out, st, targetHost, sessionUuid, st.deviceId,
            "PureScreen-Track1-Id" + connId, "1", true, connId, body,
            log, cseq, phasePrefix, sentDetail, successDetail, resetGrantFlagOnNon200, connectAndWarmVideo);
    }

    private static int executeStreamSetupCandidate(
            InputStream in, OutputStream out, RtspRunState st, String targetHost, String sessionUuid, String deviceId,
            String profile, String track, boolean useSessionStreamBuilder, long streamConnectionId, byte[] body,
            ProbeSession.Log log, int cseq,
            String phasePrefix, String sentDetail, String successDetail,
            boolean resetGrantFlagOnNon200, boolean connectAndWarmVideo) {
        String trackLabel = (track == null || track.isEmpty()) ? "/" : track;
        try {
            int streamCSeq = cseq++;
            st.lastCSeq = streamCSeq;
            log.event(phasePrefix + "_SENT", "cseq=" + streamCSeq + " " + sentDetail
                + " profile=" + profile + " track=" + trackLabel + " len=" + body.length);
            byte[] streamReq = useSessionStreamBuilder
                ? RtspMessage.setupAirPlay2Stream(streamCSeq, targetHost, 0, track, sessionUuid, null, body, st.userAgent)
                : RtspMessage.setupAirPlay2Binary(streamCSeq, targetHost, 0, track, null, body, deviceId, sessionUuid, null, st.userAgent);
            out.write(streamReq);
            out.flush();
            RtspMessage.Response streamRsp = RtspMessage.readResponse(in);
            log.event(phasePrefix + "_RESPONSE", "status=" + streamRsp.statusCode + " " + streamRsp.statusMessage
                + " cseq=" + streamRsp.getCSeq() + " profile=" + profile + " track=" + trackLabel + " len=" + streamRsp.getContentLength());
            if (streamRsp.statusCode == 200) {
                Long serverDataPort = null;
                if (streamRsp.body != null && streamRsp.body.length >= 8
                        && streamRsp.body[0] == 'b' && streamRsp.body[1] == 'p') {
                    Map<String, Object> streamDict = BinaryPlistReader.parseRootDict(streamRsp.body);
                    if (streamDict != null) {
                        serverDataPort = InfoDescriptorParser.extractDataPortFromPlist(streamDict);
                        log.event("RTSP_SETUP_STREAM_BODY_KEYS",
                            "Stream SETUP 响应解析: profile=" + profile + " track=" + trackLabel
                            + " body_len=" + streamRsp.body.length
                            + " keys=" + streamDict.keySet()
                            + " dataPort=" + (serverDataPort != null ? serverDataPort : "none")
                            + InfoDescriptorParser.summarizeStreamSetupBody(streamDict)
                            + (streamRsp.body.length <= 42 && streamDict.isEmpty() ? " (empty_bplist_dict)" : ""));
                    }
                } else if (streamRsp.body != null && streamRsp.body.length > 0) {
                    log.event("RTSP_SETUP_STREAM_BODY_KEYS",
                        "Stream SETUP 非bplist响应: profile=" + profile + " track=" + trackLabel + " body_len=" + streamRsp.body.length);
                }
                if (serverDataPort != null && serverDataPort > 0) {
                    st.videoStreamConnectionId = streamConnectionId != 0L ? streamConnectionId : 1L;
                    st.activeVideoPort.set(serverDataPort.intValue());
                    st.videoPortConfirmed.set(true);
                    st.streamSetupSuccess.set(true);
                    st.grantStreamSetupDone.set(true);
                    st.videoTcpRefused.set(false);
                    log.event("RTSP_STREAM_DATA_PORT", "车机在 Stream SETUP 响应中确认分配视频端口: profile=" + profile + " dataPort=" + serverDataPort);
                    log.event("RTSP_VIDEO_PORT_CONFIRMED", "车机已确认视频接收端口 dataPort=" + serverDataPort + " profile=" + profile);
                    if (!st.altScreenActive.get()
                            && !st.altScreenStopRequested.get()
                            && shouldAutoReopenPeerClosedAltScreen(
                                st.primaryIsMapApp.get(),
                                st.turnByTurnActive.get(),
                                st.altScreenShowUiReceived.get())
                            && st.altScreenClosedByPeer.compareAndSet(true, false)) {
                        st.altScreenReconnectNotBeforeMs.set(0L);
                        st.altScreenReopenRequested.set(true);
                        log.event("RTSP_ALT_SCREEN_AUTO_REOPEN_QUEUED",
                            "主屏视频通道已重建，自动排队恢复此前因切出 CarPlay 被车机关闭的仪表盘副屏地图 (type=111)");
                    }
                    if (successDetail != null) {
                        log.event(phasePrefix + "_SUCCESS", successDetail);
                    }
                    if (connectAndWarmVideo) {
                        int confirmedPort = st.activeVideoPort.get();
                        java.net.Socket confirmedTcp = connectVideoTcp(st, targetHost, confirmedPort, log);
                        java.net.DatagramSocket confirmedUdp = selectFallbackUdpIfNoTcp(st.activeVideoUdp, confirmedTcp, st.localIp, log);
                        VideoStreamCipher confirmedCipher = (confirmedTcp != null) ? st.activeVideoCipher.get() : null;
                        if (confirmedCipher == null) {
                            try {
                                java.net.InetAddress tAddr = java.net.InetAddress.getByName(targetHost);
                                H264VideoStreamer.injectHeartbeat(confirmedUdp, confirmedTcp, tAddr, confirmedPort, null);
                                H264VideoStreamer.injectStatsHeartbeat(confirmedUdp, confirmedTcp, tAddr, confirmedPort, null);
                                log.event("VIDEO_STREAM_ESTABLISHED_KEEPALIVE", "Stream SETUP 200 OK 完成，已向端口 " + confirmedPort
                                    + " 发送初始同步心跳 (UDP Opcode 2+5)");
                            } catch (Exception ignored) {}
                        }
                    }
                } else {
                    if (!st.videoPortConfirmed.get()) {
                        st.activeVideoPort.set(H264VideoStreamer.DEFAULT_VIDEO_PORT);
                        st.videoPortConfirmed.set(false);
                        st.streamSetupSuccess.set(false);
                        st.grantStreamSetupDone.set(false);
                        log.event(phasePrefix + "_PENDING", "Stream SETUP 200 OK 但未下发有效 dataPort (pending)，profile=" + profile
                            + " track=" + trackLabel + "，保持 grantStreamSetupDone=false");
                    } else {
                        log.event(phasePrefix + "_PENDING_KEEP_CONFIRMED", "Stream SETUP 200 OK 未附带新 dataPort；保留已确认端口 activeVideoPort="
                            + st.activeVideoPort.get() + " (profile=" + profile + " track=" + trackLabel + ")");
                    }
                }
            } else {
                if (resetGrantFlagOnNon200) {
                    st.grantStreamSetupDone.set(false);
                }
                log.event(phasePrefix + "_WARN", "Stream SETUP 返回非 200 状态码: profile=" + profile + " track=" + trackLabel
                    + " status=" + streamRsp.statusCode + " " + streamRsp.statusMessage);
            }
        } catch (Exception ex) {
            if (RtspMessage.isConnectionClosed(ex)) {
                st.controlClosed.set(true);
                log.event("RTSP_CONTROL_CHANNEL_CLOSED", "车机已关闭 RTSP 控制连接（" + phasePrefix + " profile=" + profile + " 时读取返回流结束）");
                return cseq;
            }
            if (resetGrantFlagOnNon200) {
                st.grantStreamSetupDone.set(false);
            }
            log.event(phasePrefix + "_EXCEPTION", "profile=" + profile + " exception=" + ex.getClass().getSimpleName());
        }
        return cseq;
    }

    private static void startVideoUdpInboundListener(final java.net.DatagramSocket sock, final ProbeSession.Log log) {
        Thread thread = new Thread(() -> {
            byte[] buffer = new byte[2048];
            int logged = 0;
            try {
                sock.setSoTimeout(1000);
            } catch (Exception ignored) {}
            while (!sock.isClosed()) {
                try {
                    java.net.DatagramPacket pkt = new java.net.DatagramPacket(buffer, buffer.length);
                    sock.receive(pkt);
                    if (logged < MAX_INBOUND_LOGS) {
                        log.event("VIDEO_UDP_INBOUND", "车机向本机视频 UDP 端口回送数据: len=" + pkt.getLength()
                            + " from=" + pkt.getAddress().getHostAddress() + ":" + pkt.getPort());
                        logged++;
                    }
                } catch (java.net.SocketTimeoutException idle) {
                    // No inbound traffic; keep waiting until the socket closes.
                } catch (Exception e) {
                    if (sock.isClosed()) return;
                    log.event("VIDEO_UDP_LISTENER_WARN", "视频 UDP 入站监听已停止: class=" + e.getClass().getSimpleName());
                    return;
                }
            }
        }, "CarPlay-Video-Udp-Inbound");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * Re-scans the head unit's TCP ports inside the grant window on a daemon thread, because no
     * pre-session scan can see a listener that only opens after the screen is granted.
     */
    private static void startGrantPortScan(final String host, final ProbeSession.Log log) {
        Thread thread = new Thread(() -> {
            long started = System.currentTimeMillis();
            java.util.List<Integer> open = TcpPortProbe.scan(host, TcpPortProbe.GRANT_PORTS, TcpPortProbe.DEFAULT_TIMEOUT_MS);
            log.event("WIFI_PORT_SCAN_AFTER_GRANT", "授权窗口内重扫车机 TCP 端口: target=" + host
                + " scanned=" + TcpPortProbe.GRANT_PORTS.length + " open_count=" + open.size()
                + " open_ports=" + open + " elapsed_ms=" + (System.currentTimeMillis() - started));
        }, "CarPlay-Grant-Port-Scan");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * Returns null when an active video TCP socket is connected so traffic goes solely via TCP;
     * otherwise lazily creates the fallback UDP socket.
     */
    static java.net.DatagramSocket selectFallbackUdpIfNoTcp(
            java.util.concurrent.atomic.AtomicReference<java.net.DatagramSocket> activeVideoUdp,
            java.net.Socket tcpSock,
            ProbeSession.Log log) {
        return selectFallbackUdpIfNoTcp(activeVideoUdp, tcpSock, null, log);
    }

    static java.net.DatagramSocket selectFallbackUdpIfNoTcp(
            java.util.concurrent.atomic.AtomicReference<java.net.DatagramSocket> activeVideoUdp,
            java.net.Socket tcpSock,
            String localIp,
            ProbeSession.Log log) {
        if (tcpSock != null && tcpSock.isConnected() && !tcpSock.isClosed()) {
            return null;
        }
        return getOrCreateVideoUdp(activeVideoUdp, localIp, log);
    }

    /**
     * Ensures activeVideoUdp holds an open, bound DatagramSocket with inbound listener active.
     */
    public static java.net.DatagramSocket getOrCreateVideoUdp(
            java.util.concurrent.atomic.AtomicReference<java.net.DatagramSocket> activeVideoUdp,
            ProbeSession.Log log) {
        return getOrCreateVideoUdp(activeVideoUdp, null, log);
    }

    /**
     * Ensures activeVideoUdp holds an open DatagramSocket optionally bound to non-loopback {@code localIp}.
     */
    public static java.net.DatagramSocket getOrCreateVideoUdp(
            java.util.concurrent.atomic.AtomicReference<java.net.DatagramSocket> activeVideoUdp,
            String localIp,
            ProbeSession.Log log) {
        synchronized (activeVideoUdp) {
            java.net.DatagramSocket vUdp = activeVideoUdp.get();
            if (vUdp == null || vUdp.isClosed()) {
                try {
                    java.net.InetAddress bindAddr = RtspRunState.parseNonLoopbackIpv4(localIp);
                    if (bindAddr != null) {
                        try {
                            vUdp = new java.net.DatagramSocket(new java.net.InetSocketAddress(bindAddr, 0));
                        } catch (Exception bindErr) {
                            vUdp = new java.net.DatagramSocket();
                        }
                    } else {
                        vUdp = new java.net.DatagramSocket();
                    }
                    activeVideoUdp.set(vUdp);
                    if (log != null) {
                        log.event("VIDEO_UDP_LOCAL_PORT", "视频 UDP 套接字已绑定本机端口 " + vUdp.getLocalPort()
                            + "；车机若按来源端口回送数据，该端口即为唯一可观测入口");
                    }
                    startVideoUdpInboundListener(vUdp, log);
                } catch (Exception e) {
                    if (log != null) {
                        log.event("VIDEO_UDP_INIT_FAILED", "exception=" + e.getClass().getSimpleName());
                    }
                    return null;
                }
            }
            return vUdp;
        }
    }

    private static Thread startVideoPumpThread(
            final RtspRunState st,
            final String targetHost,
            final java.util.concurrent.atomic.AtomicBoolean pumpStop,
            final BooleanSupplier canceled,
            final ProbeSession.Log log) {
        Thread pump = new Thread(() -> {
            long nextHeartbeat = System.currentTimeMillis();
            long nextIdleLogMs = nextHeartbeat + 10000L;
            long videoPolls = 0L;
            long realFramesSent = 0L;
            VideoBitrateAdapter bitrateAdapter = null;
            java.net.InetAddress cachedTargetAddr = null;
            while (!pumpStop.get() && !canceled.getAsBoolean() && !st.controlClosed.get()) {
                long now = System.currentTimeMillis();
                if (cachedTargetAddr == null) {
                    try {
                        cachedTargetAddr = java.net.InetAddress.getByName(targetHost);
                    } catch (Exception ignored) {}
                }
                if (now >= nextHeartbeat) {
                    long kaInterval = 500L;
                    if (st.streamSetupSuccess.get() || st.videoPortConfirmed.get() || st.fallbackUdpStreamActive.get()) {
                        try {
                            java.net.Socket tcpSock = st.activeVideoTcp.get();
                            boolean awaitTcpPublish = st.hapControlActive
                                && st.videoPortConfirmed.get() && tcpSock == null && !st.videoTcpRefused.get();
                            if (!awaitTcpPublish && !st.isEncryptedVideoPendingCipher(tcpSock) && cachedTargetAddr != null) {
                                java.net.DatagramSocket loopUdp = selectFallbackUdpIfNoTcp(st.activeVideoUdp, tcpSock, st.localIp, log);
                                VideoStreamCipher loopCipher = (tcpSock != null) ? st.activeVideoCipher.get() : null;
                                if (loopCipher != null && loopCipher.matchesSocket(tcpSock)) {
                                    kaInterval = 1000L;
                                    if (loopCipher.hasSentCodecConfig()) {
                                        H264VideoStreamer.injectStatsHeartbeat(null, tcpSock, cachedTargetAddr, st.activeVideoPort.get(), loopCipher);
                                    }
                                } else {
                                    H264VideoStreamer.injectHeartbeat(loopUdp, tcpSock, cachedTargetAddr, st.activeVideoPort.get(), loopCipher);
                                    H264VideoStreamer.injectStatsHeartbeat(loopUdp, tcpSock, cachedTargetAddr, st.activeVideoPort.get(), loopCipher);
                                }
                            } else {
                                kaInterval = awaitTcpPublish ? 20L : 100L;
                            }
                        } catch (Exception ignored) {}
                    }
                    nextHeartbeat = now + kaInterval;
                }
                int sentNals = 0;
                boolean borrowedPause = st.screenBorrowed.get();
                if (!borrowedPause
                        && (st.streamSetupSuccess.get() || st.videoPortConfirmed.get() || st.fallbackUdpStreamActive.get())) {
                    try {
                        int pumpPort = st.activeVideoPort.get();
                        java.net.Socket tcpSock = st.activeVideoTcp.get();
                        boolean awaitTcpPublish = st.hapControlActive
                            && st.videoPortConfirmed.get() && tcpSock == null && !st.videoTcpRefused.get();
                        if (!awaitTcpPublish && !st.isEncryptedVideoPendingCipher(tcpSock) && cachedTargetAddr != null) {
                            java.net.DatagramSocket loopUdp = selectFallbackUdpIfNoTcp(st.activeVideoUdp, tcpSock, st.localIp, log);
                            VideoStreamCipher loopCipher = (tcpSock != null) ? st.activeVideoCipher.get() : null;
                            if (st.pendingUnborrowRefresh.compareAndSet(true, false)) {
                                if (st.videoSource != null) {
                                    try { st.videoSource.prepareKeyFrameRefresh(); } catch (Throwable ignored) {}
                                }
                                if (loopCipher != null && loopCipher.matchesSocket(tcpSock) && loopCipher.hasSentCodecConfig()) {
                                    H264VideoStreamer.injectCodecConfigRefresh(
                                        tcpSock, pumpPort, st.activeDisplayWidth, st.activeDisplayHeight, st.videoStream, log, loopCipher);
                                } else {
                                    H264VideoStreamer.injectCodecConfigFromSource(
                                        loopUdp, tcpSock, cachedTargetAddr, pumpPort, st.activeDisplayWidth, st.activeDisplayHeight, st.videoStream, log, loopCipher);
                                }
                                int unborrowIdr = H264VideoStreamer.injectKeyFrameFromSource(
                                    loopUdp, tcpSock, cachedTargetAddr, pumpPort, st.activeDisplayWidth, st.activeDisplayHeight, st.videoStream, log, loopCipher);
                                if (unborrowIdr > 0) {
                                    sentNals += unborrowIdr;
                                    realFramesSent++;
                                }
                            }
                            for (int drainBurst = 0; drainBurst < 4
                                    && !pumpStop.get() && !canceled.getAsBoolean() && !st.controlClosed.get()
                                    && !st.screenBorrowed.get(); drainBurst++) {
                                if (loopCipher == null ? (videoPolls % 10L == 0L) : !loopCipher.hasSentCodecConfig()) {
                                    ProbeSession.Log cfgLog = (loopCipher != null && !loopCipher.hasSentCodecConfig()) ? log : null;
                                    H264VideoStreamer.injectCodecConfigFromSource(
                                        loopUdp, tcpSock, cachedTargetAddr, pumpPort, st.activeDisplayWidth, st.activeDisplayHeight, st.videoStream, cfgLog, loopCipher);
                                }
                                int nals = (drainBurst == 0)
                                    ? H264VideoStreamer.injectKeyFrameFromSource(
                                        loopUdp, tcpSock, cachedTargetAddr, pumpPort, st.activeDisplayWidth, st.activeDisplayHeight, st.videoStream, null, loopCipher)
                                    : H264VideoStreamer.injectQueuedFrameFromSource(
                                        loopUdp, tcpSock, cachedTargetAddr, pumpPort, st.activeDisplayWidth, st.activeDisplayHeight, st.videoStream, null, loopCipher);
                                videoPolls++;
                                if (nals <= 0) {
                                    break;
                                }
                                sentNals += nals;
                                realFramesSent++;
                                if (loopCipher != null && loopCipher.matchesSocket(tcpSock)) {
                                    int nomBitrate = st.videoStream.configuredBitrateBps();
                                    if (nomBitrate > 0) {
                                        if (bitrateAdapter == null || bitrateAdapter.getTargetBitrateBps() != nomBitrate) {
                                            int minFloor = st.videoStream.isHevc()
                                                ? VideoBitrateAdapter.MIN_HEVC_BITRATE_BPS
                                                : VideoBitrateAdapter.MIN_BITRATE_BPS;
                                            bitrateAdapter = new VideoBitrateAdapter(nomBitrate, minFloor);
                                        }
                                        long writeMs = loopCipher.getLastWriteMs();
                                        int prevBps = bitrateAdapter.getCurrentBitrateBps();
                                        int nextBps = bitrateAdapter.onTcpWriteSample(writeMs, System.currentTimeMillis());
                                        if (nextBps > 0) {
                                            st.videoStream.updateBitrateBps(nextBps);
                                            log.event("VIDEO_BITRATE_ADAPTED",
                                                "bitrate=" + nextBps + " prev=" + prevBps + " writeMs=" + writeMs);
                                        }
                                    }
                                }
                                if (realFramesSent == 1L || realFramesSent == 300L || realFramesSent % 1800L == 0L) {
                                    nextIdleLogMs = System.currentTimeMillis() + 60_000L;
                                    log.event("VIDEO_STREAM_PUMPING",
                                        "视频推流管线持续活跃: realSent=" + realFramesSent + " polls=" + videoPolls
                                        + " (实时推流)，帧源=" + st.videoStream.describe()
                                        + ", vfr=" + queryVfrTierLabel()
                                        + ", target=" + targetHost + ":" + pumpPort
                                        + ", fallbackUdp=" + st.fallbackUdpStreamActive.get()
                                        + ", 累计发送(含心跳/配置) " + VideoSendStats.summary());
                                }
                            }
                            if (sentNals == 0 && now >= nextIdleLogMs) {
                                nextIdleLogMs = now + 60_000L;
                                log.event("VIDEO_STREAM_PUMPING",
                                    "视频推流管线持续活跃: realSent=" + realFramesSent + " polls=" + videoPolls
                                    + " (静态保活等待新帧)，帧源=" + st.videoStream.describe()
                                    + ", vfr=" + queryVfrTierLabel()
                                    + ", target=" + targetHost + ":" + pumpPort
                                    + ", fallbackUdp=" + st.fallbackUdpStreamActive.get()
                                    + ", 累计发送(含心跳/配置) " + VideoSendStats.summary());
                            }
                        }
                    } catch (Exception ignored) {}
                }
                if (sentNals == 0) {
                    long idleSleepMs = borrowedPause ? 25L
                        : ((st.videoStream != null && st.videoStream.describe().startsWith("mediacodec:"))
                            ? DaemonRecoveryPolicy.VIDEO_PUMP_IDLE_SLEEP_MS : 10L);
                    try {
                        Thread.sleep(idleSleepMs);
                    } catch (InterruptedException ie) {
                        break;
                    }
                }
            }
        }, "CarPlay-Video-Pump");
        pump.setPriority(Math.min(Thread.MAX_PRIORITY, Thread.NORM_PRIORITY + 2));
        pump.setDaemon(true);
        pump.start();
        return pump;
    }

    private static int pollControlReadable(
            InputStream ctrlIn,
            java.util.function.IntConsumer soTimeoutSetter,
            boolean supportsSocketTimeout,
            int pollTimeoutMs,
            int normalTimeoutMs) throws IOException {
        if (ctrlIn instanceof HapStreamCipher.HapInputStream) {
            return ((HapStreamCipher.HapInputStream) ctrlIn).pollReadable(
                supportsSocketTimeout ? soTimeoutSetter : null, pollTimeoutMs, normalTimeoutMs);
        }
        if (ctrlIn.available() > 0) {
            return 1;
        }
        if (!supportsSocketTimeout || soTimeoutSetter == null || !(ctrlIn instanceof PushbackInputStream)) {
            return 0;
        }
        PushbackInputStream pbi = (PushbackInputStream) ctrlIn;
        int b0;
        try {
            soTimeoutSetter.accept(pollTimeoutMs);
        } catch (Exception ignored) {
            return 0;
        }
        try {
            b0 = pbi.read();
        } catch (java.net.SocketTimeoutException timeout) {
            return 0;
        } finally {
            try { soTimeoutSetter.accept(normalTimeoutMs); } catch (Exception ignored) {}
        }
        if (b0 < 0) {
            return -1;
        }
        pbi.unread(b0);
        return 1;
    }

    private static Map<String, Object> parseOptionalBplistPayload(byte[] msg) {
        if (msg == null || msg.length < 8) return null;
        int bplistIdx = -1;
        for (int i = 0; i <= msg.length - 8; i++) {
            if (msg[i] == 'b' && msg[i + 1] == 'p' && msg[i + 2] == 'l' && msg[i + 3] == 'i'
                    && msg[i + 4] == 's' && msg[i + 5] == 't') {
                bplistIdx = i;
                break;
            }
        }
        if (bplistIdx < 0) return null;
        byte[] plistBytes = new byte[msg.length - bplistIdx];
        System.arraycopy(msg, bplistIdx, plistBytes, 0, plistBytes.length);
        return BinaryPlistReader.parseRootDict(plistBytes);
    }

    private static void pollControlInbound(
            InputStream ctrlIn,
            OutputStream out,
            RtspRunState st,
            String targetHost,
            ProbeSession.Log log) {
        while (!st.controlClosed.get()) {
            int ready;
            try {
                ready = pollControlReadable(ctrlIn, st.soTimeoutSetter, st.supportsSocketTimeout, 80, 6000);
            } catch (Exception ex) {
                if (RtspMessage.isConnectionClosed(ex) || ex instanceof java.net.SocketException || ex instanceof HapStreamCipher.HapProtocolException) {
                    st.controlClosed.set(true);
                    log.event("RTSP_CONTROL_CHANNEL_CLOSED", "车机已关闭 TCP 7000 RTSP 控制连接 (poll exception=" + ex.getClass().getSimpleName() + ")");
                } else {
                    log.event("RTSP_CONTROL_INBOUND_WARN", "exception=" + ex.getClass().getSimpleName());
                }
                return;
            }
            if (ready < 0) {
                st.controlClosed.set(true);
                log.event("RTSP_CONTROL_CHANNEL_CLOSED", "车机已主动关闭 TCP 7000 RTSP 控制连接 (EOF)");
                return;
            }
            if (ready == 0) {
                return;
            }
            try {
                byte[] msg = EventChannelListener.readNextEventMessage(ctrlIn);
                if (msg == null || msg.length == 0) {
                    st.controlClosed.set(true);
                    log.event("RTSP_CONTROL_CHANNEL_CLOSED", "车机已关闭 TCP 7000 RTSP 控制连接 (EOS)");
                    return;
                }
                int hdrLen = Math.min(msg.length, 512);
                String reqStr = new String(msg, 0, hdrLen, StandardCharsets.US_ASCII);
                String[] lines = reqStr.split("\r\n");
                String firstLine = lines.length > 0 ? lines[0] : "";
                int reqCSeq = -1;
                for (String l : lines) {
                    if (l.regionMatches(true, 0, "CSeq:", 0, 5)) {
                        try { reqCSeq = Integer.parseInt(l.substring(5).trim()); } catch (Exception ignored) {}
                        break;
                    }
                }
                if (firstLine.startsWith("RTSP/") || firstLine.startsWith("HTTP/")) {
                    log.event("RTSP_CONTROL_INBOUND_RESPONSE", firstLine + (reqCSeq >= 0 ? " cseq=" + reqCSeq : "") + " len=" + msg.length);
                    continue;
                }
                Map<String, Object> reqDict = null;
                String payloadSummary = null;
                String payloadWarn = null;
                try {
                    reqDict = parseOptionalBplistPayload(msg);
                    if (reqDict != null) {
                        payloadSummary = EventChannelListener.summarizeEventPayload(reqDict);
                    }
                } catch (Exception e) {
                    payloadWarn = e.getClass().getSimpleName();
                }
                boolean hidEvent = EventChannelListener.isHidEvent(firstLine, reqDict);
                if (!hidEvent) {
                    log.event("RTSP_CONTROL_INBOUND_REQUEST", "TCP 7000 收到车机入站请求: " + firstLine
                        + (reqCSeq >= 0 ? " cseq=" + reqCSeq : "") + " len=" + msg.length);
                    if (payloadSummary != null) {
                        log.event("RTSP_CONTROL_INBOUND_PAYLOAD", payloadSummary);
                    } else if (payloadWarn != null) {
                        log.event("RTSP_CONTROL_INBOUND_WARN", "payload_parse=" + payloadWarn);
                    }
                }
                byte[] ackBody = null;
                if (reqDict != null && "changeModes".equals(reqDict.get("type"))) {
                    ackBody = EventChannelListener.buildAckForChangeModes(reqDict, st.carPlayWifiAudioActive);
                }
                int ackLen = ackBody != null ? ackBody.length : 0;
                StringBuilder ackSb = new StringBuilder();
                ackSb.append(firstLine.contains("HTTP/") ? "HTTP/1.1 200 OK\r\n" : "RTSP/1.0 200 OK\r\n");
                if (reqCSeq >= 0) {
                    ackSb.append("CSeq: ").append(reqCSeq).append("\r\n");
                }
                if (ackLen > 0) {
                    ackSb.append("Content-Type: application/x-apple-binary-plist\r\n");
                }
                ackSb.append("Content-Length: ").append(ackLen).append("\r\n\r\n");
                out.write(ackSb.toString().getBytes(StandardCharsets.US_ASCII));
                if (ackLen > 0) {
                    out.write(ackBody);
                }
                out.flush();
                if (!hidEvent) {
                    log.event("RTSP_CONTROL_INBOUND_ACK_SENT", "已应答 TCP 7000 入站请求 (status=200"
                        + (reqCSeq >= 0 ? " cseq=" + reqCSeq : "") + " body_len=" + ackLen + ")");
                }
                if (firstLine.regionMatches(true, 0, "TEARDOWN ", 0, 9)) {
                    st.controlClosed.set(true);
                    log.event("RTSP_CONTROL_REMOTE_TEARDOWN", "车机通过 TCP 7000 下发 TEARDOWN，标记控制通道关闭并退出保持循环");
                    return;
                }
                if (reqDict != null || hidEvent) {
                    EventChannelListener.dispatchParsedEvent(firstLine, reqDict, targetHost, st, log);
                }
            } catch (Exception ex) {
                if (RtspMessage.isConnectionClosed(ex) || ex instanceof java.net.SocketException || ex instanceof HapStreamCipher.HapProtocolException) {
                    st.controlClosed.set(true);
                    log.event("RTSP_CONTROL_CHANNEL_CLOSED", "读取/处理 TCP 7000 入站报文时连接关闭 (exception=" + ex.getClass().getSimpleName() + ")");
                } else {
                    log.event("RTSP_CONTROL_INBOUND_WARN", "exception=" + ex.getClass().getSimpleName());
                }
                return;
            }
        }
    }

    /**
     * Drains inbound bytes from the video TCP data socket so the receive buffer never blocks.
     */
    private static void startVideoTcpInboundDrainer(final java.net.Socket sock, final ProbeSession.Log log) {
        Thread thread = new Thread(() -> {
            byte[] buf = new byte[4096];
            int logged = 0;
            try {
                InputStream in = sock.getInputStream();
                while (!sock.isClosed()) {
                    int n = in.read(buf);
                    if (n < 0) {
                        if (log != null) {
                            log.event("VIDEO_TCP_EOF", "车机已关闭视频 TCP 通道 (EOF)");
                        }
                        break;
                    }
                    if (logged < 5) {
                        logged++;
                        if (log != null) {
                            log.event("VIDEO_TCP_INBOUND", "收到车机视频 TCP 回传数据: " + n + "B");
                        }
                    }
                }
            } catch (Exception e) {
                if (!sock.isClosed() && log != null) {
                    log.event("VIDEO_TCP_READ_ERR", "视频 TCP 入站读取异常: class=" + e.getClass().getSimpleName());
                }
            }
        }, "CarPlay-Video-Tcp-Drain");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * Connects or returns the persistent video TCP data socket to targetHost:port (e.g. 6030).
     * On Apple AirPlay 2 screen mirroring, the screen data channel is an active TCP connection
     * (or dual TCP/UDP) to the server's negotiated dataPort.
     */
    public static java.net.Socket connectVideoTcp(
            RtspRunState st,
            String targetHost,
            int port,
            ProbeSession.Log log) {
        if (st == null || targetHost == null || targetHost.isEmpty() || port <= 0) {
            return null;
        }
        synchronized (st) {
            if (st.videoTcpRefused.get()) {
                return null;
            }
            java.net.Socket existing = st.activeVideoTcp.get();
            if (existing != null && existing.isConnected() && !existing.isClosed()) {
                return existing;
            }
            try {
                java.net.Socket sock = new java.net.Socket();
                java.net.InetAddress bindAddr = RtspRunState.parseNonLoopbackIpv4(st.localIp);
                if (bindAddr != null) {
                    try {
                        sock.bind(new java.net.InetSocketAddress(bindAddr, 0));
                    } catch (Exception bindErr) {
                        try { sock.close(); } catch (Exception ignored) {}
                        sock = new java.net.Socket();
                    }
                }
                sock.setTcpNoDelay(true);
                sock.setSendBufferSize(DaemonRecoveryPolicy.VIDEO_TCP_SEND_BUFFER_BYTES);
                try { sock.setTrafficClass(QOS_DSCP_CS4); } catch (Exception ignored) {}
                sock.setKeepAlive(true);
                sock.connect(new java.net.InetSocketAddress(targetHost, port), 1500);
                // Publish cipher BEFORE publishing activeVideoTcp so concurrent listeners never
                // observe a connected Pair-Verify TCP socket with activeVideoCipher == null.
                if (st.pairVerifySucceeded && st.hapSharedKey != null && st.hapSharedKey.length >= 32) {
                    VideoStreamCipher cipher = VideoStreamCipher.forPairVerify(sock, st.hapSharedKey, st.videoStreamConnectionId);
                    cipher.setDefaultLog(log);
                    st.activeVideoCipher.set(cipher);
                    if (log != null) {
                        log.event("VIDEO_STREAM_CIPHER_READY", "mode=ChaCha20-Poly1305 streamConnId=" + cipher.getStreamConnectionId()
                            + " localPort=" + sock.getLocalPort() + " (VideoConfig small_param[1]=0x04, VideoFrame AEAD)");
                    }
                } else {
                    st.activeVideoCipher.set(null);
                }
                st.activeVideoTcp.set(sock);
                if (log != null) {
                    log.event("VIDEO_TCP_CONNECTED", "已成功建立视频 TCP 数据推流通道 target=" + targetHost + ":" + port
                        + " localPort=" + sock.getLocalPort() + " (对标商业盒子: video screen keepLive start, sock=" + sock.getLocalPort() + ")");
                }
                startVideoTcpInboundDrainer(sock, log);
                return sock;
            } catch (Exception e) {
                st.videoTcpRefused.set(true);
                if (log != null) {
                    log.event("VIDEO_TCP_CONNECT_WARN", "直连视频 TCP 端口 target=" + targetHost + ":" + port
                        + " 失败 (class=" + e.getClass().getSimpleName() + ")；将降级为纯 UDP 推流");
                }
                return null;
            }
        }
    }

    private static void startKeepAliveUdpChannel(final RtspRunState st, final String host, final int port, final ProbeSession.Log log) {
        if (port <= 0 || st.keepAliveUdpSocket != null) return;
        try {
            java.net.InetAddress bindAddr = RtspRunState.parseNonLoopbackIpv4(st.localIp);
            final java.net.DatagramSocket kaUdp;
            if (bindAddr != null) {
                java.net.DatagramSocket boundSock;
                try {
                    boundSock = new java.net.DatagramSocket(new java.net.InetSocketAddress(bindAddr, 0));
                } catch (Exception bindErr) {
                    boundSock = new java.net.DatagramSocket();
                }
                kaUdp = boundSock;
            } else {
                kaUdp = new java.net.DatagramSocket();
            }
            st.keepAliveUdpSocket = kaUdp;
            byte[] initPing = new byte[4];
            java.net.InetAddress addr = java.net.InetAddress.getByName(host);
            kaUdp.send(new java.net.DatagramPacket(initPing, initPing.length, addr, port));
            log.event("RTSP_KEEPALIVE_UDP_STARTED", "已启动 keepAlivePort UDP 心跳通路 source=" + st.keepAlivePortSource
                + " target=" + host + ":" + port + " localPort=" + kaUdp.getLocalPort() + " payload_len=4");
            Thread rx = new Thread(() -> {
                byte[] buf = new byte[512];
                int seen = 0;
                while (!kaUdp.isClosed() && seen < 5) {
                    try {
                        java.net.DatagramPacket dp = new java.net.DatagramPacket(buf, buf.length);
                        kaUdp.receive(dp);
                        seen++;
                        log.event("RTSP_KEEPALIVE_UDP_INBOUND", "收到 keepAlivePort UDP 回包 port=" + dp.getPort()
                            + " len=" + dp.getLength() + " seq=" + seen);
                    } catch (Exception e) {
                        break;
                    }
                }
            }, "CarPlay-KeepAlive-Udp-Recv");
            rx.setDaemon(true);
            rx.start();
        } catch (Exception e) {
            log.event("RTSP_KEEPALIVE_UDP_WARN", "port=" + port + " exception=" + e.getClass().getSimpleName());
        }
    }

    public static void updateNegotiatedDisplayResolution(
            RtspRunState st,
            InfoDescriptorParser.DisplayDescriptor disp,
            ProbeSession.Log log) {
        int newW = disp.widthPixels;
        int newH = disp.heightPixels;
        MainSafeAreaListener saListener = mainSafeAreaListener;
        if (saListener != null) {
            try {
                if (disp.safeAreaWidth > 0 && disp.safeAreaHeight > 0) {
                    saListener.onMainSafeArea(
                        disp.safeAreaOriginX, disp.safeAreaOriginY, disp.safeAreaWidth, disp.safeAreaHeight);
                } else {
                    saListener.onMainSafeArea(0, 0, 0, 0);
                }
            } catch (Throwable ignored) {}
        }
        int prevW = st.activeDisplayWidth;
        int prevH = st.activeDisplayHeight;
        st.activeDisplayWidth = newW;
        st.activeDisplayHeight = newH;
        DisplaySizeNegotiatedListener sizeListener = displaySizeNegotiatedListener;
        if (sizeListener != null && newW >= 640 && newH >= 360) {
            try {
                sizeListener.onDisplaySizeNegotiated(newW, newH);
            } catch (Throwable ignored) {}
        }

        boolean wantHevc = st.hevcFeatureNegotiated && RtspRunState.preferHevcEnabled;
        boolean sourceMatches = st.videoSource != null
            && st.videoSource.width() == newW
            && st.videoSource.height() == newH
            && st.videoSource.isHevc() == wantHevc;
        if (newW != prevW || newH != prevH || (!sourceMatches && st.videoSourceFactory != null)) {
            if (st.videoSourceFactory != null) {
                VideoFrameSource old = st.videoSource;
                VideoFrameSource replacement = null;
                try {
                    VideoFrameSource created = st.videoSourceFactory.create(newW, newH, wantHevc);
                    if (created != null && !"mediacodec:none".equals(created.describe())) {
                        replacement = created;
                    } else if (created != null) {
                        created.release();
                    }
                    if (replacement == null && wantHevc) {
                        if (log != null) {
                            log.event("VIDEO_HEVC_FALLBACK_H264", "reason=hevc_encoder_unavailable_retrying_h264");
                        }
                        VideoFrameSource fallback = st.videoSourceFactory.create(newW, newH, false);
                        if (fallback != null && !"mediacodec:none".equals(fallback.describe())) {
                            replacement = fallback;
                        } else if (fallback != null) {
                            fallback.release();
                        }
                    }
                } catch (Exception ignored) {}
                st.videoSource = replacement;
                st.videoStream = new VideoStreamSelector(replacement, newW, newH, log);
                if (old != null && old != replacement) {
                    try { old.release(); } catch (Exception ignored) {}
                }
            } else if (st.videoSource == null) {
                st.videoStream = new VideoStreamSelector(null, newW, newH, log);
            }
        }
        if (log != null) {
            log.event("VIDEO_DISPLAY_NEGOTIATED", "size=" + newW + "x" + newH
                + (disp.maxFps > 0 ? "@" + disp.maxFps + "fps" : "")
                + (disp.safeAreaWidth > 0
                    ? " safeArea=" + disp.safeAreaWidth + "x" + disp.safeAreaHeight + "+" + disp.safeAreaOriginX + "+" + disp.safeAreaOriginY
                    : "")
                + " stream=" + st.videoStream.describe());
        }
    }

    private static final int MAX_INBOUND_LOGS = 20;

    public static String resolveSessionStatus(boolean controlClosed) {
        if (controlClosed) return "RTSP_CONTROL_CLOSED";
        return "RTSP_HANDSHAKE_COMPLETE";
    }
}
