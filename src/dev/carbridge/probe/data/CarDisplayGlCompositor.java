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
import android.graphics.Shader;
import android.graphics.SurfaceTexture;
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

import dev.carbridge.probe.domain.CarDisplayLayout;
import dev.carbridge.probe.domain.ClusterMapLayout;
import dev.carbridge.probe.domain.DaemonRecoveryPolicy;
import dev.carbridge.probe.domain.Iap2RouteGuidanceHelper;
import dev.carbridge.probe.domain.ProbeSession;

/**
 * EGL14/GLES20 Apple CarPlay single-VirtualDisplay split compositor combining the hardware
 * {@link android.hardware.display.VirtualDisplay} navigation canvas on the left with a
 * zero-overhead GL-cached Apple CarPlay Now-Playing Right Media Card and 168px Dock sidebar.
 */
public final class CarDisplayGlCompositor {

    private static final int EGL_RECORDABLE_ANDROID = 0x3142;
    private static final long STATIC_REPAINT_INTERVAL_MS = 350L;
    private static final int MEDIA_TEX_W = 960;
    private static final int MEDIA_TEX_H = 765;
    private static final int HOME_TEX_W = 1440;
    private static final int HOME_TEX_H = 705;
    private static volatile boolean highFpsMode = true;
    private static volatile boolean adaptiveCruiseFps = true;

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

    private long minFrameIntervalNs() {
        boolean activeVideo = mediaSessionVideoPlaying
            || DaemonRecoveryPolicy.isVideoPlaybackPackage(CarDisplayController.getLastPrimaryPackage());
        return DaemonRecoveryPolicy.resolveCompositorFrameIntervalNs(
            highFpsMode,
            adaptiveCruiseFps,
            System.nanoTime() - lastInteractionNs,
            activeVideo);
    }

    private static final String VERTEX_SHADER =
        "attribute vec2 aPosition;\n"
        + "attribute vec2 aTexCoord;\n"
        + "uniform mat4 uTexMatrix;\n"
        + "uniform float uZoom;\n"
        + "varying vec2 vTexCoord;\n"
        + "void main() {\n"
        + "  gl_Position = vec4(aPosition, 0.0, 1.0);\n"
        + "  vec2 zoomedUv = (aTexCoord - 0.5) / max(1.0, uZoom) + 0.5;\n"
        + "  vTexCoord = (uTexMatrix * vec4(zoomedUv, 0.0, 1.0)).xy;\n"
        + "}\n";

    private static final String FRAGMENT_SHADER =
        "#extension GL_OES_EGL_image_external : require\n"
        + "precision mediump float;\n"
        + "uniform samplerExternalOES uTexture;\n"
        + "varying vec2 vTexCoord;\n"
        + "void main() {\n"
        + "  gl_FragColor = vec4(texture2D(uTexture, vTexCoord).rgb, 1.0);\n"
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
    private int clusterOverlayTexId = 0;
    private boolean clusterOverlayTexAllocated = false;
    private Bitmap clusterOverlayBitmap;
    private int clusterOverlayBmpW = 0;
    private int clusterOverlayBmpH = 0;
    private String lastClusterOverlayFingerprint = "";
    private long lastClusterRenderNs = 0L;
    private long lastClusterSwapPtsNs = 0L;
    private static final long CLUSTER_MIN_INTERVAL_NS = 66_000_000L;

    private int oesTexPrimary;
    private int programId;
    private int aPositionLoc = -1;
    private int aTexCoordLoc = -1;
    private int uTexMatrixLoc = -1;
    private int uZoomLoc = -1;
    private int uTextureLoc = -1;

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
    private long lastSwapPtsNs;
    private long lastRenderNs;
    private volatile long lastInteractionNs = System.nanoTime();
    private volatile boolean nightMode = true;
    private volatile int homeFocusIndex = -1;
    private volatile int knobFocusSlot = -1;
    private volatile float knobFocusLeftNorm = 0f;
    private volatile float knobFocusTopNorm = 0f;
    private volatile float knobFocusRightNorm = 0f;
    private volatile float knobFocusBottomNorm = 0f;
    private volatile boolean mediaSessionVideoPlaying = false;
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
            if (!latch.await(800L, TimeUnit.MILLISECONDS)) {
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

    /** Controls whether the secondary {@code type=111} cluster mirrors the primary map surface. */
    public void setClusterPrimaryIsMapApp(boolean isMap) {
        clusterPrimaryIsMapApp = isMap;
        if (released || glHandler == null) return;
        glHandler.post(() -> {
            if (released) return;
            lastClusterOverlayFingerprint = "";
            if (clusterEglSurface != EGL14.EGL_NO_SURFACE) {
                renderClusterFrameLocked(System.nanoTime(), true);
                ensureEglCurrentLocked();
            }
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

    /** Updates the iDrive rotary focus ring over a projected app card (normalized 0..1 coords). */
    public void setKnobFocusNormalized(int slot, float left, float top, float right, float bottom) {
        noteUserInteraction();
        if (released) return;
        this.knobFocusSlot = slot;
        this.knobFocusLeftNorm = Math.max(0f, Math.min(1f, left));
        this.knobFocusTopNorm = Math.max(0f, Math.min(1f, top));
        this.knobFocusRightNorm = Math.max(0f, Math.min(1f, right));
        this.knobFocusBottomNorm = Math.max(0f, Math.min(1f, bottom));
        if (glHandler != null && hasFirstFrame) {
            glHandler.post(() -> {
                if (!released && hasFirstFrame) renderCurrentFrameLocked();
            });
        }
    }

    /** Clears the iDrive rotary focus ring from the projected app card. */
    public void clearKnobFocus() {
        if (this.knobFocusSlot < 0) return;
        this.knobFocusSlot = -1;
        if (!released && glHandler != null && hasFirstFrame) {
            glHandler.post(() -> {
                if (!released && hasFirstFrame) renderCurrentFrameLocked();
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
        }
        homeOverlayVisible = visible;
        if (visible) {
            boolean needRender;
            synchronized (homeBitmapLock) {
                needRender = (readyHomeIdx < 0);
            }
            if (needRender || homeFocusIndex >= 0) {
                scheduleHomeOverlayRender(0L);
            }
        }
        if (glHandler != null) {
            glHandler.post(() -> {
                if (released) return;
                lastDockStateKey = "";
                renderCurrentFrameLocked();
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
        boolean hasAccess = snap == null || snap.hasAccess;
        boolean isPlaying = snap != null && snap.isPlaying;
        mediaSessionVideoPlaying = isPlaying && DaemonRecoveryPolicy.isVideoPlaybackPackage(snap.packageName);
        int progHalfBucket = (hasSession && snap.durationMs > 0L)
            ? Math.max(0, Math.min(50, Math.round((snap.positionMs * 50f) / snap.durationMs)))
            : 0;
        long fiveSecBucket = hasSession ? (snap.positionMs / 5000L) : 0L;
        long durMs = hasSession ? snap.durationMs : 0L;
        String trackKey = snap != null ? snap.trackKey : "";
        boolean night = nightMode;

        boolean needRender;
        synchronized (mediaBitmapLock) {
            needRender = (readyMediaIdx < 0);
        }
        String vKey = minuteBucket + "|" + screenOff + "|" + night + "|" + hasSession + "|" + hasAccess + "|"
            + trackKey + "|" + isPlaying + "|" + progHalfBucket + "|" + durMs + "|" + fiveSecBucket;
        if (sg.splitMode && sg.supportsSplit() && (needRender || forceMediaRepaint || !vKey.equals(mediaPollerVisualKey))) {
            mediaPollerVisualKey = vKey;
            renderMediaCardBitmapOnWorker(sg, snap, nowMs, screenOff);
            boolean force = forceMediaRepaint;
            forceMediaRepaint = false;
            // Piggyback onto active 60Hz VSync frames when left map/video is animating; only kick GL thread if forced or idle.
            if (hasFirstFrame && glHandler != null && sg.splitMode && sg.supportsSplit()
                    && (force || lastRenderNs == 0L || (System.nanoTime() - lastRenderNs) >= 100_000_000L)) {
                glHandler.removeCallbacks(mediaRepaintRunnable);
                glHandler.post(mediaRepaintRunnable);
            }
        }
        long nextDelayMs = hasSession ? (isPlaying ? 2500L : 4000L) : 15_000L;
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
        try {
            if (!ensureEglCurrentLocked()) return;
            surfaceTexturePrimary.updateTexImage();
            surfaceTexturePrimary.getTransformMatrix(stMatrixPrimary);
            hasFirstFrame = true;
            CarDisplayController.onVirtualDisplayFrameArrived(SystemClock.elapsedRealtime());
        } catch (Throwable ignored) {
            return;
        }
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
                    primaryCard.width, primaryCard.height, primaryZoom);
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

    private void renderClusterFrameLocked(long renderNs, boolean forceRedraw) {
        if (released || clusterEglSurface == EGL14.EGL_NO_SURFACE || eglDisplay == EGL14.EGL_NO_DISPLAY
                || clusterOutW <= 0 || clusterOutH <= 0) {
            return;
        }
        if (!forceRedraw && lastClusterRenderNs != 0L && (renderNs - lastClusterRenderNs) < CLUSTER_MIN_INTERVAL_NS) {
            return;
        }
        try {
            if (!EGL14.eglMakeCurrent(eglDisplay, clusterEglSurface, clusterEglSurface, eglContext)) {
                return;
            }
            lastClusterRenderNs = renderNs;
            GLES20.glViewport(0, 0, clusterOutW, clusterOutH);
            GLES20.glClearColor(0.043f, 0.063f, 0.094f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

            if (clusterPrimaryIsMapApp && hasFirstFrame && surfaceTexturePrimary != null) {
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
                    clusterOutW, clusterOutH, 1.0f);
            }

            if (dockProgramId != 0 && clusterOverlayTexId != 0) {
                maybeUpdateClusterOverlayTextureLocked();
                if (clusterOverlayTexAllocated) {
                    GLES20.glEnable(GLES20.GL_BLEND);
                    GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
                    drawTextureQuadLocked(clusterOverlayTexId, -1f, -1f, 1f, 1f);
                    GLES20.glDisable(GLES20.GL_BLEND);
                }
            }

            long ptsNs = Math.max(lastClusterSwapPtsNs + 1_000_000L, renderNs);
            lastClusterSwapPtsNs = ptsNs;
            EGLExt.eglPresentationTimeANDROID(eglDisplay, clusterEglSurface, ptsNs);
            EGL14.eglSwapBuffers(eglDisplay, clusterEglSurface);
        } catch (Throwable ignored) {}
    }

    private void maybeUpdateClusterOverlayTextureLocked() {
        Iap2RouteGuidanceHelper.RouteGuidanceSnapshot snap = Iap2RouteGuidanceHelper.selectFresherSnapshot(
            AmapAutoNavTracker.queryCurrentSnapshot(),
            AmapLinkNavTracker.queryCurrentSnapshot(),
            android.os.SystemClock.elapsedRealtime());
        String etaClock = null;
        if (snap != null && snap.etaEpochSec > 0L) {
            etaClock = dockTimeFormat.format(new Date(snap.etaEpochSec * 1000L));
        } else {
            etaClock = dockTimeFormat.format(new Date());
        }
        ClusterMapLayout.BannerModel model = ClusterMapLayout.fromSnapshot(snap, clusterShowEta, etaClock);
        boolean night = nightMode;
        boolean mapAppActive = clusterPrimaryIsMapApp;
        if (!model.activeRoute && !mapAppActive) {
            model = new ClusterMapLayout.BannerModel(
                false, model.maneuverType, model.distanceText,
                "未打开导航地图 · 仪表盘待机", model.remainingText, model.etaText,
                model.lanes, "standby|" + model.etaText);
        }
        String fp = model.fingerprint + "|" + night + "|" + mapAppActive + "|" + clusterOutW + "x" + clusterOutH
            + "|" + clusterSafeX + "," + clusterSafeY + "," + clusterSafeW + "," + clusterSafeH;
        if (fp.equals(lastClusterOverlayFingerprint) && clusterOverlayTexAllocated) {
            return;
        }
        lastClusterOverlayFingerprint = fp;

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
        if (night && hasFirstFrame) {
            canvas.drawColor(Color.argb(48, 0, 0, 0));
        }
        drawClusterHudBanner(canvas, layout, model, night);

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, clusterOverlayTexId);
        if (!clusterOverlayTexAllocated) {
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, clusterOverlayBitmap, 0);
            clusterOverlayTexAllocated = true;
        } else {
            GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, clusterOverlayBitmap);
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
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
        p.setFakeBoldText(true);
        p.setColor(Color.WHITE);
        p.setTextSize(Math.max(22f, bh * 0.36f));
        canvas.drawText(model.distanceText, textLeft, top + bh * 0.44f, p);
        float distW = p.measureText(model.distanceText) + 16f;

        p.setFakeBoldText(false);
        p.setColor(Color.rgb(203, 213, 225));
        p.setTextSize(Math.max(18f, bh * 0.28f));
        float roadAvail = Math.max(60f, availW - distW);
        CharSequence roadEllip = android.text.TextUtils.ellipsize(
            model.roadText, new android.text.TextPaint(p), roadAvail, android.text.TextUtils.TruncateAt.END);
        canvas.drawText(roadEllip.toString(), textLeft + distW, top + bh * 0.44f, p);

        if (!model.lanes.isEmpty()) {
            float laneY = top + bh * 0.76f;
            float laneX = textLeft;
            float laneW = Math.max(18f, bh * 0.24f);
            float laneGap = 8f;
            p.setTextAlign(Paint.Align.CENTER);
            p.setTextSize(Math.max(15f, bh * 0.22f));
            for (int i = 0; i < model.lanes.size() && (laneX + laneW) < (textLeft + availW); i++) {
                Iap2RouteGuidanceHelper.LaneInfo li = model.lanes.get(i);
                boolean good = li.status == Iap2RouteGuidanceHelper.LANE_STATUS_PREFERRED
                    || li.status == Iap2RouteGuidanceHelper.LANE_STATUS_GOOD;
                p.setColor(good ? Color.rgb(34, 197, 94) : Color.rgb(71, 85, 105));
                int deg = (li.angles != null && li.angles.length > 0) ? li.angles[0] : 0;
                String arrow = deg <= -30 ? "↖" : (deg >= 30 ? "↗" : "↑");
                canvas.drawText(arrow, laneX + laneW * 0.5f, laneY, p);
                laneX += laneW + laneGap;
            }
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
            int cardWidthPx, int cardHeightPx, float zoom) {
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

    private void drawKnobFocusRingLocked(CarDisplayLayout.SplitGeometry sg) {
        int slot = knobFocusSlot;
        CarDisplayLayout.CardRect card = (slot == CarDisplayLayout.SLOT_SECONDARY && sg.splitMode && sg.supportsSplit())
            ? sg.splitSecondaryCard
            : sg.activePrimaryCard();
        if (card == null || card.width <= 0 || card.height <= 0) return;
        int x1 = card.x + Math.round(knobFocusLeftNorm * card.width);
        int x2 = card.x + Math.round(knobFocusRightNorm * card.width);
        int yTop = card.y + Math.round(knobFocusTopNorm * card.height);
        int yBot = card.y + Math.round(knobFocusBottomNorm * card.height);
        // Convert top-down screen Y to bottom-up OpenGL viewport Y
        int glBottom = Math.max(0, sg.outH - yBot);
        int glTop = Math.min(sg.outH, sg.outH - yTop);
        int rx = Math.max(0, Math.min(sg.outW - 1, x1));
        int rw = Math.max(12, Math.min(sg.outW - rx, x2 - x1));
        int ry = Math.max(0, Math.min(sg.outH - 1, glBottom));
        int rh = Math.max(12, Math.min(sg.outH - ry, glTop - glBottom));
        int border = Math.max(4, Math.min(8, sg.outH / 120));

        GLES20.glEnable(GLES20.GL_SCISSOR_TEST);
        // High-contrast CarPlay cyan focus border (top, bottom, left, right edges)
        GLES20.glClearColor(0.18f, 0.72f, 1.0f, 1.0f);
        GLES20.glScissor(rx, ry + rh - border, rw, border);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glScissor(rx, ry, rw, border);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glScissor(rx, ry, border, rh);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glScissor(rx + rw - border, ry, border, rh);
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
            boolean screenOff) {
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
        final int cCardBgTop = night ? Color.rgb(22, 29, 44) : Color.rgb(255, 255, 255);
        final int cCardBgBottom = night ? Color.rgb(15, 20, 32) : Color.rgb(246, 248, 252);
        final int cHairline = night ? Color.argb(28, 255, 255, 255) : Color.argb(26, 15, 23, 42);
        final int cPrimaryText = night ? Color.rgb(248, 250, 252) : Color.rgb(15, 23, 42);
        final int cSecondaryText = night ? Color.rgb(168, 182, 204) : Color.rgb(92, 106, 128);
        final int cMutedText = night ? Color.rgb(138, 154, 180) : Color.rgb(116, 130, 152);
        final int cTrackBg = night ? Color.argb(65, 255, 255, 255) : Color.rgb(222, 229, 239);
        final int cRowBg = night ? Color.argb(185, 28, 37, 56) : Color.rgb(241, 245, 250);
        final int cBtnBg = night ? Color.argb(215, 39, 51, 76) : Color.rgb(229, 235, 244);
        final int cPillBg = night ? Color.argb(200, 30, 40, 60) : Color.rgb(236, 240, 247);
        final int cAccent = night ? Color.rgb(10, 132, 255) : Color.rgb(0, 122, 255);

        Canvas c = new Canvas(bmp);
        c.save();
        c.scale(MEDIA_TEX_W / (float) w, MEDIA_TEX_H / (float) h);
        c.drawColor(cOuterBg);

        RectF cardRect = new RectF(1f, 1f, w - 1f, h - 1f);
        Paint cardBg = new Paint(Paint.ANTI_ALIAS_FLAG);
        cardBg.setShader(new LinearGradient(0f, 0f, 0f, h, cCardBgTop, cCardBgBottom, Shader.TileMode.CLAMP));
        c.drawRoundRect(cardRect, 26f, 26f, cardBg);

        // Subtle CarPlay album-art ambient glow (top wash inside card clip)
        if (hasSession && snap.albumArt != null && !snap.albumArt.isRecycled()) {
            int ambient = extractAmbientAccent(snap.albumArt, cAccent);
            int glowTop = Color.argb(night ? 46 : 26, Color.red(ambient), Color.green(ambient), Color.blue(ambient));
            c.save();
            Path cardClip = new Path();
            cardClip.addRoundRect(cardRect, 26f, 26f, Path.Direction.CW);
            c.clipPath(cardClip);
            Paint glowP = new Paint(Paint.ANTI_ALIAS_FLAG);
            glowP.setShader(new LinearGradient(0f, 0f, 0f, h * 0.56f, glowTop, Color.TRANSPARENT, Shader.TileMode.CLAMP));
            c.drawRect(0f, 0f, w, h * 0.56f, glowP);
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
        hdrP.setFakeBoldText(true);
        hdrP.setTextSize(25f);
        String hdrLabel = (hasSession && !snap.appLabel.isEmpty()) ? snap.appLabel : "CarPlay 媒体与控制";
        c.drawText(ellipsize(hdrLabel, 14), w * 0.086f, h * 0.086f, hdrP);

        Paint clkSmallP = new Paint(Paint.ANTI_ALIAS_FLAG);
        clkSmallP.setColor(cPrimaryText);
        clkSmallP.setFakeBoldText(true);
        clkSmallP.setTextAlign(Paint.Align.RIGHT);
        clkSmallP.setTextSize(28f);
        c.drawText(minute, w * 0.948f, h * 0.088f, clkSmallP);

        if (hasSession) {
            float artSize = Math.min(186f, h * 0.25f);
            float artLeft = w * 0.05f;
            float artTop = h * 0.14f;
            RectF artDst = new RectF(artLeft, artTop, artLeft + artSize, artTop + artSize);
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
            titleP.setFakeBoldText(true);
            titleP.setTextSize(38f);
            c.drawText(ellipsizeToWidth(snap.title, titleP, textMaxW), textLeft, artTop + artSize * 0.42f, titleP);

            Paint artistP = new Paint(Paint.ANTI_ALIAS_FLAG);
            artistP.setColor(cSecondaryText);
            artistP.setFakeBoldText(true);
            artistP.setTextSize(27f);
            String sub = snap.artist.isEmpty() ? (snap.album.isEmpty() ? "CarPlay 音频" : snap.album) : snap.artist;
            c.drawText(ellipsizeToWidth(sub, artistP, textMaxW), textLeft, artTop + artSize * 0.77f, artistP);

            // Sleek 4px Apple-style progress bar + times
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
            timeP.setFakeBoldText(true);
            timeP.setTextSize(21f);
            c.drawText(elapsedStr, barLeft, h * 0.498f, timeP);
            timeP.setTextAlign(Paint.Align.RIGHT);
            c.drawText(durStr, barRight, h * 0.498f, timeP);
        } else {
            Paint bigClk = new Paint(Paint.ANTI_ALIAS_FLAG);
            bigClk.setColor(cPrimaryText);
            bigClk.setFakeBoldText(true);
            bigClk.setTextSize(96f);
            c.drawText(minute, w * 0.055f, h * 0.305f, bigClk);

            Paint dateP = new Paint(Paint.ANTI_ALIAS_FLAG);
            dateP.setColor(cSecondaryText);
            dateP.setFakeBoldText(true);
            dateP.setTextSize(29f);
            c.drawText(mediaDateFormat.format(new Date(nowMs)), w * 0.055f, h * 0.382f, dateP);

            Paint hintP = new Paint(Paint.ANTI_ALIAS_FLAG);
            hintP.setColor(cMutedText);
            hintP.setTextSize(21f);
            String hint = hasAccess
                ? "播放 QQ音乐 / 网易云 / Spotify 即可同步封面与歌名"
                : "在手机【设置 → 媒体卡片通知使用权】开启后显示封面";
            c.drawText(ellipsizeToWidth(hint, hintP, w * 0.89f), w * 0.055f, h * 0.456f, hintP);
        }

        // Transport row (ny: 0.54..0.75) matching CarDisplayLayout.mapRightMediaCardTouch
        Paint rowBox = new Paint(Paint.ANTI_ALIAS_FLAG);
        rowBox.setColor(cRowBg);
        RectF tBox = new RectF(w * 0.042f, h * 0.538f, w * 0.958f, h * 0.748f);
        c.drawRoundRect(tBox, 26f, 26f, rowBox);

        float cy = h * 0.643f;
        drawMediaVectorTransport(c, w * 0.19f, cy, 54f, cBtnBg, cPrimaryText, MEDIA_ICON_PREV);
        drawMediaVectorTransport(c, w * 0.50f, cy, 66f, cAccent, Color.WHITE,
            (hasSession && isPlaying) ? MEDIA_ICON_PAUSE : MEDIA_ICON_PLAY);
        drawMediaVectorTransport(c, w * 0.81f, cy, 54f, cBtnBg, cPrimaryText, MEDIA_ICON_NEXT);

        // Bottom action pills (ny: 0.77..0.97) matching CarDisplayLayout.mapRightMediaCardTouch
        drawMediaIconPillButton(c, w * 0.042f, h * 0.785f, w * 0.482f, h * 0.952f,
            cPillBg, hairline, cPrimaryText, MEDIA_PILL_EXPAND, "展开完整音乐", 25f);
        int scrBtnBg = screenOff
            ? cAccent
            : cPillBg;
        int scrBtnText = screenOff ? Color.WHITE : cPrimaryText;
        drawMediaIconPillButton(c, w * 0.518f, h * 0.785f, w * 0.958f, h * 0.952f,
            scrBtnBg, screenOff ? null : hairline, scrBtnText,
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
            Canvas c, float cx, float cy, float r, int bgColor, int fgColor, int iconKind) {
        Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        bg.setColor(bgColor);
        c.drawCircle(cx, cy, r, bg);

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

        drawMediaPillButton(c, w * 0.44f, h * 0.045f, w * 0.63f, h * 0.165f,
            cSplitPill, hairline, cPrimaryText, sg.splitMode ? "切换全屏" : "切换分屏", 23f);
        drawMediaPillButton(c, w * 0.65f, h * 0.045f, w * 0.81f, h * 0.165f,
            cDangerPill, null, Color.WHITE, "结束投屏", 23f);
        drawMediaPillButton(c, w * 0.83f, h * 0.045f, w * 0.96f, h * 0.165f,
            cAccent, null, Color.WHITE, "返回", 23f);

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

                Bitmap iconBmp = (ctx != null)
                    ? CarDisplayController.getCachedAppIconBitmap(ctx, app.packageName, 128)
                    : null;
                if (iconBmp != null && !iconBmp.isRecycled()) {
                    c.save();
                    Path clip = new Path();
                    clip.addRoundRect(iconDst, ir, ir, Path.Direction.CW);
                    c.clipPath(clip);
                    c.drawBitmap(iconBmp, new Rect(0, 0, iconBmp.getWidth(), iconBmp.getHeight()), iconDst, iconPaint);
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
        String stateKey = quick[0] + "|" + quick[1] + "|" + sg.splitMode + "|" + batteryPct + "|" + focusedSlot + "|" + homeOpen + "|" + night;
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

        // 1. Top Status Zone (0.00..0.17): Big CarPlay Clock + Signal Bars + Battery %
        Paint clockPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        clockPaint.setTextAlign(Paint.Align.CENTER);
        clockPaint.setColor(night ? Color.WHITE : Color.rgb(17, 24, 39));
        clockPaint.setFakeBoldText(true);
        clockPaint.setTextSize(Math.max(32f, dockW * 0.265f));
        canvas.drawText(minute, dockW * 0.5f, dockH * 0.082f, clockPaint);

        drawStatusSignalAndBattery(canvas, dockW, dockH * 0.125f, batteryPct, night);

        // 2. Quick Slot 1 (Left Map App, 0.17..0.33) & Quick Slot 2 (Right Music App, 0.33..0.49)
        drawDockAppIconSlot(
            canvas, dockW, dockH, 0.25f, appIcons[0], quick[0],
            Color.rgb(10, 132, 255), focusedSlot == CarDisplayLayout.SLOT_PRIMARY, night);
        drawDockAppIconSlot(
            canvas, dockW, dockH, 0.41f, appIcons[1], quick[1],
            Color.rgb(48, 209, 88), sg.splitMode && focusedSlot == CarDisplayLayout.SLOT_SECONDARY, night);

        // 3. Split / Fullscreen Toggle (0.49..0.65)
        drawDockSplitToggleButton(canvas, dockW, dockH, 0.57f, sg.splitMode, night);

        // 4. Vector Back Button (0.65..0.81)
        drawDockBackButton(canvas, dockW, dockH, 0.73f, night);

        // 5. Apple CarPlay 3x3 App Grid Home Button (0.81..0.98)
        drawDockCarPlayHomeGrid(canvas, dockW, dockH, 0.895f, homeOpen, night);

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
        Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        float startX = dockW * 0.18f;
        for (int i = 0; i < 4; i++) {
            barPaint.setColor(i < 3
                ? (night ? Color.rgb(48, 209, 88) : Color.rgb(34, 197, 94))
                : (night ? Color.rgb(120, 136, 160) : Color.rgb(148, 163, 184)));
            float bw = Math.max(4f, dockW * 0.03f);
            float bh = (i + 1) * 4.5f;
            float bx = startX + i * (bw + 3.5f);
            canvas.drawRoundRect(new RectF(bx, cy + 9f - bh, bx + bw, cy + 9f), 2f, 2f, barPaint);
        }

        String batText = batteryPct >= 0 ? (batteryPct + "%") : "5G";
        Paint batPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        batPaint.setTextAlign(Paint.Align.LEFT);
        batPaint.setFakeBoldText(true);
        batPaint.setTextSize(Math.max(18f, dockW * 0.125f));
        batPaint.setColor(batteryPct >= 0 && batteryPct <= 20
            ? Color.rgb(255, 149, 0)
            : (night ? Color.rgb(208, 222, 242) : Color.rgb(55, 65, 81)));
        canvas.drawText(batText, dockW * 0.50f, cy + 8f, batPaint);
    }

    private static void drawDockAppIconSlot(
            Canvas canvas, int dockW, int dockH,
            float centerFracY, Bitmap iconBmp, String fallbackLabel,
            int accentColor, boolean showActiveCapsule, boolean night) {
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
    }

    private static void drawDockSplitToggleButton(
            Canvas canvas, int dockW, int dockH, float centerFracY, boolean splitMode, boolean night) {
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
    }

    private static void drawDockBackButton(Canvas canvas, int dockW, int dockH, float centerFracY, boolean night) {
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
    }

    private static void drawDockCarPlayHomeGrid(
            Canvas canvas, int dockW, int dockH, float centerFracY, boolean active, boolean night) {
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
        }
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
