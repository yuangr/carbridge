// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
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
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import dev.carbridge.probe.domain.CarPlayTouchMapper;
import dev.carbridge.probe.domain.DaemonRecoveryPolicy;
import dev.carbridge.probe.domain.ProbeSession;

/**
 * Hardware GLES20 + EGL14 texture bridge converting Android's center-fitted {@code VirtualDisplay}
 * into full-screen widescreen frames on {@code MediaCodec.createInputSurface()}.
 *
 * <p>Strips SurfaceFlinger's pillarbox/letterbox black bars dynamically per frame according to live
 * phone dimensions (portrait or landscape) and the selected {@link CarPlayTouchMapper.ScaleMode}.
 */
public final class GlFullScreenMirrorBridge {

    private static final int EGL_RECORDABLE_ANDROID = 0x3142;
    private static final long STATIC_REPAINT_INTERVAL_MS = DaemonRecoveryPolicy.STATIC_REPAINT_INTERVAL_MS;
    private static final long MIN_FRAME_INTERVAL_NS = 33_333_333L;

    private static final String VERTEX_SHADER =
        "attribute vec2 aPosition;\n"
        + "attribute vec2 aTexCoord;\n"
        + "uniform mat4 uTexMatrix;\n"
        + "varying vec2 vTexCoord;\n"
        + "void main() {\n"
        + "  gl_Position = vec4(aPosition, 0.0, 1.0);\n"
        + "  vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;\n"
        + "}\n";

    private static final String FRAGMENT_SHADER =
        "#extension GL_OES_EGL_image_external : require\n"
        + "precision mediump float;\n"
        + "uniform samplerExternalOES uTexture;\n"
        + "uniform float uDim;\n"
        + "varying vec2 vTexCoord;\n"
        + "void main() {\n"
        + "  vec4 c = texture2D(uTexture, vTexCoord);\n"
        + "  gl_FragColor = vec4(c.rgb * uDim, 1.0);\n"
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

    public interface ResizeHandler {
        boolean resize(int width, int height);
    }

    private final Surface encoderInputSurface;
    private final int outW;
    private final int outH;
    private int captureW;
    private int captureH;
    private final Supplier<int[]> phoneDimsSupplier;
    private final Supplier<CarPlayTouchMapper.ScaleMode> scaleModeSupplier;
    private final ResizeHandler resizeHandler;
    private final ProbeSession.Log log;

    private HandlerThread glThread;
    private Handler glHandler;
    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
    private int oesTexId;
    private int programId;
    private int aPositionLoc = -1;
    private int aTexCoordLoc = -1;
    private int uTexMatrixLoc = -1;
    private int uTextureLoc = -1;
    private int uDimLoc = -1;
    private int dockProgramId;
    private int dockTexId;
    private int dockPosLoc = -1;
    private int dockTexLoc = -1;
    private int dockSamplerLoc = -1;
    private SurfaceTexture surfaceTexture;
    private Surface virtualDisplaySurface;

    private final float[] stMatrix = new float[16];
    private final FloatBuffer vertexBuffer;
    private volatile boolean released;
    private boolean hasFirstFrame;
    private long lastSwapPtsNs;
    private long lastRenderNs;
    private boolean throttledRenderScheduled;
    private int lastLoggedPhoneW = -1;
    private int lastLoggedPhoneH = -1;
    private int lastLoggedCaptureW = -1;
    private int lastLoggedCaptureH = -1;
    private CarPlayTouchMapper.ScaleMode lastLoggedMode;
    private String lastDockMinute = "";
    private int lastDockW = -1;
    private int lastDockH = -1;
    private boolean lastDockLandscape;
    private boolean lastDockForceLandscape;

    private final Runnable throttledRenderRunnable = new Runnable() {
        @Override
        public void run() {
            throttledRenderScheduled = false;
            if (!released && hasFirstFrame) {
                renderCurrentFrameLocked(false);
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
                renderCurrentFrameLocked(false);
            }
            if (!released && glHandler != null) {
                glHandler.postDelayed(this, STATIC_REPAINT_INTERVAL_MS);
            }
        }
    };

    private GlFullScreenMirrorBridge(
            Surface encoderInputSurface,
            int outW,
            int outH,
            int captureW,
            int captureH,
            Supplier<int[]> phoneDimsSupplier,
            Supplier<CarPlayTouchMapper.ScaleMode> scaleModeSupplier,
            ResizeHandler resizeHandler,
            ProbeSession.Log log) {
        this.encoderInputSurface = encoderInputSurface;
        this.outW = outW;
        this.outH = outH;
        this.captureW = captureW;
        this.captureH = captureH;
        this.phoneDimsSupplier = phoneDimsSupplier;
        this.scaleModeSupplier = scaleModeSupplier;
        this.resizeHandler = resizeHandler;
        this.log = log;
        this.vertexBuffer = ByteBuffer.allocateDirect(16 * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer();
    }

    /**
     * Synchronously initializes EGL14 + GLES20 on a dedicated GL thread and returns the ready bridge,
     * or {@code null} if initialization fails on this device.
     */
    public static GlFullScreenMirrorBridge create(
            Surface encoderInputSurface,
            int outW,
            int outH,
            int captureW,
            int captureH,
            Supplier<int[]> phoneDimsSupplier,
            Supplier<CarPlayTouchMapper.ScaleMode> scaleModeSupplier,
            ResizeHandler resizeHandler,
            ProbeSession.Log log) {
        if (encoderInputSurface == null || outW <= 0 || outH <= 0 || captureW <= 0 || captureH <= 0) {
            return null;
        }
        GlFullScreenMirrorBridge bridge = new GlFullScreenMirrorBridge(
            encoderInputSurface, outW, outH, captureW, captureH,
            phoneDimsSupplier, scaleModeSupplier, resizeHandler, log);
        if (!bridge.init()) {
            bridge.release();
            return null;
        }
        return bridge;
    }

    public Surface getVirtualDisplaySurface() {
        return virtualDisplaySurface;
    }

    private boolean init() {
        glThread = new HandlerThread("CarBridge-GL-Mirror");
        glThread.start();
        glHandler = new Handler(glThread.getLooper());

        final CountDownLatch latch = new CountDownLatch(1);
        final boolean[] ok = { false };
        glHandler.post(() -> {
            try {
                ok[0] = initGlOnThread();
            } catch (Throwable t) {
                if (log != null) {
                    log.event("VIDEO_GL_INIT_WARN", "class=" + t.getClass().getSimpleName());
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
        return ok[0];
    }

    private boolean initGlOnThread() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) return false;
        int[] vers = new int[2];
        if (!EGL14.eglInitialize(eglDisplay, vers, 0, vers, 1)) return false;

        EGLConfig config = chooseEglConfig(true);
        if (config == null) {
            config = chooseEglConfig(false);
        }
        if (config == null) return false;

        eglContext = EGL14.eglCreateContext(
            eglDisplay, config, EGL14.EGL_NO_CONTEXT,
            new int[] { EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE }, 0);
        if (eglContext == EGL14.EGL_NO_CONTEXT) return false;

        eglSurface = EGL14.eglCreateWindowSurface(
            eglDisplay, config, encoderInputSurface, new int[] { EGL14.EGL_NONE }, 0);
        if (eglSurface == EGL14.EGL_NO_SURFACE) return false;

        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) return false;

        programId = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER);
        if (programId == 0) return false;
        aPositionLoc = GLES20.glGetAttribLocation(programId, "aPosition");
        aTexCoordLoc = GLES20.glGetAttribLocation(programId, "aTexCoord");
        uTexMatrixLoc = GLES20.glGetUniformLocation(programId, "uTexMatrix");
        uTextureLoc = GLES20.glGetUniformLocation(programId, "uTexture");
        uDimLoc = GLES20.glGetUniformLocation(programId, "uDim");

        int[] texIds = new int[2];
        GLES20.glGenTextures(2, texIds, 0);
        oesTexId = texIds[0];
        dockTexId = texIds[1];
        if (oesTexId == 0) return false;

        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0);

        dockProgramId = buildProgram(DOCK_VERTEX_SHADER, DOCK_FRAGMENT_SHADER);
        if (dockProgramId != 0 && dockTexId != 0) {
            dockPosLoc = GLES20.glGetAttribLocation(dockProgramId, "aPosition");
            dockTexLoc = GLES20.glGetAttribLocation(dockProgramId, "aTexCoord");
            dockSamplerLoc = GLES20.glGetUniformLocation(dockProgramId, "uTexture");
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, dockTexId);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        }

        surfaceTexture = new SurfaceTexture(oesTexId);
        surfaceTexture.setDefaultBufferSize(captureW, captureH);
        surfaceTexture.setOnFrameAvailableListener(st -> onFrameAvailableOnGlThread(), glHandler);
        virtualDisplaySurface = new Surface(surfaceTexture);
        glHandler.postDelayed(staticRepaintRunnable, STATIC_REPAINT_INTERVAL_MS);
        return true;
    }

    private void onFrameAvailableOnGlThread() {
        if (released || surfaceTexture == null || eglDisplay == EGL14.EGL_NO_DISPLAY) return;
        try {
            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) return;
            surfaceTexture.updateTexImage();
            hasFirstFrame = true;
        } catch (Throwable ignored) {
            return;
        }
        long nowNs = System.nanoTime();
        long elapsedNs = nowNs - lastRenderNs;
        if (lastRenderNs == 0L || elapsedNs >= MIN_FRAME_INTERVAL_NS) {
            if (glHandler != null && throttledRenderScheduled) {
                glHandler.removeCallbacks(throttledRenderRunnable);
                throttledRenderScheduled = false;
            }
            renderCurrentFrameLocked(false);
        } else if (!throttledRenderScheduled && glHandler != null) {
            long delayMs = Math.max(1L, (MIN_FRAME_INTERVAL_NS - elapsedNs + 999_999L) / 1_000_000L);
            throttledRenderScheduled = true;
            glHandler.postDelayed(throttledRenderRunnable, delayMs);
        }
    }

    private EGLConfig chooseEglConfig(boolean preferRecordable) {
        int[] attribs = preferRecordable
            ? new int[] {
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
            }
            : new int[] {
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_NONE
            };
        EGLConfig[] configs = new EGLConfig[1];
        int[] num = new int[1];
        if (EGL14.eglChooseConfig(eglDisplay, attribs, 0, configs, 0, 1, num, 0) && num[0] > 0) {
            return configs[0];
        }
        return null;
    }

    private void renderCurrentFrameLocked(boolean updateImage) {
        if (released || surfaceTexture == null || eglDisplay == EGL14.EGL_NO_DISPLAY) return;
        try {
            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) return;
            if (updateImage) {
                surfaceTexture.updateTexImage();
                hasFirstFrame = true;
            }
            if (!hasFirstFrame) return;

            surfaceTexture.getTransformMatrix(stMatrix);

            int[] dims = phoneDimsSupplier != null ? phoneDimsSupplier.get() : null;
            int phoneW = (dims != null && dims.length >= 2 && dims[0] > 0) ? dims[0] : captureW;
            int phoneH = (dims != null && dims.length >= 2 && dims[1] > 0) ? dims[1] : captureH;
            int[] desiredCap = CarPlayTouchMapper.computeOrientationCaptureSize(phoneW, phoneH, 2400);
            if (desiredCap[0] != captureW || desiredCap[1] != captureH) {
                surfaceTexture.setDefaultBufferSize(desiredCap[0], desiredCap[1]);
                if (resizeHandler != null && resizeHandler.resize(desiredCap[0], desiredCap[1])) {
                    captureW = desiredCap[0];
                    captureH = desiredCap[1];
                }
            }
            CarPlayTouchMapper.ScaleMode mode = scaleModeSupplier != null
                ? scaleModeSupplier.get()
                : CarPlayTouchMapper.ScaleMode.SMART_DOCK;

            CarPlayTouchMapper.RenderRect rect = CarPlayTouchMapper.computeRenderRect(
                captureW, captureH, phoneW, phoneH, outW, outH, mode);
            int dockW = CarPlayTouchMapper.computeDockWidth(outW, mode);
            float vpNdcLeft = ((float) dockW / (float) outW) * 2f - 1f;
            if (log != null && (phoneW != lastLoggedPhoneW || phoneH != lastLoggedPhoneH
                    || captureW != lastLoggedCaptureW || captureH != lastLoggedCaptureH || mode != lastLoggedMode)) {
                lastLoggedPhoneW = phoneW;
                lastLoggedPhoneH = phoneH;
                lastLoggedCaptureW = captureW;
                lastLoggedCaptureH = captureH;
                lastLoggedMode = mode;
                log.event("VIDEO_GL_FRAME_GEOMETRY", String.format(Locale.ROOT,
                    "phone=%dx%d capture=%dx%d out=%dx%d dockW=%d mode=%s uv=[%.3f..%.3f,%.3f..%.3f] ndc=[%.3f..%.3f,%.3f..%.3f]",
                    phoneW, phoneH, captureW, captureH, outW, outH, dockW, mode,
                    rect.u0, rect.u1, rect.v0, rect.v1, rect.ndcLeft, rect.ndcRight, rect.ndcBottom, rect.ndcTop));
            }

            GLES20.glViewport(0, 0, outW, outH);
            GLES20.glClearColor(0.05f, 0.06f, 0.09f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

            if (mode == CarPlayTouchMapper.ScaleMode.SMART_DOCK
                    && (rect.ndcLeft > vpNdcLeft + 0.01f || rect.ndcRight < 0.99f)) {
                drawOesQuadLocked(vpNdcLeft, -1f, 1f, 1f, rect.u0, rect.v0, rect.u1, rect.v1, 0.18f);
            }
            drawOesQuadLocked(rect.ndcLeft, rect.ndcBottom, rect.ndcRight, rect.ndcTop,
                rect.u0, rect.v0, rect.u1, rect.v1, 1.0f);

            if (dockW > 0 && dockProgramId != 0 && dockTexId != 0) {
                maybeUpdateDockTextureLocked(dockW, outH, phoneW >= phoneH,
                    CarPlayAccessibilityService.isForceLandscapeActive());
                drawDockQuadLocked(-1f, -1f, vpNdcLeft, 1f);
            }

            long ptsNs = surfaceTexture.getTimestamp();
            if (ptsNs <= lastSwapPtsNs) {
                ptsNs = Math.max(lastSwapPtsNs + 1_000_000L, System.nanoTime());
            }
            lastSwapPtsNs = ptsNs;
            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsNs);
            EGL14.eglSwapBuffers(eglDisplay, eglSurface);
            lastRenderNs = System.nanoTime();
        } catch (Throwable ignored) {}
    }

    private void drawOesQuadLocked(
            float ndcLeft, float ndcBottom, float ndcRight, float ndcTop,
            float u0, float v0, float u1, float v1, float dim) {
        float[] quad = new float[] {
            ndcLeft,  ndcBottom, u0, v0,
            ndcRight, ndcBottom, u1, v0,
            ndcLeft,  ndcTop,    u0, v1,
            ndcRight, ndcTop,    u1, v1,
        };
        vertexBuffer.clear();
        vertexBuffer.put(quad);
        vertexBuffer.position(0);

        GLES20.glUseProgram(programId);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId);
        GLES20.glUniform1i(uTextureLoc, 0);
        GLES20.glUniform1f(uDimLoc, dim);
        GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, stMatrix, 0);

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

    private void drawDockQuadLocked(float ndcLeft, float ndcBottom, float ndcRight, float ndcTop) {
        float[] quad = new float[] {
            ndcLeft,  ndcBottom, 0f, 1f,
            ndcRight, ndcBottom, 1f, 1f,
            ndcLeft,  ndcTop,    0f, 0f,
            ndcRight, ndcTop,    1f, 0f,
        };
        vertexBuffer.clear();
        vertexBuffer.put(quad);
        vertexBuffer.position(0);

        GLES20.glUseProgram(dockProgramId);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, dockTexId);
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

    private void maybeUpdateDockTextureLocked(int dockW, int dockH, boolean landscapeNow, boolean forceLandscapeOn) {
        String minute = new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date());
        if (minute.equals(lastDockMinute)
                && dockW == lastDockW && dockH == lastDockH
                && landscapeNow == lastDockLandscape
                && forceLandscapeOn == lastDockForceLandscape) {
            return;
        }
        lastDockMinute = minute;
        lastDockW = dockW;
        lastDockH = dockH;
        lastDockLandscape = landscapeNow;
        lastDockForceLandscape = forceLandscapeOn;

        Bitmap bmp = Bitmap.createBitmap(dockW, dockH, Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(bmp);
            canvas.drawColor(Color.rgb(18, 22, 31));

            Paint linePaint = new Paint();
            linePaint.setColor(Color.rgb(43, 52, 69));
            linePaint.setStrokeWidth(2f);
            canvas.drawLine(dockW - 1f, 0f, dockW - 1f, dockH, linePaint);

            Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            textPaint.setTextAlign(Paint.Align.CENTER);
            textPaint.setColor(Color.WHITE);
            textPaint.setFakeBoldText(true);
            textPaint.setTextSize(Math.max(24f, dockW * 0.22f));
            canvas.drawText(minute, dockW * 0.5f, dockH * 0.11f, textPaint);

            textPaint.setFakeBoldText(false);
            textPaint.setColor(Color.rgb(154, 176, 209));
            textPaint.setTextSize(Math.max(16f, dockW * 0.11f));
            canvas.drawText(landscapeNow ? "横屏镜像" : "竖屏 1:1", dockW * 0.5f, dockH * 0.18f, textPaint);

            drawDockButton(canvas, dockW, dockH, 0.24f, 0.40f, "主页", Color.rgb(33, 41, 56));
            drawDockButton(canvas, dockW, dockH, 0.43f, 0.59f, "返回", Color.rgb(33, 41, 56));
            drawDockButton(canvas, dockW, dockH, 0.62f, 0.78f, "切换", Color.rgb(33, 41, 56));
            drawDockButton(canvas, dockW, dockH, 0.81f, 0.97f,
                forceLandscapeOn ? "横屏:开" : "横屏:关",
                forceLandscapeOn ? Color.rgb(30, 100, 216) : Color.rgb(43, 51, 66));

            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, dockTexId);
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        } finally {
            bmp.recycle();
        }
    }

    private static void drawDockButton(
            Canvas canvas, int dockW, int dockH,
            float topFrac, float bottomFrac, String label, int bgColor) {
        float padX = dockW * 0.10f;
        float top = dockH * topFrac;
        float bottom = dockH * bottomFrac;
        Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        bg.setColor(bgColor);
        RectF rect = new RectF(padX, top, dockW - padX, bottom);
        canvas.drawRoundRect(rect, 20f, 20f, bg);

        Paint txt = new Paint(Paint.ANTI_ALIAS_FLAG);
        txt.setColor(Color.WHITE);
        txt.setTextAlign(Paint.Align.CENTER);
        txt.setFakeBoldText(true);
        txt.setTextSize(Math.max(18f, dockW * 0.135f));
        Paint.FontMetrics fm = txt.getFontMetrics();
        float cy = (top + bottom) * 0.5f - (fm.ascent + fm.descent) * 0.5f;
        canvas.drawText(label, dockW * 0.5f, cy, txt);
    }

    public void release() {
        if (released) return;
        released = true;
        Handler h = glHandler;
        HandlerThread ht = glThread;
        glHandler = null;
        glThread = null;
        if (h != null) {
            final CountDownLatch done = new CountDownLatch(1);
            h.post(() -> {
                try {
                    throttledRenderScheduled = false;
                    h.removeCallbacks(throttledRenderRunnable);
                    h.removeCallbacks(staticRepaintRunnable);
                    h.removeCallbacksAndMessages(null);
                    releaseGlOnThread();
                } finally {
                    done.countDown();
                }
            });
            try { done.await(1500L, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) {}
        }
        if (ht != null) {
            try { ht.quitSafely(); } catch (Throwable ignored) {}
        }
    }

    private void releaseGlOnThread() {
        if (virtualDisplaySurface != null) {
            try { virtualDisplaySurface.release(); } catch (Throwable ignored) {}
            virtualDisplaySurface = null;
        }
        if (surfaceTexture != null) {
            try { surfaceTexture.setOnFrameAvailableListener(null); } catch (Throwable ignored) {}
            try { surfaceTexture.release(); } catch (Throwable ignored) {}
            surfaceTexture = null;
        }
        if (oesTexId != 0) {
            try { GLES20.glDeleteTextures(1, new int[] { oesTexId }, 0); } catch (Throwable ignored) {}
            oesTexId = 0;
        }
        if (dockTexId != 0) {
            try { GLES20.glDeleteTextures(1, new int[] { dockTexId }, 0); } catch (Throwable ignored) {}
            dockTexId = 0;
        }
        if (programId != 0) {
            try { GLES20.glDeleteProgram(programId); } catch (Throwable ignored) {}
            programId = 0;
        }
        if (dockProgramId != 0) {
            try { GLES20.glDeleteProgram(dockProgramId); } catch (Throwable ignored) {}
            dockProgramId = 0;
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            try { EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT); } catch (Throwable ignored) {}
            if (eglSurface != EGL14.EGL_NO_SURFACE) {
                try { EGL14.eglDestroySurface(eglDisplay, eglSurface); } catch (Throwable ignored) {}
                eglSurface = EGL14.EGL_NO_SURFACE;
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                try { EGL14.eglDestroyContext(eglDisplay, eglContext); } catch (Throwable ignored) {}
                eglContext = EGL14.EGL_NO_CONTEXT;
            }
            try { EGL14.eglTerminate(eglDisplay); } catch (Throwable ignored) {}
            eglDisplay = EGL14.EGL_NO_DISPLAY;
        }
    }

    private static int buildProgram(String vsSrc, String fsSrc) {
        int vs = compileShader(GLES20.GL_VERTEX_SHADER, vsSrc);
        if (vs == 0) return 0;
        int fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fsSrc);
        if (fs == 0) {
            GLES20.glDeleteShader(vs);
            return 0;
        }
        int prog = GLES20.glCreateProgram();
        if (prog == 0) return 0;
        GLES20.glAttachShader(prog, vs);
        GLES20.glAttachShader(prog, fs);
        GLES20.glLinkProgram(prog);
        GLES20.glDeleteShader(vs);
        GLES20.glDeleteShader(fs);
        int[] linkStatus = new int[1];
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linkStatus, 0);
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
