// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

/**
 * Mutable per-run state shared between the RtspSession orchestrator and its probes.
 * Fields keep the original local variable names so the split bodies stay byte-identical.
 */
public final class RtspRunState {
    public java.net.Socket eventSocket;
    public java.net.Socket aliveSocket;
    public NtpTimingResponder ntpResponder;
    public final java.util.concurrent.CountDownLatch screenGrantLatch = new java.util.concurrent.CountDownLatch(1);
    public final java.util.concurrent.atomic.AtomicBoolean pendingModesChanged = new java.util.concurrent.atomic.AtomicBoolean(false);
    public final java.util.concurrent.atomic.AtomicBoolean streamSetupSuccess = new java.util.concurrent.atomic.AtomicBoolean(false);
    public final java.util.concurrent.atomic.AtomicReference<java.net.DatagramSocket> activeVideoUdp = new java.util.concurrent.atomic.AtomicReference<>();
    public final java.util.concurrent.atomic.AtomicReference<java.net.Socket> activeVideoTcp = new java.util.concurrent.atomic.AtomicReference<>();
    public final java.util.concurrent.atomic.AtomicReference<VideoStreamCipher> activeVideoCipher = new java.util.concurrent.atomic.AtomicReference<>();
    public final java.util.concurrent.atomic.AtomicInteger activeVideoPort = new java.util.concurrent.atomic.AtomicInteger(H264VideoStreamer.DEFAULT_VIDEO_PORT);
    public final java.util.concurrent.atomic.AtomicBoolean videoTcpRefused = new java.util.concurrent.atomic.AtomicBoolean(false);
    public final CarPlayHidDecoder hidDecoder = new CarPlayHidDecoder();
    public final DiagnosticLogPolicy.Iap2SendLogSampler iap2SendLogSampler =
        new DiagnosticLogPolicy.Iap2SendLogSampler();
    public volatile java.util.function.Consumer<CarPlayHidDecoder.DecodedReport> hidEventListener;
    public volatile long videoStreamConnectionId = 1L;
    final java.util.concurrent.atomic.AtomicLong nextVideoStreamConnectionId =
        new java.util.concurrent.atomic.AtomicLong(1L);

    long currentVideoStreamConnectionId() {
        long id = nextVideoStreamConnectionId.get();
        return id > 0L ? id : 1L;
    }

    long advanceVideoStreamConnectionId() {
        return nextVideoStreamConnectionId.incrementAndGet();
    }

    /**
     * Returns true when a Pair-Verify encrypted session has a connected video TCP socket whose
     * matching {@link VideoStreamCipher} has not been published yet; prevents plaintext fallback.
     */
    public boolean isEncryptedVideoPendingCipher(java.net.Socket tcpSock) {
        if (tcpSock == null || !pairVerifySucceeded || hapSharedKey == null || hapSharedKey.length < 32) {
            return false;
        }
        VideoStreamCipher cipher = activeVideoCipher.get();
        return cipher == null || !cipher.matchesSocket(tcpSock);
    }

    /** Updates Pair-Verify encryption context on this run state. */
    public void setPairVerifyState(boolean succeeded, byte[] sharedKey) {
        this.pairVerifySucceeded = succeeded;
        this.hapSharedKey = (sharedKey != null) ? sharedKey.clone() : null;
    }

    public RtspRunState() {}

    /**
     * Optional platform frame source (for example an Android MediaCodec encoder). When null, the
     * probes fall back to the pure-Java synthetic generator in {@link H264VideoStreamer}.
     */
    public VideoFrameSource videoSource;
    public VideoFrameSource.Factory videoSourceFactory;

    /**
     * Session-wide bitstream choice: serves the platform source when it produces keyframes and
     * switches permanently to the synthetic generator after a sustained stall. Never mixes both.
     */
    volatile VideoStreamSelector videoStream;

    /**
     * True only when the head unit actually told us where to send video (a dataPort in the stream
     * SETUP response or Transport header). A 200 OK with an empty body does not count: rounds 42 and
     * 43 both got 200 OK plus an empty dictionary.
     */
    public final java.util.concurrent.atomic.AtomicBoolean videoPortConfirmed =
        new java.util.concurrent.atomic.AtomicBoolean(false);

    /** Number of grant windows observed in this session. */
    final java.util.concurrent.atomic.AtomicInteger grantCount = new java.util.concurrent.atomic.AtomicInteger(0);

    /**
     * True once a read on the RTSP control connection returned end-of-stream. The head unit closed
     * the connection, so every further request would be written into a dead socket: round 48 wrote
     * eight Stream SETUP candidates and a video burst after that point.
     */
    final java.util.concurrent.atomic.AtomicBoolean controlClosed = new java.util.concurrent.atomic.AtomicBoolean(false);

    /**
     * True once Track 1 Stream SETUP has been executed upon receiving screen grant / modesChanged.
     * Prevents duplicate/rapid Stream SETUP blasts during user interaction while ensuring the initial
     * screen takeover triggers the head unit's display compositor switch.
     */
    final java.util.concurrent.atomic.AtomicBoolean grantStreamSetupDone =
        new java.util.concurrent.atomic.AtomicBoolean(false);

    /**
     * True once the head unit explicitly requested or lent the CarPlay screen via
     * requestUI or changeModes(transferType=3 borrow).
     */
    final java.util.concurrent.atomic.AtomicBoolean screenGrantRequested =
        new java.util.concurrent.atomic.AtomicBoolean(false);

    /**
     * True once the head unit itself sent requestUI, changeModes(untake/unborrow),
     * or changeUIContext. Separate from screenGrantRequested so startup auto-jump
     * post-iAP2 retry remains reachable.
     */
    public final java.util.concurrent.atomic.AtomicBoolean carRequestedUiOrGrant =
        new java.util.concurrent.atomic.AtomicBoolean(false);

    public boolean isScreenGrantRequested() {
        return screenGrantRequested.get();
    }

    /**
     * True once a screen-grant transition (requestUI / borrow) ran grant SETUP /1 without
     * receiving a positive dataPort (42B empty bplist), authorizing continuous 20fps UDP
     * fallback streaming on the default video port while leaving grantStreamSetupDone=false.
     */
    final java.util.concurrent.atomic.AtomicBoolean fallbackUdpStreamActive =
        new java.util.concurrent.atomic.AtomicBoolean(false);

    /**
     * True once the grant-window "streams" candidate matrix has been probed under HAP AEAD.
     */
    final java.util.concurrent.atomic.AtomicBoolean grantStreamsMatrixTried =
        new java.util.concurrent.atomic.AtomicBoolean(false);

    /**
     * True once {@code changeModes(transferType=1 take)} arrives while a video stream is active,
     * scheduling stream-level {@code TEARDOWN} and clean reset on the control thread for re-entry.
     */
    public final java.util.concurrent.atomic.AtomicBoolean pendingStreamTeardown =
        new java.util.concurrent.atomic.AtomicBoolean(false);

    /**
     * True while main screen was temporarily borrowed by the head unit ({@code transferType=3 borrow})
     * after video streaming started and has not yet been returned via {@code unborrow(4)}.
     */
    public final java.util.concurrent.atomic.AtomicBoolean screenBorrowed =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    public final java.util.concurrent.atomic.AtomicBoolean videoStreamTornDownByTake =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    public final java.util.concurrent.atomic.AtomicBoolean pendingUnborrowRefresh =
        new java.util.concurrent.atomic.AtomicBoolean(false);

    /**
     * Ensures {@code disableBluetooth} and {@code SETUP /1 (type=130)} WLAN iAP2 tunnel handoff run
     * once per session after the first screen stream is live.
     */
    final java.util.concurrent.atomic.AtomicBoolean postVideoHandoffAttempted =
        new java.util.concurrent.atomic.AtomicBoolean(false);

    /** Active outbound socket for AirPlay Data Stream {@code type=130} (WLAN iAP2 tunnel), if any. */
    final java.util.concurrent.atomic.AtomicReference<java.net.Socket> activeIap2TunnelTcp =
        new java.util.concurrent.atomic.AtomicReference<>(null);

    /** True once the tunneled {@code type=130} iAP2 session completes identification/MFi auth. */
    public final java.util.concurrent.atomic.AtomicBoolean iap2TunnelHandshakeDone =
        new java.util.concurrent.atomic.AtomicBoolean(false);

    /** Ensures {@code hidSetInputMode} arming for hardkey/knob HID devices runs once after video grant. */
    final java.util.concurrent.atomic.AtomicBoolean hidHardKeyArmed =
        new java.util.concurrent.atomic.AtomicBoolean(false);

    /** Native CarPlay Wi-Fi media audio state ({@code MainHighAudio type=102} or opt-in {@code type=100}). */
    public static volatile boolean lowLatencyMainAudioEnabled = false;
    /**
     * When true (default), automatically hot-swaps main audio {@code type=102 <-> type=100}
     * in-session when entering/leaving known video apps without disconnecting CarPlay.
     */
    public static volatile boolean autoVideoLowLatencyAudioEnabled = true;
    /**
     * Opt-in (default false): after RECORD/standby when the head unit has not yet granted screen,
     * sends a single {@code changeModes} Take Screen command to auto-jump into CarPlay.
     */
    public static volatile boolean autoJumpToCarPlayEnabled = false;
    final java.util.concurrent.atomic.AtomicBoolean startupAutoJumpDeferred =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    volatile long startupAutoJumpDeadlineMs = 0L;
    final java.util.concurrent.atomic.AtomicBoolean startupAutoJumpPostRetrySent =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    volatile long startupAutoJumpCompletedMs = 0L;
    private volatile boolean startupScreenResolved;

    void cancelStartupAutoJump() {
        startupScreenResolved = true;
        startupAutoJumpDeferred.set(false);
        startupAutoJumpPostRetrySent.set(true);
    }

    public boolean mayAutoJumpAtStartup() {
        return !startupScreenResolved && !screenGrantRequested.get() && !grantStreamSetupDone.get();
    }
    volatile boolean anyHidInputReceived = false;
    volatile boolean supportsMainHighAudioAac48k = false;
    volatile int mainHighAudioLatencyMs = -1;
    public volatile long lowLatencyMainAudioOutputFormats = 0L;
    volatile int lowLatencyMainAudioLatencyMs = -1;
    volatile int activeMainAudioStreamType = CarPlayAudioStreamer.STREAM_TYPE_MAIN_HIGH_AUDIO;
    public volatile boolean carPlayWifiAudioActive = false;
    volatile long activeMainAudioConnId = 0L;
    public volatile boolean audioHotSwapDisabledForSession = false;
    volatile long videoAppExitDetectedMs = 0L;
    volatile long lastAudioHotSwapMs = 0L;
    volatile boolean resumeMainAudioAfterTelephony = false;
    volatile boolean resumeMediaPlaybackAfterTelephony = false;
    final PostCallRestore postCallRestore = new PostCallRestore();

    boolean callOwnsAudio() {
        return telephonyActive.get() || telephonySetupRequested.get() || telephonyTeardownPending.get()
            || alertRingtoneActive.get() || alertRingtoneRequested.get() || alertRingtoneTeardownPending.get()
            || postCallRestore.hasActiveCalls();
    }
    final java.util.concurrent.atomic.AtomicBoolean audioSetupAttempted =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    public final java.util.concurrent.atomic.AtomicBoolean audioPumpStop =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    public final java.util.concurrent.atomic.AtomicBoolean mainAudioBorrowedByCar =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    public final java.util.concurrent.atomic.AtomicLong mainAudioOwnershipEpoch =
        new java.util.concurrent.atomic.AtomicLong(0L);
    public volatile long mainAudioBorrowedSinceMs = 0L;
    public final java.util.concurrent.atomic.AtomicBoolean mainAudioResyncRequested =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    public final java.util.concurrent.atomic.AtomicBoolean mainAudioRebuildRequested =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    final java.util.concurrent.atomic.AtomicReference<java.net.Socket> activeAudioTcp =
        new java.util.concurrent.atomic.AtomicReference<>(null);
    final java.util.concurrent.atomic.AtomicReference<java.net.DatagramSocket> activeAudioUdp =
        new java.util.concurrent.atomic.AtomicReference<>(null);
    final java.util.concurrent.atomic.AtomicReference<java.net.DatagramSocket> activeAudioControlUdp =
        new java.util.concurrent.atomic.AtomicReference<>(null);
    volatile AudioFrameSource audioSource;
    volatile AudioFrameSource.Factory audioSourceFactory;

    /** Experimental independent navigation audio channel ({@code type=101}) state. */
    public static volatile boolean independentNavAudioEnabled = false;
    /** Opt-in strict AudioPolicy exclusion of nav UIDs from main media capture (default false). */
    public static volatile boolean strictAudioIsolationEnabled = false;
    public static volatile boolean navSpeechLocalDuckActive = false;
    volatile boolean navAudioSessionEnabled = false;
    volatile boolean supportsNavAudioType101 = false;
    volatile long navAudioOutputFormats = 0L;
    volatile boolean navAudioActive = false;
    public volatile long activeNavAudioConnId = 0L;
    public volatile boolean resumeNavAudioAfterTelephony = false;
    final java.util.concurrent.atomic.AtomicBoolean navAudioSetupAttempted =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    final java.util.concurrent.atomic.AtomicBoolean navAudioPumpStop =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    final java.util.concurrent.atomic.AtomicReference<java.net.DatagramSocket> activeNavAudioUdp =
        new java.util.concurrent.atomic.AtomicReference<>(null);
    final java.util.concurrent.atomic.AtomicReference<java.net.DatagramSocket> activeNavAudioControlUdp =
        new java.util.concurrent.atomic.AtomicReference<>(null);
    final java.util.concurrent.atomic.AtomicReference<java.net.Socket> activeNavAudioTcp =
        new java.util.concurrent.atomic.AtomicReference<>(null);
    volatile AudioFrameSource navAudioSource;
    volatile AudioFrameSource.Factory navAudioSourceFactory;
    final java.util.concurrent.atomic.AtomicInteger navDuckRequest =
        new java.util.concurrent.atomic.AtomicInteger(0);
    volatile boolean navDuckCurrentlyDucked = false;
    volatile long navDuckStartedMs = 0L;
    volatile boolean navDuckSupported = true;

    /** Incoming call synthesized alert ringtone ({@code type=100 audioType=alert}) state. */
    volatile long alertAudioOutputFormats = 0L;
    volatile int alertAudioLatencyMs = -1;
    public final java.util.concurrent.atomic.AtomicBoolean alertRingtoneRequested =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    public final java.util.concurrent.atomic.AtomicBoolean alertRingtoneActive =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    public final java.util.concurrent.atomic.AtomicBoolean alertRingtoneTeardownPending =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    volatile long activeAlertConnId = 0L;
    final java.util.concurrent.atomic.AtomicBoolean alertRingtoneStop =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    final java.util.concurrent.atomic.AtomicReference<java.net.DatagramSocket> activeAlertUdp =
        new java.util.concurrent.atomic.AtomicReference<>(null);
    final java.util.concurrent.atomic.AtomicReference<java.net.DatagramSocket> activeAlertControlUdp =
        new java.util.concurrent.atomic.AtomicReference<>(null);
    volatile long alertRingtoneStartedElapsedMs = 0L;
    volatile AudioFrameSource alertRingtoneSource;
    volatile AudioFrameSource.Factory alertRingtoneSourceFactory;

    /** CarPlay head-unit microphone uplink ({@code type=107} / {@code type=100 speechRecognition}) state. */
    public static final int VOICE_ENGINE_SYSTEM = 0;
    public static final int VOICE_ENGINE_AMAP = 1;
    public static volatile int voiceAssistEngineMode = VOICE_ENGINE_SYSTEM;
    public static volatile boolean videoKnobPlaybackControlEnabled = true;
    public static volatile java.util.Set<String> enabledVoipPackages =
        java.util.Collections.singleton(AppCatalog.PKG_WECHAT);
    public static volatile boolean carMicUplinkEnabled = false;
    volatile CarPlayMicProtocol.MicStreamSpec micStreamSpec;
    public final java.util.concurrent.atomic.AtomicBoolean micCaptureRequested =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    public final java.util.concurrent.atomic.AtomicBoolean micCaptureActive =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    public final java.util.concurrent.atomic.AtomicBoolean micTeardownPending =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    volatile int activeMicStreamType = 0;
    volatile long activeMicConnId = 0L;

    /** CarPlay duplex telephony ({@code type=100 audioType=telephony}) state. */
    public static volatile boolean telephonyCallBridgeEnabled = true;
    public static volatile boolean voipCallBridgeEnabled = true;
    volatile CarPlayTelephonyProtocol.TelephonyStreamSpec telephonyStreamSpec;
    public final java.util.concurrent.atomic.AtomicBoolean telephonySetupRequested =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    public final java.util.concurrent.atomic.AtomicBoolean telephonyActive =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    public final java.util.concurrent.atomic.AtomicBoolean telephonyTeardownPending =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    volatile long activeTelephonyConnId = 0L;

    /** Experimental secondary cluster map ({@code type=111 / altScreen}) state. */
    public static volatile boolean clusterMapAltScreenEnabled = false;
    public static volatile boolean clusterNavCardOnly = false;
    public static volatile boolean altScreenStripSpsPps = true;
    /** Main-screen ({@code type=110}) video AV-sync delay settings. */
    public static volatile int avSyncMode = VideoSyncDelayBuffer.MODE_VIDEO_APPS_AUTO;
    public static volatile int avSyncVideoDelayMs = VideoSyncDelayBuffer.DEFAULT_VIDEO_DELAY_MS;
    public final VideoSyncDelayBuffer videoSyncDelayBuffer = new VideoSyncDelayBuffer();
    volatile boolean altScreenFeatureNegotiated = false;
    volatile boolean uiContextFeatureNegotiated = false;
    volatile boolean keepAliveSendStatsAsBody = true;
    public final java.util.concurrent.atomic.AtomicBoolean turnByTurnActive =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    volatile boolean lastSentTurnByTurnMode = false;
    public final java.util.concurrent.atomic.AtomicBoolean pendingTurnByTurnModesChanged =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    public final java.util.concurrent.atomic.AtomicBoolean primaryIsMapApp =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    public final java.util.concurrent.atomic.AtomicBoolean pendingMapsUiContext =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    volatile String lastSentUiContextUrl = null;
    volatile long lastSentUiContextMainConnId = -1L;
    volatile String lastFeedbackStatsSummary = null;
    volatile long lastFeedbackStatsLogMs = 0L;
    public volatile String altDisplayUuid;
    volatile int altDisplayWidth = 0;
    volatile int altDisplayHeight = 0;
    volatile int altDisplayFps = 30;
    public volatile int altSafeAreaX = 0;
    public volatile int altSafeAreaY = 0;
    public volatile int altSafeAreaWidth = 0;
    public volatile int altSafeAreaHeight = 0;
    public volatile ClusterMapLayout.ShowUiOptions altShowUiOptions = ClusterMapLayout.ShowUiOptions.DEFAULT;
    public final java.util.concurrent.atomic.AtomicBoolean altScreenSetupAttempted =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    final java.util.concurrent.atomic.AtomicBoolean altScreenSuggestUiSent =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    public final java.util.concurrent.atomic.AtomicBoolean altScreenShowUiReceived =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    public final java.util.concurrent.atomic.AtomicBoolean altScreenActive =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    public final java.util.concurrent.atomic.AtomicBoolean altScreenPaused =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    public final java.util.concurrent.atomic.AtomicLong altScreenPausedSinceMs =
        new java.util.concurrent.atomic.AtomicLong(0L);
    public final java.util.concurrent.atomic.AtomicBoolean altScreenIdrResetRequested =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    public final java.util.concurrent.atomic.AtomicBoolean altScreenStopRequested =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    public final java.util.concurrent.atomic.AtomicBoolean altScreenKeyFrameRequested =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    public final java.util.concurrent.atomic.AtomicBoolean altScreenReopenRequested =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    public final java.util.concurrent.atomic.AtomicBoolean altScreenReSuggestPending =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    public final java.util.concurrent.atomic.AtomicBoolean altScreenTeardownPending =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    public final java.util.concurrent.atomic.AtomicBoolean altScreenVisibleBeforePeerClose =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    public final java.util.concurrent.atomic.AtomicBoolean altScreenReturningAfterStopUi =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    private boolean persistentClusterMap;
    public volatile boolean altDisplayIsBmwCluster = false;
    final java.util.concurrent.atomic.AtomicLong clusterScene = new java.util.concurrent.atomic.AtomicLong();

    public long clusterSceneId() { return clusterScene.get(); }

    public boolean isBmwClusterDisplay() {
        return ClusterStreamCoordinator.isBmwInstrumentCluster(altDisplayUuid, altDisplayIsBmwCluster);
    }

    public boolean acceptsClusterSync(long scene, java.util.List<byte[]> units, boolean hevc) {
        return clusterScene.get() == scene && !altScreenPaused.get()
            && !altScreenStopRequested.get() && !controlClosed.get()
            && VideoSyncDelayBuffer.isIdrAccessUnit(units, hevc);
    }

    public void configureClusterLifecycle(String profileId) {
        boolean bmwClusterProfile = HeadunitProfileRegistry.PROFILE_BMW_MGU.equals(profileId)
            || HeadunitProfileRegistry.PROFILE_BMW_ID9.equals(profileId);
        persistentClusterMap = bmwClusterProfile && isBmwClusterDisplay();
    }

    public boolean updateClusterNavigation(boolean navigating) {
        boolean changed = turnByTurnActive.getAndSet(navigating) != navigating;
        if (!persistentClusterMap) return false;
        if (changed) {
            clusterScene.incrementAndGet();
            if (altScreenActive.get() && altScreenShowUiReceived.get() && !altScreenPaused.get()) {
                altScreenKeyFrameRequested.set(true);
            }
        }
        return true;
    }

    volatile boolean altScreenNavEverActive = false;
    volatile long altScreenNavEndedSinceMs = 0L;
    public final java.util.concurrent.atomic.AtomicBoolean altScreenClosedByStopUi =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    public final java.util.concurrent.atomic.AtomicBoolean altScreenTornDownOnNavEnd =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    public final java.util.concurrent.atomic.AtomicBoolean altScreenClosedByPeer =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    public final java.util.concurrent.atomic.AtomicBoolean altScreenPeerCloseTeardownPending =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    public final java.util.concurrent.atomic.AtomicInteger altScreenReconnectAttempts =
        new java.util.concurrent.atomic.AtomicInteger(0);
    public final java.util.concurrent.atomic.AtomicLong altScreenReconnectNotBeforeMs =
        new java.util.concurrent.atomic.AtomicLong(0L);
    final java.util.concurrent.atomic.AtomicInteger activeAltVideoPort =
        new java.util.concurrent.atomic.AtomicInteger(0);
    final java.util.concurrent.atomic.AtomicReference<java.net.Socket> activeAltVideoTcp =
        new java.util.concurrent.atomic.AtomicReference<>(null);
    final java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CountDownLatch> activeAltPumpExitLatch =
        new java.util.concurrent.atomic.AtomicReference<>(null);
    final java.util.concurrent.atomic.AtomicReference<VideoStreamCipher> activeAltVideoCipher =
        new java.util.concurrent.atomic.AtomicReference<>(null);
    volatile VideoFrameSource altVideoSource;
    volatile VideoFrameSource.Factory altVideoSourceFactory;
    volatile long altVideoStreamConnectionId = 0L;
    volatile String headunitModel;
    volatile String headunitManufacturer;
    volatile String headunitSourceVersion;

    /**
     * UI context requested by the car (from requestUI or changeUIContext params).
     * Null until the head unit explicitly requests a UI context transition.
     */
    final java.util.concurrent.atomic.AtomicReference<String> requestedUiUrl =
        new java.util.concurrent.atomic.AtomicReference<>(null);

    /**
     * Canonical CarPlay session UUID matching the paired AirPlay DACP identity (80B68E967D6F9AE0).
     * Head units (such as BMW MGU) reject session takeover / POST /command if the session UUID drifts.
     */
    public static final String CANONICAL_SESSION_UUID = "43C10532-7CBC-419E-9BB3-528F7D6F9AE0";

    public static final String DEFAULT_CONTROLLER_DEVICE_ID = "02:CB:48:6E:91:93";

    /**
     * Normalizes a user-supplied controller Bluetooth MAC / device ID into uppercase colon format
     * ({@code AA:BB:CC:DD:EE:FF}), rejecting placeholder or broadcast addresses.
     */
    public static String normalizeControllerDeviceId(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        StringBuilder hex = new StringBuilder(12);
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c == ':' || c == '-') {
                continue;
            }
            boolean isHex = (c >= '0' && c <= '9')
                || (c >= 'a' && c <= 'f')
                || (c >= 'A' && c <= 'F');
            if (!isHex) {
                return null;
            }
            hex.append(Character.toUpperCase(c));
        }
        if (hex.length() != 12) {
            return null;
        }
        String normalized = hex.substring(0, 2) + ":" + hex.substring(2, 4) + ":" + hex.substring(4, 6)
            + ":" + hex.substring(6, 8) + ":" + hex.substring(8, 10) + ":" + hex.substring(10, 12);
        if ("00:00:00:00:00:00".equals(normalized)
                || "02:00:00:00:00:00".equals(normalized)
                || "FF:FF:FF:FF:FF:FF".equals(normalized)) {
            return null;
        }
        return normalized;
    }

    /** Resolves a controller device ID override, falling back to {@link #DEFAULT_CONTROLLER_DEVICE_ID}. */
    public static String resolveControllerDeviceId(String raw) {
        String normalized = normalizeControllerDeviceId(raw);
        return normalized != null ? normalized : DEFAULT_CONTROLLER_DEVICE_ID;
    }

    /** Active session UUID, display UUID/geometry, device ID, and target host for clean negotiation and teardown. */
    public volatile String sessionUuid = CANONICAL_SESSION_UUID;
    volatile String activeDisplayUuid = "13997179-6b5c-4b0c-b182-4de0b4b3ff43";
    public volatile int activeDisplayWidth = H264VideoStreamer.DEFAULT_DISPLAY_WIDTH;
    public volatile int activeDisplayHeight = H264VideoStreamer.DEFAULT_DISPLAY_HEIGHT;
    volatile String deviceId = DEFAULT_CONTROLLER_DEVICE_ID;
    volatile String accessoryBluetoothId;
    volatile String targetHost;
    public volatile String userAgent = RtspMessage.USER_AGENT;
    public volatile java.util.function.IntConsumer soTimeoutSetter;
    public volatile boolean supportsSocketTimeout = false;
    volatile int lastCSeq = 50;

    /** Shared HAP key (64B SRP or 32B ECDH) and pairing mode flags negotiated for this RTSP attempt. */
    volatile byte[] hapSharedKey;
    volatile boolean hapControlActive = false;
    volatile boolean pairVerifySucceeded = false;
    volatile boolean useCarPlaySessionSetup = false;
    volatile boolean modernCarPlayFeaturesEnabled = false;
    public static volatile boolean preferHevcEnabled = false;
    public volatile boolean hevcFeatureNegotiated = false;
    volatile boolean infoNegotiatedDisplay = false;
    volatile String clientPairingId = PairingProbe.DEFAULT_PERSISTENT_PAIRING_ID;
    public volatile String localIp;
    public volatile boolean forceBaselineSingleDisplay = false;
    public volatile boolean deferStreamSetupUntilEvent = false;
    public final java.util.concurrent.atomic.AtomicBoolean pendingEventStreamSetup = new java.util.concurrent.atomic.AtomicBoolean(false);
    public volatile Runnable onSessionSetupSuccess;
    private Iap2OverAirPlayBridge iap2AirPlayBridge;

    public volatile boolean infoInitialScreenHeldByAccessory = false;
    public final java.util.concurrent.atomic.AtomicBoolean videoStreamOpenedByStartupAutoJump =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    public final java.util.concurrent.atomic.AtomicBoolean startupAutoJumpRebuildDone =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    public volatile long explicitNonMapUiContextUntilMs = 0L;

    public synchronized Iap2OverAirPlayBridge getOrCreateIap2Bridge() {
        if (iap2AirPlayBridge == null) {
            iap2AirPlayBridge = new Iap2OverAirPlayBridge(clientPairingId);
            iap2AirPlayBridge.setConsumerKeyListener(StreamSetupProbe::notifyConsumerKey);
            iap2AirPlayBridge.setVehicleLocationListener(StreamSetupProbe::notifyVehicleLocation);
        }
        return iap2AirPlayBridge;
    }

    synchronized Iap2OverAirPlayBridge getExistingIap2Bridge() {
        return iap2AirPlayBridge;
    }

    synchronized byte[] pollPendingIap2Outbound() {
        return iap2AirPlayBridge != null ? iap2AirPlayBridge.pollOutbound() : null;
    }

    /** Real keepAlivePort / alivePort negotiated from SETUP / (UDP/TCP session watchdog). */
    volatile boolean explicitKeepAlivePort = false;
    volatile String keepAlivePortSource = "default_5020";
    volatile int negotiatedKeepAlivePort = 5020;
    volatile java.net.DatagramSocket keepAliveUdpSocket;
    volatile boolean feedbackSupported = true;
    volatile int feedbackKeepAliveCount = 0;

    /** Parses a literal dotted-quad IPv4 string into an InetAddress without DNS resolution. */
    public static java.net.InetAddress parseLiteralIpv4(String ip) {
        if (ip == null) {
            return null;
        }
        String s = ip.trim();
        if (s.isEmpty()) {
            return null;
        }
        String[] parts = s.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        byte[] octets = new byte[4];
        for (int i = 0; i < 4; i++) {
            String p = parts[i];
            if (p.isEmpty() || p.length() > 3) {
                return null;
            }
            int v = 0;
            for (int j = 0; j < p.length(); j++) {
                char c = p.charAt(j);
                if (c < '0' || c > '9') {
                    return null;
                }
                v = v * 10 + (c - '0');
            }
            if (v > 255) {
                return null;
            }
            octets[i] = (byte) v;
        }
        if ((octets[0] & 0xFF) == 0 && (octets[1] & 0xFF) == 0
                && (octets[2] & 0xFF) == 0 && (octets[3] & 0xFF) == 0) {
            return null;
        }
        try {
            return java.net.InetAddress.getByAddress(octets);
        } catch (java.net.UnknownHostException ignored) {
            return null;
        }
    }

    /** Returns an InetAddress only for non-loopback, non-wildcard literal IPv4 interface addresses. */
    public static java.net.InetAddress parseNonLoopbackIpv4(String ip) {
        java.net.InetAddress addr = parseLiteralIpv4(ip);
        if (addr == null || addr.isLoopbackAddress() || addr.isAnyLocalAddress()) {
            return null;
        }
        return addr;
    }
}
