// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.SystemClock;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import dev.carbridge.probe.domain.AmapTrafficLightHelper;
import dev.carbridge.probe.domain.AppCatalog;
import dev.carbridge.probe.domain.CarDisplayLayout;
import dev.carbridge.probe.domain.ClusterMapLayout;
import dev.carbridge.probe.domain.DaemonRecoveryPolicy;
import dev.carbridge.probe.domain.Iap2RouteGuidanceHelper;
import dev.carbridge.probe.domain.ProbeSession;
import dev.carbridge.probe.ui.CarUiTokens;

/**
 * EGL14/GLES20 Apple CarPlay single-VirtualDisplay split compositor combining the hardware
 * {@link android.hardware.display.VirtualDisplay} navigation canvas on the left with a
 * zero-overhead GL-cached Apple CarPlay Now-Playing Right Media Card and 168px Dock sidebar.
 */
public final class CarDisplayGlCompositor {

    private static final int EGL_RECORDABLE_ANDROID = 0x3142;
    private static final long STATIC_REPAINT_INTERVAL_MS = DaemonRecoveryPolicy.STATIC_REPAINT_INTERVAL_MS;
    private static final int MEDIA_TEX_W = 960;
    private static final int MEDIA_TEX_H = 765;
    private static final int HOME_TEX_W = 1440;
    private static final int HOME_TEX_H = 705;
    private static volatile boolean highFpsMode = true;
    private static volatile boolean adaptiveCruiseFps = true;
    private static volatile String lastVfrTierLabel = "ACTIVE/60fps";

    public static void setHighFpsMode(boolean enabled) {
        highFpsMode = enabled;
    }

    public static boolean isHighFpsMode() {
        return highFpsMode;
    }

    public static void setAdaptiveCruiseFps(boolean enabled) {
        adaptiveCruiseFps = enabled;
    }

    public static boolean isAdaptiveCruiseFps() {
        return adaptiveCruiseFps;
    }

    /** Returns the most recently evaluated VFR tier label (e.g. {@code ACTIVE/60fps}, {@code CRUISE/30fps}, {@code IDLE/8fps}). */
    public static String getCurrentVfrTierLabel() {
        return lastVfrTierLabel;
    }

    private long minFrameIntervalNs() {
        long nowNs = System.nanoTime();
        boolean activeVideo = mediaSessionVideoPlaying
            || DaemonRecoveryPolicy.isVideoPlaybackPackage(CarDisplayController.getLastPrimaryPackage());
        long sinceContentNs = lastContentFrameNs > 0L ? Math.max(0L, nowNs - lastContentFrameNs) : 0L;
        long intervalNs = DaemonRecoveryPolicy.resolveThermalCompositorFrameIntervalNs(
            highFpsMode,
            adaptiveCruiseFps,
            Math.max(0L, nowNs - lastInteractionNs),
            sinceContentNs,
            activeVideo);
        lastVfrTierLabel = DaemonRecoveryPolicy.describeCompositorVfrTier(intervalNs);
        return intervalNs;
    }

    private static final Typeface TF_BOLD = Typeface.create(Typeface.SANS_SERIF, 700, false);
    private static final Typeface TF_SEMIBOLD = Typeface.create(Typeface.SANS_SERIF, 600, false);
    private static final long FOCUS_ANIM_DURATION_NS = 90_000_000L;

    private static final String VERTEX_SHADER =
        "attribute vec2 aPosition;\n"
        + "attribute vec2 aTexCoord;\n"
        + "uniform mat4 uTexMatrix;\n"
        + "uniform float uZoom;\n"
        + "varying vec2 vTexCoord;\n"
        + "varying vec2 vLocalUv;\n"
        + "void main() {\n"
        + "  gl_Position = vec4(aPosition, 0.0, 1.0);\n"
        + "  vLocalUv = aTexCoord;\n"
        + "  vec2 zoomedUv = (aTexCoord - 0.5) / max(1.0, uZoom) + 0.5;\n"
        + "  vTexCoord = (uTexMatrix * vec4(zoomedUv, 0.0, 1.0)).xy;\n"
        + "}\n";

    private static final String FRAGMENT_SHADER =
        "#extension GL_OES_EGL_image_external : require\n"
        + "precision mediump float;\n"
        + "uniform samplerExternalOES uTexture;\n"
        + "uniform vec2 uCardSize;\n"
        + "uniform float uCornerRadius;\n"
        + "uniform vec3 uOuterBg;\n"
        + "uniform vec4 uBorderColor;\n"
        + "varying vec2 vTexCoord;\n"
        + "varying vec2 vLocalUv;\n"
        + "void main() {\n"
        + "  vec3 texColor = texture2D(uTexture, vTexCoord).rgb;\n"
        + "  if (uCornerRadius <= 0.5) {\n"
        + "    gl_FragColor = vec4(texColor, 1.0);\n"
        + "    return;\n"
        + "  }\n"
        + "  vec2 pos = vLocalUv * uCardSize;\n"
        + "  vec2 halfSize = uCardSize * 0.5;\n"
        + "  vec2 p = abs(pos - halfSize) - (halfSize - vec2(uCornerRadius));\n"
        + "  float dist = length(max(p, vec2(0.0))) + min(max(p.x, p.y), 0.0) - uCornerRadius;\n"
        + "  float edgeMask = 1.0 - smoothstep(-0.75, 0.75, dist);\n"
        + "  float innerStroke = smoothstep(-2.2, -1.0, dist);\n"
        + "  vec3 bordered = mix(texColor, uBorderColor.rgb, innerStroke * uBorderColor.a);\n"
        + "  vec3 finalRgb = mix(uOuterBg, bordered, edgeMask);\n"
        + "  gl_FragColor = vec4(finalRgb, 1.0);\n"
        + "}\n";

    private static final String FOCUS_VERTEX_SHADER =
        "attribute vec2 aPosition;\n"
        + "attribute vec2 aTexCoord;\n"
        + "varying vec2 vLocalUv;\n"
        + "void main() {\n"
        + "  gl_Position = vec4(aPosition, 0.0, 1.0);\n"
        + "  vLocalUv = aTexCoord;\n"
        + "}\n";

    private static final String FOCUS_FRAGMENT_SHADER =
        "precision mediump float;\n"
        + "uniform vec2 uQuadSize;\n"
        + "uniform vec2 uRectHalf;\n"
        + "uniform float uRadius;\n"
        + "uniform float uNight;\n"
        + "varying vec2 vLocalUv;\n"
        + "void main() {\n"
        + "  vec2 p = abs((vLocalUv - vec2(0.5)) * uQuadSize) - (uRectHalf - vec2(uRadius));\n"
        + "  float d = length(max(p, vec2(0.0))) + min(max(p.x, p.y), 0.0) - uRadius;\n"
        + "  float ringAlpha = 1.0 - smoothstep(1.8, 2.7, abs(d));\n"
        + "  float glowAlpha = (1.0 - smoothstep(0.0, 8.5, max(d, 0.0))) * 0.36;\n"
        + "  float dayOutline = (1.0 - uNight) * (1.0 - smoothstep(2.0, 3.6, abs(d + 2.4))) * 0.55;\n"
        + "  vec3 blue = vec3(0.180, 0.722, 1.0);\n"
        + "  vec3 dark = vec3(0.059, 0.090, 0.165);\n"
        + "  float alpha = clamp(max(ringAlpha, max(glowAlpha, dayOutline)), 0.0, 1.0);\n"
        + "  vec3 color = mix(blue, dark, dayOutline * (1.0 - ringAlpha));\n"
        + "  gl_FragColor = vec4(color, alpha);\n"
        + "}\n";

    private static final String DOCK_VERTEX_SHADER =
        "attribute vec2 aPosition;\n"
        + "attribute vec2 aTexCoord;\n"
        + "varying vec2 vTexCoord;\n"
        + "void main() {\n"
        + "  gl_Position = vec4(aPosition, 0.0, 1.0);\n"
        + "  vTexCoord = aTexCoord;\n"
        + "}\n";

    private static final String DOCK_FRAGMENT_SHADER =
        "precision mediump float;\n"
        + "uniform sampler2D uTexture;\n"
        + "varying vec2 vTexCoord;\n"
        + "void main() {\n"
        + "  gl_FragColor = texture2D(uTexture, vTexCoord);\n"
        + "}\n";

    private final Surface encoderInputSurface;
    private final ProbeSession.Log log;
    private volatile CarDisplayLayout.SplitGeometry splitGeo;
    private volatile float primaryZoom = 1.0f;
    private volatile int primarySurfaceWidth = 0;
    private volatile int primarySurfaceHeight = 0;

    private HandlerThread glThread;
    private Handler glHandler;
    private HandlerThread mediaThread;
    private Handler mediaHandler;
    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLConfig eglConfig;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
    private Surface clusterOutputSurface;
    private EGLSurface clusterEglSurface = EGL14.EGL_NO_SURFACE;
    private int clusterOutW = 0;
    private int clusterOutH = 0;
    private int clusterSafeX = 0;
    private int clusterSafeY = 0;
    private int clusterSafeW = 0;
    private int clusterSafeH = 0;
    private volatile boolean clusterShowEta = true;
    private volatile boolean clusterPrimaryIsMapApp = true;
    private volatile String clusterPrimaryPackage = "";
    private volatile boolean clusterCardOnlyMode = true;
    private int clusterSwitchSeq = 0;
    private Runnable pendingClusterMapRestore = null;
    private volatile String latestClusterMediaLabel = "";
    private int clusterMaxRouteRemainDisM = 0;
    private String clusterRouteKey = "";
    private int clusterOverlayTexId = 0;
    private boolean clusterOverlayTexAllocated = false;
    private Bitmap clusterOverlayBitmap;
    private int clusterOverlayBmpW = 0;
    private int clusterOverlayBmpH = 0;
    private String lastClusterOverlayFingerprint = "";
    private long lastClusterRenderNs = 0L;
    private long lastClusterSwapPtsNs = 0L;
    private static final long CLUSTER_MIN_INTERVAL_NS = DaemonRecoveryPolicy.CLUSTER_FRAME_INTERVAL_NS;

    private int oesTexPrimary;
    private int programId;
    private int aPositionLoc = -1;
    private int aTexCoordLoc = -1;
    private int uTexMatrixLoc = -1;
    private int uZoomLoc = -1;
    private int uTextureLoc = -1;
    private int uCardSizeLoc = -1;
    private int uCornerRadiusLoc = -1;
    private int uOuterBgLoc = -1;
    private int uBorderColorLoc = -1;

    private int focusProgramId;
    private int focusPosLoc = -1;
    private int focusTexLoc = -1;
    private int focusQuadSizeLoc = -1;
    private int focusRectHalfLoc = -1;
    private int focusRadiusLoc = -1;
    private int focusNightLoc = -1;

    private final float[] focusAnimStart = new float[4];
    private final float[] focusAnimTarget = new float[4];
    private long focusAnimStartNs = 0L;
    private boolean focusAnimActive = false;
    private int focusAnimLastSlot = -1;
    private boolean focusAnimScheduled = false;

    private int dockProgramId;
    private int dockTexId;
    private int mediaCardTexId;
    private int homeOverlayTexId;
    private int dockPosLoc = -1;
    private int dockTexLoc = -1;
    private int dockSamplerLoc = -1;

    private SurfaceTexture surfaceTexturePrimary;
    private Surface virtualDisplaySurface;

    private final float[] stMatrixPrimary = new float[] {
        1, 0, 0, 0,
        0, 1, 0, 0,
        0, 0, 1, 0,
        0, 0, 0, 1
    };
    private final FloatBuffer vertexBuffer;
    private final float[] quadScratch = new float[16];
    private volatile boolean released;
    private boolean hasFirstFrame;
    private boolean primaryFramePending;
    private long lastSwapPtsNs;
    private long lastRenderNs;
    private volatile long lastContentFrameNs;
    private volatile long lastInteractionNs = System.nanoTime();
    private volatile boolean nightMode = true;
    private volatile int homeFocusIndex = -1;
    private volatile int homePressedHit = CarDisplayLayout.HOME_HIT_NONE;
    private volatile int dockKnobFocusSlot = CarDisplayLayout.DOCK_SLOT_NONE;
    private volatile int knobFocusSlot = -1;
    private volatile float knobFocusLeftNorm = 0f;
    private volatile float knobFocusTopNorm = 0f;
    private volatile float knobFocusRightNorm = 0f;
    private volatile float knobFocusBottomNorm = 0f;
    private volatile boolean mediaSessionVideoPlaying = false;
    private volatile boolean mediaSessionActive = false;
    private volatile int pressedMediaAction = CarDisplayLayout.MEDIA_BTN_NONE;
    private boolean throttledRenderScheduled;
    private long lastDockMinuteBucket = -1L;
    private String lastDockStateKey = "";
    private Bitmap dockBitmap;
    private int dockBmpW = 0;
    private int dockBmpH = 0;
    private boolean dockTexAllocated = false;

    private final Object mediaBitmapLock = new Object();
    private final Bitmap[] mediaCardBitmaps = new Bitmap[3];
    private int readyMediaIdx = -1;
    private int uploadingMediaIdx = -1;
    private volatile boolean mediaCardDirty = false;
    private boolean mediaCardTexAllocated = false;
    private volatile boolean forceMediaRepaint = false;
    private final Object homeBitmapLock = new Object();
    private final Bitmap[] homeOverlayBitmaps = new Bitmap[3];
    private int readyHomeIdx = -1;
    private int uploadingHomeIdx = -1;
    private volatile boolean homeOverlayDirty = false;
    private boolean homeOverlayTexAllocated = false;
    private volatile boolean homeOverlayVisible = false;
    private volatile boolean lyricsExpanded = false;
    private String mediaPollerTrackKey = "";
    private Bitmap mediaPollerArt = null;
    private String mediaPollerVisualKey = "";
    private final SimpleDateFormat dockTimeFormat = new SimpleDateFormat("HH:mm", Locale.getDefault());
    private final SimpleDateFormat mediaClockFormat = new SimpleDateFormat("HH:mm", Locale.getDefault());
    private final SimpleDateFormat mediaDateFormat = new SimpleDateFormat("M月d日 EEEE", Locale.CHINA);

    private final CarMediaSessionTracker.Listener mediaSessionListener = () -> scheduleMediaPoll(0L);
    private final Runnable mediaPollRunnable = this::pollMediaOnWorker;
    private final Runnable homeRenderRunnable = this::renderHomeOverlayBitmapOnWorker;
    private final Runnable mediaRepaintRunnable = () -> {
        if (!released && hasFirstFrame && splitGeo.splitMode && splitGeo.supportsSplit()) {
            scheduleOrRenderLocked();
        }
    };
    private final Runnable clearMediaPressRunnable = () -> {
        if (released) return;
        if (pressedMediaAction != CarDisplayLayout.MEDIA_BTN_NONE) {
            pressedMediaAction = CarDisplayLayout.MEDIA_BTN_NONE;
            mediaPollerVisualKey = "";
            forceMediaRepaint = true;
            scheduleMediaPoll(0L);
        }
    };
    private final Runnable focusAnimRunnable = () -> {
        focusAnimScheduled = false;
        if (!released && hasFirstFrame && knobFocusSlot >= 0 && !homeOverlayVisible) {
            renderCurrentFrameLocked();
        }
    };

    private final Runnable throttledRenderRunnable = new Runnable() {
        @Override
        public void run() {
            throttledRenderScheduled = false;
            if (!released && hasFirstFrame) {
                renderCurrentFrameLocked();
            }
        }
    };

    private final Runnable staticRepaintRunnable = new Runnable() {
        @Override
        public void run() {
            if (released || glHandler == null) return;
            if (hasFirstFrame
                    && (lastRenderNs == 0L
                        || (System.nanoTime() - lastRenderNs) >= STATIC_REPAINT_INTERVAL_MS * 1_000_000L)) {
                renderCurrentFrameLocked();
            } else if (clusterEglSurface != EGL14.EGL_NO_SURFACE
                    && (lastClusterRenderNs == 0L
                        || (System.nanoTime() - lastClusterRenderNs) >= STATIC_REPAINT_INTERVAL_MS * 1_000_000L)) {
                renderClusterFrameLocked(System.nanoTime(), true);
            }
            if (!released && glHandler != null) {
                glHandler.postDelayed(this, STATIC_REPAINT_INTERVAL_MS);
            }
        }
    };

    private CarDisplayGlCompositor(
            Surface encoderInputSurface,
            CarDisplayLayout.SplitGeometry splitGeo,
            ProbeSession.Log log) {
        this.encoderInputSurface = encoderInputSurface;
        this.splitGeo = splitGeo;
        this.log = log;
        this.vertexBuffer = ByteBuffer.allocateDirect(16 * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer();
    }

    /** Legacy single-display factory kept for compatibility; wraps into SplitGeometry. */
    public static CarDisplayGlCompositor create(
            Surface encoderInputSurface,
            CarDisplayLayout.Geometry geo,
            ProbeSession.Log log) {
        if (encoderInputSurface == null || geo == null) return null;
        CarDisplayLayout.CardRect full = new CarDisplayLayout.CardRect(
            geo.dockWidth, 0, geo.virtualWidth, geo.virtualHeight);
        CarDisplayLayout.SplitGeometry sg = new CarDisplayLayout.SplitGeometry(
            geo.outW, geo.outH, geo.dockWidth, geo.dpi, false, full, null, full);
        return createSplit(encoderInputSurface, sg, log);
    }

    /** Creates an Apple CarPlay dual-card compositor (Left Primary + Right Secondary + Dock). */
    public static CarDisplayGlCompositor createSplit(
            Surface encoderInputSurface,
            CarDisplayLayout.SplitGeometry splitGeo,
            ProbeSession.Log log) {
        if (encoderInputSurface == null || splitGeo == null) return null;
        CarDisplayGlCompositor comp = new CarDisplayGlCompositor(encoderInputSurface, splitGeo, log);
        if (!comp.init()) {
            comp.release();
            return null;
        }
        return comp;
    }

    public Surface getVirtualDisplaySurface() {
        return virtualDisplaySurface;
    }

    /** Always returns {@code null} in single-VirtualDisplay split mode (Right Card is GL-rendered). */
    public Surface getSecondaryVirtualDisplaySurface() {
        return null;
    }

    public CarDisplayLayout.SplitGeometry getSplitGeometry() {
        return splitGeo;
    }

    /**
     * Attaches the secondary {@code type=111} cluster encoder input Surface to this compositor so
     * live primary map frames + turn-by-turn navigation HUD overlay are rendered at ~15 fps.
     */
    public boolean attachClusterOutputSurface(
            Surface surface,
            int outW,
            int outH,
            int safeX,
            int safeY,
            int safeW,
            int safeH,
            boolean showEta) {
        if (released || surface == null || !surface.isValid() || glHandler == null || outW <= 0 || outH <= 0) {
            return false;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        final boolean[] ok = { false };
        glHandler.post(() -> {
            try {
                if (released || eglDisplay == EGL14.EGL_NO_DISPLAY || eglConfig == null
                        || eglContext == EGL14.EGL_NO_CONTEXT) {
                    return;
                }
                destroyClusterSurfaceOnThreadLocked();
                int[] surfAttribs = new int[] { EGL14.EGL_NONE };
                EGLSurface surf = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, surfAttribs, 0);
                if (surf == null || surf == EGL14.EGL_NO_SURFACE) {
                    return;
                }
                clusterOutputSurface = surface;
                clusterEglSurface = surf;
                clusterOutW = outW;
                clusterOutH = outH;
                clusterSafeX = safeX;
                clusterSafeY = safeY;
                clusterSafeW = safeW;
                clusterSafeH = safeH;
                clusterShowEta = showEta;
                lastClusterOverlayFingerprint = "";
                lastClusterRenderNs = 0L;
                if (clusterOverlayTexId == 0 && dockProgramId != 0) {
                    int[] ct = new int[1];
                    GLES20.glGenTextures(1, ct, 0);
                    clusterOverlayTexId = ct[0];
                    if (clusterOverlayTexId != 0) {
                        configure2dTexture(clusterOverlayTexId);
                    }
                    clusterOverlayTexAllocated = false;
                }
                renderClusterFrameLocked(System.nanoTime(), true);
                ensureEglCurrentLocked();
                ok[0] = true;
            } catch (Throwable ignored) {
                destroyClusterSurfaceOnThreadLocked();
            } finally {
                latch.countDown();
            }
        });
        try {
            if (!latch.await(1500L, TimeUnit.MILLISECONDS)) {
                return false;
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return false;
        }
        return ok[0];
    }

    /** Updates cluster safe-area / {@code showETA} configuration dynamically. */
    public void updateClusterConfig(int safeX, int safeY, int safeW, int safeH, boolean showEta) {
        if (released || glHandler == null) return;
        glHandler.post(() -> {
            if (released) return;
            clusterSafeX = safeX;
            clusterSafeY = safeY;
            clusterSafeW = safeW;
            clusterSafeH = safeH;
            clusterShowEta = showEta;
            lastClusterOverlayFingerprint = "";
            if (clusterEglSurface != EGL14.EGL_NO_SURFACE) {
                renderClusterFrameLocked(System.nanoTime(), true);
                ensureEglCurrentLocked();
            }
        });
    }

    /** Pre-syncs cluster mode flags before {@link #attachClusterOutputSurface} renders its initial frame. */
    public void syncClusterStateImmediate(boolean cardOnly, boolean isMap) {
        syncClusterStateImmediate(cardOnly, isMap, clusterPrimaryPackage);
    }

    /** Pre-syncs cluster mode flags and foreground map package before initial cluster render. */
    public void syncClusterStateImmediate(boolean cardOnly, boolean isMap, String primaryPkg) {
        final String cleanPkg = primaryPkg != null ? primaryPkg : "";
        clusterCardOnlyMode = cardOnly;
        clusterPrimaryIsMapApp = isMap;
        clusterPrimaryPackage = cleanPkg;
        if (released || glHandler == null) {
            return;
        }
        glHandler.post(() -> {
            if (released) return;
            clusterSwitchSeq++;
            if (pendingClusterMapRestore != null) {
                glHandler.removeCallbacks(pendingClusterMapRestore);
                pendingClusterMapRestore = null;
            }
            clusterCardOnlyMode = cardOnly;
            clusterPrimaryIsMapApp = isMap;
            clusterPrimaryPackage = cleanPkg;
            lastClusterOverlayFingerprint = "";
        });
    }

    /** Controls whether the secondary {@code type=111} cluster stays in Style A nav-card mode. */
    public void setClusterCardOnlyMode(boolean cardOnly) {
        if (released || glHandler == null) {
            clusterCardOnlyMode = cardOnly;
            return;
        }
        glHandler.post(() -> {
            if (released) return;
            clusterCardOnlyMode = cardOnly;
            lastClusterOverlayFingerprint = "";
            if (clusterEglSurface != EGL14.EGL_NO_SURFACE) {
                renderClusterFrameLocked(System.nanoTime(), true);
                ensureEglCurrentLocked();
            }
        });
    }

    /** Controls whether the secondary {@code type=111} cluster mirrors the primary map surface. */
    public void setClusterPrimaryIsMapApp(boolean isMap) {
        setClusterPrimaryMapState(isMap, isMap ? clusterPrimaryPackage : "");
    }

    /** Updates foreground map flag and package name for cluster card-vs-live-mirror arbitration. */
    public void setClusterPrimaryMapState(boolean isMap, String primaryPkg) {
        final String cleanPkg = primaryPkg != null ? primaryPkg : "";
        if (released || glHandler == null) {
            clusterPrimaryIsMapApp = isMap;
            clusterPrimaryPackage = cleanPkg;
            return;
        }
        glHandler.post(() -> {
            if (released) return;
            final int seq = ++clusterSwitchSeq;
            if (pendingClusterMapRestore != null) {
                glHandler.removeCallbacks(pendingClusterMapRestore);
                pendingClusterMapRestore = null;
            }
            if (isMap && !clusterPrimaryIsMapApp && (!clusterCardOnlyMode || !AppCatalog.isAmapPackage(cleanPkg))) {
                // Delay switching back to live OES mirror briefly (~220ms) so the main map app
                // finishes rendering its foreground frame and avoids flashing stale non-map UI.
                Runnable restoreTask = () -> {
                    pendingClusterMapRestore = null;
                    if (released || seq != clusterSwitchSeq) return;
                    clusterPrimaryIsMapApp = true;
                    clusterPrimaryPackage = cleanPkg;
                    lastClusterOverlayFingerprint = "";
                    if (clusterEglSurface != EGL14.EGL_NO_SURFACE) {
                        renderClusterFrameLocked(System.nanoTime(), true);
                        ensureEglCurrentLocked();
                    }
                };
                pendingClusterMapRestore = restoreTask;
                glHandler.postDelayed(restoreTask, 220L);
                return;
            }
            clusterPrimaryIsMapApp = isMap;
            clusterPrimaryPackage = cleanPkg;
            lastClusterOverlayFingerprint = "";
            if (clusterEglSurface != EGL14.EGL_NO_SURFACE) {
                renderClusterFrameLocked(System.nanoTime(), true);
                ensureEglCurrentLocked();
            }
        });
    }

    /** Forces an immediate cluster GL redraw (e.g. when BMW sends {@code forceKeyFrame} or {@code showUI}). */
    public void requestClusterRedraw() {
        if (released || glHandler == null) return;
        glHandler.post(() -> {
            if (released || clusterEglSurface == EGL14.EGL_NO_SURFACE) return;
            renderClusterFrameLocked(System.nanoTime(), true);
            ensureEglCurrentLocked();
        });
    }

    /** Detaches the secondary cluster encoder input Surface cleanly on the GL thread. */
    public void detachClusterOutputSurface(Surface surface) {
        if (glHandler == null) return;
        final CountDownLatch latch = new CountDownLatch(1);
        glHandler.post(() -> {
            try {
                if (surface == null || surface == clusterOutputSurface) {
                    destroyClusterSurfaceOnThreadLocked();
                    ensureEglCurrentLocked();
                }
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(600L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private void destroyClusterSurfaceOnThreadLocked() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY && clusterEglSurface != EGL14.EGL_NO_SURFACE) {
            try {
                EGL14.eglDestroySurface(eglDisplay, clusterEglSurface);
            } catch (Throwable ignored) {}
        }
        clusterEglSurface = EGL14.EGL_NO_SURFACE;
        clusterOutputSurface = null;
        clusterOutW = 0;
        clusterOutH = 0;
        clusterOverlayTexAllocated = false;
        lastClusterOverlayFingerprint = "";
        lastClusterRenderNs = 0L;
    }

    /** Updates the OES SurfaceTexture default buffer size for density-matched VirtualDisplays. */
    public void setPrimarySurfaceBufferSize(int width, int height) {
        if (width <= 0 || height <= 0 || released) return;
        primarySurfaceWidth = width;
        primarySurfaceHeight = height;
        SurfaceTexture st = surfaceTexturePrimary;
        if (st != null) {
            try {
                st.setDefaultBufferSize(width, height);
            } catch (Throwable ignored) {}
        }
    }

    /** Switches between Left+Right Split Mode and Fullscreen Mode live without restarting apps. */
    public void setSplitMode(boolean split) {
        noteUserInteraction();
        if (released || glHandler == null) return;
        glHandler.post(() -> {
            if (released) return;
            CarDisplayLayout.SplitGeometry next = splitGeo.withSplitMode(split);
            splitGeo = next;
            if (surfaceTexturePrimary != null) {
                CarDisplayLayout.CardRect primary = next.activePrimaryCard();
                int bufW = primarySurfaceWidth > 0 ? primarySurfaceWidth : primary.width;
                int bufH = primarySurfaceHeight > 0 ? primarySurfaceHeight : primary.height;
                try {
                    surfaceTexturePrimary.setDefaultBufferSize(bufW, bufH);
                } catch (Throwable ignored) {}
            }
            lastDockMinuteBucket = -1L;
            lastDockStateKey = "";
            if (split && next.supportsSplit()) {
                mediaPollerVisualKey = "";
                forceMediaRepaint = true;
                scheduleMediaPoll(0L);
            }
            scheduleHomeOverlayRender(0L);
            renderCurrentFrameLocked();
        });
    }

    public void noteUserInteraction() {
        lastInteractionNs = System.nanoTime();
    }

    public boolean isNightMode() {
        return nightMode;
    }

    /** Switches Dock, Right Media Card, and GL Home Overlay between Night Obsidian and Daylight light themes. */
    public void setNightMode(boolean night) {
        if (this.nightMode == night || released) return;
        this.nightMode = night;
        invalidateDock();
        invalidateMediaCard();
        invalidateHomeOverlay();
    }

    public int getHomeFocusIndex() {
        return homeFocusIndex;
    }

    /** Moves the iDrive rotary focus ring inside the GL Home Overlay and refreshes the texture. */
    public void setHomeFocusIndex(int index) {
        noteUserInteraction();
        if (this.homeFocusIndex == index || released) return;
        this.homeFocusIndex = index;
        invalidateHomeOverlay();
    }

    /** Highlights the currently pressed app icon or header pill on the GL Home Overlay. */
    public void setHomePressedHit(int hit) {
        noteUserInteraction();
        if (this.homePressedHit == hit || released) return;
        this.homePressedHit = hit;
        if (homeOverlayVisible) {
            invalidateHomeOverlay();
        }
    }

    /** Updates the iDrive rotary focus ring over a projected app card (normalized 0..1 coords). */
    public void setKnobFocusNormalized(int slot, float left, float top, float right, float bottom) {
        noteUserInteraction();
        if (released) return;
        final boolean clearDock = (this.dockKnobFocusSlot != CarDisplayLayout.DOCK_SLOT_NONE);
        final float cl = Math.max(0f, Math.min(1f, left));
        final float ct = Math.max(0f, Math.min(1f, top));
        final float cr = Math.max(0f, Math.min(1f, right));
        final float cb = Math.max(0f, Math.min(1f, bottom));
        this.dockKnobFocusSlot = CarDisplayLayout.DOCK_SLOT_NONE;
        this.knobFocusSlot = slot;
        this.knobFocusLeftNorm = cl;
        this.knobFocusTopNorm = ct;
        this.knobFocusRightNorm = cr;
        this.knobFocusBottomNorm = cb;
        if (glHandler != null) {
            glHandler.post(() -> {
                if (released) return;
                if (clearDock) {
                    lastDockStateKey = "";
                }
                long nowNs = System.nanoTime();
                if (focusAnimLastSlot == slot && focusAnimLastSlot >= 0) {
                    float[] cur = resolveCurrentFocusNormLocked(nowNs);
                    focusAnimStart[0] = cur[0];
                    focusAnimStart[1] = cur[1];
                    focusAnimStart[2] = cur[2];
                    focusAnimStart[3] = cur[3];
                    focusAnimTarget[0] = cl;
                    focusAnimTarget[1] = ct;
                    focusAnimTarget[2] = cr;
                    focusAnimTarget[3] = cb;
                    focusAnimStartNs = nowNs;
                    focusAnimActive = true;
                } else {
                    focusAnimStart[0] = cl;
                    focusAnimStart[1] = ct;
                    focusAnimStart[2] = cr;
                    focusAnimStart[3] = cb;
                    focusAnimTarget[0] = cl;
                    focusAnimTarget[1] = ct;
                    focusAnimTarget[2] = cr;
                    focusAnimTarget[3] = cb;
                    focusAnimActive = false;
                }
                focusAnimLastSlot = slot;
                if (hasFirstFrame) renderCurrentFrameLocked();
            });
        }
    }

    /** Moves the iDrive rotary focus halo onto one of the Left Dock slots (or DOCK_SLOT_NONE). */
    public void setDockKnobFocusSlot(int slot) {
        noteUserInteraction();
        if (released) return;
        boolean hadAppFocus = (slot != CarDisplayLayout.DOCK_SLOT_NONE && this.knobFocusSlot >= 0);
        boolean changed = (this.dockKnobFocusSlot != slot) || hadAppFocus;
        this.dockKnobFocusSlot = slot;
        if (slot != CarDisplayLayout.DOCK_SLOT_NONE) {
            this.knobFocusSlot = -1;
            if (glHandler != null) {
                glHandler.post(() -> {
                    focusAnimActive = false;
                    focusAnimLastSlot = -1;
                    if (focusAnimScheduled && glHandler != null) {
                        glHandler.removeCallbacks(focusAnimRunnable);
                        focusAnimScheduled = false;
                    }
                });
            }
        }
        if (!changed) return;
        invalidateDock();
    }

    /** Clears both app-card and Left Dock iDrive rotary focus rings. */
    public void clearKnobFocus() {
        boolean hadApp = (this.knobFocusSlot >= 0);
        boolean hadDock = (this.dockKnobFocusSlot != CarDisplayLayout.DOCK_SLOT_NONE);
        if (!hadApp && !hadDock) return;
        this.knobFocusSlot = -1;
        this.dockKnobFocusSlot = CarDisplayLayout.DOCK_SLOT_NONE;
        if (!released && glHandler != null) {
            glHandler.post(() -> {
                if (released) return;
                focusAnimActive = false;
                focusAnimLastSlot = -1;
                if (focusAnimScheduled) {
                    glHandler.removeCallbacks(focusAnimRunnable);
                    focusAnimScheduled = false;
                }
                if (hadDock) {
                    lastDockStateKey = "";
                }
                if (hasFirstFrame) renderCurrentFrameLocked();
            });
        }
    }

    public boolean isHomeOverlayVisible() {
        return homeOverlayVisible;
    }

    /** Toggles the 0ms GL-composited Apple CarPlay 3x3 app launcher overlay over the Primary Card. */
    public void setHomeOverlayVisible(boolean visible) {
        noteUserInteraction();
        if (released) return;
        if (!visible) {
            homeFocusIndex = -1;
            homePressedHit = CarDisplayLayout.HOME_HIT_NONE;
        }
        homeOverlayVisible = visible;
        if (visible) {
            boolean needRender;
            synchronized (homeBitmapLock) {
                needRender = (readyHomeIdx < 0);
            }
            if (needRender || homeFocusIndex >= 0 || homePressedHit != CarDisplayLayout.HOME_HIT_NONE) {
                scheduleHomeOverlayRender(0L);
            }
        }
        if (glHandler != null) {
            glHandler.post(() -> {
                if (released) return;
                lastDockStateKey = "";
                renderCurrentFrameLocked();
                if (clusterEglSurface != EGL14.EGL_NO_SURFACE) {
                    renderClusterFrameLocked(System.nanoTime(), true);
                    ensureEglCurrentLocked();
                }
            });
        }
    }

    /** Re-renders the GL Home Overlay off-thread after whitelist or icon changes. */
    public void invalidateHomeOverlay() {
        if (released) return;
        scheduleHomeOverlayRender(0L);
    }

    private void scheduleHomeOverlayRender(long delayMs) {
        if (released || mediaHandler == null) return;
        mediaHandler.removeCallbacks(homeRenderRunnable);
        if (delayMs <= 0L) {
            mediaHandler.post(homeRenderRunnable);
        } else {
            mediaHandler.postDelayed(homeRenderRunnable, delayMs);
        }
    }

    /** Sets optional centered viewport zoom (1.0f..1.30f) on the Primary Left Card. */
    public void setPrimaryZoom(float zoom) {
        noteUserInteraction();
        this.primaryZoom = Math.max(1.0f, Math.min(1.30f, zoom));
        if (!released && glHandler != null && hasFirstFrame) {
            glHandler.post(() -> {
                if (!released && hasFirstFrame) renderCurrentFrameLocked();
            });
        }
    }

    /** Invalidates the Dock icon/label cache so whitelist changes show immediately. */
    public void invalidateDock() {
        if (released || glHandler == null) return;
        glHandler.post(() -> {
            if (released) return;
            lastDockMinuteBucket = -1L;
            lastDockStateKey = "";
            if (hasFirstFrame) {
                renderCurrentFrameLocked();
            }
        });
    }

    /** Returns true when a live MediaSession is currently displayed on the Right Media Card. */
    public boolean hasActiveMediaSession() {
        return mediaSessionActive;
    }

    /** Toggles full-card multi-line lyrics mode on the Right Media Card. */
    public boolean toggleLyricsExpanded() {
        boolean next = !lyricsExpanded;
        lyricsExpanded = next;
        invalidateMediaCard();
        return next;
    }

    public boolean isLyricsExpanded() {
        return lyricsExpanded;
    }

    /** Flashes 120ms tactile press feedback on the tapped Right Media Card button or pill. */
    public void flashMediaCardPress(int action) {
        if (released || action == CarDisplayLayout.MEDIA_BTN_NONE) return;
        pressedMediaAction = action;
        mediaPollerVisualKey = "";
        forceMediaRepaint = true;
        if (mediaHandler != null) {
            mediaHandler.removeCallbacks(clearMediaPressRunnable);
            scheduleMediaPoll(0L);
            mediaHandler.postDelayed(clearMediaPressRunnable, 120L);
        }
    }

    /** Refreshes the GL-rendered Right Media Card texture immediately after user controls or screen-off. */
    public void invalidateMediaCard() {
        if (released) return;
        mediaPollerVisualKey = "";
        forceMediaRepaint = true;
        scheduleMediaPoll(0L);
    }

    private void scheduleMediaPoll(long delayMs) {
        if (released || mediaHandler == null) return;
        mediaHandler.removeCallbacks(mediaPollRunnable);
        if (delayMs <= 0L) {
            mediaHandler.post(mediaPollRunnable);
        } else {
            mediaHandler.postDelayed(mediaPollRunnable, delayMs);
        }
    }

    private void pollMediaOnWorker() {
        if (released) return;
        Context ctx = CarDisplayController.getAppContext();
        CarMediaSessionTracker.NowPlayingSnapshot snap = (ctx != null)
            ? CarMediaSessionTracker.queryNowPlaying(ctx, mediaPollerTrackKey, mediaPollerArt)
            : null;
        if (snap != null) {
            mediaPollerTrackKey = snap.trackKey;
            mediaPollerArt = snap.albumArt;
        }
        CarDisplayLayout.SplitGeometry sg = splitGeo;
        long nowMs = System.currentTimeMillis();
        long minuteBucket = nowMs / 60_000L;
        boolean screenOff = CarDisplayController.isPhysicalScreenOff();
        boolean hasSession = snap != null && snap.hasSession;
        mediaSessionActive = hasSession;
        boolean hasAccess = snap == null || snap.hasAccess;
        boolean isPlaying = snap != null && snap.isPlaying;
        mediaSessionVideoPlaying = isPlaying && DaemonRecoveryPolicy.isVideoPlaybackPackage(snap.packageName);
        String nextClusterMediaLabel = "";
        if (hasSession && isPlaying && snap.title != null && !snap.title.trim().isEmpty()) {
            String t = snap.title.trim();
            String a = snap.artist != null ? snap.artist.trim() : "";
            nextClusterMediaLabel = a.isEmpty() ? t : (t + " · " + a);
        }
        boolean clusterMediaChanged = !nextClusterMediaLabel.equals(latestClusterMediaLabel);
        latestClusterMediaLabel = nextClusterMediaLabel;
        if (clusterMediaChanged && clusterEglSurface != EGL14.EGL_NO_SURFACE && glHandler != null) {
            glHandler.post(() -> {
                if (!released && clusterEglSurface != EGL14.EGL_NO_SURFACE) {
                    renderClusterFrameLocked(System.nanoTime(), false);
                    ensureEglCurrentLocked();
                }
            });
        }
        int progHalfBucket = (hasSession && snap.durationMs > 0L)
            ? Math.max(0, Math.min(50, Math.round((snap.positionMs * 50f) / snap.durationMs)))
            : 0;
        long fiveSecBucket = hasSession ? (snap.positionMs / 5000L) : 0L;
        long durMs = hasSession ? snap.durationMs : 0L;
        String trackKey = snap != null ? snap.trackKey : "";
        String lyricLine = (hasSession && isPlaying && snap.lyricLine != null) ? snap.lyricLine : "";
        boolean showLyricsPage = hasSession && lyricsExpanded;
        if (!hasSession && lyricsExpanded) {
            lyricsExpanded = false;
        }
        String lyricWinSig = "";
        if (showLyricsPage && isPlaying && snap != null && snap.lyricWindow != null) {
            StringBuilder lsb = new StringBuilder();
            for (String ln : snap.lyricWindow) {
                lsb.append(ln != null ? ln : "").append('\u001f');
            }
            lyricWinSig = lsb.toString();
        }
        boolean night = nightMode;
        int pressAction = pressedMediaAction;
        List<CarDisplayController.AppEntry> quickMusic = !hasSession
            ? CarDisplayController.getStandbyQuickMusicApps(ctx)
            : null;
        StringBuilder quickSig = new StringBuilder();
        if (quickMusic != null) {
            for (CarDisplayController.AppEntry e : quickMusic) {
                quickSig.append(e.packageName).append(',');
            }
        }

        boolean needRender;
        synchronized (mediaBitmapLock) {
            needRender = (readyMediaIdx < 0);
        }
        String vKey = minuteBucket + "|" + screenOff + "|" + night + "|" + hasSession + "|" + hasAccess + "|"
            + trackKey + "|" + isPlaying + "|" + progHalfBucket + "|" + durMs + "|" + fiveSecBucket
            + "|" + lyricLine + "|" + showLyricsPage + "|" + lyricWinSig + "|" + pressAction + "|" + quickSig;
        if (sg.splitMode && sg.supportsSplit() && (needRender || forceMediaRepaint || !vKey.equals(mediaPollerVisualKey))) {
            mediaPollerVisualKey = vKey;
            renderMediaCardBitmapOnWorker(sg, snap, nowMs, screenOff, quickMusic, pressAction);
            boolean force = forceMediaRepaint;
            forceMediaRepaint = false;
            // Piggyback onto active 60Hz VSync frames when left map/video is animating; only kick GL thread if forced or idle.
            if (hasFirstFrame && glHandler != null && sg.splitMode && sg.supportsSplit()
                    && (force || lastRenderNs == 0L || (System.nanoTime() - lastRenderNs) >= 100_000_000L)) {
                glHandler.removeCallbacks(mediaRepaintRunnable);
                glHandler.post(mediaRepaintRunnable);
            }
        }
        long nextDelayMs;
        if (!hasSession) {
            nextDelayMs = 15_000L;
        } else if (!isPlaying) {
            nextDelayMs = 4000L;
        } else if (snap.nextLyricDelayMs > 0L) {
            nextDelayMs = Math.max(80L, Math.min(2500L, snap.nextLyricDelayMs + 25L));
        } else if (dev.carbridge.probe.domain.MusicLyricsHelper.PKG_NETEASE_CLOUDMUSIC.equals(snap.packageName)
                && lyricLine.isEmpty()) {
            nextDelayMs = 1200L;
        } else {
            nextDelayMs = 2500L;
        }
        if (!released && mediaHandler != null) {
            mediaHandler.postDelayed(mediaPollRunnable, nextDelayMs);
        }
    }

    private boolean init() {
        glThread = new HandlerThread("CarBridge-VDisplay-GL", Process.THREAD_PRIORITY_DISPLAY);
        glThread.start();
        glHandler = new Handler(glThread.getLooper());

        mediaThread = new HandlerThread("CarBridge-Media-Poller", Process.THREAD_PRIORITY_BACKGROUND);
        mediaThread.start();
        mediaHandler = new Handler(mediaThread.getLooper());
        CarMediaSessionTracker.addListener(mediaSessionListener);

        final CountDownLatch latch = new CountDownLatch(1);
        final boolean[] ok = { false };
        glHandler.post(() -> {
            try {
                ok[0] = initGlOnThread();
            } catch (Throwable t) {
                if (log != null) {
                    log.event("VDISPLAY_GL_INIT_WARN", "class=" + t.getClass().getSimpleName());
                }
                ok[0] = false;
            } finally {
                latch.countDown();
            }
        });

        try {
            if (!latch.await(3000L, TimeUnit.MILLISECONDS)) {
                return false;
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return false;
        }
        if (ok[0]) {
            scheduleMediaPoll(100L);
            scheduleHomeOverlayRender(150L);
        }
        return ok[0];
    }

    private boolean initGlOnThread() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) return false;
        int[] ver = new int[2];
        if (!EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1)) return false;

        EGLConfig config = chooseEglConfig(eglDisplay);
        if (config == null) return false;
        this.eglConfig = config;

        int[] ctxAttribs = new int[] { EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE };
        eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0);
        if (eglContext == EGL14.EGL_NO_CONTEXT) return false;

        int[] surfAttribs = new int[] { EGL14.EGL_NONE };
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, config, encoderInputSurface, surfAttribs, 0);
        if (eglSurface == EGL14.EGL_NO_SURFACE) return false;

        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) return false;

        programId = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER);
        if (programId == 0) return false;
        aPositionLoc = GLES20.glGetAttribLocation(programId, "aPosition");
        aTexCoordLoc = GLES20.glGetAttribLocation(programId, "aTexCoord");
        uTexMatrixLoc = GLES20.glGetUniformLocation(programId, "uTexMatrix");
        uZoomLoc = GLES20.glGetUniformLocation(programId, "uZoom");
        uTextureLoc = GLES20.glGetUniformLocation(programId, "uTexture");
        uCardSizeLoc = GLES20.glGetUniformLocation(programId, "uCardSize");
        uCornerRadiusLoc = GLES20.glGetUniformLocation(programId, "uCornerRadius");
        uOuterBgLoc = GLES20.glGetUniformLocation(programId, "uOuterBg");
        uBorderColorLoc = GLES20.glGetUniformLocation(programId, "uBorderColor");

        focusProgramId = buildProgram(FOCUS_VERTEX_SHADER, FOCUS_FRAGMENT_SHADER);
        if (focusProgramId != 0) {
            focusPosLoc = GLES20.glGetAttribLocation(focusProgramId, "aPosition");
            focusTexLoc = GLES20.glGetAttribLocation(focusProgramId, "aTexCoord");
            focusQuadSizeLoc = GLES20.glGetUniformLocation(focusProgramId, "uQuadSize");
            focusRectHalfLoc = GLES20.glGetUniformLocation(focusProgramId, "uRectHalf");
            focusRadiusLoc = GLES20.glGetUniformLocation(focusProgramId, "uRadius");
            focusNightLoc = GLES20.glGetUniformLocation(focusProgramId, "uNight");
        }

        dockProgramId = buildProgram(DOCK_VERTEX_SHADER, DOCK_FRAGMENT_SHADER);
        if (dockProgramId != 0) {
            dockPosLoc = GLES20.glGetAttribLocation(dockProgramId, "aPosition");
            dockTexLoc = GLES20.glGetAttribLocation(dockProgramId, "aTexCoord");
            dockSamplerLoc = GLES20.glGetUniformLocation(dockProgramId, "uTexture");
            int[] dt = new int[3];
            GLES20.glGenTextures(3, dt, 0);
            dockTexId = dt[0];
            configure2dTexture(dockTexId);
            mediaCardTexId = dt[1];
            configure2dTexture(mediaCardTexId);
            homeOverlayTexId = dt[2];
            configure2dTexture(homeOverlayTexId);
        }

        CarDisplayLayout.SplitGeometry sg = splitGeo;
        CarDisplayLayout.CardRect primaryCard = sg.activePrimaryCard();

        oesTexPrimary = createOesTexture();
        surfaceTexturePrimary = new SurfaceTexture(oesTexPrimary);
        int initW = primarySurfaceWidth > 0 ? primarySurfaceWidth : primaryCard.width;
        int initH = primarySurfaceHeight > 0 ? primarySurfaceHeight : primaryCard.height;
        surfaceTexturePrimary.setDefaultBufferSize(initW, initH);
        surfaceTexturePrimary.setOnFrameAvailableListener(st -> onPrimaryFrameAvailable(), glHandler);
        virtualDisplaySurface = new Surface(surfaceTexturePrimary);

        renderInitialPlaceholderLocked();
        glHandler.postDelayed(staticRepaintRunnable, STATIC_REPAINT_INTERVAL_MS);
        return true;
    }

    private static void configure2dTexture(int texId) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
    }

    private static int createOesTexture() {
        int[] tex = new int[1];
        GLES20.glGenTextures(1, tex, 0);
        int id = tex[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, id);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0);
        return id;
    }

    private boolean ensureEglCurrentLocked() {
        if (eglDisplay == EGL14.EGL_NO_DISPLAY
                || eglSurface == EGL14.EGL_NO_SURFACE
                || eglContext == EGL14.EGL_NO_CONTEXT) {
            return false;
        }
        if (eglContext.equals(EGL14.eglGetCurrentContext())
                && eglSurface.equals(EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW))) {
            return true;
        }
        return EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext);
    }

    private void onPrimaryFrameAvailable() {
        if (released || surfaceTexturePrimary == null) return;
        primaryFramePending = true;
        hasFirstFrame = true;
        lastContentFrameNs = System.nanoTime();
        CarDisplayController.onVirtualDisplayFrameArrived(SystemClock.elapsedRealtime());
        scheduleOrRenderLocked();
    }

    /** Forces an immediate GL frame repaint on the compositor thread (e.g. unlock recovery). */
    public void requestImmediateRepaint() {
        if (released || glHandler == null) return;
        glHandler.post(() -> {
            if (!released && hasFirstFrame) {
                renderCurrentFrameLocked();
            }
        });
    }

    private void scheduleOrRenderLocked() {
        long minIntervalNs = minFrameIntervalNs();
        long nowNs = System.nanoTime();
        long elapsedNs = nowNs - lastRenderNs;
        if (lastRenderNs == 0L || elapsedNs >= minIntervalNs) {
            if (throttledRenderScheduled && glHandler != null) {
                glHandler.removeCallbacks(throttledRenderRunnable);
                throttledRenderScheduled = false;
            }
            renderCurrentFrameLocked();
        } else if (!throttledRenderScheduled && glHandler != null) {
            throttledRenderScheduled = true;
            long delayMs = Math.max(1L, (minIntervalNs - elapsedNs + 999_999L) / 1_000_000L);
            glHandler.postDelayed(throttledRenderRunnable, delayMs);
        }
    }

    private void renderInitialPlaceholderLocked() {
        try {
            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) return;
            CarDisplayLayout.SplitGeometry sg = splitGeo;
            GLES20.glViewport(0, 0, sg.outW, sg.outH);
            if (nightMode) {
                GLES20.glClearColor(0.039f, 0.051f, 0.078f, 1f);
            } else {
                GLES20.glClearColor(0.925f, 0.941f, 0.965f, 1f);
            }
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            if (sg.dockWidth > 0 && dockProgramId != 0 && dockTexId != 0) {
                maybeUpdateDockTextureLocked(sg);
                drawDockQuadLocked(sg.dockLeftNdc(), sg.dockBottomNdc(), sg.dockRightNdc(), sg.dockTopNdc());
            }
            long ptsNs = System.nanoTime();
            lastRenderNs = ptsNs;
            lastSwapPtsNs = ptsNs;
            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsNs);
            EGL14.eglSwapBuffers(eglDisplay, eglSurface);
        } catch (Throwable ignored) {}
    }

    private void renderCurrentFrameLocked() {
        if (released || surfaceTexturePrimary == null || eglDisplay == EGL14.EGL_NO_DISPLAY) return;
        try {
            if (!ensureEglCurrentLocked()) return;
            if (primaryFramePending && surfaceTexturePrimary != null) {
                primaryFramePending = false;
                try {
                    surfaceTexturePrimary.updateTexImage();
                    surfaceTexturePrimary.getTransformMatrix(stMatrixPrimary);
                } catch (Throwable ignored) {}
            }
            maybeUploadHomeOverlayTextureLocked();
            if (!hasFirstFrame && !(homeOverlayVisible && homeOverlayTexAllocated)) return;

            long renderStartNs = System.nanoTime();
            lastRenderNs = renderStartNs;
            CarDisplayLayout.SplitGeometry sg = splitGeo;

            GLES20.glViewport(0, 0, sg.outW, sg.outH);
            if (nightMode) {
                GLES20.glClearColor(0.039f, 0.051f, 0.078f, 1f);
            } else {
                GLES20.glClearColor(0.925f, 0.941f, 0.965f, 1f);
            }
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

            CarDisplayLayout.CardRect primaryCard = sg.activePrimaryCard();
            if (homeOverlayVisible && homeOverlayTexAllocated && dockProgramId != 0 && homeOverlayTexId != 0) {
                drawTextureQuadLocked(
                    homeOverlayTexId,
                    primaryCard.leftNdc(sg.outW), primaryCard.bottomNdc(sg.outH),
                    primaryCard.rightNdc(sg.outW), primaryCard.topNdc(sg.outH));
            } else if (hasFirstFrame) {
                drawCardOesLocked(
                    oesTexPrimary, stMatrixPrimary,
                    primaryCard.leftNdc(sg.outW), primaryCard.bottomNdc(sg.outH),
                    primaryCard.rightNdc(sg.outW), primaryCard.topNdc(sg.outH),
                    primaryCard.width, primaryCard.height, primaryZoom, CarUiTokens.CARD_CORNER_RADIUS_PX);
            }

            if (sg.splitMode && sg.supportsSplit() && dockProgramId != 0 && mediaCardTexId != 0) {
                maybeUploadMediaCardTextureLocked();
                if (mediaCardTexAllocated) {
                    CarDisplayLayout.CardRect secCard = sg.splitSecondaryCard;
                    drawTextureQuadLocked(
                        mediaCardTexId,
                        secCard.leftNdc(sg.outW), secCard.bottomNdc(sg.outH),
                        secCard.rightNdc(sg.outW), secCard.topNdc(sg.outH));
                }
            }

            if (sg.dockWidth > 0 && dockProgramId != 0 && dockTexId != 0) {
                maybeUpdateDockTextureLocked(sg);
                drawTextureQuadLocked(dockTexId, sg.dockLeftNdc(), sg.dockBottomNdc(), sg.dockRightNdc(), sg.dockTopNdc());
            }

            if (!homeOverlayVisible && knobFocusSlot >= 0) {
                drawKnobFocusRingLocked(sg);
            }

            // Pure monotonic swap timestamp: avoids mixing VirtualDisplay capture PTS with
            // System.nanoTime() so Qualcomm H.264 VBR rate control outputs steady 60fps.
            long ptsNs = Math.max(lastSwapPtsNs + 1_000_000L, renderStartNs);
            lastSwapPtsNs = ptsNs;
            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsNs);
            EGL14.eglSwapBuffers(eglDisplay, eglSurface);

            if (clusterEglSurface != EGL14.EGL_NO_SURFACE
                    && (lastClusterRenderNs == 0L || (renderStartNs - lastClusterRenderNs) >= CLUSTER_MIN_INTERVAL_NS)) {
                renderClusterFrameLocked(renderStartNs, false);
                ensureEglCurrentLocked();
            }
        } catch (Throwable ignored) {}
    }

    private static final class ClusterCardRenderState {
        final boolean showLiveMap;
        final boolean night;
        final Iap2RouteGuidanceHelper.RouteGuidanceSnapshot snap;
        final ClusterMapLayout.BannerModel model;
        final String secondaryText;
        final String remainTimeText;
        final String etaClock;
        final int signalColor;
        final String signalText;
        final float routeProgress;
        final String mediaLabel;
        final String standbyTitle;
        final String standbySubtitle;
        final String fingerprint;

        ClusterCardRenderState(
                boolean showLiveMap,
                boolean night,
                Iap2RouteGuidanceHelper.RouteGuidanceSnapshot snap,
                ClusterMapLayout.BannerModel model,
                String secondaryText,
                String remainTimeText,
                String etaClock,
                int signalColor,
                String signalText,
                float routeProgress,
                String mediaLabel,
                String standbyTitle,
                String standbySubtitle,
                String fingerprint) {
            this.showLiveMap = showLiveMap;
            this.night = night;
            this.snap = snap;
            this.model = model;
            this.secondaryText = secondaryText;
            this.remainTimeText = remainTimeText;
            this.etaClock = etaClock;
            this.signalColor = signalColor;
            this.signalText = signalText;
            this.routeProgress = routeProgress;
            this.mediaLabel = mediaLabel;
            this.standbyTitle = standbyTitle;
            this.standbySubtitle = standbySubtitle;
            this.fingerprint = fingerprint;
        }
    }

    private ClusterCardRenderState buildClusterCardRenderStateLocked(
            boolean showLiveMap,
            Iap2RouteGuidanceHelper.RouteGuidanceSnapshot snap) {
        String etaClock = (snap != null && snap.etaEpochSec > 0L)
            ? dockTimeFormat.format(new Date(snap.etaEpochSec * 1000L))
            : dockTimeFormat.format(new Date());
        ClusterMapLayout.BannerModel model = ClusterMapLayout.fromSnapshot(
            snap, clusterShowEta, etaClock, ClusterMapLayout.clusterMapLabel(clusterPrimaryPackage));
        boolean night = nightMode;
        if (showLiveMap) {
            String fp = "map|" + model.fingerprint + "|" + night + "|" + clusterOutW + "x" + clusterOutH
                + "|" + clusterSafeX + "," + clusterSafeY + "," + clusterSafeW + "," + clusterSafeH;
            return new ClusterCardRenderState(
                true, night, snap, model, "", "", etaClock, 0, "", 0f, "", "", "", fp);
        }

        String secondaryText = (snap != null && snap.secondaryManeuver != null)
            ? ClusterMapLayout.formatSecondaryManeuver(snap.secondaryManeuver)
            : "";
        String remainTimeText = (snap != null && snap.routeRemainTimeSec > 0)
            ? ClusterMapLayout.formatRemainTimeMinutes(snap.routeRemainTimeSec)
            : "";
        AmapTrafficLightHelper.TrafficSignal trafficSig = AmapLinkNavTracker.queryFreshTrafficSignal();
        int signalColor = trafficSig != null ? trafficSig.color : 0;
        String signalText = trafficSig != null
            ? trafficSig.formatLabel(android.os.SystemClock.elapsedRealtime())
            : "";

        float progress = 0f;
        int progBucket = 0;
        if (snap != null && snap.isActiveRoute() && snap.routeRemainDisM > 0) {
            String rKey = (snap.destinationName != null ? snap.destinationName : "")
                + "|" + (snap.sourceName != null ? snap.sourceName : "");
            if (!rKey.equals(clusterRouteKey) || snap.routeRemainDisM > clusterMaxRouteRemainDisM) {
                clusterRouteKey = rKey;
                clusterMaxRouteRemainDisM = snap.routeRemainDisM;
            }
            if (clusterMaxRouteRemainDisM > 0) {
                progress = Math.max(0.04f, Math.min(1.0f,
                    1.0f - (snap.routeRemainDisM / (float) clusterMaxRouteRemainDisM)));
                progBucket = Math.round(progress * 40f);
            }
        } else if (snap == null || !snap.isActiveRoute()) {
            clusterRouteKey = "";
            clusterMaxRouteRemainDisM = 0;
        }

        String mediaLabel = !model.activeRoute ? latestClusterMediaLabel : "";
        String standbyTitle = (clusterPrimaryIsMapApp && !AppCatalog.isAmapPackage(clusterPrimaryPackage))
            ? "地图巡航 · 仪表盘待机"
            : "高德巡航 · 仪表盘待机";
        String standbySubtitle = (clusterCardOnlyMode && clusterPrimaryIsMapApp)
            ? "仪表盘精简模式"
            : "主屏已切换至其他应用";
        String fp = "cardA|" + model.fingerprint + "|" + night + "|" + secondaryText + "|"
            + remainTimeText + "|" + signalColor + "|" + signalText + "|" + progBucket + "|"
            + standbyTitle + "|" + standbySubtitle + "|" + mediaLabel + "|" + clusterOutW + "x" + clusterOutH
            + "|" + clusterSafeX + "," + clusterSafeY + "," + clusterSafeW + "," + clusterSafeH;
        return new ClusterCardRenderState(
            false, night, snap, model, secondaryText, remainTimeText, etaClock,
            signalColor, signalText, progress, mediaLabel, standbyTitle, standbySubtitle, fp);
    }

    private void renderClusterFrameLocked(long renderNs, boolean forceRedraw) {
        if (released || clusterEglSurface == EGL14.EGL_NO_SURFACE || eglDisplay == EGL14.EGL_NO_DISPLAY
                || clusterOutW <= 0 || clusterOutH <= 0) {
            return;
        }
        Iap2RouteGuidanceHelper.RouteGuidanceSnapshot snap = Iap2RouteGuidanceHelper.selectFresherSnapshot(
            AmapAutoNavTracker.queryCurrentSnapshot(),
            AmapLinkNavTracker.queryCurrentSnapshot(),
            CarMediaNotificationListener.queryNavNotificationSnapshot(),
            android.os.SystemClock.elapsedRealtime());
        boolean hasStructuredGuidance = snap != null && snap.isActiveRoute();
        boolean showLiveMap = ClusterMapLayout.shouldShowClusterLiveMap(
            clusterCardOnlyMode,
            clusterPrimaryIsMapApp,
            clusterPrimaryPackage,
            hasStructuredGuidance,
            homeOverlayVisible,
            hasFirstFrame && surfaceTexturePrimary != null);
        if (showLiveMap) {
            if (!forceRedraw && lastClusterRenderNs != 0L && (renderNs - lastClusterRenderNs) < CLUSTER_MIN_INTERVAL_NS) {
                return;
            }
        }

        ClusterCardRenderState cardState = buildClusterCardRenderStateLocked(showLiveMap, snap);
        if (!showLiveMap) {
            boolean dirty = !clusterOverlayTexAllocated
                || !cardState.fingerprint.equals(lastClusterOverlayFingerprint);
            if (!forceRedraw && !dirty && lastClusterRenderNs != 0L
                    && (renderNs - lastClusterRenderNs) < 950_000_000L) {
                return;
            }
        }

        try {
            if (!EGL14.eglMakeCurrent(eglDisplay, clusterEglSurface, clusterEglSurface, eglContext)) {
                return;
            }
            lastClusterRenderNs = renderNs;
            GLES20.glViewport(0, 0, clusterOutW, clusterOutH);
            GLES20.glClearColor(0.020f, 0.031f, 0.051f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

            if (showLiveMap) {
                CarDisplayLayout.CardRect primaryCard = splitGeo.activePrimaryCard();
                int srcW = Math.max(1, primaryCard.width);
                int srcH = Math.max(1, primaryCard.height);
                float srcAspect = srcW / (float) srcH;
                float dstAspect = clusterOutW / (float) Math.max(1, clusterOutH);
                float ndcHalfW = srcAspect > dstAspect ? (srcAspect / dstAspect) : 1.0f;
                float ndcHalfH = srcAspect < dstAspect ? (dstAspect / srcAspect) : 1.0f;
                drawCardOesLocked(
                    oesTexPrimary, stMatrixPrimary,
                    -ndcHalfW, -ndcHalfH, ndcHalfW, ndcHalfH,
                    clusterOutW, clusterOutH, 1.0f, 0f);
            }

            if (dockProgramId != 0 && clusterOverlayTexId != 0) {
                maybeUpdateClusterOverlayTextureLocked(cardState);
                if (clusterOverlayTexAllocated) {
                    if (showLiveMap) {
                        GLES20.glEnable(GLES20.GL_BLEND);
                        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
                        drawTextureQuadLocked(clusterOverlayTexId, -1f, -1f, 1f, 1f);
                        GLES20.glDisable(GLES20.GL_BLEND);
                    } else {
                        drawTextureQuadLocked(clusterOverlayTexId, -1f, -1f, 1f, 1f);
                    }
                }
            }

            long ptsNs = Math.max(lastClusterSwapPtsNs + 1_000_000L, renderNs);
            lastClusterSwapPtsNs = ptsNs;
            EGLExt.eglPresentationTimeANDROID(eglDisplay, clusterEglSurface, ptsNs);
            EGL14.eglSwapBuffers(eglDisplay, clusterEglSurface);
        } catch (Throwable ignored) {}
    }

    private void maybeUpdateClusterOverlayTextureLocked(ClusterCardRenderState state) {
        if (state.fingerprint.equals(lastClusterOverlayFingerprint) && clusterOverlayTexAllocated) {
            return;
        }
        lastClusterOverlayFingerprint = state.fingerprint;

        int bmpW = Math.min(clusterOutW, 1280);
        int bmpH = Math.max(120, Math.round(clusterOutH * (bmpW / (float) Math.max(1, clusterOutW))));
        if (clusterOverlayBitmap == null || clusterOverlayBitmap.isRecycled()
                || clusterOverlayBmpW != bmpW || clusterOverlayBmpH != bmpH) {
            if (clusterOverlayBitmap != null && !clusterOverlayBitmap.isRecycled()) {
                clusterOverlayBitmap.recycle();
            }
            clusterOverlayBitmap = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888);
            clusterOverlayBmpW = bmpW;
            clusterOverlayBmpH = bmpH;
            clusterOverlayTexAllocated = false;
        }
        float scaleX = bmpW / (float) Math.max(1, clusterOutW);
        float scaleY = bmpH / (float) Math.max(1, clusterOutH);
        int sx = Math.round(clusterSafeX * scaleX);
        int sy = Math.round(clusterSafeY * scaleY);
        int sw = clusterSafeW > 0 ? Math.round(clusterSafeW * scaleX) : bmpW;
        int sh = clusterSafeH > 0 ? Math.round(clusterSafeH * scaleY) : bmpH;
        ClusterMapLayout.Layout layout = ClusterMapLayout.compute(bmpW, bmpH, sx, sy, sw, sh);

        Canvas canvas = new Canvas(clusterOverlayBitmap);
        canvas.drawColor(Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR);
        if (state.showLiveMap) {
            if (state.night && hasFirstFrame) {
                canvas.drawColor(Color.argb(48, 0, 0, 0));
            }
            drawClusterHudBanner(canvas, layout, state.model, state.night);
        } else {
            drawClusterStyleACard(canvas, layout, state);
        }

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, clusterOverlayTexId);
        if (!clusterOverlayTexAllocated) {
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, clusterOverlayBitmap, 0);
            clusterOverlayTexAllocated = true;
        } else {
            GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, clusterOverlayBitmap);
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
    }

    /** Renders the Style A immersive centered navigation/standby card inside {@code safeArea}. */
    static void drawClusterStyleACard(
            Canvas canvas,
            ClusterMapLayout.Layout layout,
            ClusterCardRenderState state) {
        if (canvas == null || layout == null || state == null) return;
        float vw = layout.viewW;
        float vh = layout.viewH;
        float cx = layout.safeX + layout.safeW * 0.5f;
        float cy = layout.safeY + layout.safeH * 0.5f;
        float s = Math.min(layout.safeW / 612f, layout.safeH / 526f);
        float originX = cx - 306f * s;
        float originY = layout.safeY + Math.max(0f, (layout.safeH - 526f * s) * 0.5f);

        // 1. Ambient radial gradient background centered on safeArea
        Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        bgPaint.setShader(new RadialGradient(
            cx, cy, Math.max(vw, vh) * 0.52f,
            state.night
                ? new int[] { Color.rgb(18, 32, 54), Color.rgb(11, 18, 30), Color.rgb(5, 8, 13) }
                : new int[] { Color.rgb(27, 45, 71), Color.rgb(16, 27, 44), Color.rgb(9, 16, 26) },
            new float[] { 0f, 0.55f, 1f },
            Shader.TileMode.CLAMP));
        canvas.drawRect(0f, 0f, vw, vh, bgPaint);

        // Subtle perspective horizon lines
        Paint lineP = new Paint(Paint.ANTI_ALIAS_FLAG);
        lineP.setColor(state.night ? Color.argb(15, 56, 189, 248) : Color.argb(23, 125, 211, 252));
        lineP.setStrokeWidth(Math.max(1f, 1.5f * s));
        for (int i = -3; i <= 3; i++) {
            canvas.drawLine(cx + i * 24f * s, originY + 270f * s, cx + i * 180f * s, vh, lineP);
        }

        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        if (!state.model.activeRoute) {
            // Standby / Cruise card
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(2f, 3f * s));
            p.setColor(Color.argb(115, 56, 189, 248));
            canvas.drawCircle(cx, originY + 128f * s, 34f * s, p);

            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.rgb(56, 189, 248));
            Path navTri = new Path();
            navTri.moveTo(cx, originY + 106f * s);
            navTri.lineTo(cx + 12f * s, originY + 144f * s);
            navTri.lineTo(cx, originY + 136f * s);
            navTri.lineTo(cx - 12f * s, originY + 144f * s);
            navTri.close();
            canvas.drawPath(navTri, p);

            p.setTextAlign(Paint.Align.CENTER);
            p.setTypeface(TF_BOLD);
            p.setFontFeatureSettings("tnum");
            p.setColor(Color.rgb(248, 250, 252));
            p.setTextSize(104f * s);
            canvas.drawText(state.etaClock, cx, originY + 266f * s, p);

            p.setFontFeatureSettings(null);
            p.setTypeface(Typeface.SANS_SERIF);
            p.setColor(Color.rgb(203, 213, 225));
            p.setTextSize(26f * s);
            canvas.drawText(state.standbyTitle, cx, originY + 328f * s, p);

            p.setColor(Color.rgb(100, 116, 139));
            p.setTextSize(20f * s);
            canvas.drawText(state.standbySubtitle, cx, originY + 364f * s, p);

            if (!state.mediaLabel.isEmpty()) {
                p.setTextSize(22f * s);
                String mTxt = android.text.TextUtils.ellipsize(
                    "♪  " + state.mediaLabel,
                    new android.text.TextPaint(p),
                    layout.safeW - 84f * s,
                    android.text.TextUtils.TruncateAt.END).toString();
                float mw = p.measureText(mTxt) + 52f * s;
                RectF pillRect = new RectF(cx - mw * 0.5f, originY + 422f * s, cx + mw * 0.5f, originY + 470f * s);
                p.setColor(Color.argb(18, 255, 255, 255));
                canvas.drawRoundRect(pillRect, 24f * s, 24f * s, p);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(Math.max(1f, 1.5f * s));
                p.setColor(Color.argb(36, 255, 255, 255));
                canvas.drawRoundRect(pillRect, 24f * s, 24f * s, p);
                p.setStyle(Paint.Style.FILL);
                p.setColor(Color.rgb(226, 232, 240));
                float baseY = pillRect.centerY() - (p.ascent() + p.descent()) * 0.5f;
                canvas.drawText(mTxt, cx, baseY, p);
            }
            return;
        }

        // Active navigation Style A
        // 1. Top traffic signal pill or subtitle
        if (!state.signalText.isEmpty()) {
            int dotColor;
            int bgColor;
            int borderColor;
            int txtColor;
            if (state.signalColor == AmapTrafficLightHelper.COLOR_RED) {
                dotColor = Color.rgb(239, 68, 68);
                bgColor = Color.argb(56, 239, 68, 68);
                borderColor = Color.argb(190, 248, 113, 113);
                txtColor = Color.rgb(254, 202, 202);
            } else if (state.signalColor == AmapTrafficLightHelper.COLOR_GREEN) {
                dotColor = Color.rgb(34, 197, 94);
                bgColor = Color.argb(56, 34, 197, 94);
                borderColor = Color.argb(190, 74, 222, 128);
                txtColor = Color.rgb(187, 247, 208);
            } else {
                dotColor = Color.rgb(250, 204, 21);
                bgColor = Color.argb(56, 234, 179, 8);
                borderColor = Color.argb(190, 250, 204, 21);
                txtColor = Color.rgb(254, 240, 138);
            }
            p.setTypeface(TF_SEMIBOLD);
            p.setFontFeatureSettings("tnum");
            p.setTextSize(22f * s);
            float tw = p.measureText(state.signalText);
            float pw = tw + 56f * s;
            float ph = 40f * s;
            float py = originY + 20f * s;
            RectF sigRect = new RectF(cx - pw * 0.5f, py, cx + pw * 0.5f, py + ph);
            p.setColor(bgColor);
            canvas.drawRoundRect(sigRect, ph * 0.5f, ph * 0.5f, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(1.5f, 2f * s));
            p.setColor(borderColor);
            canvas.drawRoundRect(sigRect, ph * 0.5f, ph * 0.5f, p);
            p.setStyle(Paint.Style.FILL);
            p.setColor(dotColor);
            canvas.drawCircle(sigRect.left + 22f * s, sigRect.centerY(), 7.5f * s, p);
            p.setColor(txtColor);
            p.setTextAlign(Paint.Align.LEFT);
            canvas.drawText(state.signalText, sigRect.left + 38f * s,
                sigRect.centerY() - (p.ascent() + p.descent()) * 0.5f, p);
            p.setFontFeatureSettings(null);
        } else {
            p.setTextAlign(Paint.Align.CENTER);
            p.setColor(Color.argb(190, 148, 163, 184));
            p.setTextSize(21f * s);
            canvas.drawText("实时导航指引", cx, originY + 46f * s, p);
        }

        // 2. Soft glow + Large maneuver icon + Big distance
        Paint glowP = new Paint(Paint.ANTI_ALIAS_FLAG);
        glowP.setShader(new RadialGradient(
            cx, originY + 152f * s, 110f * s,
            new int[] { Color.argb(56, 56, 189, 248), Color.argb(0, 56, 189, 248) },
            null, Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, originY + 152f * s, 110f * s, glowP);

        String[] distParts = ClusterMapLayout.splitDistance(state.snap != null ? state.snap.segRemainDisM : 0);
        p.setStyle(Paint.Style.FILL);
        p.setTypeface(TF_BOLD);
        p.setFontFeatureSettings("tnum");
        p.setTextSize(84f * s);
        float numW = p.measureText(distParts[0]);
        p.setTypeface(TF_SEMIBOLD);
        p.setTextSize(34f * s);
        float unitW = distParts[1].isEmpty() ? 0f : p.measureText(distParts[1]);
        float gapAfterIcon = 22f * s;
        float gapAfterNum = distParts[1].isEmpty() ? 0f : 8f * s;
        float iconW = 104f * s;
        float totalW = iconW + gapAfterIcon + numW + gapAfterNum + unitW;
        float startX = cx - totalW * 0.5f;

        drawManeuverGlyph(canvas, startX + iconW * 0.5f, originY + 158f * s, 52f * s, state.model.maneuverType);
        p.setTextAlign(Paint.Align.LEFT);
        p.setTypeface(TF_BOLD);
        p.setFontFeatureSettings("tnum");
        p.setColor(Color.WHITE);
        p.setTextSize(84f * s);
        canvas.drawText(distParts[0], startX + iconW + gapAfterIcon, originY + 188f * s, p);
        if (!distParts[1].isEmpty()) {
            p.setTypeface(TF_SEMIBOLD);
            p.setColor(Color.rgb(203, 213, 225));
            p.setTextSize(34f * s);
            canvas.drawText(distParts[1], startX + iconW + gapAfterIcon + numW + gapAfterNum, originY + 184f * s, p);
        }

        // 3. Prefix + Road name + Secondary maneuver
        p.setFontFeatureSettings(null);
        p.setTextAlign(Paint.Align.CENTER);
        p.setTypeface(Typeface.SANS_SERIF);
        p.setColor(Color.rgb(148, 163, 184));
        p.setTextSize(22f * s);
        String prefix = (state.snap != null && state.snap.afterRoadName != null && !state.snap.afterRoadName.trim().isEmpty())
            ? "进入" : "沿当前";
        canvas.drawText(prefix, cx, originY + 236f * s, p);

        p.setTypeface(TF_BOLD);
        p.setColor(Color.rgb(248, 250, 252));
        p.setTextSize(40f * s);
        String roadEllip = android.text.TextUtils.ellipsize(
            state.model.roadText, new android.text.TextPaint(p),
            layout.safeW - 36f * s, android.text.TextUtils.TruncateAt.END).toString();
        canvas.drawText(roadEllip, cx, originY + 282f * s, p);

        if (!state.secondaryText.isEmpty()) {
            p.setTypeface(Typeface.SANS_SERIF);
            p.setColor(Color.rgb(148, 163, 184));
            p.setTextSize(22f * s);
            canvas.drawText(state.secondaryText, cx, originY + 324f * s, p);
        }

        // 4. Centered lane-guidance pill
        if (!state.model.lanes.isEmpty()) {
            int count = state.model.lanes.size();
            float laneW = 54f * s;
            float boxW = count * laneW + 24f * s;
            float boxH = 58f * s;
            float bx = cx - boxW * 0.5f;
            float by = originY + 354f * s;
            RectF laneRect = new RectF(bx, by, bx + boxW, by + boxH);
            p.setColor(Color.argb(15, 255, 255, 255));
            canvas.drawRoundRect(laneRect, 16f * s, 16f * s, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(1f, 1.5f * s));
            p.setColor(Color.argb(30, 255, 255, 255));
            canvas.drawRoundRect(laneRect, 16f * s, 16f * s, p);
            p.setStyle(Paint.Style.FILL);
            Paint divP = new Paint(Paint.ANTI_ALIAS_FLAG);
            divP.setColor(Color.argb(30, 255, 255, 255));
            divP.setStrokeWidth(Math.max(1f, s));
            for (int i = 0; i < count; i++) {
                Iap2RouteGuidanceHelper.LaneInfo li = state.model.lanes.get(i);
                boolean good = li.status == Iap2RouteGuidanceHelper.LANE_STATUS_PREFERRED
                    || li.status == Iap2RouteGuidanceHelper.LANE_STATUS_GOOD;
                int deg = (li.angles != null && li.angles.length > 0) ? li.angles[0] : 0;
                int color = good ? Color.rgb(56, 189, 248) : Color.argb(88, 148, 163, 184);
                float lcx = bx + 12f * s + i * laneW + laneW * 0.5f;
                drawLaneArrowGlyph(canvas, lcx, by + boxH * 0.5f, 19f * s, deg, color);
                if (i < count - 1) {
                    canvas.drawLine(lcx + laneW * 0.5f, by + 12f * s, lcx + laneW * 0.5f, by + boxH - 12f * s, divP);
                }
            }
        }

        // 5. Divider + Progress bar + Bottom ETA summary
        float divY = originY + 434f * s;
        float divLeft = originX + 44f * s;
        float divRight = originX + 568f * s;
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(Math.max(1f, 1.5f * s));
        p.setColor(Color.argb(26, 255, 255, 255));
        canvas.drawLine(divLeft, divY, divRight, divY, p);
        if (state.routeProgress > 0f) {
            p.setStrokeWidth(Math.max(2f, 3f * s));
            p.setColor(Color.rgb(56, 189, 248));
            canvas.drawLine(divLeft, divY, divLeft + (divRight - divLeft) * state.routeProgress, divY, p);
        }

        p.setStyle(Paint.Style.FILL);
        p.setTextAlign(Paint.Align.CENTER);
        p.setTypeface(TF_SEMIBOLD);
        p.setFontFeatureSettings("tnum");
        p.setColor(Color.rgb(248, 250, 252));
        p.setTextSize(26f * s);
        String remDistClean = state.model.remainingText.replaceFirst("^剩余\\s*", "");
        String etaClean = state.model.etaText.replaceFirst("^预计\\s*", "");
        StringBuilder footer = new StringBuilder();
        if (!remDistClean.isEmpty()) footer.append(remDistClean);
        if (!state.remainTimeText.isEmpty()) {
            if (footer.length() > 0) footer.append("  ·  ");
            footer.append(state.remainTimeText);
        }
        if (!etaClean.isEmpty()) {
            if (footer.length() > 0) footer.append("  ·  ");
            footer.append(etaClean);
        }
        if (footer.length() > 0) {
            String footEllip = android.text.TextUtils.ellipsize(
                footer.toString(), new android.text.TextPaint(p),
                layout.safeW - 36f * s, android.text.TextUtils.TruncateAt.END).toString();
            canvas.drawText(footEllip, cx, originY + 478f * s, p);
        }
    }

    /** Renders a dark BMW CarPlay cluster navigation HUD banner inside {@code safeArea}. */
    static void drawClusterHudBanner(
            Canvas canvas,
            ClusterMapLayout.Layout layout,
            ClusterMapLayout.BannerModel model,
            boolean night) {
        if (canvas == null || layout == null || model == null) return;
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        float marginX = Math.max(12f, layout.padding);
        float barLeft = layout.safeX + marginX;
        float barRight = layout.safeX + layout.safeW - marginX;
        if (barRight <= barLeft + 80f) {
            barLeft = layout.safeX;
            barRight = layout.safeX + layout.safeW;
        }
        float bh = model.activeRoute
            ? Math.max(76f, layout.bannerHeight)
            : Math.max(46f, layout.bannerHeight * 0.65f);
        float top = layout.topBanner ? (layout.safeY + 10f) : (layout.safeY + layout.safeH - bh - 10f);
        float bottom = top + bh;
        RectF barRect = new RectF(barLeft, top, barRight, bottom);

        p.setStyle(Paint.Style.FILL);
        p.setColor(night ? Color.argb(220, 12, 18, 28) : Color.argb(228, 17, 24, 39));
        canvas.drawRoundRect(barRect, 20f, 20f, p);

        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(2f);
        p.setColor(Color.argb(64, 255, 255, 255));
        canvas.drawRoundRect(barRect, 20f, 20f, p);
        p.setStyle(Paint.Style.FILL);

        if (!model.activeRoute) {
            p.setColor(Color.rgb(226, 232, 240));
            p.setTextSize(Math.max(20f, bh * 0.45f));
            float baseY = top + bh * 0.5f - (p.ascent() + p.descent()) * 0.5f;
            canvas.drawText(model.roadText, barLeft + 22f, baseY, p);
            if (!model.etaText.isEmpty()) {
                p.setTextAlign(Paint.Align.RIGHT);
                p.setColor(Color.rgb(148, 163, 184));
                canvas.drawText(model.etaText, barRight - 22f, baseY, p);
            }
            return;
        }

        float iconSize = bh * 0.58f;
        float iconCx = barLeft + 22f + iconSize * 0.5f;
        float iconCy = top + bh * 0.5f;
        drawManeuverGlyph(canvas, iconCx, iconCy, iconSize * 0.45f, model.maneuverType);

        float rightReserve = 0f;
        if (!model.etaText.isEmpty() || !model.remainingText.isEmpty()) {
            p.setTextAlign(Paint.Align.RIGHT);
            p.setTypeface(TF_SEMIBOLD);
            p.setFontFeatureSettings("tnum");
            p.setColor(Color.rgb(226, 232, 240));
            p.setTextSize(Math.max(18f, bh * 0.28f));
            if (!model.etaText.isEmpty()) {
                canvas.drawText(model.etaText, barRight - 20f, top + bh * 0.42f, p);
                rightReserve = Math.max(rightReserve, p.measureText(model.etaText));
            }
            if (!model.remainingText.isEmpty()) {
                p.setColor(Color.rgb(148, 163, 184));
                canvas.drawText(model.remainingText, barRight - 20f, top + bh * 0.78f, p);
                rightReserve = Math.max(rightReserve, p.measureText(model.remainingText));
            }
            rightReserve += 36f;
        }

        float textLeft = barLeft + 34f + iconSize;
        float availW = Math.max(80f, barRight - rightReserve - textLeft - 16f);
        p.setTextAlign(Paint.Align.LEFT);
        p.setTypeface(TF_BOLD);
        p.setFontFeatureSettings("tnum");
        p.setColor(Color.WHITE);
        p.setTextSize(Math.max(24f, bh * 0.40f));
        canvas.drawText(model.distanceText, textLeft, top + bh * 0.45f, p);
        float distW = p.measureText(model.distanceText) + 16f;

        p.setTypeface(Typeface.SANS_SERIF);
        p.setFontFeatureSettings(null);
        p.setColor(Color.rgb(203, 213, 225));
        p.setTextSize(Math.max(18f, bh * 0.28f));
        float roadAvail = Math.max(60f, availW - distW);
        CharSequence roadEllip = android.text.TextUtils.ellipsize(
            model.roadText, new android.text.TextPaint(p), roadAvail, android.text.TextUtils.TruncateAt.END);
        canvas.drawText(roadEllip.toString(), textLeft + distW, top + bh * 0.44f, p);

        if (!model.lanes.isEmpty()) {
            float laneCy = top + bh * 0.74f;
            float laneX = textLeft;
            float laneSize = Math.max(18f, bh * 0.25f);
            float laneGap = 10f;
            for (int i = 0; i < model.lanes.size() && (laneX + laneSize) < (textLeft + availW); i++) {
                Iap2RouteGuidanceHelper.LaneInfo li = model.lanes.get(i);
                boolean good = li.status == Iap2RouteGuidanceHelper.LANE_STATUS_PREFERRED
                    || li.status == Iap2RouteGuidanceHelper.LANE_STATUS_GOOD;
                int deg = (li.angles != null && li.angles.length > 0) ? li.angles[0] : 0;
                int color = good ? Color.rgb(48, 209, 88) : Color.argb(98, 203, 213, 225);
                drawLaneArrowGlyph(canvas, laneX + laneSize * 0.5f, laneCy, laneSize * 0.46f, deg, color);
                laneX += laneSize + laneGap;
            }
        }
    }

    private static void drawLaneArrowGlyph(Canvas canvas, float cx, float cy, float r, int deg, int color) {
        Paint lp = new Paint(Paint.ANTI_ALIAS_FLAG);
        lp.setStyle(Paint.Style.STROKE);
        lp.setStrokeWidth(Math.max(2.8f, r * 0.34f));
        lp.setStrokeCap(Paint.Cap.ROUND);
        lp.setStrokeJoin(Paint.Join.ROUND);
        lp.setColor(color);

        Path path = new Path();
        if (deg <= -60) {
            path.moveTo(cx + r * 0.3f, cy + r * 0.9f);
            path.lineTo(cx + r * 0.3f, cy - r * 0.1f);
            path.lineTo(cx - r * 0.7f, cy - r * 0.1f);
            canvas.drawPath(path, lp);
            drawArrowHead(canvas, lp, cx - r * 0.7f, cy - r * 0.1f, -1f, 0f, r * 0.55f);
        } else if (deg <= -25) {
            path.moveTo(cx + r * 0.2f, cy + r * 0.9f);
            path.lineTo(cx + r * 0.2f, cy + r * 0.1f);
            path.lineTo(cx - r * 0.55f, cy - r * 0.75f);
            canvas.drawPath(path, lp);
            drawArrowHead(canvas, lp, cx - r * 0.55f, cy - r * 0.75f, -0.7f, -0.7f, r * 0.52f);
        } else if (deg >= 60) {
            path.moveTo(cx - r * 0.3f, cy + r * 0.9f);
            path.lineTo(cx - r * 0.3f, cy - r * 0.1f);
            path.lineTo(cx + r * 0.7f, cy - r * 0.1f);
            canvas.drawPath(path, lp);
            drawArrowHead(canvas, lp, cx + r * 0.7f, cy - r * 0.1f, 1f, 0f, r * 0.55f);
        } else if (deg >= 25) {
            path.moveTo(cx - r * 0.2f, cy + r * 0.9f);
            path.lineTo(cx - r * 0.2f, cy + r * 0.1f);
            path.lineTo(cx + r * 0.55f, cy - r * 0.75f);
            canvas.drawPath(path, lp);
            drawArrowHead(canvas, lp, cx + r * 0.55f, cy - r * 0.75f, 0.7f, -0.7f, r * 0.52f);
        } else {
            path.moveTo(cx, cy + r * 0.9f);
            path.lineTo(cx, cy - r * 0.85f);
            canvas.drawPath(path, lp);
            drawArrowHead(canvas, lp, cx, cy - r * 0.85f, 0f, -1f, r * 0.55f);
        }
    }

    private static void drawManeuverGlyph(Canvas canvas, float cx, float cy, float r, int maneuverType) {
        Paint mp = new Paint(Paint.ANTI_ALIAS_FLAG);
        mp.setStyle(Paint.Style.STROKE);
        mp.setStrokeWidth(Math.max(5f, r * 0.22f));
        mp.setStrokeCap(Paint.Cap.ROUND);
        mp.setStrokeJoin(Paint.Join.ROUND);
        mp.setColor(Color.rgb(56, 189, 248));

        Path path = new Path();
        if (maneuverType == Iap2RouteGuidanceHelper.MAN_TYPE_LEFT_TURN
                || maneuverType == Iap2RouteGuidanceHelper.MAN_TYPE_SHARP_LEFT_TURN) {
            path.moveTo(cx + r * 0.35f, cy + r * 0.85f);
            path.lineTo(cx + r * 0.35f, cy - r * 0.15f);
            path.lineTo(cx - r * 0.65f, cy - r * 0.15f);
            canvas.drawPath(path, mp);
            drawArrowHead(canvas, mp, cx - r * 0.65f, cy - r * 0.15f, -1f, 0f, r * 0.38f);
        } else if (maneuverType == Iap2RouteGuidanceHelper.MAN_TYPE_RIGHT_TURN
                || maneuverType == Iap2RouteGuidanceHelper.MAN_TYPE_SHARP_RIGHT_TURN) {
            path.moveTo(cx - r * 0.35f, cy + r * 0.85f);
            path.lineTo(cx - r * 0.35f, cy - r * 0.15f);
            path.lineTo(cx + r * 0.65f, cy - r * 0.15f);
            canvas.drawPath(path, mp);
            drawArrowHead(canvas, mp, cx + r * 0.65f, cy - r * 0.15f, 1f, 0f, r * 0.38f);
        } else if (maneuverType == Iap2RouteGuidanceHelper.MAN_TYPE_SLIGHT_LEFT_TURN
                || maneuverType == Iap2RouteGuidanceHelper.MAN_TYPE_KEEP_LEFT) {
            path.moveTo(cx + r * 0.25f, cy + r * 0.85f);
            path.lineTo(cx + r * 0.25f, cy + r * 0.10f);
            path.lineTo(cx - r * 0.45f, cy - r * 0.65f);
            canvas.drawPath(path, mp);
            drawArrowHead(canvas, mp, cx - r * 0.45f, cy - r * 0.65f, -0.7f, -0.7f, r * 0.36f);
        } else if (maneuverType == Iap2RouteGuidanceHelper.MAN_TYPE_SLIGHT_RIGHT_TURN
                || maneuverType == Iap2RouteGuidanceHelper.MAN_TYPE_KEEP_RIGHT
                || maneuverType == Iap2RouteGuidanceHelper.MAN_TYPE_OFF_RAMP) {
            path.moveTo(cx - r * 0.25f, cy + r * 0.85f);
            path.lineTo(cx - r * 0.25f, cy + r * 0.10f);
            path.lineTo(cx + r * 0.45f, cy - r * 0.65f);
            canvas.drawPath(path, mp);
            drawArrowHead(canvas, mp, cx + r * 0.45f, cy - r * 0.65f, 0.7f, -0.7f, r * 0.36f);
        } else if (maneuverType == Iap2RouteGuidanceHelper.MAN_TYPE_U_TURN) {
            path.moveTo(cx + r * 0.40f, cy + r * 0.85f);
            path.lineTo(cx + r * 0.40f, cy - r * 0.25f);
            path.arcTo(new RectF(cx - r * 0.45f, cy - r * 0.75f, cx + r * 0.40f, cy + r * 0.15f), 0f, -180f, false);
            path.lineTo(cx - r * 0.45f, cy + r * 0.50f);
            canvas.drawPath(path, mp);
            drawArrowHead(canvas, mp, cx - r * 0.45f, cy + r * 0.50f, 0f, 1f, r * 0.36f);
        } else if (maneuverType == Iap2RouteGuidanceHelper.MAN_TYPE_ARRIVE_AT_DESTINATION) {
            mp.setColor(Color.rgb(34, 197, 94));
            canvas.drawCircle(cx, cy, r * 0.55f, mp);
            mp.setStyle(Paint.Style.FILL);
            canvas.drawCircle(cx, cy, r * 0.22f, mp);
        } else {
            path.moveTo(cx, cy + r * 0.85f);
            path.lineTo(cx, cy - r * 0.75f);
            canvas.drawPath(path, mp);
            drawArrowHead(canvas, mp, cx, cy - r * 0.75f, 0f, -1f, r * 0.38f);
        }
    }

    private static void drawArrowHead(Canvas canvas, Paint p, float tipX, float tipY, float dx, float dy, float size) {
        float px = -dy;
        float py = dx;
        Path head = new Path();
        head.moveTo(tipX - dx * size + px * size * 0.6f, tipY - dy * size + py * size * 0.6f);
        head.lineTo(tipX, tipY);
        head.lineTo(tipX - dx * size - px * size * 0.6f, tipY - dy * size - py * size * 0.6f);
        canvas.drawPath(head, p);
    }

    private void drawCardOesLocked(
            int texId, float[] matrix,
            float ndcLeft, float ndcBottom, float ndcRight, float ndcTop,
            int cardWidthPx, int cardHeightPx, float zoom, float cornerRadiusPx) {
        quadScratch[0] = ndcLeft;  quadScratch[1]  = ndcBottom; quadScratch[2]  = 0f; quadScratch[3]  = 0f;
        quadScratch[4] = ndcRight; quadScratch[5]  = ndcBottom; quadScratch[6]  = 1f; quadScratch[7]  = 0f;
        quadScratch[8] = ndcLeft;  quadScratch[9]  = ndcTop;    quadScratch[10] = 0f; quadScratch[11] = 1f;
        quadScratch[12] = ndcRight; quadScratch[13] = ndcTop;   quadScratch[14] = 1f; quadScratch[15] = 1f;
        vertexBuffer.clear();
        vertexBuffer.put(quadScratch);
        vertexBuffer.position(0);

        GLES20.glUseProgram(programId);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
        GLES20.glUniform1i(uTextureLoc, 0);
        GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, matrix, 0);
        if (uZoomLoc >= 0) {
            GLES20.glUniform1f(uZoomLoc, Math.max(1.0f, Math.min(1.35f, zoom)));
        }
        if (uCardSizeLoc >= 0) {
            GLES20.glUniform2f(uCardSizeLoc, Math.max(1f, (float) cardWidthPx), Math.max(1f, (float) cardHeightPx));
        }
        if (uCornerRadiusLoc >= 0) {
            GLES20.glUniform1f(uCornerRadiusLoc, Math.max(0f, cornerRadiusPx));
        }
        if (uOuterBgLoc >= 0) {
            if (nightMode) {
                GLES20.glUniform3f(uOuterBgLoc, CarUiTokens.NIGHT_BG_R, CarUiTokens.NIGHT_BG_G, CarUiTokens.NIGHT_BG_B);
            } else {
                GLES20.glUniform3f(uOuterBgLoc, CarUiTokens.DAY_BG_R, CarUiTokens.DAY_BG_G, CarUiTokens.DAY_BG_B);
            }
        }
        if (uBorderColorLoc >= 0) {
            if (nightMode) {
                GLES20.glUniform4f(uBorderColorLoc, 1f, 1f, 1f, 0.11f);
            } else {
                GLES20.glUniform4f(uBorderColorLoc, 0.059f, 0.090f, 0.165f, 0.10f);
            }
        }

        vertexBuffer.position(0);
        GLES20.glEnableVertexAttribArray(aPositionLoc);
        GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer);

        vertexBuffer.position(2);
        GLES20.glEnableVertexAttribArray(aTexCoordLoc);
        GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer);

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

        GLES20.glDisableVertexAttribArray(aPositionLoc);
        GLES20.glDisableVertexAttribArray(aTexCoordLoc);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0);
    }

    private float[] resolveCurrentFocusNormLocked(long nowNs) {
        if (!focusAnimActive) {
            return new float[] { knobFocusLeftNorm, knobFocusTopNorm, knobFocusRightNorm, knobFocusBottomNorm };
        }
        float rawT = (nowNs - focusAnimStartNs) / (float) FOCUS_ANIM_DURATION_NS;
        if (rawT >= 1f) {
            focusAnimActive = false;
            return new float[] { focusAnimTarget[0], focusAnimTarget[1], focusAnimTarget[2], focusAnimTarget[3] };
        }
        float t = Math.max(0f, rawT);
        float inv = 1f - t;
        float ease = 1f - inv * inv * inv;
        return new float[] {
            focusAnimStart[0] + (focusAnimTarget[0] - focusAnimStart[0]) * ease,
            focusAnimStart[1] + (focusAnimTarget[1] - focusAnimStart[1]) * ease,
            focusAnimStart[2] + (focusAnimTarget[2] - focusAnimStart[2]) * ease,
            focusAnimStart[3] + (focusAnimTarget[3] - focusAnimStart[3]) * ease
        };
    }

    private void drawKnobFocusRingLocked(CarDisplayLayout.SplitGeometry sg) {
        int slot = knobFocusSlot;
        CarDisplayLayout.CardRect card = (slot == CarDisplayLayout.SLOT_SECONDARY && sg.splitMode && sg.supportsSplit())
            ? sg.splitSecondaryCard
            : sg.activePrimaryCard();
        if (card == null || card.width <= 0 || card.height <= 0) return;

        long nowNs = System.nanoTime();
        float[] norm = resolveCurrentFocusNormLocked(nowNs);
        if (focusAnimActive && !focusAnimScheduled && glHandler != null) {
            focusAnimScheduled = true;
            glHandler.postDelayed(focusAnimRunnable, 16L);
        }

        float fx1 = card.x + norm[0] * card.width;
        float fx2 = card.x + norm[2] * card.width;
        float fyTop = card.y + norm[1] * card.height;
        float fyBot = card.y + norm[3] * card.height;
        float rw = Math.max(16f, Math.min(sg.outW, fx2 - fx1));
        float rh = Math.max(16f, Math.min(sg.outH, fyBot - fyTop));

        if (focusProgramId != 0 && focusPosLoc >= 0 && focusTexLoc >= 0) {
            float pad = 10f;
            float ql = fx1 - pad;
            float qr = fx1 + rw + pad;
            float qt = fyTop - pad;
            float qb = fyTop + rh + pad;
            float ndcLeft = (ql / sg.outW) * 2f - 1f;
            float ndcRight = (qr / sg.outW) * 2f - 1f;
            float ndcTop = 1f - (qt / sg.outH) * 2f;
            float ndcBottom = 1f - (qb / sg.outH) * 2f;

            quadScratch[0] = ndcLeft;  quadScratch[1]  = ndcBottom; quadScratch[2]  = 0f; quadScratch[3]  = 0f;
            quadScratch[4] = ndcRight; quadScratch[5]  = ndcBottom; quadScratch[6]  = 1f; quadScratch[7]  = 0f;
            quadScratch[8] = ndcLeft;  quadScratch[9]  = ndcTop;    quadScratch[10] = 0f; quadScratch[11] = 1f;
            quadScratch[12] = ndcRight; quadScratch[13] = ndcTop;   quadScratch[14] = 1f; quadScratch[15] = 1f;
            vertexBuffer.clear();
            vertexBuffer.put(quadScratch);
            vertexBuffer.position(0);

            GLES20.glEnable(GLES20.GL_BLEND);
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
            GLES20.glUseProgram(focusProgramId);
            if (focusQuadSizeLoc >= 0) GLES20.glUniform2f(focusQuadSizeLoc, rw + pad * 2f, rh + pad * 2f);
            if (focusRectHalfLoc >= 0) GLES20.glUniform2f(focusRectHalfLoc, rw * 0.5f, rh * 0.5f);
            if (focusRadiusLoc >= 0) GLES20.glUniform1f(focusRadiusLoc, Math.min(18f, Math.min(rw, rh) * 0.25f));
            if (focusNightLoc >= 0) GLES20.glUniform1f(focusNightLoc, nightMode ? 1.0f : 0.0f);

            vertexBuffer.position(0);
            GLES20.glEnableVertexAttribArray(focusPosLoc);
            GLES20.glVertexAttribPointer(focusPosLoc, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer);
            vertexBuffer.position(2);
            GLES20.glEnableVertexAttribArray(focusTexLoc);
            GLES20.glVertexAttribPointer(focusTexLoc, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer);

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

            GLES20.glDisableVertexAttribArray(focusPosLoc);
            GLES20.glDisableVertexAttribArray(focusTexLoc);
            GLES20.glDisable(GLES20.GL_BLEND);
            return;
        }

        // Fallback scissor focus ring if focusProgramId failed to compile
        int x1 = Math.round(fx1);
        int glBottom = Math.max(0, sg.outH - Math.round(fyBot));
        int glTop = Math.min(sg.outH, sg.outH - Math.round(fyTop));
        int rx = Math.max(0, Math.min(sg.outW - 1, x1));
        int rwi = Math.max(12, Math.min(sg.outW - rx, Math.round(rw)));
        int ry = Math.max(0, Math.min(sg.outH - 1, glBottom));
        int rhi = Math.max(12, Math.min(sg.outH - ry, glTop - glBottom));
        int border = Math.max(4, Math.min(8, sg.outH / 120));

        GLES20.glEnable(GLES20.GL_SCISSOR_TEST);
        GLES20.glClearColor(0.18f, 0.72f, 1.0f, 1.0f);
        GLES20.glScissor(rx, ry + rhi - border, rwi, border);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glScissor(rx, ry, rwi, border);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glScissor(rx, ry, border, rhi);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glScissor(rx + rwi - border, ry, border, rhi);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST);
    }

    private void drawDockQuadLocked(float ndcLeft, float ndcBottom, float ndcRight, float ndcTop) {
        drawTextureQuadLocked(dockTexId, ndcLeft, ndcBottom, ndcRight, ndcTop);
    }

    private void drawTextureQuadLocked(int texId, float ndcLeft, float ndcBottom, float ndcRight, float ndcTop) {
        quadScratch[0] = ndcLeft;  quadScratch[1]  = ndcBottom; quadScratch[2]  = 0f; quadScratch[3]  = 1f;
        quadScratch[4] = ndcRight; quadScratch[5]  = ndcBottom; quadScratch[6]  = 1f; quadScratch[7]  = 1f;
        quadScratch[8] = ndcLeft;  quadScratch[9]  = ndcTop;    quadScratch[10] = 0f; quadScratch[11] = 0f;
        quadScratch[12] = ndcRight; quadScratch[13] = ndcTop;   quadScratch[14] = 1f; quadScratch[15] = 0f;
        vertexBuffer.clear();
        vertexBuffer.put(quadScratch);
        vertexBuffer.position(0);

        GLES20.glUseProgram(dockProgramId);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId);
        GLES20.glUniform1i(dockSamplerLoc, 0);

        vertexBuffer.position(0);
        GLES20.glEnableVertexAttribArray(dockPosLoc);
        GLES20.glVertexAttribPointer(dockPosLoc, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer);

        vertexBuffer.position(2);
        GLES20.glEnableVertexAttribArray(dockTexLoc);
        GLES20.glVertexAttribPointer(dockTexLoc, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer);

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

        GLES20.glDisableVertexAttribArray(dockPosLoc);
        GLES20.glDisableVertexAttribArray(dockTexLoc);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
    }

    private void maybeUploadMediaCardTextureLocked() {
        if (!mediaCardDirty || mediaCardTexId == 0) {
            return;
        }
        final Bitmap src;
        synchronized (mediaBitmapLock) {
            if (readyMediaIdx < 0 || readyMediaIdx >= mediaCardBitmaps.length) {
                return;
            }
            uploadingMediaIdx = readyMediaIdx;
            src = mediaCardBitmaps[uploadingMediaIdx];
            mediaCardDirty = false;
        }
        try {
            if (src != null && !src.isRecycled()) {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mediaCardTexId);
                if (!mediaCardTexAllocated) {
                    GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, src, 0);
                    mediaCardTexAllocated = true;
                } else {
                    GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, src);
                }
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
            }
        } finally {
            synchronized (mediaBitmapLock) {
                uploadingMediaIdx = -1;
            }
        }
    }

    private void renderMediaCardBitmapOnWorker(
            CarDisplayLayout.SplitGeometry sg,
            CarMediaSessionTracker.NowPlayingSnapshot snap,
            long nowMs,
            boolean screenOff,
            List<CarDisplayController.AppEntry> quickMusic,
            int pressAction) {
        if (released || sg == null || sg.splitSecondaryCard == null) return;
        int drawIdx = -1;
        Bitmap bmp = null;
        synchronized (mediaBitmapLock) {
            for (int i = 0; i < mediaCardBitmaps.length; i++) {
                if (i != readyMediaIdx && i != uploadingMediaIdx) {
                    drawIdx = i;
                    break;
                }
            }
            if (drawIdx < 0) return;
            bmp = mediaCardBitmaps[drawIdx];
            if (bmp == null || bmp.isRecycled()) {
                bmp = Bitmap.createBitmap(MEDIA_TEX_W, MEDIA_TEX_H, Bitmap.Config.ARGB_8888);
                mediaCardBitmaps[drawIdx] = bmp;
            }
        }

        CarDisplayLayout.CardRect secCard = sg.splitSecondaryCard;
        int w = Math.max(240, secCard.width);
        int h = Math.max(240, secCard.height);
        boolean night = nightMode;
        boolean hasSession = snap != null && snap.hasSession;
        boolean hasAccess = snap == null || snap.hasAccess;
        boolean isPlaying = snap != null && snap.isPlaying;
        mediaSessionVideoPlaying = isPlaying && DaemonRecoveryPolicy.isVideoPlaybackPackage(snap.packageName);
        int progBucket = (hasSession && snap.durationMs > 0L)
            ? Math.max(0, Math.min(100, Math.round((snap.positionMs * 100f) / snap.durationMs)))
            : 0;
        String elapsedStr = hasSession ? formatMediaMs(snap.positionMs) : "";
        String durStr = (hasSession && snap.durationMs > 0L) ? formatMediaMs(snap.durationMs) : "--:--";

        final int cOuterBg = night ? Color.rgb(10, 13, 20) : Color.rgb(236, 239, 245);
        boolean hasAlbumBackdrop = hasSession && snap.albumArt != null && !snap.albumArt.isRecycled();
        boolean darkPalette = night || hasAlbumBackdrop;
        final int cCardBgTop = night ? Color.rgb(22, 29, 44) : Color.rgb(255, 255, 255);
        final int cCardBgBottom = night ? Color.rgb(15, 20, 32) : Color.rgb(246, 248, 252);
        final int cHairline = darkPalette ? Color.argb(38, 255, 255, 255) : Color.argb(26, 15, 23, 42);
        final int cPrimaryText = darkPalette ? Color.rgb(248, 250, 252) : Color.rgb(15, 23, 42);
        final int cSecondaryText = darkPalette
            ? (hasAlbumBackdrop ? Color.argb(218, 226, 235, 248) : Color.rgb(168, 182, 204))
            : Color.rgb(92, 106, 128);
        final int cMutedText = darkPalette
            ? (hasAlbumBackdrop ? Color.argb(175, 206, 218, 236) : Color.rgb(138, 154, 180))
            : Color.rgb(116, 130, 152);
        final int cTrackBg = darkPalette ? Color.argb(72, 255, 255, 255) : Color.rgb(222, 229, 239);
        final int cRowBg = darkPalette
            ? (hasAlbumBackdrop ? Color.argb(118, 14, 20, 34) : Color.argb(185, 28, 37, 56))
            : Color.rgb(241, 245, 250);
        final int cBtnBg = darkPalette
            ? (hasAlbumBackdrop ? Color.argb(145, 28, 38, 58) : Color.argb(215, 39, 51, 76))
            : Color.rgb(229, 235, 244);
        final int cPillBg = darkPalette
            ? (hasAlbumBackdrop ? Color.argb(132, 18, 26, 42) : Color.argb(200, 30, 40, 60))
            : Color.rgb(236, 240, 247);
        final int cAccent = darkPalette ? Color.rgb(10, 132, 255) : Color.rgb(0, 122, 255);

        Canvas c = new Canvas(bmp);
        c.save();
        c.scale(MEDIA_TEX_W / (float) w, MEDIA_TEX_H / (float) h);
        c.drawColor(cOuterBg);

        RectF cardRect = new RectF(1f, 1f, w - 1f, h - 1f);
        Paint cardBg = new Paint(Paint.ANTI_ALIAS_FLAG);
        cardBg.setShader(new LinearGradient(0f, 0f, 0f, h, cCardBgTop, cCardBgBottom, Shader.TileMode.CLAMP));
        c.drawRoundRect(cardRect, 26f, 26f, cardBg);

        // Full-card blurred album-art ambient backdrop (Apple Music / HyperCar style)
        if (hasAlbumBackdrop) {
            c.save();
            Path cardClip = new Path();
            cardClip.addRoundRect(cardRect, 26f, 26f, Path.Direction.CW);
            c.clipPath(cardClip);
            Bitmap softBackdrop = createSoftBackdropBitmap(snap.albumArt);
            if (softBackdrop != null && !softBackdrop.isRecycled()) {
                Paint bgImgP = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
                bgImgP.setAlpha(night ? 215 : 230);
                c.drawBitmap(
                    softBackdrop,
                    new Rect(0, 0, softBackdrop.getWidth(), softBackdrop.getHeight()),
                    cardRect,
                    bgImgP);
                softBackdrop.recycle();
            }
            int ambient = extractAmbientAccent(snap.albumArt, cAccent);
            int scrimTop = Color.argb(night ? 128 : 112, 10, 14, 24);
            int scrimMid = Color.argb(night ? 168 : 154,
                Math.max(10, Color.red(ambient) / 6),
                Math.max(14, Color.green(ambient) / 6),
                Math.max(24, Color.blue(ambient) / 5));
            int scrimBot = Color.argb(night ? 222 : 206, 8, 12, 20);
            Paint glowP = new Paint(Paint.ANTI_ALIAS_FLAG);
            glowP.setShader(new LinearGradient(
                0f, 0f, 0f, h,
                new int[] { scrimTop, scrimMid, scrimBot },
                new float[] { 0f, 0.48f, 1f },
                Shader.TileMode.CLAMP));
            c.drawRect(cardRect, glowP);
            c.restore();
        }

        Paint hairline = new Paint(Paint.ANTI_ALIAS_FLAG);
        hairline.setStyle(Paint.Style.STROKE);
        hairline.setStrokeWidth(1.5f);
        hairline.setColor(cHairline);
        c.drawRoundRect(cardRect, 26f, 26f, hairline);

        String minute = mediaClockFormat.format(new Date(nowMs));
        Paint dotP = new Paint(Paint.ANTI_ALIAS_FLAG);
        dotP.setColor((hasSession && isPlaying)
            ? (night ? Color.rgb(48, 209, 88) : Color.rgb(22, 163, 74))
            : cMutedText);
        c.drawCircle(w * 0.058f, h * 0.074f, 7f, dotP);

        Paint hdrP = new Paint(Paint.ANTI_ALIAS_FLAG);
        hdrP.setColor(cSecondaryText);
        hdrP.setTypeface(TF_SEMIBOLD);
        hdrP.setTextSize(25f);
        String hdrLabel = (hasSession && !snap.appLabel.isEmpty()) ? snap.appLabel : "CarPlay 媒体与控制";
        dev.carbridge.probe.domain.AmapTrafficLightHelper.TrafficSignal trafficSig =
            AmapLinkNavTracker.queryFreshTrafficSignal();
        String trafficText = trafficSig != null
            ? trafficSig.formatLabel(android.os.SystemClock.elapsedRealtime())
            : "";
        c.drawText(ellipsize(hdrLabel, trafficText.isEmpty() ? 14 : 8), w * 0.086f, h * 0.086f, hdrP);

        if (!trafficText.isEmpty()) {
            int sigCol;
            int sigBg;
            if (trafficSig.color == dev.carbridge.probe.domain.AmapTrafficLightHelper.COLOR_RED) {
                sigCol = night ? Color.rgb(255, 105, 97) : Color.rgb(220, 38, 38);
                sigBg = night ? Color.argb(65, 239, 68, 68) : Color.argb(34, 220, 38, 38);
            } else if (trafficSig.color == dev.carbridge.probe.domain.AmapTrafficLightHelper.COLOR_GREEN) {
                sigCol = night ? Color.rgb(74, 222, 128) : Color.rgb(22, 163, 74);
                sigBg = night ? Color.argb(65, 34, 197, 94) : Color.argb(34, 22, 163, 74);
            } else {
                sigCol = night ? Color.rgb(250, 204, 21) : Color.rgb(202, 138, 4);
                sigBg = night ? Color.argb(65, 234, 179, 8) : Color.argb(34, 202, 138, 4);
            }
            Paint sigTextP = new Paint(Paint.ANTI_ALIAS_FLAG);
            sigTextP.setColor(sigCol);
            sigTextP.setTypeface(TF_BOLD);
            sigTextP.setFontFeatureSettings("tnum");
            sigTextP.setTextSize(22f);
            float tw = sigTextP.measureText(trafficText);
            float pillRight = w * 0.785f;
            float pillLeft = Math.max(w * 0.36f, pillRight - tw - 42f);
            float pillTop = h * 0.044f;
            float pillBot = h * 0.104f;
            Paint sigBgP = new Paint(Paint.ANTI_ALIAS_FLAG);
            sigBgP.setColor(sigBg);
            c.drawRoundRect(new RectF(pillLeft, pillTop, pillRight, pillBot), 99f, 99f, sigBgP);
            Paint sigDotP = new Paint(Paint.ANTI_ALIAS_FLAG);
            sigDotP.setColor(sigCol);
            c.drawCircle(pillLeft + 17f, (pillTop + pillBot) * 0.5f, 6.5f, sigDotP);
            c.drawText(trafficText, pillLeft + 30f, (pillTop + pillBot) * 0.5f + 7.5f, sigTextP);
        }

        Paint clkSmallP = new Paint(Paint.ANTI_ALIAS_FLAG);
        clkSmallP.setColor(cPrimaryText);
        clkSmallP.setTypeface(TF_BOLD);
        clkSmallP.setFontFeatureSettings("tnum");
        clkSmallP.setTextAlign(Paint.Align.RIGHT);
        clkSmallP.setTextSize(28f);
        c.drawText(minute, w * 0.948f, h * 0.088f, clkSmallP);

        if (hasSession) {
            boolean hasLyric = isPlaying && snap.lyricLine != null && !snap.lyricLine.isEmpty();
            if (lyricsExpanded) {
                drawExpandedLyricsArea(c, w, h, snap, isPlaying, darkPalette, hasAlbumBackdrop,
                    cPrimaryText, cSecondaryText, cMutedText, cAccent, cPillBg, hairline);
            } else {
                float artSize = Math.min(hasLyric ? 148f : 186f, h * (hasLyric ? 0.198f : 0.25f));
                float artLeft = w * 0.05f;
                float artTop = h * (hasLyric ? 0.118f : 0.14f);
                RectF artDst = new RectF(artLeft, artTop, artLeft + artSize, artTop + artSize);
                // Soft elevated shadow under album cover
                Paint artShadow = new Paint(Paint.ANTI_ALIAS_FLAG);
                artShadow.setColor(cPillBg);
                artShadow.setShadowLayer(18f, 0f, 8f, night ? Color.argb(135, 0, 0, 0) : Color.argb(54, 15, 23, 42));
                c.drawRoundRect(artDst, 24f, 24f, artShadow);
                if (snap.albumArt != null && !snap.albumArt.isRecycled()) {
                    c.save();
                    Path clip = new Path();
                    clip.addRoundRect(artDst, 24f, 24f, Path.Direction.CW);
                    c.clipPath(clip);
                    Paint bp = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
                    c.drawBitmap(snap.albumArt, new Rect(0, 0, snap.albumArt.getWidth(), snap.albumArt.getHeight()), artDst, bp);
                    c.restore();
                } else {
                    Paint abg = new Paint(Paint.ANTI_ALIAS_FLAG);
                    abg.setColor(cPillBg);
                    c.drawRoundRect(artDst, 24f, 24f, abg);
                    drawVectorMusicNote(c, artDst.centerX(), artDst.centerY(), artSize * 0.24f, cAccent);
                }
                c.drawRoundRect(artDst, 24f, 24f, hairline);

                float textLeft = artLeft + artSize + 24f;
                float textMaxW = w * 0.95f - textLeft;
                Paint titleP = new Paint(Paint.ANTI_ALIAS_FLAG);
                titleP.setColor(cPrimaryText);
                titleP.setTypeface(TF_BOLD);
                titleP.setTextSize(38f);
                c.drawText(ellipsizeToWidth(snap.title, titleP, textMaxW), textLeft, artTop + artSize * 0.42f, titleP);

                Paint artistP = new Paint(Paint.ANTI_ALIAS_FLAG);
                artistP.setColor(cSecondaryText);
                artistP.setTypeface(TF_SEMIBOLD);
                artistP.setTextSize(27f);
                String sub = snap.artist.isEmpty() ? (snap.album.isEmpty() ? "CarPlay 音频" : snap.album) : snap.artist;
                c.drawText(ellipsizeToWidth(sub, artistP, textMaxW), textLeft, artTop + artSize * 0.77f, artistP);

                if (hasLyric) {
                    float pillLeft = w * 0.045f;
                    float pillRight = w * 0.955f;
                    float pillTop = h * 0.332f;
                    float pillBot = h * 0.424f;
                    drawLyricWashAndText(
                        c, snap.lyricLine, pillLeft, pillTop, pillRight, pillBot,
                        34f, 26f, darkPalette);
                }
            }

            // Sleek Apple-style progress bar + tabular times
            float barLeft = w * 0.05f;
            float barRight = w * 0.95f;
            float barTop = h * 0.438f;
            float barBottom = h * 0.451f;
            float barR = (barBottom - barTop) * 0.5f;
            Paint trackBg = new Paint(Paint.ANTI_ALIAS_FLAG);
            trackBg.setColor(cTrackBg);
            c.drawRoundRect(new RectF(barLeft, barTop, barRight, barBottom), barR, barR, trackBg);

            float frac = Math.max(0.02f, Math.min(1.0f, progBucket / 100f));
            Paint trackFill = new Paint(Paint.ANTI_ALIAS_FLAG);
            trackFill.setColor(cAccent);
            c.drawRoundRect(new RectF(barLeft, barTop, barLeft + (barRight - barLeft) * frac, barBottom), barR, barR, trackFill);

            Paint timeP = new Paint(Paint.ANTI_ALIAS_FLAG);
            timeP.setColor(cSecondaryText);
            timeP.setTypeface(TF_SEMIBOLD);
            timeP.setFontFeatureSettings("tnum");
            timeP.setTextSize(21f);
            c.drawText(elapsedStr, barLeft, h * 0.498f, timeP);
            timeP.setTextAlign(Paint.Align.RIGHT);
            c.drawText(durStr, barRight, h * 0.498f, timeP);
        } else {
            boolean hasQuick = quickMusic != null && !quickMusic.isEmpty();
            Paint bigClk = new Paint(Paint.ANTI_ALIAS_FLAG);
            bigClk.setColor(cPrimaryText);
            bigClk.setTypeface(TF_BOLD);
            bigClk.setFontFeatureSettings("tnum");
            bigClk.setTextSize(hasQuick ? 86f : 96f);
            c.drawText(minute, w * 0.055f, h * (hasQuick ? 0.275f : 0.305f), bigClk);

            Paint dateP = new Paint(Paint.ANTI_ALIAS_FLAG);
            dateP.setColor(cSecondaryText);
            dateP.setTypeface(TF_SEMIBOLD);
            dateP.setTextSize(hasQuick ? 27f : 29f);
            c.drawText(mediaDateFormat.format(new Date(nowMs)), w * 0.055f, h * (hasQuick ? 0.352f : 0.382f), dateP);

            if (hasQuick) {
                Paint pressStroke = makePressStroke(cAccent);
                int qCount = Math.min(2, quickMusic.size());
                float qTop = h * 0.415f;
                float qBot = h * 0.515f;
                if (qCount == 1) {
                    boolean p1 = (pressAction == CarDisplayLayout.MEDIA_BTN_QUICK_MUSIC_1
                        || pressAction == CarDisplayLayout.MEDIA_BTN_QUICK_MUSIC_2);
                    drawMediaIconPillButton(c, w * 0.042f, qTop, w * 0.958f, qBot,
                        p1 ? applyPressTint(cPillBg, night) : cPillBg,
                        p1 ? pressStroke : hairline, cPrimaryText, MEDIA_PILL_MUSIC,
                        "启动 " + ellipsize(quickMusic.get(0).label, 12), 23f);
                } else {
                    boolean p1 = (pressAction == CarDisplayLayout.MEDIA_BTN_QUICK_MUSIC_1);
                    boolean p2 = (pressAction == CarDisplayLayout.MEDIA_BTN_QUICK_MUSIC_2);
                    drawMediaIconPillButton(c, w * 0.042f, qTop, w * 0.482f, qBot,
                        p1 ? applyPressTint(cPillBg, night) : cPillBg,
                        p1 ? pressStroke : hairline, cPrimaryText, MEDIA_PILL_MUSIC,
                        ellipsize(quickMusic.get(0).label, 8), 22f);
                    drawMediaIconPillButton(c, w * 0.518f, qTop, w * 0.958f, qBot,
                        p2 ? applyPressTint(cPillBg, night) : cPillBg,
                        p2 ? pressStroke : hairline, cPrimaryText, MEDIA_PILL_MUSIC,
                        ellipsize(quickMusic.get(1).label, 8), 22f);
                }
            } else {
                Paint hintP = new Paint(Paint.ANTI_ALIAS_FLAG);
                hintP.setColor(cMutedText);
                hintP.setTextSize(21f);
                String hint = hasAccess
                    ? "播放 QQ音乐 / 网易云 / Spotify 即可同步封面与歌名"
                    : "在手机【设置 → 媒体卡片通知使用权】开启后显示封面";
                c.drawText(ellipsizeToWidth(hint, hintP, w * 0.89f), w * 0.055f, h * 0.456f, hintP);
            }
        }

        // Transport row (ny: 0.54..0.75) matching CarDisplayLayout.mapRightMediaCardTouch
        Paint rowBox = new Paint(Paint.ANTI_ALIAS_FLAG);
        rowBox.setColor(cRowBg);
        RectF tBox = new RectF(w * 0.042f, h * 0.538f, w * 0.958f, h * 0.748f);
        c.drawRoundRect(tBox, 26f, 26f, rowBox);

        float cy = h * 0.643f;
        Paint pressStroke = makePressStroke(cAccent);
        boolean prevPressed = (pressAction == CarDisplayLayout.MEDIA_BTN_PREV);
        boolean playPressed = (pressAction == CarDisplayLayout.MEDIA_BTN_PLAY_PAUSE);
        boolean nextPressed = (pressAction == CarDisplayLayout.MEDIA_BTN_NEXT);
        drawMediaVectorTransport(c, w * 0.19f, cy, 54f,
            prevPressed ? applyPressTint(cBtnBg, night) : cBtnBg, cPrimaryText, MEDIA_ICON_PREV, prevPressed ? pressStroke : null);
        drawMediaVectorTransport(c, w * 0.50f, cy, 66f,
            playPressed ? applyPressTint(cAccent, night) : cAccent, Color.WHITE,
            (hasSession && isPlaying) ? MEDIA_ICON_PAUSE : MEDIA_ICON_PLAY,
            playPressed ? makePressStroke(Color.WHITE) : null);
        drawMediaVectorTransport(c, w * 0.81f, cy, 54f,
            nextPressed ? applyPressTint(cBtnBg, night) : cBtnBg, cPrimaryText, MEDIA_ICON_NEXT, nextPressed ? pressStroke : null);

        // Bottom action pills (ny: 0.77..0.97) matching CarDisplayLayout.mapRightMediaCardTouch
        boolean expPressed = (pressAction == CarDisplayLayout.MEDIA_BTN_EXPAND_APP);
        boolean scrPressed = (pressAction == CarDisplayLayout.MEDIA_BTN_SCREEN_POWER);
        drawMediaIconPillButton(c, w * 0.042f, h * 0.785f, w * 0.482f, h * 0.952f,
            expPressed ? applyPressTint(cPillBg, night) : cPillBg,
            expPressed ? pressStroke : hairline, cPrimaryText, MEDIA_PILL_EXPAND, "展开完整音乐", 25f);
        int scrBtnBg = screenOff ? cAccent : cPillBg;
        int scrBtnText = screenOff ? Color.WHITE : cPrimaryText;
        drawMediaIconPillButton(c, w * 0.518f, h * 0.785f, w * 0.958f, h * 0.952f,
            scrPressed ? applyPressTint(scrBtnBg, night) : scrBtnBg,
            scrPressed ? makePressStroke(screenOff ? Color.WHITE : cAccent) : (screenOff ? null : hairline),
            scrBtnText,
            screenOff ? MEDIA_PILL_SUN : MEDIA_PILL_MOON,
            screenOff ? "点亮手机屏" : "熄灭手机屏", 25f);
        c.restore();

        synchronized (mediaBitmapLock) {
            readyMediaIdx = drawIdx;
            mediaCardDirty = true;
        }
    }

    private static final int MEDIA_ICON_PREV = 0;
    private static final int MEDIA_ICON_PLAY = 1;
    private static final int MEDIA_ICON_PAUSE = 2;
    private static final int MEDIA_ICON_NEXT = 3;

    private static final int MEDIA_PILL_NONE = 0;
    private static final int MEDIA_PILL_EXPAND = 1;
    private static final int MEDIA_PILL_MOON = 2;
    private static final int MEDIA_PILL_SUN = 3;
    private static final int MEDIA_PILL_MUSIC = 4;

    private static Paint makePressStroke(int color) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(2.4f);
        p.setColor(color);
        return p;
    }

    private static int applyPressTint(int color, boolean night) {
        int a = Color.alpha(color);
        int r = Color.red(color);
        int g = Color.green(color);
        int b = Color.blue(color);
        if (night) {
            r = Math.min(255, r + Math.round((255 - r) * 0.22f));
            g = Math.min(255, g + Math.round((255 - g) * 0.22f));
            b = Math.min(255, b + Math.round((255 - b) * 0.22f));
        } else {
            r = Math.max(0, Math.round(r * 0.86f));
            g = Math.max(0, Math.round(g * 0.86f));
            b = Math.max(0, Math.round(b * 0.86f));
        }
        return Color.argb(a, r, g, b);
    }

    private static int extractAmbientAccent(Bitmap art, int fallback) {
        if (art == null || art.isRecycled()) return fallback;
        try {
            int bw = art.getWidth();
            int bh = art.getHeight();
            if (bw <= 0 || bh <= 0) return fallback;
            long rSum = 0L, gSum = 0L, bSum = 0L;
            int count = 0;
            for (int yi = 1; yi <= 5; yi++) {
                int py = Math.min(bh - 1, (bh * yi) / 6);
                for (int xi = 1; xi <= 5; xi++) {
                    int px = Math.min(bw - 1, (bw * xi) / 6);
                    int p = art.getPixel(px, py);
                    if (Color.alpha(p) < 128) continue;
                    rSum += Color.red(p);
                    gSum += Color.green(p);
                    bSum += Color.blue(p);
                    count++;
                }
            }
            if (count <= 0) return fallback;
            return Color.rgb((int) (rSum / count), (int) (gSum / count), (int) (bSum / count));
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static void drawVectorMusicNote(Canvas c, float cx, float cy, float size, int color) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(color);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(Math.max(4f, size * 0.14f));
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);

        float stemH = size * 1.15f;
        float x1 = cx - size * 0.25f;
        float x2 = cx + size * 0.55f;
        float yTop1 = cy - stemH * 0.45f;
        float yTop2 = cy - stemH * 0.62f;
        float yBot1 = cy + stemH * 0.52f;
        float yBot2 = cy + stemH * 0.36f;

        c.drawLine(x1, yBot1, x1, yTop1, p);
        c.drawLine(x2, yBot2, x2, yTop2, p);
        c.drawLine(x1, yTop1, x2, yTop2, p);

        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setColor(color);
        c.drawOval(new RectF(x1 - size * 0.42f, yBot1 - size * 0.24f, x1 + size * 0.08f, yBot1 + size * 0.22f), fill);
        c.drawOval(new RectF(x2 - size * 0.42f, yBot2 - size * 0.24f, x2 + size * 0.08f, yBot2 + size * 0.22f), fill);
    }

    private static void drawMediaVectorTransport(
            Canvas c, float cx, float cy, float r, int bgColor, int fgColor, int iconKind, Paint ringStroke) {
        Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        bg.setColor(bgColor);
        c.drawCircle(cx, cy, r, bg);
        if (ringStroke != null) {
            c.drawCircle(cx, cy, r - 1f, ringStroke);
        }

        Paint fg = new Paint(Paint.ANTI_ALIAS_FLAG);
        fg.setColor(fgColor);
        fg.setStyle(Paint.Style.FILL);

        float s = r * 0.42f;
        Path path = new Path();
        if (iconKind == MEDIA_ICON_PLAY) {
            float ox = s * 0.14f;
            path.moveTo(cx - s * 0.62f + ox, cy - s * 0.86f);
            path.lineTo(cx + s * 0.92f + ox, cy);
            path.lineTo(cx - s * 0.62f + ox, cy + s * 0.86f);
            path.close();
            c.drawPath(path, fg);
        } else if (iconKind == MEDIA_ICON_PAUSE) {
            float barW = s * 0.46f;
            float barH = s * 1.56f;
            float gap = s * 0.34f;
            float cr = barW * 0.35f;
            c.drawRoundRect(new RectF(cx - gap * 0.5f - barW, cy - barH * 0.5f, cx - gap * 0.5f, cy + barH * 0.5f), cr, cr, fg);
            c.drawRoundRect(new RectF(cx + gap * 0.5f, cy - barH * 0.5f, cx + gap * 0.5f + barW, cy + barH * 0.5f), cr, cr, fg);
        } else if (iconKind == MEDIA_ICON_PREV) {
            float barW = s * 0.22f;
            float hHalf = s * 0.68f;
            c.drawRoundRect(new RectF(cx - s * 0.88f, cy - hHalf, cx - s * 0.88f + barW, cy + hHalf), 3f, 3f, fg);
            // Left triangle
            path.moveTo(cx - s * 0.62f, cy);
            path.lineTo(cx + s * 0.10f, cy - hHalf);
            path.lineTo(cx + s * 0.10f, cy + hHalf);
            path.close();
            // Right triangle
            path.moveTo(cx + s * 0.10f, cy);
            path.lineTo(cx + s * 0.84f, cy - hHalf);
            path.lineTo(cx + s * 0.84f, cy + hHalf);
            path.close();
            c.drawPath(path, fg);
        } else if (iconKind == MEDIA_ICON_NEXT) {
            float barW = s * 0.22f;
            float hHalf = s * 0.68f;
            c.drawRoundRect(new RectF(cx + s * 0.88f - barW, cy - hHalf, cx + s * 0.88f, cy + hHalf), 3f, 3f, fg);
            // Left triangle
            path.moveTo(cx - s * 0.84f, cy - hHalf);
            path.lineTo(cx - s * 0.10f, cy);
            path.lineTo(cx - s * 0.84f, cy + hHalf);
            path.close();
            // Right triangle
            path.moveTo(cx - s * 0.10f, cy - hHalf);
            path.lineTo(cx + s * 0.62f, cy);
            path.lineTo(cx - s * 0.10f, cy + hHalf);
            path.close();
            c.drawPath(path, fg);
        }
    }

    private static void drawMediaIconPillButton(
            Canvas c, float l, float t, float r, float b,
            int bgColor, Paint border, int textColor, int iconKind, String label, float textSize) {
        Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        bg.setColor(bgColor);
        RectF rect = new RectF(l, t, r, b);
        c.drawRoundRect(rect, 22f, 22f, bg);
        if (border != null) {
            c.drawRoundRect(rect, 22f, 22f, border);
        }
        Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG);
        tp.setColor(textColor);
        tp.setFakeBoldText(true);
        tp.setTextSize(textSize);
        Paint.FontMetrics fm = tp.getFontMetrics();
        float textY = rect.centerY() - (fm.ascent + fm.descent) * 0.5f;

        if (iconKind == MEDIA_PILL_NONE) {
            tp.setTextAlign(Paint.Align.CENTER);
            c.drawText(label, rect.centerX(), textY, tp);
            return;
        }

        float iconSize = textSize * 0.92f;
        float gap = 10f;
        float textW = tp.measureText(label);
        float totalW = iconSize + gap + textW;
        float startX = rect.centerX() - totalW * 0.5f;
        float iconCx = startX + iconSize * 0.5f;
        float iconCy = rect.centerY();

        drawPillVectorIcon(c, iconCx, iconCy, iconSize * 0.48f, textColor, iconKind);
        tp.setTextAlign(Paint.Align.LEFT);
        c.drawText(label, startX + iconSize + gap, textY, tp);
    }

    private static void drawPillVectorIcon(Canvas c, float cx, float cy, float rad, int color, int kind) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(color);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(Math.max(2.6f, rad * 0.24f));
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);

        if (kind == MEDIA_PILL_EXPAND) {
            // Clean expand-arrows icon
            float d = rad * 0.85f;
            float a = rad * 0.45f;
            c.drawLine(cx - d, cy + d, cx + d, cy - d, p);
            c.drawLine(cx + d - a, cy - d, cx + d, cy - d, p);
            c.drawLine(cx + d, cy - d, cx + d, cy - d + a, p);
            c.drawLine(cx - d, cy + d - a, cx - d, cy + d, p);
            c.drawLine(cx - d, cy + d, cx - d + a, cy + d, p);
        } else if (kind == MEDIA_PILL_MOON) {
            Path path = new Path();
            path.moveTo(cx + rad * 0.78f, cy + rad * 0.32f);
            path.cubicTo(cx + rad * 0.30f, cy + rad * 0.52f, cx - rad * 0.22f, cy + rad * 0.22f, cx - rad * 0.14f, cy - rad * 0.34f);
            path.cubicTo(cx - rad * 0.10f, cy - rad * 0.58f, cx + rad * 0.04f, cy - rad * 0.78f, cx + rad * 0.22f, cy - rad * 0.90f);
            path.cubicTo(cx - rad * 0.45f, cy - rad * 0.86f, cx - rad * 0.95f, cy - rad * 0.30f, cx - rad * 0.92f, cy + rad * 0.30f);
            path.cubicTo(cx - rad * 0.88f, cy + rad * 0.90f, cx - rad * 0.25f, cy + rad * 1.05f, cx + rad * 0.32f, cy + rad * 0.86f);
            path.cubicTo(cx + rad * 0.54f, cy + rad * 0.78f, cx + rad * 0.72f, cy + rad * 0.58f, cx + rad * 0.82f, cy + rad * 0.36f);
            path.close();
            c.drawPath(path, p);
        } else if (kind == MEDIA_PILL_SUN) {
            c.drawCircle(cx, cy, rad * 0.46f, p);
            for (int i = 0; i < 8; i++) {
                double ang = i * Math.PI / 4.0;
                float x1 = cx + (float) Math.cos(ang) * rad * 0.74f;
                float y1 = cy + (float) Math.sin(ang) * rad * 0.74f;
                float x2 = cx + (float) Math.cos(ang) * rad * 1.04f;
                float y2 = cy + (float) Math.sin(ang) * rad * 1.04f;
                c.drawLine(x1, y1, x2, y2, p);
            }
        } else if (kind == MEDIA_PILL_MUSIC) {
            drawVectorMusicNote(c, cx, cy, rad * 0.95f, color);
        }
    }

    private static void drawMediaPillButton(
            Canvas c, float l, float t, float r, float b,
            int bgColor, Paint border, int textColor, String label, float textSize) {
        drawMediaIconPillButton(c, l, t, r, b, bgColor, border, textColor, MEDIA_PILL_NONE, label, textSize);
    }

    private static String formatMediaMs(long ms) {
        long sec = Math.max(0L, ms / 1000L);
        return String.format(Locale.US, "%d:%02d", sec / 60L, sec % 60L);
    }

    private static String ellipsize(String s, int maxChars) {
        if (s == null) return "";
        return s.length() <= maxChars ? s : (s.substring(0, Math.max(1, maxChars - 1)) + "…");
    }

    private static String ellipsizeToWidth(String text, Paint p, float maxW) {
        if (text == null || text.isEmpty() || maxW <= 20f) return "";
        if (p.measureText(text) <= maxW) return text;
        int len = text.length();
        while (len > 1 && p.measureText(text, 0, len) + p.measureText("…") > maxW) {
            len--;
        }
        return text.substring(0, len) + "…";
    }

    /** Fits {@code text} into {@code maxW} by scaling Paint textSize between {@code minPx} and {@code maxPx}. */
    private static float fitTextSize(String text, Paint p, float maxPx, float minPx, float maxW) {
        if (text == null || text.isEmpty() || maxW <= 20f) return maxPx;
        p.setTextSize(maxPx);
        float w = p.measureText(text);
        if (w <= maxW || w <= 1f) return maxPx;
        float scaled = maxPx * (maxW / w);
        return Math.max(minPx, Math.min(maxPx, scaled));
    }

    /** Produces a smooth low-resolution ambient backdrop from album art without extra GPU passes. */
    private static Bitmap createSoftBackdropBitmap(Bitmap art) {
        if (art == null || art.isRecycled()) return null;
        Bitmap tiny = null;
        try {
            tiny = Bitmap.createScaledBitmap(art, 20, 20, true);
            return Bitmap.createScaledBitmap(tiny, 96, 96, true);
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (tiny != null && !tiny.isRecycled()) {
                tiny.recycle();
            }
        }
    }

    /**
     * Draws a HyperCar-inspired soft horizontal glow wash and ice-blue-to-white gradient lyric text.
     */
    private static void drawLyricWashAndText(
            Canvas c,
            String text,
            float left,
            float top,
            float right,
            float bottom,
            float maxPx,
            float minPx,
            boolean darkPalette) {
        if (text == null || text.isEmpty()) return;
        float cx = (left + right) * 0.5f;
        float cy = (top + bottom) * 0.5f;

        Paint washP = new Paint(Paint.ANTI_ALIAS_FLAG);
        int washCenter = darkPalette ? Color.argb(46, 170, 232, 255) : Color.argb(34, 10, 118, 224);
        int washMid = darkPalette ? Color.argb(26, 255, 255, 255) : Color.argb(18, 10, 118, 224);
        washP.setShader(new LinearGradient(
            left, cy, right, cy,
            new int[] { Color.TRANSPARENT, washMid, washCenter, washMid, Color.TRANSPARENT },
            new float[] { 0f, 0.16f, 0.50f, 0.84f, 1f },
            Shader.TileMode.CLAMP));
        c.drawRoundRect(new RectF(left, top, right, bottom), 18f, 18f, washP);

        Paint lineP = new Paint(Paint.ANTI_ALIAS_FLAG);
        int lineCol = darkPalette ? Color.argb(56, 188, 244, 255) : Color.argb(42, 10, 118, 224);
        lineP.setShader(new LinearGradient(
            left, bottom, right, bottom,
            new int[] { Color.TRANSPARENT, lineCol, Color.TRANSPARENT },
            new float[] { 0.08f, 0.50f, 0.92f },
            Shader.TileMode.CLAMP));
        c.drawRect(left + 12f, bottom - 1.5f, right - 12f, bottom, lineP);

        Paint lyricP = new Paint(Paint.ANTI_ALIAS_FLAG);
        lyricP.setTypeface(TF_BOLD);
        lyricP.setTextAlign(Paint.Align.CENTER);
        float maxW = Math.max(40f, (right - left) - 24f);
        float fitted = fitTextSize(text, lyricP, maxPx, minPx, maxW);
        lyricP.setTextSize(fitted);
        String drawn = ellipsizeToWidth(text, lyricP, maxW);
        float halfW = Math.max(40f, lyricP.measureText(drawn) * 0.5f);
        if (darkPalette) {
            lyricP.setShadowLayer(10f, 0f, 2f, Color.argb(150, 0, 0, 0));
            lyricP.setShader(new LinearGradient(
                cx - halfW, cy, cx + halfW, cy,
                new int[] { Color.rgb(188, 244, 255), Color.WHITE, Color.rgb(217, 231, 255) },
                new float[] { 0f, 0.5f, 1f },
                Shader.TileMode.CLAMP));
        } else {
            lyricP.setShader(new LinearGradient(
                cx - halfW, cy, cx + halfW, cy,
                new int[] { Color.rgb(9, 68, 86), Color.rgb(16, 27, 53), Color.rgb(34, 57, 103) },
                new float[] { 0f, 0.5f, 1f },
                Shader.TileMode.CLAMP));
        }
        Paint.FontMetrics fm = lyricP.getFontMetrics();
        float baseY = cy - (fm.ascent + fm.descent) * 0.5f;
        c.drawText(drawn, cx, baseY, lyricP);
    }

    /**
     * Draws the full-card multi-line lyrics area (HyperCar-inspired: 5-line tiered-alpha centered view
     * with soft horizontal wash and ice-blue gradient current line) inside the upper half of the Right Media Card.
     */
    private static void drawExpandedLyricsArea(
            Canvas c,
            int w,
            int h,
            CarMediaSessionTracker.NowPlayingSnapshot snap,
            boolean isPlaying,
            boolean darkPalette,
            boolean hasAlbumBackdrop,
            int cPrimaryText,
            int cSecondaryText,
            int cMutedText,
            int cAccent,
            int cPillBg,
            Paint hairline) {
        float areaLeft = w * 0.042f;
        float areaRight = w * 0.958f;
        float areaTop = h * 0.108f;
        float areaBot = h * 0.428f;
        float areaW = areaRight - areaLeft;
        float cx = (areaLeft + areaRight) * 0.5f;

        if (!hasAlbumBackdrop) {
            Paint boxBg = new Paint(Paint.ANTI_ALIAS_FLAG);
            boxBg.setColor(darkPalette ? Color.argb(118, 14, 21, 36) : Color.argb(150, 236, 242, 250));
            RectF boxRect = new RectF(areaLeft, areaTop, areaRight, areaBot);
            c.drawRoundRect(boxRect, 20f, 20f, boxBg);
            c.drawRoundRect(boxRect, 20f, 20f, hairline);
        }

        // Compact track title bar at the top of the lyrics panel so the song stays identifiable
        Paint miniTitleP = new Paint(Paint.ANTI_ALIAS_FLAG);
        miniTitleP.setColor(cSecondaryText);
        miniTitleP.setTypeface(TF_SEMIBOLD);
        miniTitleP.setTextSize(20f);
        miniTitleP.setTextAlign(Paint.Align.CENTER);
        String trackHead = snap.artist.isEmpty() ? snap.title : (snap.title + " · " + snap.artist);
        c.drawText(ellipsizeToWidth(trackHead, miniTitleP, areaW - 32f), cx, areaTop + 23f, miniTitleP);

        String[] win = snap.lyricWindow;
        boolean hasAny = false;
        if (isPlaying && win != null && win.length == 5) {
            for (String ln : win) {
                if (ln != null && !ln.isEmpty()) {
                    hasAny = true;
                    break;
                }
            }
        }
        float contentTop = areaTop + 32f;
        float contentBot = areaBot - 6f;
        float contentH = Math.max(40f, contentBot - contentTop);
        float maxTextW = areaW - 28f;

        if (!hasAny) {
            Paint emptyP = new Paint(Paint.ANTI_ALIAS_FLAG);
            emptyP.setColor(cMutedText);
            emptyP.setTypeface(TF_SEMIBOLD);
            emptyP.setTextSize(30f);
            emptyP.setTextAlign(Paint.Align.CENTER);
            String msg = isPlaying ? "暂无同步歌词（点此返回封面）" : "已暂停（点此返回封面）";
            Paint.FontMetrics fm = emptyP.getFontMetrics();
            float baseY = (contentTop + contentBot) * 0.5f - (fm.ascent + fm.descent) * 0.5f;
            c.drawText(ellipsizeToWidth(msg, emptyP, maxTextW), cx, baseY, emptyP);
            return;
        }

        String prev2 = win[0] != null ? win[0] : "";
        String prevLine = win[1] != null ? win[1] : "";
        String curLine = win[2] != null ? win[2] : "";
        String nextLine = win[3] != null ? win[3] : "";
        String next2 = win[4] != null ? win[4] : "";
        boolean singleLineOnly = prev2.isEmpty() && prevLine.isEmpty() && nextLine.isEmpty() && next2.isEmpty() && !curLine.isEmpty();

        if (singleLineOnly) {
            float hlTop = contentTop + contentH * 0.18f;
            float hlBot = contentBot - contentH * 0.18f;
            drawLyricWashAndText(c, curLine, areaLeft + 8f, hlTop, areaRight - 8f, hlBot, 44f, 28f, darkPalette);
            return;
        }

        boolean hasOuter = !prev2.isEmpty() || !next2.isEmpty();
        float rowPrev2Cy = contentTop + contentH * 0.10f;
        float rowPrev1Cy = contentTop + contentH * (hasOuter ? 0.27f : 0.20f);
        float rowCurTop = contentTop + contentH * (hasOuter ? 0.36f : 0.34f);
        float rowCurBot = contentTop + contentH * (hasOuter ? 0.64f : 0.68f);
        float rowNext1Cy = contentTop + contentH * (hasOuter ? 0.73f : 0.82f);
        float rowNext2Cy = contentTop + contentH * 0.90f;

        Paint outerP = new Paint(Paint.ANTI_ALIAS_FLAG);
        outerP.setColor(darkPalette ? Color.argb(104, 226, 232, 240) : Color.argb(105, 51, 65, 85));
        outerP.setTypeface(TF_SEMIBOLD);
        outerP.setTextAlign(Paint.Align.CENTER);

        Paint nearP = new Paint(Paint.ANTI_ALIAS_FLAG);
        nearP.setColor(darkPalette ? Color.argb(190, 236, 242, 250) : Color.argb(185, 51, 65, 85));
        nearP.setTypeface(TF_SEMIBOLD);
        nearP.setTextAlign(Paint.Align.CENTER);

        if (hasOuter && !prev2.isEmpty()) {
            float sz = fitTextSize(prev2, outerP, 20f, 16f, maxTextW);
            outerP.setTextSize(sz);
            Paint.FontMetrics fm = outerP.getFontMetrics();
            c.drawText(ellipsizeToWidth(prev2, outerP, maxTextW), cx, rowPrev2Cy - (fm.ascent + fm.descent) * 0.5f, outerP);
        }
        if (!prevLine.isEmpty()) {
            float sz = fitTextSize(prevLine, nearP, hasOuter ? 24f : 27f, 19f, maxTextW);
            nearP.setTextSize(sz);
            Paint.FontMetrics fm = nearP.getFontMetrics();
            c.drawText(ellipsizeToWidth(prevLine, nearP, maxTextW), cx, rowPrev1Cy - (fm.ascent + fm.descent) * 0.5f, nearP);
        }
        if (!nextLine.isEmpty()) {
            float sz = fitTextSize(nextLine, nearP, hasOuter ? 24f : 27f, 19f, maxTextW);
            nearP.setTextSize(sz);
            Paint.FontMetrics fm = nearP.getFontMetrics();
            c.drawText(ellipsizeToWidth(nextLine, nearP, maxTextW), cx, rowNext1Cy - (fm.ascent + fm.descent) * 0.5f, nearP);
        }
        if (hasOuter && !next2.isEmpty()) {
            float sz = fitTextSize(next2, outerP, 20f, 16f, maxTextW);
            outerP.setTextSize(sz);
            Paint.FontMetrics fm = outerP.getFontMetrics();
            c.drawText(ellipsizeToWidth(next2, outerP, maxTextW), cx, rowNext2Cy - (fm.ascent + fm.descent) * 0.5f, outerP);
        }
        if (!curLine.isEmpty()) {
            drawLyricWashAndText(
                c, curLine, areaLeft + 8f, rowCurTop, areaRight - 8f, rowCurBot,
                hasOuter ? 36f : 40f, 26f, darkPalette);
        }
    }

    private void maybeUploadHomeOverlayTextureLocked() {
        if (!homeOverlayDirty || homeOverlayTexId == 0) {
            return;
        }
        final Bitmap src;
        synchronized (homeBitmapLock) {
            if (readyHomeIdx < 0 || readyHomeIdx >= homeOverlayBitmaps.length) {
                return;
            }
            uploadingHomeIdx = readyHomeIdx;
            src = homeOverlayBitmaps[uploadingHomeIdx];
            homeOverlayDirty = false;
        }
        try {
            if (src != null && !src.isRecycled()) {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, homeOverlayTexId);
                if (!homeOverlayTexAllocated) {
                    GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, src, 0);
                    homeOverlayTexAllocated = true;
                } else {
                    GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, src);
                }
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
            }
        } finally {
            synchronized (homeBitmapLock) {
                uploadingHomeIdx = -1;
            }
        }
    }

    private void renderHomeOverlayBitmapOnWorker() {
        if (released) return;
        CarDisplayLayout.SplitGeometry sg = splitGeo;
        if (sg == null) return;
        CarDisplayLayout.CardRect card = sg.activePrimaryCard();
        int w = Math.max(480, card.width);
        int h = Math.max(320, card.height);

        int drawIdx = -1;
        Bitmap bmp = null;
        synchronized (homeBitmapLock) {
            for (int i = 0; i < homeOverlayBitmaps.length; i++) {
                if (i != readyHomeIdx && i != uploadingHomeIdx) {
                    drawIdx = i;
                    break;
                }
            }
            if (drawIdx < 0) return;
            bmp = homeOverlayBitmaps[drawIdx];
            if (bmp == null || bmp.isRecycled()) {
                bmp = Bitmap.createBitmap(HOME_TEX_W, HOME_TEX_H, Bitmap.Config.ARGB_8888);
                homeOverlayBitmaps[drawIdx] = bmp;
            }
        }

        Context ctx = CarDisplayController.getAppContext();
        List<CarDisplayController.AppEntry> entries = CarDisplayController.getWhitelistAppEntries(ctx);
        int visibleCount = Math.min(entries.size(), CarDisplayLayout.HOME_MAX_VISIBLE_APPS);
        boolean night = nightMode;
        int focusIdx = homeFocusIndex;
        int pressedHit = homePressedHit;

        final int cOuterBg = night ? Color.rgb(10, 13, 20) : Color.rgb(236, 239, 245);
        final int cPanelBgTop = night ? Color.rgb(18, 24, 38) : Color.rgb(249, 251, 254);
        final int cPanelBgBottom = night ? Color.rgb(12, 16, 26) : Color.rgb(239, 243, 249);
        final int cFocusFill = night ? Color.argb(66, 10, 132, 255) : Color.argb(34, 0, 122, 255);
        final int cHairline = night ? Color.argb(28, 255, 255, 255) : Color.argb(24, 15, 23, 42);
        final int cPrimaryText = night ? Color.rgb(248, 250, 252) : Color.rgb(15, 23, 42);
        final int cSecondaryText = night ? Color.rgb(168, 182, 204) : Color.rgb(92, 106, 128);
        final int cSplitPill = night ? Color.argb(210, 32, 42, 62) : Color.rgb(230, 236, 245);
        final int cDangerPill = night ? Color.rgb(235, 68, 58) : Color.rgb(220, 38, 38);
        final int cAccent = night ? Color.rgb(10, 132, 255) : Color.rgb(0, 122, 255);

        Canvas c = new Canvas(bmp);
        c.save();
        c.scale(HOME_TEX_W / (float) w, HOME_TEX_H / (float) h);
        c.drawColor(cOuterBg);

        RectF panelRect = new RectF(1f, 1f, w - 1f, h - 1f);
        Paint panelBg = new Paint(Paint.ANTI_ALIAS_FLAG);
        panelBg.setShader(new LinearGradient(0f, 0f, 0f, h, cPanelBgTop, cPanelBgBottom, Shader.TileMode.CLAMP));
        c.drawRoundRect(panelRect, 26f, 26f, panelBg);

        Paint hairline = new Paint(Paint.ANTI_ALIAS_FLAG);
        hairline.setStyle(Paint.Style.STROKE);
        hairline.setStrokeWidth(1.5f);
        hairline.setColor(cHairline);
        c.drawRoundRect(panelRect, 26f, 26f, hairline);

        // Header Zone (ny: 0.03..0.19)
        Paint titleP = new Paint(Paint.ANTI_ALIAS_FLAG);
        titleP.setColor(cPrimaryText);
        titleP.setFakeBoldText(true);
        titleP.setTextSize(34f);
        c.drawText("CarPlay 应用", w * 0.042f, h * 0.095f, titleP);

        Paint subP = new Paint(Paint.ANTI_ALIAS_FLAG);
        subP.setColor(cSecondaryText);
        subP.setFakeBoldText(true);
        subP.setTextSize(22f);
        String time = mediaClockFormat.format(new Date(System.currentTimeMillis()));
        c.drawText(time + (sg.splitMode ? " · 双区布局" : " · 全屏模式"), w * 0.042f, h * 0.155f, subP);

        Paint hdrPressStroke = makePressStroke(cAccent);
        boolean splitPressed = (pressedHit == CarDisplayLayout.HOME_HIT_SPLIT_TOGGLE);
        boolean stopPressed = (pressedHit == CarDisplayLayout.HOME_HIT_STOP_SESSION);
        boolean closePressed = (pressedHit == CarDisplayLayout.HOME_HIT_CLOSE);
        drawMediaPillButton(c, w * 0.44f, h * 0.045f, w * 0.63f, h * 0.165f,
            splitPressed ? applyPressTint(cSplitPill, night) : cSplitPill,
            splitPressed ? hdrPressStroke : hairline, cPrimaryText, sg.splitMode ? "切换全屏" : "切换分屏", 23f);
        drawMediaPillButton(c, w * 0.65f, h * 0.045f, w * 0.81f, h * 0.165f,
            stopPressed ? applyPressTint(cDangerPill, night) : cDangerPill,
            stopPressed ? makePressStroke(Color.WHITE) : null, Color.WHITE, "结束投屏", 23f);
        drawMediaPillButton(c, w * 0.83f, h * 0.045f, w * 0.96f, h * 0.165f,
            closePressed ? applyPressTint(cAccent, night) : cAccent,
            closePressed ? makePressStroke(Color.WHITE) : null, Color.WHITE, "返回", 23f);

        if (visibleCount <= 0) {
            Paint emptyP = new Paint(Paint.ANTI_ALIAS_FLAG);
            emptyP.setColor(cSecondaryText);
            emptyP.setTextAlign(Paint.Align.CENTER);
            emptyP.setTextSize(26f);
            c.drawText("尚未配置车载应用，请在手机端【应用】页勾选", w * 0.50f, h * 0.56f, emptyP);
        } else {
            int cols = 4;
            int rows = (visibleCount > 8) ? 3 : 2;
            float gridL = w * 0.03f;
            float gridT = h * 0.21f;
            float gridW = w * 0.94f;
            float gridH = h * 0.75f;
            float cellW = gridW / cols;
            float cellH = gridH / rows;
            float padX = Math.max(8f, cellW * 0.045f);
            float padY = Math.max(8f, cellH * 0.055f);

            Paint focusTileBg = new Paint(Paint.ANTI_ALIAS_FLAG);
            focusTileBg.setColor(cFocusFill);
            Paint focusRing = new Paint(Paint.ANTI_ALIAS_FLAG);
            focusRing.setStyle(Paint.Style.STROKE);
            focusRing.setStrokeWidth(4.5f);
            focusRing.setColor(cAccent);
            Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            Paint lblP = new Paint(Paint.ANTI_ALIAS_FLAG);
            lblP.setColor(cPrimaryText);
            lblP.setTextAlign(Paint.Align.CENTER);
            lblP.setFakeBoldText(true);
            lblP.setTextSize(rows == 3 ? 23f : 26f);

            for (int i = 0; i < visibleCount; i++) {
                CarDisplayController.AppEntry app = entries.get(i);
                int r = i / cols;
                int col = i % cols;
                RectF tile = new RectF(
                    gridL + col * cellW + padX,
                    gridT + r * cellH + padY,
                    gridL + (col + 1) * cellW - padX,
                    gridT + (r + 1) * cellH - padY);
                boolean isFocused = (i == focusIdx);
                boolean isPressed = (i == pressedHit);
                // Borderless Apple CarPlay aesthetic: render focus halo only on rotary-selected app
                if (isFocused) {
                    c.drawRoundRect(tile, 24f, 24f, focusTileBg);
                    c.drawRoundRect(tile, 24f, 24f, focusRing);
                }

                float innerW = tile.width();
                float innerH = tile.height();
                float iconSize = Math.min(innerW * 0.50f, innerH * 0.56f);
                float ix = tile.centerX() - iconSize * 0.5f;
                float iy = tile.top + innerH * 0.11f;
                RectF iconDst = new RectF(ix, iy, ix + iconSize, iy + iconSize);
                float ir = iconSize * 0.25f;
                if (isPressed) {
                    float hitPad = Math.max(10f, iconSize * 0.10f);
                    RectF pressRect = new RectF(
                        Math.max(tile.left, iconDst.left - hitPad),
                        Math.max(tile.top, iconDst.top - hitPad),
                        Math.min(tile.right, iconDst.right + hitPad),
                        Math.min(tile.bottom, iconDst.bottom + (tile.bottom - iconDst.bottom) * 0.82f));
                    Paint pressFill = new Paint(Paint.ANTI_ALIAS_FLAG);
                    pressFill.setColor(night ? Color.argb(82, 56, 189, 248) : Color.argb(46, 0, 122, 255));
                    c.drawRoundRect(pressRect, 24f, 24f, pressFill);
                    c.drawRoundRect(pressRect, 24f, 24f, focusRing);
                    float shrink = iconSize * 0.04f;
                    iconDst = new RectF(
                        iconDst.left + shrink,
                        iconDst.top + shrink,
                        iconDst.right - shrink,
                        iconDst.bottom - shrink);
                    ir = iconDst.width() * 0.25f;
                }

                Bitmap iconBmp = (ctx != null)
                    ? CarDisplayController.getCachedAppIconBitmap(ctx, app.packageName, 128)
                    : null;
                if (iconBmp != null && !iconBmp.isRecycled()) {
                    c.save();
                    Path clip = new Path();
                    clip.addRoundRect(iconDst, ir, ir, Path.Direction.CW);
                    c.clipPath(clip);
                    c.drawBitmap(iconBmp, new Rect(0, 0, iconBmp.getWidth(), iconBmp.getHeight()), iconDst, iconPaint);
                    if (isPressed) {
                        Paint dimP = new Paint(Paint.ANTI_ALIAS_FLAG);
                        dimP.setColor(Color.argb(48, 0, 0, 0));
                        c.drawRect(iconDst, dimP);
                    }
                    c.restore();
                    c.drawRoundRect(iconDst, ir, ir, hairline);
                } else {
                    Paint fb = new Paint(Paint.ANTI_ALIAS_FLAG);
                    fb.setColor(cSplitPill);
                    c.drawRoundRect(iconDst, ir, ir, fb);
                }

                c.drawText(
                    ellipsizeToWidth(app.label, lblP, innerW - 14f),
                    tile.centerX(),
                    iconDst.bottom + (tile.bottom - iconDst.bottom) * 0.62f,
                    lblP);
            }
        }
        c.restore();

        synchronized (homeBitmapLock) {
            readyHomeIdx = drawIdx;
            homeOverlayDirty = true;
        }
        if (homeOverlayVisible && glHandler != null) {
            glHandler.post(() -> {
                if (!released) {
                    renderCurrentFrameLocked();
                }
            });
        }
    }

    private void maybeUpdateDockTextureLocked(CarDisplayLayout.SplitGeometry sg) {
        long nowMs = System.currentTimeMillis();
        long minuteBucket = nowMs / 60_000L;
        int batteryPct = CarDisplayController.getPhoneBatteryPercent();
        String[] quick = CarDisplayController.getQuickDockLabels();
        int focusedSlot = CarDisplayController.getLastFocusedSlot();
        boolean homeOpen = homeOverlayVisible;
        boolean night = nightMode;
        int dockFocus = homeOpen ? CarDisplayLayout.DOCK_SLOT_NONE : dockKnobFocusSlot;
        String stateKey = quick[0] + "|" + quick[1] + "|" + sg.splitMode + "|" + batteryPct
            + "|" + focusedSlot + "|" + homeOpen + "|" + night + "|" + dockFocus;
        if (minuteBucket == lastDockMinuteBucket && stateKey.equals(lastDockStateKey)) {
            return;
        }
        lastDockMinuteBucket = minuteBucket;
        lastDockStateKey = stateKey;
        String minute = dockTimeFormat.format(new Date(nowMs));
        Bitmap[] appIcons = CarDisplayController.getQuickDockBitmaps(96);

        int dockW = sg.dockWidth;
        int dockH = Math.max(240, sg.safeHeight > 0 ? sg.safeHeight : sg.outH);
        if (dockBitmap == null || dockBitmap.isRecycled() || dockBmpW != dockW || dockBmpH != dockH) {
            if (dockBitmap != null && !dockBitmap.isRecycled()) {
                dockBitmap.recycle();
            }
            dockBitmap = Bitmap.createBitmap(dockW, dockH, Bitmap.Config.ARGB_8888);
            dockBmpW = dockW;
            dockBmpH = dockH;
            dockTexAllocated = false;
        }
        Canvas canvas = new Canvas(dockBitmap);
        // Apple CarPlay obsidian (night) or crisp daylight light sidebar with hairline divider
        canvas.drawColor(night ? Color.rgb(17, 22, 34) : Color.rgb(244, 246, 250));
        Paint divider = new Paint();
        divider.setColor(night ? Color.argb(26, 255, 255, 255) : Color.argb(24, 15, 23, 42));
        divider.setStrokeWidth(1.5f);
        canvas.drawLine(dockW - 1f, 0f, dockW - 1f, dockH, divider);

        // 1. Top Status Zone (0.00..0.17): Big CarPlay Clock + Live Status Dot + Battery Capsule
        Paint clockPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        clockPaint.setTextAlign(Paint.Align.CENTER);
        clockPaint.setColor(night ? Color.WHITE : Color.rgb(17, 24, 39));
        clockPaint.setTypeface(TF_BOLD);
        clockPaint.setFontFeatureSettings("tnum");
        clockPaint.setTextSize(Math.max(32f, dockW * 0.265f));
        canvas.drawText(minute, dockW * 0.5f, dockH * 0.082f, clockPaint);

        drawStatusSignalAndBattery(canvas, dockW, dockH * 0.125f, batteryPct, night);

        // 2. Quick Slot 1 (Left Map App, 0.17..0.33) & Quick Slot 2 (Right Music App, 0.33..0.49)
        drawDockAppIconSlot(
            canvas, dockW, dockH, 0.25f, appIcons[0], quick[0],
            Color.rgb(10, 132, 255), focusedSlot == CarDisplayLayout.SLOT_PRIMARY,
            dockFocus == CarDisplayLayout.DOCK_SLOT_QUICK_1, night);
        drawDockAppIconSlot(
            canvas, dockW, dockH, 0.41f, appIcons[1], quick[1],
            Color.rgb(48, 209, 88), sg.splitMode && focusedSlot == CarDisplayLayout.SLOT_SECONDARY,
            dockFocus == CarDisplayLayout.DOCK_SLOT_QUICK_2, night);

        // 3. Split / Fullscreen Toggle (0.49..0.65)
        drawDockSplitToggleButton(
            canvas, dockW, dockH, 0.57f, sg.splitMode,
            dockFocus == CarDisplayLayout.DOCK_SLOT_SPLIT_TOGGLE, night);

        // 4. Vector Back Button (0.65..0.81)
        drawDockBackButton(
            canvas, dockW, dockH, 0.73f,
            dockFocus == CarDisplayLayout.DOCK_SLOT_BACK, night);

        // 5. Apple CarPlay 3x3 App Grid Home Button (0.81..0.98)
        drawDockCarPlayHomeGrid(
            canvas, dockW, dockH, 0.895f, homeOpen,
            dockFocus == CarDisplayLayout.DOCK_SLOT_HOME, night);

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, dockTexId);
        if (!dockTexAllocated) {
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, dockBitmap, 0);
            dockTexAllocated = true;
        } else {
            GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, dockBitmap);
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
    }

    private static void drawStatusSignalAndBattery(Canvas canvas, int dockW, float cy, int batteryPct, boolean night) {
        boolean lowBat = batteryPct >= 0 && batteryPct <= 20;
        String batText = batteryPct >= 0 ? (batteryPct + "%") : "--";

        Paint batPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        batPaint.setTextAlign(Paint.Align.LEFT);
        batPaint.setTypeface(TF_SEMIBOLD);
        batPaint.setFontFeatureSettings("tnum");
        batPaint.setTextSize(Math.max(17f, dockW * 0.118f));
        batPaint.setColor(lowBat
            ? Color.rgb(255, 149, 0)
            : (night ? Color.rgb(208, 222, 242) : Color.rgb(55, 65, 81)));

        float dotR = 4.5f;
        float capW = Math.max(24f, dockW * 0.17f);
        float capH = Math.max(13f, capW * 0.52f);
        float nubW = 2.8f;
        float gap = 6f;
        float textW = batPaint.measureText(batText);
        float totalW = (dotR * 2f) + gap + capW + nubW + gap + textW;
        float x = (dockW - totalW) * 0.5f;

        // Live connected status dot (replaces static fake signal bars)
        Paint dotP = new Paint(Paint.ANTI_ALIAS_FLAG);
        dotP.setColor(night ? Color.rgb(48, 209, 88) : Color.rgb(22, 163, 74));
        canvas.drawCircle(x + dotR, cy, dotR, dotP);
        x += dotR * 2f + gap;

        // Vector battery capsule
        RectF body = new RectF(x, cy - capH * 0.5f, x + capW, cy + capH * 0.5f);
        Paint outline = new Paint(Paint.ANTI_ALIAS_FLAG);
        outline.setStyle(Paint.Style.STROKE);
        outline.setStrokeWidth(1.8f);
        outline.setColor(lowBat
            ? Color.rgb(255, 149, 0)
            : (night ? Color.argb(175, 208, 222, 242) : Color.argb(175, 55, 65, 81)));
        canvas.drawRoundRect(body, 3.5f, 3.5f, outline);

        Paint nub = new Paint(Paint.ANTI_ALIAS_FLAG);
        nub.setColor(outline.getColor());
        canvas.drawRoundRect(new RectF(body.right + 1f, cy - capH * 0.24f, body.right + 1f + nubW, cy + capH * 0.24f), 1.4f, 1.4f, nub);

        int pct = batteryPct >= 0 ? Math.max(4, Math.min(100, batteryPct)) : 65;
        float inset = 2.5f;
        float fillW = Math.max(2f, (capW - inset * 2f) * (pct / 100f));
        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setColor(lowBat
            ? Color.rgb(255, 149, 0)
            : (night ? Color.rgb(48, 209, 88) : Color.rgb(22, 163, 74)));
        canvas.drawRoundRect(new RectF(body.left + inset, body.top + inset, body.left + inset + fillW, body.bottom - inset), 1.8f, 1.8f, fill);

        x = body.right + nubW + gap;
        Paint.FontMetrics fm = batPaint.getFontMetrics();
        float textY = cy - (fm.ascent + fm.descent) * 0.5f;
        canvas.drawText(batText, x, textY, batPaint);
    }

    private static void drawDockKnobFocusHalo(Canvas canvas, int dockW, RectF target, float radius) {
        RectF halo = new RectF(
            Math.max(4f, target.left - 5f),
            Math.max(4f, target.top - 5f),
            Math.min(dockW - 4f, target.right + 5f),
            target.bottom + 5f);
        Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
        glow.setStyle(Paint.Style.STROKE);
        glow.setStrokeWidth(9f);
        glow.setColor(Color.argb(95, 46, 184, 255));
        canvas.drawRoundRect(halo, radius + 4f, radius + 4f, glow);

        Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeWidth(4.5f);
        ring.setColor(Color.rgb(46, 184, 255));
        canvas.drawRoundRect(halo, radius + 4f, radius + 4f, ring);
    }

    private static void drawDockAppIconSlot(
            Canvas canvas, int dockW, int dockH,
            float centerFracY, Bitmap iconBmp, String fallbackLabel,
            int accentColor, boolean showActiveCapsule, boolean knobFocused, boolean night) {
        float cy = dockH * centerFracY;
        float iconSize = Math.min(dockW * 0.54f, dockH * 0.115f);
        float left = (dockW - iconSize) * 0.5f;
        float top = cy - iconSize * 0.5f;
        RectF dst = new RectF(left, top, left + iconSize, top + iconSize);
        float radius = iconSize * 0.25f;

        if (showActiveCapsule) {
            Paint cap = new Paint(Paint.ANTI_ALIAS_FLAG);
            cap.setColor(accentColor);
            canvas.drawRoundRect(new RectF(5f, cy - iconSize * 0.26f, 11f, cy + iconSize * 0.26f), 3.5f, 3.5f, cap);
        }

        if (iconBmp != null && !iconBmp.isRecycled()) {
            canvas.save();
            Path clip = new Path();
            clip.addRoundRect(dst, radius, radius, Path.Direction.CW);
            canvas.clipPath(clip);
            Paint bmpPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            canvas.drawBitmap(iconBmp, new Rect(0, 0, iconBmp.getWidth(), iconBmp.getHeight()), dst, bmpPaint);
            canvas.restore();

            Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(1.5f);
            stroke.setColor(night ? Color.argb(45, 255, 255, 255) : Color.argb(32, 15, 23, 42));
            canvas.drawRoundRect(dst, radius, radius, stroke);
        } else {
            Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
            bg.setColor(night ? Color.rgb(30, 40, 62) : Color.rgb(226, 232, 240));
            canvas.drawRoundRect(dst, radius, radius, bg);
            Paint txt = new Paint(Paint.ANTI_ALIAS_FLAG);
            txt.setColor(night ? Color.WHITE : Color.rgb(17, 24, 39));
            txt.setTextAlign(Paint.Align.CENTER);
            txt.setFakeBoldText(true);
            txt.setTextSize(Math.max(20f, dockW * 0.15f));
            Paint.FontMetrics fm = txt.getFontMetrics();
            float ty = cy - (fm.ascent + fm.descent) * 0.5f;
            canvas.drawText(fallbackLabel != null ? fallbackLabel : "App", dockW * 0.5f, ty, txt);
        }
        if (knobFocused) {
            drawDockKnobFocusHalo(canvas, dockW, dst, radius);
        }
    }

    private static void drawDockSplitToggleButton(
            Canvas canvas, int dockW, int dockH, float centerFracY,
            boolean splitMode, boolean knobFocused, boolean night) {
        float cy = dockH * centerFracY;
        float w = dockW * 0.66f;
        float h = dockH * 0.115f;
        RectF pill = new RectF((dockW - w) * 0.5f, cy - h * 0.5f, (dockW + w) * 0.5f, cy + h * 0.5f);

        Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        if (splitMode) {
            bg.setColor(night ? Color.argb(72, 10, 132, 255) : Color.rgb(219, 234, 254));
        } else {
            bg.setColor(night ? Color.argb(195, 28, 37, 54) : Color.rgb(231, 236, 245));
        }
        canvas.drawRoundRect(pill, 22f, 22f, bg);

        if (splitMode) {
            Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(2f);
            stroke.setColor(night ? Color.rgb(10, 132, 255) : Color.rgb(0, 122, 255));
            canvas.drawRoundRect(pill, 22f, 22f, stroke);
        }

        int ink = night ? Color.WHITE : (splitMode ? Color.rgb(0, 102, 220) : Color.rgb(17, 24, 39));

        // Vector split [■|□] or fullscreen [■■] glyph
        float gw = w * 0.50f;
        float gh = h * 0.34f;
        float gLeft = dockW * 0.5f - gw * 0.5f;
        float gTop = cy - h * 0.28f;
        Paint outline = new Paint(Paint.ANTI_ALIAS_FLAG);
        outline.setStyle(Paint.Style.STROKE);
        outline.setStrokeWidth(3f);
        outline.setColor(ink);
        canvas.drawRoundRect(new RectF(gLeft, gTop, gLeft + gw, gTop + gh), 6f, 6f, outline);
        if (splitMode) {
            float divX = gLeft + gw * 0.60f;
            canvas.drawLine(divX, gTop + 2f, divX, gTop + gh - 2f, outline);
        } else {
            Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
            fill.setColor(night ? Color.argb(120, 255, 255, 255) : Color.argb(70, 17, 24, 39));
            canvas.drawRoundRect(new RectF(gLeft + 5f, gTop + 5f, gLeft + gw - 5f, gTop + gh - 5f), 4f, 4f, fill);
        }

        Paint lbl = new Paint(Paint.ANTI_ALIAS_FLAG);
        lbl.setColor(ink);
        lbl.setTextAlign(Paint.Align.CENTER);
        lbl.setFakeBoldText(true);
        lbl.setTextSize(Math.max(20f, dockW * 0.145f));
        canvas.drawText(splitMode ? "分屏" : "全屏", dockW * 0.5f, cy + h * 0.36f, lbl);
        if (knobFocused) {
            drawDockKnobFocusHalo(canvas, dockW, pill, 22f);
        }
    }

    private static void drawDockBackButton(
            Canvas canvas, int dockW, int dockH, float centerFracY, boolean knobFocused, boolean night) {
        float cy = dockH * centerFracY;
        float w = dockW * 0.66f;
        float h = dockH * 0.115f;
        RectF pill = new RectF((dockW - w) * 0.5f, cy - h * 0.5f, (dockW + w) * 0.5f, cy + h * 0.5f);

        Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        bg.setColor(night ? Color.argb(195, 28, 37, 54) : Color.rgb(231, 236, 245));
        canvas.drawRoundRect(pill, 22f, 22f, bg);

        // Crisp vector "<" chevron
        Paint chevron = new Paint(Paint.ANTI_ALIAS_FLAG);
        chevron.setStyle(Paint.Style.STROKE);
        chevron.setStrokeCap(Paint.Cap.ROUND);
        chevron.setStrokeJoin(Paint.Join.ROUND);
        chevron.setStrokeWidth(4.5f);
        chevron.setColor(night ? Color.WHITE : Color.rgb(17, 24, 39));
        Path p = new Path();
        float cx = dockW * 0.5f;
        float arrowCy = cy - h * 0.12f;
        p.moveTo(cx + 8f, arrowCy - 12f);
        p.lineTo(cx - 8f, arrowCy);
        p.lineTo(cx + 8f, arrowCy + 12f);
        canvas.drawPath(p, chevron);

        Paint lbl = new Paint(Paint.ANTI_ALIAS_FLAG);
        lbl.setColor(night ? Color.rgb(224, 232, 245) : Color.rgb(31, 41, 55));
        lbl.setTextAlign(Paint.Align.CENTER);
        lbl.setFakeBoldText(true);
        lbl.setTextSize(Math.max(20f, dockW * 0.145f));
        canvas.drawText("返回", dockW * 0.5f, cy + h * 0.36f, lbl);
        if (knobFocused) {
            drawDockKnobFocusHalo(canvas, dockW, pill, 22f);
        }
    }

    private static void drawDockCarPlayHomeGrid(
            Canvas canvas, int dockW, int dockH, float centerFracY,
            boolean active, boolean knobFocused, boolean night) {
        float cy = dockH * centerFracY;
        float w = dockW * 0.66f;
        float h = dockH * 0.12f;
        RectF pill = new RectF((dockW - w) * 0.5f, cy - h * 0.5f, (dockW + w) * 0.5f, cy + h * 0.5f);

        Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        if (active) {
            bg.setColor(night ? Color.rgb(10, 132, 255) : Color.rgb(0, 122, 255));
        } else {
            bg.setColor(night ? Color.argb(215, 34, 45, 66) : Color.rgb(231, 236, 245));
        }
        canvas.drawRoundRect(pill, 24f, 24f, bg);

        // Iconic Apple CarPlay 3x3 rounded-square dot matrix
        Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
        dot.setColor((active || night) ? Color.WHITE : Color.rgb(17, 24, 39));
        float dotSize = Math.max(9f, dockW * 0.068f);
        float gap = Math.max(7f, dockW * 0.052f);
        float gridW = dotSize * 3f + gap * 2f;
        float startX = dockW * 0.5f - gridW * 0.5f;
        float startY = cy - gridW * 0.5f;
        for (int r = 0; r < 3; r++) {
            for (int c = 0; c < 3; c++) {
                float x = startX + c * (dotSize + gap);
                float y = startY + r * (dotSize + gap);
                canvas.drawRoundRect(new RectF(x, y, x + dotSize, y + dotSize), 3.5f, 3.5f, dot);
            }
        }
        if (knobFocused) {
            drawDockKnobFocusHalo(canvas, dockW, pill, 24f);
        }
    }

    private static EGLConfig chooseEglConfig(EGLDisplay display) {
        int[] attribs = new int[] {
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        };
        EGLConfig[] configs = new EGLConfig[1];
        int[] numConfigs = new int[1];
        if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0) {
            return null;
        }
        return configs[0];
    }

    public void release() {
        if (released) return;
        released = true;
        CarMediaSessionTracker.removeListener(mediaSessionListener);
        CarMediaSessionTracker.disconnectNeteaseLyricsBrowser();
        if (mediaHandler != null) {
            mediaHandler.removeCallbacksAndMessages(null);
        }
        if (mediaThread != null) {
            mediaThread.quitSafely();
            try {
                mediaThread.join(500L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            mediaThread = null;
            mediaHandler = null;
        }
        if (glHandler != null) {
            final CountDownLatch latch = new CountDownLatch(1);
            glHandler.post(() -> {
                releaseGlOnThread();
                latch.countDown();
            });
            try {
                latch.await(1500L, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
        if (glThread != null) {
            glThread.quitSafely();
            try {
                glThread.join(1000L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            glThread = null;
        }
        synchronized (mediaBitmapLock) {
            for (int i = 0; i < mediaCardBitmaps.length; i++) {
                if (mediaCardBitmaps[i] != null && !mediaCardBitmaps[i].isRecycled()) {
                    mediaCardBitmaps[i].recycle();
                }
                mediaCardBitmaps[i] = null;
            }
            readyMediaIdx = -1;
            uploadingMediaIdx = -1;
            mediaCardDirty = false;
        }
        synchronized (homeBitmapLock) {
            for (int i = 0; i < homeOverlayBitmaps.length; i++) {
                if (homeOverlayBitmaps[i] != null && !homeOverlayBitmaps[i].isRecycled()) {
                    homeOverlayBitmaps[i].recycle();
                }
                homeOverlayBitmaps[i] = null;
            }
            readyHomeIdx = -1;
            uploadingHomeIdx = -1;
            homeOverlayDirty = false;
        }
        if (dockBitmap != null && !dockBitmap.isRecycled()) {
            dockBitmap.recycle();
        }
        dockBitmap = null;
        if (clusterOverlayBitmap != null && !clusterOverlayBitmap.isRecycled()) {
            clusterOverlayBitmap.recycle();
        }
        clusterOverlayBitmap = null;
    }

    private void releaseGlOnThread() {
        destroyClusterSurfaceOnThreadLocked();
        if (glHandler != null) {
            glHandler.removeCallbacks(throttledRenderRunnable);
            glHandler.removeCallbacks(staticRepaintRunnable);
            glHandler.removeCallbacks(mediaRepaintRunnable);
            glHandler.removeCallbacks(focusAnimRunnable);
            if (pendingClusterMapRestore != null) {
                glHandler.removeCallbacks(pendingClusterMapRestore);
                pendingClusterMapRestore = null;
            }
        }
        focusAnimActive = false;
        focusAnimScheduled = false;
        if (virtualDisplaySurface != null) {
            try { virtualDisplaySurface.release(); } catch (Throwable ignored) {}
            virtualDisplaySurface = null;
        }
        if (surfaceTexturePrimary != null) {
            try { surfaceTexturePrimary.setOnFrameAvailableListener(null); } catch (Throwable ignored) {}
            try { surfaceTexturePrimary.release(); } catch (Throwable ignored) {}
            surfaceTexturePrimary = null;
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            if (eglContext != EGL14.EGL_NO_CONTEXT && eglSurface != EGL14.EGL_NO_SURFACE) {
                try {
                    EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext);
                } catch (Throwable ignored) {}
            }
            if (oesTexPrimary != 0) {
                GLES20.glDeleteTextures(1, new int[] { oesTexPrimary }, 0);
                oesTexPrimary = 0;
            }
            if (dockTexId != 0) {
                GLES20.glDeleteTextures(1, new int[] { dockTexId }, 0);
                dockTexId = 0;
            }
            if (mediaCardTexId != 0) {
                GLES20.glDeleteTextures(1, new int[] { mediaCardTexId }, 0);
                mediaCardTexId = 0;
            }
            if (homeOverlayTexId != 0) {
                GLES20.glDeleteTextures(1, new int[] { homeOverlayTexId }, 0);
                homeOverlayTexId = 0;
            }
            if (clusterOverlayTexId != 0) {
                GLES20.glDeleteTextures(1, new int[] { clusterOverlayTexId }, 0);
                clusterOverlayTexId = 0;
            }
            if (programId != 0) {
                GLES20.glDeleteProgram(programId);
                programId = 0;
            }
            if (dockProgramId != 0) {
                GLES20.glDeleteProgram(dockProgramId);
                dockProgramId = 0;
            }
            if (focusProgramId != 0) {
                GLES20.glDeleteProgram(focusProgramId);
                focusProgramId = 0;
            }
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (eglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, eglSurface);
                eglSurface = EGL14.EGL_NO_SURFACE;
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext);
                eglContext = EGL14.EGL_NO_CONTEXT;
            }
            EGL14.eglTerminate(eglDisplay);
            eglDisplay = EGL14.EGL_NO_DISPLAY;
        }
    }

    private static int buildProgram(String vs, String fs) {
        int vShader = compileShader(GLES20.GL_VERTEX_SHADER, vs);
        int fShader = compileShader(GLES20.GL_FRAGMENT_SHADER, fs);
        if (vShader == 0 || fShader == 0) return 0;
        int prog = GLES20.glCreateProgram();
        GLES20.glAttachShader(prog, vShader);
        GLES20.glAttachShader(prog, fShader);
        GLES20.glLinkProgram(prog);
        int[] linkStatus = new int[1];
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linkStatus, 0);
        GLES20.glDeleteShader(vShader);
        GLES20.glDeleteShader(fShader);
        if (linkStatus[0] == 0) {
            GLES20.glDeleteProgram(prog);
            return 0;
        }
        return prog;
    }

    private static int compileShader(int type, String src) {
        int shader = GLES20.glCreateShader(type);
        if (shader == 0) return 0;
        GLES20.glShaderSource(shader, src);
        GLES20.glCompileShader(shader);
        int[] compiled = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0);
        if (compiled[0] == 0) {
            GLES20.glDeleteShader(shader);
            return 0;
        }
        return shader;
    }
}
