// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.List;

import dev.carbridge.probe.domain.CarDisplayLayout;
import dev.carbridge.probe.domain.CarPlayTouchMapper;
import dev.carbridge.probe.domain.ClusterMapLayout;
import dev.carbridge.probe.domain.DaemonRecoveryPolicy;
import dev.carbridge.probe.domain.H264Bitstream;
import dev.carbridge.probe.domain.HevcBitstream;
import dev.carbridge.probe.domain.Iap2RouteGuidanceHelper;
import dev.carbridge.probe.domain.ProbeSession;
import dev.carbridge.probe.domain.VideoBitrateAdapter;
import dev.carbridge.probe.domain.VideoFrameSource;
import dev.carbridge.probe.domain.VideoTestPattern;

/**
 * Android-side {@link VideoFrameSource} backed by the platform H.264 hardware encoder (MediaCodec).
 *
 * <p>This lives outside {@code domain} so protocol parsing stays Android-independent. It renders a
 * high-contrast animated Canvas frame into the encoder's {@link Surface} input (eliminating vendor
 * YUV stride/NV12 mismatch on non-16-aligned dimensions like 2732x794), then exposes the encoder's
 * SPS/PPS as an avcC configuration record and each access unit as AVCC length-prefixed NAL units.
 *
 * <p>It is strictly best-effort: if encoder creation, configuration or the first drain fails, the
 * constructor returns an instance that reports no codec config and no keyframes, and the stream
 * probes fall back cleanly to the pure-Java synthetic generator.
 */
public final class MediaCodecVideoSource implements VideoFrameSource {

    private static final String MIME = "video/avc";
    private static final String MIME_HEVC = "video/hevc";
    private static final long DEQUEUE_FIRST_TIMEOUT_US = 100_000L;
    private static final long DEQUEUE_POLL_TIMEOUT_US = DaemonRecoveryPolicy.VIDEO_DEQUEUE_POLL_TIMEOUT_US;
    private static volatile boolean highFpsMode = true;

    public static void setHighFpsMode(boolean enabled) {
        highFpsMode = enabled;
    }

    public static boolean isHighFpsMode() {
        return highFpsMode;
    }

    private static final int[] SURFACE_COLORS = new int[] {
        Color.rgb(211, 47, 47),   // Vivid Red
        Color.rgb(46, 125, 50),   // Emerald Green
        Color.rgb(21, 101, 192),  // Cobalt Blue
        Color.rgb(230, 81, 0),    // Deep Amber/Orange
    };

    private final int width;
    private final int height;
    private final boolean hevcMode;
    private final boolean attachDisplay;
    private final boolean altScreenMode;
    private boolean clusterOutputAttached;
    private long clusterSyncAfterUs;
    private final String activeMime;
    private final String codecName;
    private final MediaCodec codec;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private final ProbeSession.Log log;
    private final Paint bgPaint = new Paint();
    private final Paint borderPaint = new Paint();
    private final Paint cardPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint barPaint = new Paint();
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private Surface inputSurface;
    private byte[] codecConfig;
    private byte[] pendingFirstAccessUnit;
    private byte[] cachedIdrAccessUnit;
    private byte[] drainBuf = new byte[131072];
    private boolean firstKeyFrameDelivered;
    private long frameIndex;
    private boolean released;
    private Runnable registeredSyncFrameRequester;
    private boolean avccLogged;
    private boolean formatLogged;
    private boolean loopbackCheckLaunched;
    private boolean screenCaptureAttached;
    private int attachedDisplayGeneration = -1;
    private GlFullScreenMirrorBridge glBridge;
    private Surface attachedVirtualDisplaySurface;
    private boolean virtualDisplayAttached;
    private CarDisplayGlCompositor carCompositor;
    /** True only after {@code codec.start()} succeeded; a failed start must behave as "no encoder". */
    private boolean started;
    private int nominalConfiguredBitrateBps;
    private int activeBitrateBps;
    private volatile long droppedStaleFrames = 0L;
    private long reportedDrops;
    private int consecutiveStaleNonIdrDrops = 0;
    private boolean awaitingSyncFrameAfterDrop;
    private long lastSyncRecoveryRequestMs;

    public long getDroppedStaleFrames() {
        return droppedStaleFrames;
    }
    private static final int MAX_LOOPBACK_Y_BYTES = 16 * 1024 * 1024;

    public static boolean hasHardwareHevcEncoder() {
        try {
            android.media.MediaCodecList list = new android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS);
            for (MediaCodecInfo info : list.getCodecInfos()) {
                if (info.isEncoder() && info.isHardwareAccelerated() && supportsMime(info, MIME_HEVC)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /**
     * Attempts to create and start a hardware H.264 encoder for the given size.
     *
     * @return a usable source, or a degraded source that produces no frames when setup fails
     */
    public static MediaCodecVideoSource create(int width, int height, ProbeSession.Log log) {
        return create(width, height, log, false);
    }

    /**
     * Attempts to create and start a hardware H.264 or HEVC encoder for the given size.
     */
    public static MediaCodecVideoSource create(int width, int height, ProbeSession.Log log, boolean useHevc) {
        MediaCodecVideoSource source = new MediaCodecVideoSource(width, height, log, useHevc, true, false);
        source.start();
        return source;
    }

    /**
     * Creates an isolated secondary encoder for experimental {@code altScreen (type=111)} cluster map
     * without attaching or disturbing the primary CarPlay {@code VirtualDisplay}.
     */
    public static MediaCodecVideoSource createSecondaryAltScreen(
            int width, int height, ProbeSession.Log log, boolean useHevc) {
        MediaCodecVideoSource source = new MediaCodecVideoSource(width, height, log, useHevc, false, true);
        source.start();
        return source;
    }

    private MediaCodecVideoSource(int width, int height, ProbeSession.Log log, boolean useHevc, boolean attachDisplay, boolean altScreenMode) {
        this.width = width;
        this.height = height;
        this.log = log;
        this.attachDisplay = attachDisplay;
        this.altScreenMode = altScreenMode;
        boolean wantHevc = useHevc && hasHardwareHevcEncoder();
        String targetMime = wantHevc ? MIME_HEVC : MIME;
        MediaCodec created = null;
        String name = "none";
        try {
            MediaCodecInfo info = selectEncoder(targetMime);
            if (info == null && wantHevc) {
                wantHevc = false;
                targetMime = MIME;
                info = selectEncoder(MIME);
            }
            if (info != null) {
                name = info.getName();
                created = MediaCodec.createByCodecName(name);
            }
        } catch (Exception e) {
            created = null;
            event("MEDIACODEC_SELECT_FAILED", "class=" + e.getClass().getSimpleName() + " codec=" + name);
        }
        this.hevcMode = wantHevc && (created != null);
        this.activeMime = this.hevcMode ? MIME_HEVC : MIME;
        this.codec = created;
        this.codecName = name;
        this.borderPaint.setStyle(Paint.Style.STROKE);
        this.borderPaint.setStrokeWidth(4f);
        this.borderPaint.setColor(Color.WHITE);
    }

    private static MediaCodecInfo selectEncoder(String targetMime) {
        android.media.MediaCodecList list = new android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS);
        MediaCodecInfo fallback = null;
        for (MediaCodecInfo info : list.getCodecInfos()) {
            if (info.isEncoder() && supportsMime(info, targetMime)) {
                if (info.isHardwareAccelerated()) return info;
                if (fallback == null) fallback = info;
            }
        }
        return fallback;
    }

    private static boolean supportsMime(MediaCodecInfo info, String targetMime) {
        for (String type : info.getSupportedTypes()) {
            if (type.equalsIgnoreCase(targetMime)) return true;
        }
        return false;
    }

    private void start() {
        if (codec == null) {
            event("MEDIACODEC_UNAVAILABLE", "size=" + width + "x" + height + " fallback=synthetic");
            return;
        }
        try {
            boolean wantVirtualDisplay = attachDisplay && CarDisplayController.shouldUseVirtualDisplay();
            boolean wantScreen = attachDisplay && !wantVirtualDisplay && ScreenCaptureService.hasActiveProjection();
            String profileTier = configureEncoderWithFallback(wantVirtualDisplay || wantScreen || altScreenMode);
            int configuredBitRate = nominalBitrateBps();
            this.nominalConfiguredBitrateBps = configuredBitRate;
            this.activeBitrateBps = configuredBitRate;
            int configuredIFrameSec = altScreenMode
                ? DaemonRecoveryPolicy.CLUSTER_IFRAME_INTERVAL_SEC
                : DaemonRecoveryPolicy.VIDEO_IFRAME_INTERVAL_SEC;
            inputSurface = codec.createInputSurface();
            if (android.os.Build.VERSION.SDK_INT >= 30 && inputSurface != null) {
                try {
                    inputSurface.setFrameRate(
                        altScreenMode ? (float) VideoBitrateAdapter.CLUSTER_FPS : (highFpsMode ? 60f : 30f),
                        Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE);
                } catch (Throwable ignored) {}
            }
            codec.start();
            started = true;
            if (!altScreenMode) {
                registeredSyncFrameRequester = this::requestKeyFrame;
                CarDisplayController.setVideoSyncFrameRequester(registeredSyncFrameRequester);
            }
            if (altScreenMode && CarDisplayController.attachClusterOutputSurface(inputSurface, width, height, log)) {
                clusterOutputAttached = true;
            }
            if (wantVirtualDisplay) {
                int[] sa = CarDisplayController.getMainSafeArea();
                int scaleMode = CarDisplayController.getDisplayScaleMode();
                CarDisplayLayout.SplitGeometry splitGeo = CarDisplayLayout.computeSplitWithSafeArea(
                    width, height, true, 0,
                    CarDisplayController.isSplitScreenPrefEnabled(),
                    sa[0], sa[1], sa[2], sa[3], scaleMode);
                CarDisplayGlCompositor comp = CarDisplayGlCompositor.createSplit(inputSurface, splitGeo, log);
                if (comp != null && CarDisplayController.attachVirtualDisplaySplit(
                        comp.getVirtualDisplaySurface(),
                        comp.getSecondaryVirtualDisplaySurface(),
                        splitGeo, comp, log)) {
                    carCompositor = comp;
                    virtualDisplayAttached = true;
                    attachedDisplayGeneration = CarDisplayController.getSessionGeneration();
                    CarDisplayLayout.CardRect p = CarDisplayController.getActiveSplitGeometry() != null
                        ? CarDisplayController.getActiveSplitGeometry().activePrimaryCard()
                        : splitGeo.activePrimaryCard();
                    event("VIDEO_VDISPLAY_ACTIVE", "virtual=" + p.width + "x" + p.height
                        + " split=" + CarDisplayController.isSplitModeActive()
                        + " dockW=" + splitGeo.dockWidth + " output=" + width + "x" + height
                        + " dpi=" + splitGeo.dpi);
                } else {
                    if (comp != null) comp.release();
                    CarDisplayLayout.Geometry directGeo = CarDisplayLayout.compute(
                        width, height, false, CarDisplayController.getVirtualDisplayDpi());
                    if (CarDisplayController.attachVirtualDisplay(inputSurface, directGeo, log)) {
                        virtualDisplayAttached = true;
                        attachedDisplayGeneration = CarDisplayController.getSessionGeneration();
                        event("VIDEO_VDISPLAY_DIRECT", "virtual=" + directGeo.virtualWidth + "x" + directGeo.virtualHeight
                            + " output=" + width + "x" + height + " dpi=" + directGeo.dpi);
                    } else {
                        wantScreen = ScreenCaptureService.hasActiveProjection();
                    }
                }
            }
            if (!virtualDisplayAttached && wantScreen) {
                int[] capDims = ScreenCaptureService.computeCaptureDimensions();
                int capW = capDims[0];
                int capH = capDims[1];
                GlFullScreenMirrorBridge candidateBridge = GlFullScreenMirrorBridge.create(
                    inputSurface, width, height, capW, capH,
                    ScreenCaptureService::resolveCurrentPhoneDimensions,
                    ScreenCaptureService::getRequestedScaleMode,
                    (w, h) -> ScreenCaptureService.resizeVirtualDisplay(w, h, log),
                    log);
                if (candidateBridge != null) {
                    Surface vdSurf = candidateBridge.getVirtualDisplaySurface();
                    if (ScreenCaptureService.attachSurface(vdSurf, capW, capH, log)) {
                        glBridge = candidateBridge;
                        attachedVirtualDisplaySurface = vdSurf;
                        screenCaptureAttached = true;
                        ScreenCaptureService.setEffectiveScaleMode(ScreenCaptureService.getRequestedScaleMode());
                        event("VIDEO_GL_FULLSCREEN_ACTIVE", "capture=" + capW + "x" + capH
                            + " output=" + width + "x" + height
                            + " mode=" + ScreenCaptureService.getRequestedScaleMode());
                    } else {
                        candidateBridge.release();
                    }
                }
                if (!screenCaptureAttached) {
                    ScreenCaptureService.setEffectiveScaleMode(CarPlayTouchMapper.ScaleMode.FIT_CENTER);
                    screenCaptureAttached = ScreenCaptureService.attachSurface(inputSurface, width, height, log);
                    if (screenCaptureAttached) {
                        attachedVirtualDisplaySurface = inputSurface;
                    }
                    event("VIDEO_GL_BRIDGE_FALLBACK", "attached=" + screenCaptureAttached + " mode=FIT_CENTER");
                }
            }
            String inputTag = clusterOutputAttached
                ? "GL+ClusterMap"
                : (virtualDisplayAttached
                    ? (carCompositor != null ? "GL+CarVirtualDisplay" : "CarVirtualDisplay")
                    : (screenCaptureAttached ? (glBridge != null ? "GL+VirtualDisplay" : "VirtualDisplay") : "Surface"));
            event("MEDIACODEC_STARTED", "codec=" + codecName + " size=" + width + "x" + height
                + " mime=" + activeMime + " input=" + inputTag
                + " maxBFrames=0 profileTier=" + profileTier
                + " bitRate=" + configuredBitRate + " iFrameSec=" + configuredIFrameSec);
            if (clusterOutputAttached) {
                event("VIDEO_ALT_SCREEN_CLUSTER_ACTIVE", "仪表盘实时地图+HUD副屏已挂载 (" + width + "x" + height + " -> " + codecName + ")");
            } else if (altScreenMode) {
                event("VIDEO_ALT_SCREEN_HUD_FALLBACK", "仪表盘导航HUD直绘通道已启用 (" + width + "x" + height + " -> " + codecName + ")");
            } else if (virtualDisplayAttached) {
                event("VIDEO_VDISPLAY_MIRROR_ACTIVE", "独立车机虚拟屏已挂载 (" + width + "x" + height
                    + " -> " + codecName + "，手机本屏互不干扰)");
            } else if (screenCaptureAttached) {
                event("VIDEO_SCREEN_MIRROR_ACTIVE", "MediaProjection 实时屏幕采集已挂载 (" + width + "x" + height
                    + " mode=" + ScreenCaptureService.getEffectiveScaleMode() + " -> " + codecName + ")");
            } else {
                event("VIDEO_TEST_PATTERN", "Surface Canvas 测试图案已启用 (" + width + "x" + height
                    + "，高对比色块+帧计数+滚动进度条，由硬件 Surface 直接转 NV12 避免 stride 错位)");
            }
        } catch (Exception e) {
            started = false;
            event("MEDIACODEC_START_FAILED", "class=" + e.getClass().getSimpleName() + " codec=" + codecName + " fallback=synthetic");
            release();
        }
    }

    private int nominalBitrateBps() {
        if (altScreenMode) {
            return hevcMode
                ? VideoBitrateAdapter.CLUSTER_HEVC_TARGET_BITRATE_BPS
                : VideoBitrateAdapter.CLUSTER_TARGET_BITRATE_BPS;
        }
        if (hevcMode) {
            return highFpsMode
                ? VideoBitrateAdapter.HIGH_FPS_HEVC_TARGET_BITRATE_BPS
                : VideoBitrateAdapter.LOW_FPS_HEVC_TARGET_BITRATE_BPS;
        }
        return highFpsMode
            ? VideoBitrateAdapter.HIGH_FPS_TARGET_BITRATE_BPS
            : VideoBitrateAdapter.LOW_FPS_TARGET_BITRATE_BPS;
    }

    private MediaFormat createBaseVideoFormat(boolean wantScreen, int bitrateMode) {
        boolean hiFps = !altScreenMode && highFpsMode;
        int fps = altScreenMode ? VideoBitrateAdapter.CLUSTER_FPS : (hiFps ? 60 : 30);
        int bitRate = nominalBitrateBps();
        int iFrameSec = altScreenMode
            ? DaemonRecoveryPolicy.CLUSTER_IFRAME_INTERVAL_SEC
            : DaemonRecoveryPolicy.VIDEO_IFRAME_INTERVAL_SEC;
        long repeatAfterUs = altScreenMode ? 1_000_000L : (hiFps ? 1_500_000L : 2_000_000L);
        float maxFpsHeadroom = altScreenMode ? 26.0f : (hiFps ? 62.0f : 32.0f);

        MediaFormat format = MediaFormat.createVideoFormat(activeMime, width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitRate);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameSec);
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        }
        if (wantScreen) {
            format.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, repeatAfterUs);
            try {
                format.setFloat("max-fps-to-encoder", maxFpsHeadroom);
            } catch (Throwable ignored) {}
        }
        try {
            format.setInteger(MediaFormat.KEY_PRIORITY, 0);
            format.setInteger(MediaFormat.KEY_LATENCY, 0);
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
            }
            format.setInteger(MediaFormat.KEY_BITRATE_MODE, bitrateMode);
            format.setInteger(MediaFormat.KEY_OPERATING_RATE, fps);
        } catch (Throwable ignored) {}
        try {
            String hw = android.os.Build.HARDWARE != null ? android.os.Build.HARDWARE.toLowerCase(java.util.Locale.US) : "";
            String soc = "";
            if (android.os.Build.VERSION.SDK_INT >= 31 && android.os.Build.SOC_MANUFACTURER != null) {
                soc = android.os.Build.SOC_MANUFACTURER.toLowerCase(java.util.Locale.US);
            }
            if (hw.contains("qcom") || soc.contains("qualcomm")) {
                format.setInteger("vendor.qti-ext-enc-low-latency.enable", 1);
            }
        } catch (Throwable ignored) {}
        try {
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                // Allow crisp text/map quantization while still bounding CBR spikes on map->video cuts.
                format.setInteger(MediaFormat.KEY_VIDEO_QP_I_MIN, 16);
                format.setInteger(MediaFormat.KEY_VIDEO_QP_P_MIN, 18);
                format.setInteger(MediaFormat.KEY_VIDEO_QP_I_MAX, 40);
                format.setInteger(MediaFormat.KEY_VIDEO_QP_P_MAX, 42);
            }
        } catch (Throwable ignored) {}
        return format;
    }

    private String configureEncoderWithFallback(boolean wantScreen) {
        if (hevcMode) {
            // HEVC Tier 1: Main Profile + MainTier Level 4.1 + CBR + inline parameter sets
            try {
                MediaFormat hevcCbr = createBaseVideoFormat(
                    wantScreen, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
                hevcCbr.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain);
                hevcCbr.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel41);
                try {
                    if (android.os.Build.VERSION.SDK_INT >= 29) {
                        hevcCbr.setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1);
                    }
                } catch (Throwable ignored) {}
                codec.configure(hevcCbr, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                return "hevc_main_L41_cbr";
            } catch (Exception ignored) {
                try { codec.reset(); } catch (Exception ignoredReset) {}
            }

            // HEVC Tier 2: Main Profile + MainTier Level 4.1 + VBR
            try {
                MediaFormat hevcVbr = createBaseVideoFormat(
                    wantScreen, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
                hevcVbr.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain);
                hevcVbr.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel41);
                try {
                    if (android.os.Build.VERSION.SDK_INT >= 29) {
                        hevcVbr.setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1);
                    }
                } catch (Throwable ignored) {}
                codec.configure(hevcVbr, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                return "hevc_main_L41_vbr";
            } catch (Exception ignored) {
                try { codec.reset(); } catch (Exception ignoredReset) {}
            }

            // HEVC Tier 3: Encoder default
            MediaFormat hevcAuto = createBaseVideoFormat(
                wantScreen, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
            codec.configure(hevcAuto, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            return "hevc_auto";
        }

        // H.264 Tier 1: Baseline Profile + Level 4.2 + CBR + inline SPS/PPS on sync frames
        try {
            MediaFormat baselineCbr = createBaseVideoFormat(
                wantScreen, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
            baselineCbr.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
            baselineCbr.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel42);
            try {
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    baselineCbr.setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1);
                }
            } catch (Throwable ignored) {}
            codec.configure(baselineCbr, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            return "baseline_L42_cbr";
        } catch (Exception ignored) {
            try { codec.reset(); } catch (Exception ignoredReset) {}
        }

        // Tier 2: Baseline Profile + Level 4.2 + VBR + inline SPS/PPS on sync frames
        try {
            MediaFormat baselineVbr = createBaseVideoFormat(
                wantScreen, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
            baselineVbr.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
            baselineVbr.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel42);
            try {
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    baselineVbr.setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1);
                }
            } catch (Throwable ignored) {}
            codec.configure(baselineVbr, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            return "baseline_L42_vbr";
        } catch (Exception ignored) {
            try { codec.reset(); } catch (Exception ignoredReset) {}
        }

        // Tier 3: Main Profile + Level 4.2 + CBR
        try {
            MediaFormat mainCbr = createBaseVideoFormat(
                wantScreen, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
            mainCbr.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileMain);
            mainCbr.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel42);
            codec.configure(mainCbr, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            return "main_L42_cbr";
        } catch (Exception ignored) {
            try { codec.reset(); } catch (Exception ignoredReset) {}
        }

        // Tier 4: Encoder default (auto profile/level)
        MediaFormat autoFmt = createBaseVideoFormat(
            wantScreen, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
        codec.configure(autoFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        return "auto";
    }

    @Override
    public synchronized String describe() {
        if (codec == null || !started) return "mediacodec:none";
        if (virtualDisplayAttached) return "mediacodec:" + codecName + ":vdisplay";
        return screenCaptureAttached ? ("mediacodec:" + codecName + ":screen") : ("mediacodec:" + codecName);
    }

    @Override
    public int width() {
        return width;
    }

    @Override
    public int height() {
        return height;
    }

    /**
     * Returns the encoder's avcC record, encoding one frame if SPS/PPS have not arrived yet.
     *
     * <p>Synchronized because the video pump and the event-channel burst path share one encoder, and
     * {@link MediaCodec} instances are not safe for concurrent use.
     */
    @Override
    public synchronized byte[] codecConfig() {
        if (codecConfig != null) return codecConfig;
        // Hardware encoders may emit INFO_OUTPUT_FORMAT_CHANGED (-2) and Frame 0 IDR in the same drain pass.
        // Preserve that Frame 0 access unit so the first keyFrameNalUnits() after VideoConfig emits an IDR
        // instead of skipping ahead to Frame 1 (a P-frame).
        int maxAttempts = (screenCaptureAttached || clusterOutputAttached) ? 8 : 3;
        for (int attempt = 0; attempt < maxAttempts && codecConfig == null; attempt++) {
            byte[] au = encodeOneFrame();
            if (au != null && au.length > 0) {
                if (pendingFirstAccessUnit == null || (!isKeyFrameAccessUnit(pendingFirstAccessUnit) && isKeyFrameAccessUnit(au))) {
                    pendingFirstAccessUnit = au;
                }
            }
        }
        return codecConfig;
    }

    @Override
    public boolean isHevc() {
        return hevcMode && started && !released;
    }

    private boolean isKeyFrameAccessUnit(byte[] avcc) {
        return hevcMode ? HevcBitstream.containsHevcKeyFrameAvcc(avcc) : containsIdrNal(avcc);
    }

    private byte[] extractConfigRecord(byte[] annexB) {
        return hevcMode ? HevcBitstream.buildHvc1ConfigFromAnnexB(annexB) : buildAvcCRecordFromAnnexB(annexB);
    }

    private static boolean containsIdrNal(byte[] avcc) {
        if (avcc == null || avcc.length < 5) return false;
        List<byte[]> nals = splitAvccNalUnits(avcc);
        for (byte[] n : nals) {
            if (n != null && n.length >= 5 && (n[4] & 0x1F) == 5) {
                return true;
            }
        }
        return false;
    }

    @Override
    public synchronized List<byte[]> keyFrameNalUnits() {
        byte[] avcc = pendingFirstAccessUnit;
        if (avcc != null) {
            pendingFirstAccessUnit = null;
        } else {
            avcc = encodeOneFrame();
        }
        if (!firstKeyFrameDelivered && (avcc == null || !isKeyFrameAccessUnit(avcc))) {
            requestKeyFrame();
            requestImmediateLiveRepaint();
            for (int retry = 0; retry < 8 && (avcc == null || !isKeyFrameAccessUnit(avcc)); retry++) {
                byte[] next = encodeOneFrame(25_000L);
                if (next != null && next.length > 0) avcc = next;
            }
            if (avcc != null && isKeyFrameAccessUnit(avcc)) {
                awaitingSyncFrameAfterDrop = false;
            } else if (cachedIdrAccessUnit != null) {
                avcc = cachedIdrAccessUnit;
                awaitingSyncFrameAfterDrop = true;
                lastSyncRecoveryRequestMs = android.os.SystemClock.elapsedRealtime();
                requestKeyFrame();
                requestImmediateLiveRepaint();
            }
        }
        if (avcc == null || avcc.length == 0) {
            if (screenCaptureAttached || virtualDisplayAttached || clusterOutputAttached) {
                if (!firstKeyFrameDelivered && cachedIdrAccessUnit != null) {
                    firstKeyFrameDelivered = true;
                    awaitingSyncFrameAfterDrop = true;
                    lastSyncRecoveryRequestMs = android.os.SystemClock.elapsedRealtime();
                    requestKeyFrame();
                    requestImmediateLiveRepaint();
                    return splitAvccNalUnits(cachedIdrAccessUnit);
                }
                return Collections.emptyList();
            }
            if (cachedIdrAccessUnit != null) {
                firstKeyFrameDelivered = true;
                return splitAvccNalUnits(cachedIdrAccessUnit);
            }
            return Collections.emptyList();
        }
        firstKeyFrameDelivered = true;
        return splitAvccNalUnits(avcc);
    }

    @Override
    public synchronized List<byte[]> pollQueuedNalUnits() {
        if (!started || released || !firstKeyFrameDelivered
                || !(screenCaptureAttached || virtualDisplayAttached || clusterOutputAttached)) {
            return Collections.emptyList();
        }
        byte[] avcc = encodeOneFrame(0L);
        if (avcc == null || avcc.length == 0) {
            return Collections.emptyList();
        }
        return splitAvccNalUnits(avcc);
    }

    @Override
    public synchronized int drainAndDiscardWhilePaused() {
        if (codec == null || released || !started) {
            return 0;
        }
        int drained = 0;
        try {
            for (int poll = 0; poll < 8; poll++) {
                int outputIndex = codec.dequeueOutputBuffer(info, 0L);
                if (outputIndex >= 0) {
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0 && codecConfig == null && info.size > 0) {
                        ByteBuffer output = codec.getOutputBuffer(outputIndex);
                        if (output != null) {
                            output.position(info.offset);
                            output.limit(info.offset + info.size);
                            byte[] cfgBytes = new byte[info.size];
                            output.get(cfgBytes);
                            byte[] parsed = extractConfigRecord(cfgBytes);
                            if (parsed != null) {
                                codecConfig = parsed;
                                logAvcCReady("codecConfigPausedDrain");
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outputIndex, false);
                    drained++;
                } else if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    handleOutputFormatChanged();
                } else {
                    break;
                }
            }
        } catch (Throwable ignored) {}
        return drained;
    }

    /**
     * Renders one frame onto {@link #inputSurface} (or drains VirtualDisplay frames directly when
     * {@link #screenCaptureAttached}) and drains output (including INFO_OUTPUT_FORMAT_CHANGED).
     *
     * @return AVCC length-prefixed access-unit bytes when a non-config buffer was produced, else null
     */
    private byte[] encodeOneFrame() {
        return encodeOneFrame(DEQUEUE_POLL_TIMEOUT_US);
    }

    private byte[] encodeOneFrame(long firstPollTimeoutUs) {
        if (codec == null || inputSurface == null || released || !started) return null;
        try {
            final boolean liveSurface = screenCaptureAttached || virtualDisplayAttached || clusterOutputAttached;
            boolean framePosted = false;
            if (!liveSurface) {
                Canvas canvas = inputSurface.lockCanvas(null);
                if (canvas != null) {
                    try {
                        if (altScreenMode) {
                            drawClusterHudFallbackCanvas(canvas);
                        } else {
                            drawSurfaceTestPattern(canvas, frameIndex);
                        }
                    } finally {
                        inputSurface.unlockCanvasAndPost(canvas);
                    }
                    frameIndex++;
                    framePosted = true;
                }
            }

            byte[] accessUnit = null;
            boolean accessUnitIsKeyFrame = false;
            int staleSkippedThisPoll = 0;
            final int maxPolls = liveSurface ? 6 : 10;
            for (int poll = 0; poll < maxPolls; poll++) {
                long timeoutUs;
                if (accessUnit != null) {
                    timeoutUs = 0L;
                } else if (liveSurface) {
                    timeoutUs = (poll == 0 ? (codecConfig == null ? DEQUEUE_FIRST_TIMEOUT_US : firstPollTimeoutUs) : 0L);
                } else {
                    timeoutUs = ((poll == 0) ? DEQUEUE_FIRST_TIMEOUT_US : (framePosted ? firstPollTimeoutUs : 0L));
                }
                int outputIndex = codec.dequeueOutputBuffer(info, timeoutUs);
                if (outputIndex >= 0) {
                    ByteBuffer output = codec.getOutputBuffer(outputIndex);
                    if (output != null && info.size > 0) {
                        output.position(info.offset);
                        output.limit(info.offset + info.size);
                        if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            byte[] cfgBytes = new byte[info.size];
                            output.get(cfgBytes);
                            byte[] parsed = extractConfigRecord(cfgBytes);
                            if (parsed != null) {
                                codecConfig = parsed;
                                logAvcCReady("codecConfigBuffer");
                            }
                        } else {
                            if (clusterSyncAfterUs > 0L && info.presentationTimeUs < clusterSyncAfterUs) {
                                codec.releaseOutputBuffer(outputIndex, false);
                                continue;
                            }
                            if (drainBuf.length < info.size) {
                                drainBuf = new byte[info.size + 32768];
                            }
                            output.get(drainBuf, 0, info.size);
                            byte[] candidate = H264Bitstream.toAvccLengthPrefixed(drainBuf, 0, info.size);
                            boolean isKey = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                || isKeyFrameAccessUnit(candidate);
                            if (isKey) {
                                cachedIdrAccessUnit = candidate;
                                awaitingSyncFrameAfterDrop = false;
                            }
                            if (awaitingSyncFrameAfterDrop && !isKey) {
                                droppedStaleFrames++;
                                if (DaemonRecoveryPolicy.shouldReportStaleFrameDrops(
                                        droppedStaleFrames, reportedDrops, false)) {
                                    reportSkippedFrames(true);
                                }
                                codec.releaseOutputBuffer(outputIndex, false);
                                continue;
                            }
                            if (accessUnit != null) {
                                staleSkippedThisPoll++;
                                droppedStaleFrames++;
                            }
                            accessUnit = candidate;
                            accessUnitIsKeyFrame = isKey;
                        }
                    }
                    codec.releaseOutputBuffer(outputIndex, false);
                    if (accessUnit != null) {
                        // Never skip an IDR, synthetic pattern frame, or blocking keyframe request;
                        // for live non-blocking drains, peek ahead to drop stale queued P-frames.
                        if (!DaemonRecoveryPolicy.shouldPeekSkipStaleFrame(
                                liveSurface, accessUnitIsKeyFrame, firstPollTimeoutUs, staleSkippedThisPoll, altScreenMode)) {
                            break;
                        }
                    }
                } else if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    handleOutputFormatChanged();
                } else if (outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (accessUnit != null || !framePosted) break;
                }
            }
            if (accessUnit != null) {
                if (accessUnitIsKeyFrame) {
                    consecutiveStaleNonIdrDrops = 0;
                    awaitingSyncFrameAfterDrop = false;
                } else if (DaemonRecoveryPolicy.shouldGateNonIdrUntilSyncAfterDrop(staleSkippedThisPoll, false)) {
                    if (DaemonRecoveryPolicy.shouldReportStaleFrameDrops(
                            droppedStaleFrames, reportedDrops, false)) {
                        reportSkippedFrames(true);
                    }
                    awaitingSyncFrameAfterDrop = true;
                    consecutiveStaleNonIdrDrops = 0;
                    lastSyncRecoveryRequestMs = android.os.SystemClock.elapsedRealtime();
                    requestKeyFrameQuiet();
                    requestImmediateLiveRepaint();
                    accessUnit = null;
                }
            } else if (awaitingSyncFrameAfterDrop) {
                long nowElapsedMs = android.os.SystemClock.elapsedRealtime();
                if (nowElapsedMs - lastSyncRecoveryRequestMs >= 400L) {
                    lastSyncRecoveryRequestMs = nowElapsedMs;
                    requestKeyFrameQuiet();
                    requestImmediateLiveRepaint();
                }
            }
            maybeLaunchFirstFrameLoopbackCheck();
            return accessUnit;
        } catch (Exception e) {
            event("MEDIACODEC_ENCODE_FAILED", "class=" + e.getClass().getSimpleName());
            return null;
        }
    }

    private void drawClusterHudFallbackCanvas(Canvas canvas) {
        canvas.drawColor(Color.rgb(11, 16, 24));
        Iap2RouteGuidanceHelper.RouteGuidanceSnapshot snap = Iap2RouteGuidanceHelper.selectFresherSnapshot(
            AmapAutoNavTracker.queryCurrentSnapshot(),
            AmapLinkNavTracker.queryCurrentSnapshot(),
            CarMediaNotificationListener.queryNavNotificationSnapshot(),
            android.os.SystemClock.elapsedRealtime());
        String etaClock = (snap != null && snap.etaEpochSec > 0L)
            ? new java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(new java.util.Date(snap.etaEpochSec * 1000L))
            : new java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(new java.util.Date());
        int[] safe = CarDisplayController.getPendingClusterSafeArea();
        int sx = (safe != null && safe.length >= 4 && safe[2] > 0 && safe[3] > 0) ? safe[0] : 0;
        int sy = (safe != null && safe.length >= 4 && safe[2] > 0 && safe[3] > 0) ? safe[1] : 0;
        int sw = (safe != null && safe.length >= 4 && safe[2] > 0 && safe[3] > 0) ? safe[2] : width;
        int sh = (safe != null && safe.length >= 4 && safe[2] > 0 && safe[3] > 0) ? safe[3] : height;
        ClusterMapLayout.Layout layout = ClusterMapLayout.compute(width, height, sx, sy, sw, sh);
        ClusterMapLayout.BannerModel model = ClusterMapLayout.fromSnapshot(
            snap, true, etaClock,
            ClusterMapLayout.clusterMapLabel(CarDisplayController.getLastPrimaryPackage()));
        ClusterCanvasRenderer.drawClusterHudBanner(canvas, layout, model, true);
    }

    private void drawSurfaceTestPattern(Canvas canvas, long idx) {
        int phase = VideoTestPattern.bandPhase(idx);
        bgPaint.setColor(SURFACE_COLORS[phase % SURFACE_COLORS.length]);
        canvas.drawRect(0f, 0f, (float) width, (float) height, bgPaint);

        // Safe-area alignment border (e.g. 4px inset inside 2736x800 -> 2732x794 on BMW MGU-48).
        canvas.drawRect(6f, 6f, width - 6f, height - 6f, borderPaint);

        // Centered high-contrast card so text and motion are immediately legible on the vehicle head unit.
        float cardW = Math.min(width * 0.72f, 1600f);
        float cardH = Math.min(height * 0.42f, 320f);
        float left = (width - cardW) * 0.5f;
        float top = (height - cardH) * 0.46f;
        cardPaint.setColor(Color.argb(200, 18, 22, 28));
        canvas.drawRoundRect(new RectF(left, top, left + cardW, top + cardH), 36f, 36f, cardPaint);

        textPaint.setColor(Color.WHITE);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTextSize(64f);
        float cx = width * 0.5f;
        canvas.drawText("CarBridge H.264 Live Probe", cx, top + cardH * 0.42f, textPaint);

        textPaint.setTextSize(42f);
        textPaint.setColor(Color.rgb(200, 230, 255));
        canvas.drawText(
            width + "x" + height + " | " + VideoTestPattern.bandName(idx) + " | Frame #" + idx,
            cx,
            top + cardH * 0.75f,
            textPaint);

        // Moving bottom scan bar proves live motion independently of color cycling.
        float barW = Math.max(180f, width * 0.14f);
        float maxTravel = Math.max(1f, width - barW);
        float barX = (float) ((idx * 32L) % (long) maxTravel);
        float barTop = height - 44f;
        barPaint.setColor(Color.argb(230, 255, 255, 255));
        canvas.drawRect(barX, barTop, barX + barW, height - 12f, barPaint);
    }

    private void handleOutputFormatChanged() {
        try {
            MediaFormat outFmt = codec.getOutputFormat();
            ByteBuffer csd0 = outFmt.getByteBuffer("csd-0");
            ByteBuffer csd1 = outFmt.getByteBuffer("csd-1");
            if (codecConfig == null && csd0 != null && csd0.remaining() > 0) {
                byte[] combined = extractCsdAnnexB(csd0, csd1);
                byte[] fromFmt = extractConfigRecord(combined);
                if (fromFmt != null) {
                    codecConfig = fromFmt;
                    logAvcCReady("outputFormat");
                    maybeLaunchFirstFrameLoopbackCheck();
                }
            }
            if (!formatLogged) {
                formatLogged = true;
                int colorFmt = outFmt.containsKey(MediaFormat.KEY_COLOR_FORMAT)
                    ? outFmt.getInteger(MediaFormat.KEY_COLOR_FORMAT) : -1;
                event("MEDIACODEC_OUTPUT_FORMAT", "colorFormat=" + colorFmt
                    + " hasCsd0=" + (csd0 != null) + " hasCsd1=" + (csd1 != null));
            }
        } catch (Exception ignored) {}
    }

    private void logAvcCReady(String sourceTag) {
        if (!avccLogged && codecConfig != null) {
            avccLogged = true;
            String desc = hevcMode
                ? HevcBitstream.describeHvc1Config(codecConfig)
                : H264Bitstream.describeAvcC(codecConfig);
            event("MEDIACODEC_AVCC_READY", "from=" + sourceTag + " " + desc);
        }
    }

    private void maybeLaunchFirstFrameLoopbackCheck() {
        if (loopbackCheckLaunched || codecConfig == null || cachedIdrAccessUnit == null) {
            return;
        }
        loopbackCheckLaunched = true;
        if (hevcMode) {
            event("MEDIACODEC_LOOPBACK_CHECK", "ok=true skipped=hevc_mode");
            return;
        }
        launchFirstFrameLoopbackCheck(codecConfig.clone(), cachedIdrAccessUnit.clone());
    }

    private void launchFirstFrameLoopbackCheck(final byte[] avccCopy, final byte[] idrAvccCopy) {
        Thread checkThread = new Thread(() -> {
            long startNs = System.nanoTime();
            long deadlineNs = startNs + 400_000_000L;
            byte[][] spsPps = H264Bitstream.extractAvccSpsPpsAnnexB(avccCopy);
            byte[] annexBIdr = H264Bitstream.avccToAnnexB(idrAvccCopy);
            if (spsPps == null || annexBIdr.length == 0) {
                long ms = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
                event("MEDIACODEC_LOOPBACK_CHECK", "ok=false reason=invalid_bitstream elapsedMs=" + ms);
                return;
            }
            MediaCodec decoder = null;
            boolean reported = false;
            String failReason = "no_output_timeout";
            try {
                decoder = MediaCodec.createDecoderByType(MIME);
                MediaFormat decFmt = MediaFormat.createVideoFormat(MIME, width, height);
                decFmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
                decFmt.setByteBuffer("csd-0", ByteBuffer.wrap(spsPps[0]));
                decFmt.setByteBuffer("csd-1", ByteBuffer.wrap(spsPps[1]));
                decoder.configure(decFmt, null, null, 0);
                decoder.start();

                boolean idrQueued = false;
                boolean eosQueued = false;
                MediaCodec.BufferInfo outInfo = new MediaCodec.BufferInfo();
                for (int poll = 0; poll < 15 && System.nanoTime() < deadlineNs; poll++) {
                    if (!eosQueued) {
                        int inIdx = decoder.dequeueInputBuffer(20_000L);
                        if (inIdx >= 0) {
                            ByteBuffer inBuf = decoder.getInputBuffer(inIdx);
                            if (!idrQueued) {
                                if (inBuf == null || inBuf.remaining() < annexBIdr.length) {
                                    failReason = "input_buffer_too_small";
                                    break;
                                }
                                inBuf.clear();
                                inBuf.put(annexBIdr);
                                decoder.queueInputBuffer(inIdx, 0, annexBIdr.length, 0L, MediaCodec.BUFFER_FLAG_KEY_FRAME);
                                idrQueued = true;
                            } else {
                                decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                eosQueued = true;
                            }
                        }
                    }
                    int outIdx = decoder.dequeueOutputBuffer(outInfo, 20_000L);
                    if (outIdx >= 0) {
                        Image img = null;
                        try {
                            if (outInfo.size > 0 || (outInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) == 0) {
                                img = decoder.getOutputImage(outIdx);
                                if (img == null || img.getPlanes() == null || img.getPlanes().length == 0) {
                                    failReason = "null_output_image";
                                } else {
                                    Image.Plane yPlane = img.getPlanes()[0];
                                    ByteBuffer yBuf = yPlane.getBuffer().duplicate();
                                    int rem = yBuf.remaining();
                                    if (rem <= 0 || rem > MAX_LOOPBACK_Y_BYTES) {
                                        failReason = "y_plane_out_of_bounds";
                                    } else {
                                        byte[] yBytes = new byte[rem];
                                        yBuf.get(yBytes);
                                        VideoTestPattern.LumaStats stats = VideoTestPattern.analyzeYPlaneGrid(
                                            yBytes, img.getWidth(), img.getHeight(), yPlane.getRowStride(), yPlane.getPixelStride());
                                        long ms = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
                                        event("MEDIACODEC_LOOPBACK_CHECK",
                                            "ok=true decoded=" + img.getWidth() + "x" + img.getHeight()
                                            + " " + stats.formatSummary() + " elapsedMs=" + ms);
                                        reported = true;
                                        break;
                                    }
                                }
                            } else if ((outInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                failReason = "eos_without_frame";
                                break;
                            }
                        } finally {
                            if (img != null) {
                                try { img.close(); } catch (Exception ignored) {}
                            }
                            try { decoder.releaseOutputBuffer(outIdx, false); } catch (Exception ignored) {}
                        }
                        if ((outInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            break;
                        }
                    }
                }
            } catch (Exception e) {
                failReason = e.getClass().getSimpleName();
            } finally {
                if (decoder != null) {
                    try { decoder.stop(); } catch (Exception ignored) {}
                    try { decoder.release(); } catch (Exception ignored) {}
                }
            }
            if (!reported) {
                long ms = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
                event("MEDIACODEC_LOOPBACK_CHECK", "ok=false reason=" + failReason + " elapsedMs=" + ms);
            }
        }, "CarPlay-MediaCodec-Loopback");
        checkThread.setDaemon(true);
        checkThread.start();
    }

    private static byte[] extractCsdAnnexB(ByteBuffer csd0, ByteBuffer csd1) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        appendCsdBuffer(out, csd0);
        appendCsdBuffer(out, csd1);
        return out.toByteArray();
    }

    private static void appendCsdBuffer(java.io.ByteArrayOutputStream out, ByteBuffer buf) {
        if (buf == null) return;
        ByteBuffer dup = buf.duplicate();
        int rem = dup.remaining();
        if (rem <= 0) return;
        byte[] raw = new byte[rem];
        dup.get(raw);
        boolean hasStartCode = (rem >= 3 && raw[0] == 0 && raw[1] == 0 && (raw[2] == 1 || (rem >= 4 && raw[2] == 0 && raw[3] == 1)));
        if (!hasStartCode) {
            out.write(0);
            out.write(0);
            out.write(0);
            out.write(1);
        }
        out.write(raw, 0, raw.length);
    }

    /** Asks the encoder for an IDR on the next access unit (the head unit's {@code forceKeyFrame}). */
    @Override
    public synchronized void requestKeyFrame() {
        requestKeyFrameInternal(false);
    }

    @Override
    public synchronized void requestKeyFrameQuiet() {
        requestKeyFrameInternal(true);
    }

    private void requestKeyFrameInternal(boolean quiet) {
        if (codec == null || !started || released) return;
        try {
            android.os.Bundle params = new android.os.Bundle();
            params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            codec.setParameters(params);
            if (clusterOutputAttached) {
                if (quiet) {
                    CarDisplayController.requestClusterKeyFrameRedraw();
                } else {
                    CarDisplayController.requestClusterRedraw();
                }
            }
        } catch (Exception e) {
            event("MEDIACODEC_SYNC_REQUEST_FAILED", "class=" + e.getClass().getSimpleName());
        }
    }

    private void drainStaleOutputBuffersLocked() {
        if (codec == null || released || !started) return;
        for (int i = 0; i < 24; i++) {
            int idx;
            try {
                idx = codec.dequeueOutputBuffer(info, 0L);
            } catch (Exception e) {
                break;
            }
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                handleOutputFormatChanged();
            } else if (idx >= 0) {
                try {
                    ByteBuffer out = codec.getOutputBuffer(idx);
                    if (out != null && info.size > 0) {
                        out.position(info.offset);
                        out.limit(info.offset + info.size);
                        if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            byte[] cfgBytes = new byte[info.size];
                            out.get(cfgBytes);
                            byte[] parsed = extractConfigRecord(cfgBytes);
                            if (parsed != null) {
                                codecConfig = parsed;
                                logAvcCReady("codecConfigBuffer");
                            }
                        } else if ((info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) {
                            if (drainBuf.length < info.size) {
                                drainBuf = new byte[info.size + 32768];
                            }
                            out.get(drainBuf, 0, info.size);
                            byte[] candidate = H264Bitstream.toAvccLengthPrefixed(drainBuf, 0, info.size);
                            if (candidate != null && candidate.length > 0) {
                                cachedIdrAccessUnit = candidate;
                            }
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    try { codec.releaseOutputBuffer(idx, false); } catch (Exception ignored) {}
                }
            } else {
                break;
            }
        }
    }

    private void requestImmediateLiveRepaint() {
        if (!altScreenMode && carCompositor != null) {
            carCompositor.requestImmediateRepaint();
        }
    }

    @Override
    public synchronized boolean reattachClusterOutput() {
        return clusterOutputAttached && !released && inputSurface != null
            && CarDisplayController.attachClusterOutputSurface(inputSurface, width, height, log);
    }

    @Override
    public synchronized void prepareKeyFrameRefresh() {
        drainStaleOutputBuffersLocked();
        if (clusterOutputAttached) {
            cachedIdrAccessUnit = null;
            clusterSyncAfterUs = System.nanoTime() / 1000L;
        }
        pendingFirstAccessUnit = null;
        awaitingSyncFrameAfterDrop = false;
        consecutiveStaleNonIdrDrops = 0;
        firstKeyFrameDelivered = false;
        requestKeyFrame();
        requestImmediateLiveRepaint();
    }

    @Override
    public synchronized void onStreamReset() {
        drainStaleOutputBuffersLocked();
        pendingFirstAccessUnit = null;
        awaitingSyncFrameAfterDrop = false;
        consecutiveStaleNonIdrDrops = 0;
        firstKeyFrameDelivered = false;
        requestKeyFrame();
        requestImmediateLiveRepaint();
    }

    @Override
    public synchronized int configuredBitrateBps() {
        return (started && !released) ? nominalConfiguredBitrateBps : 0;
    }

    @Override
    public synchronized void updateBitrateBps(int bitRateBps) {
        if (codec == null || !started || released || bitRateBps <= 0 || bitRateBps == activeBitrateBps) {
            return;
        }
        try {
            android.os.Bundle params = new android.os.Bundle();
            params.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitRateBps);
            codec.setParameters(params);
            activeBitrateBps = bitRateBps;
        } catch (Exception e) {
            event("MEDIACODEC_BITRATE_UPDATE_FAILED", "class=" + e.getClass().getSimpleName());
        }
    }

    @Override
    public synchronized void release() {
        if (DaemonRecoveryPolicy.shouldReportStaleFrameDrops(
                droppedStaleFrames, reportedDrops, true)) {
            reportSkippedFrames(false);
        }
        released = true;
        if (!altScreenMode && registeredSyncFrameRequester != null) {
            CarDisplayController.clearVideoSyncFrameRequester(registeredSyncFrameRequester);
            registeredSyncFrameRequester = null;
        }
        if (clusterOutputAttached) {
            CarDisplayController.detachClusterOutputSurface(inputSurface);
            clusterOutputAttached = false;
        }
        if (virtualDisplayAttached) {
            CarDisplayController.detachAndReleaseIfGeneration(attachedDisplayGeneration, log);
            virtualDisplayAttached = false;
            attachedDisplayGeneration = -1;
        }
        // Stop encoder and release consumer inputSurface BEFORE tearing down carCompositor so any
        // GL thread blocked in eglSwapBuffers() on a full BufferQueue unblocks immediately.
        if (codec != null) {
            try { codec.stop(); } catch (Exception ignored) {}
            try { codec.release(); } catch (Exception ignored) {}
        }
        if (inputSurface != null) {
            try { inputSurface.release(); } catch (Exception ignored) {}
            inputSurface = null;
        }
        if (carCompositor != null) {
            try { carCompositor.release(); } catch (Exception ignored) {}
            carCompositor = null;
        }
        if (screenCaptureAttached) {
            if (attachedVirtualDisplaySurface != null) {
                ScreenCaptureService.detachSurface(attachedVirtualDisplaySurface);
            }
            ScreenCaptureService.setEffectiveScaleMode(CarPlayTouchMapper.ScaleMode.FIT_CENTER);
        }
        attachedVirtualDisplaySurface = null;
        screenCaptureAttached = false;
        if (glBridge != null) {
            try { glBridge.release(); } catch (Exception ignored) {}
            glBridge = null;
        }
    }

    private void reportSkippedFrames(boolean syncRequested) {
        long delta = droppedStaleFrames - reportedDrops;
        if (delta <= 0L) return;
        reportedDrops = droppedStaleFrames;
        event("VIDEO_STALE_FRAMES_DROPPED", "skipped=" + delta + " totalDropped=" + reportedDrops
            + " stream=" + (altScreenMode ? "cluster" : "main") + " idrRequested=" + syncRequested);
    }

    private void event(String stage, String detail) {
        if (log != null) log.event(stage, detail);
    }

    // ---------------------------------------------------------------------------------------------
    // Bitstream conversion delegates to the pure-Java domain helper so it stays JVM-testable.
    // Encoder output is Annex-B (start codes) while AirPlay expects AVCC length prefixes.
    // ---------------------------------------------------------------------------------------------

    /** Splits an AVCC length-prefixed access unit into individual length-prefixed NAL units. */
    static List<byte[]> splitAvccNalUnits(byte[] avcc) {
        return dev.carbridge.probe.domain.H264Bitstream.splitAvccNalUnits(avcc);
    }

    /** Converts an Annex-B (start-code) byte stream to AVCC length-prefixed NAL units. */
    static byte[] toAvccLengthPrefixed(byte[] annexB) {
        return dev.carbridge.probe.domain.H264Bitstream.toAvccLengthPrefixed(annexB);
    }

    /** Extracts raw NAL units (without start codes) from an Annex-B byte stream. */
    static List<byte[]> splitAnnexBNalUnits(byte[] data) {
        return dev.carbridge.probe.domain.H264Bitstream.splitAnnexBNalUnits(data);
    }

    /** Builds an avcC configuration record from an Annex-B SPS/PPS buffer emitted by the encoder. */
    static byte[] buildAvcCRecordFromAnnexB(byte[] spsPpsAnnexB) {
        return dev.carbridge.probe.domain.H264Bitstream.buildAvcCRecordFromAnnexB(spsPpsAnnexB);
    }
}
