// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Surface;
import android.view.WindowManager;

import java.util.function.Consumer;

import dev.carbridge.probe.domain.CarPlayTouchMapper;
import dev.carbridge.probe.domain.ProbeSession;

/**
 * API 31-36 compliant foreground service hosting a single-use {@link MediaProjection} and
 * {@link VirtualDisplay} for live phone-screen H.264 mirroring into {@link MediaCodecVideoSource}.
 */
public final class ScreenCaptureService extends Service {

    private static final String CHANNEL_ID = "carbridge_screen_capture";
    private static final int NOTIFICATION_ID = 1301;

    private static final Object LOCK = new Object();
    private static MediaProjection activeProjection;
    private static MediaProjection.Callback activeProjectionCallback;
    private static VirtualDisplay activeDisplay;
    private static Surface attachedSurface;
    private static int pendingResultCode;
    private static Intent pendingResultData;
    private static Consumer<Boolean> pendingCallback;
    private static int defaultDpi = 320;
    private static volatile Context appContext;
    private static volatile ScreenCaptureService activeService;
    private static volatile CarPlayTouchMapper.ScaleMode requestedScaleMode =
        CarPlayTouchMapper.ScaleMode.SMART_DOCK;
    private static volatile CarPlayTouchMapper.ScaleMode effectiveScaleMode =
        CarPlayTouchMapper.ScaleMode.FIT_CENTER;
    private static volatile boolean forceLandscapeEnabled = true;

    public static void setMirrorOptions(CarPlayTouchMapper.ScaleMode mode, boolean forceLandscape) {
        requestedScaleMode = mode != null ? mode : CarPlayTouchMapper.ScaleMode.SMART_DOCK;
        forceLandscapeEnabled = forceLandscape;
    }

    public static CarPlayTouchMapper.ScaleMode getRequestedScaleMode() {
        return requestedScaleMode;
    }

    public static void setEffectiveScaleMode(CarPlayTouchMapper.ScaleMode mode) {
        effectiveScaleMode = mode != null ? mode : CarPlayTouchMapper.ScaleMode.FIT_CENTER;
    }

    public static CarPlayTouchMapper.ScaleMode getEffectiveScaleMode() {
        return effectiveScaleMode;
    }

    public static boolean isForceLandscapeEnabled() {
        return forceLandscapeEnabled;
    }

    /** Returns live display bounds {@code [width, height]} so GL/HID math follows orientation shifts. */
    public static int[] resolveCurrentPhoneDimensions() {
        Context ctx = activeService != null ? activeService : appContext;
        if (ctx != null) {
            int boundsW = 0;
            int boundsH = 0;
            try {
                WindowManager wm = ctx.getSystemService(WindowManager.class);
                if (wm != null) {
                    Rect bounds = wm.getMaximumWindowMetrics().getBounds();
                    if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
                        boundsW = bounds.width();
                        boundsH = bounds.height();
                    }
                }
            } catch (Throwable ignored) {}
            if (boundsW <= 0 || boundsH <= 0) {
                try {
                    DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
                    if (dm != null && dm.widthPixels > 0 && dm.heightPixels > 0) {
                        boundsW = dm.widthPixels;
                        boundsH = dm.heightPixels;
                    }
                } catch (Throwable ignored) {}
            }
            int physW = 0;
            int physH = 0;
            int rotation = -1;
            try {
                DisplayManager dm = ctx.getSystemService(DisplayManager.class);
                Display display = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
                if (display != null) {
                    rotation = display.getRotation();
                    Display.Mode mode = display.getMode();
                    if (mode != null) {
                        physW = mode.getPhysicalWidth();
                        physH = mode.getPhysicalHeight();
                    }
                }
            } catch (Throwable ignored) {}
            return CarPlayTouchMapper.resolveRotatedDimensions(boundsW, boundsH, physW, physH, rotation);
        }
        return new int[] { 1080, 2340 };
    }

    /**
     * Computes orientation-matched VirtualDisplay dimensions capped at 2400px on the long edge
     * (preserving portrait or landscape aspect cleanly in even pixel counts).
     */
    public static int[] computeCaptureDimensions() {
        int[] dims = resolveCurrentPhoneDimensions();
        return CarPlayTouchMapper.computeOrientationCaptureSize(dims[0], dims[1], 2400);
    }

    /**
     * Stores the user's consent token and starts this foreground service before creating any
     * {@link MediaProjection}. The callback fires on the main looper once setup completes or fails.
     */
    public static void startWithConsent(
            Context context,
            int resultCode,
            Intent data,
            Consumer<Boolean> onReady) {
        if (context == null || data == null) {
            if (onReady != null) onReady.accept(Boolean.FALSE);
            return;
        }
        appContext = context.getApplicationContext();
        synchronized (LOCK) {
            releaseProjectionLocked();
            pendingResultCode = resultCode;
            pendingResultData = new Intent(data);
            pendingCallback = onReady;
            try {
                int dpi = context.getResources().getDisplayMetrics().densityDpi;
                defaultDpi = Math.max(160, Math.min(480, dpi));
            } catch (Throwable ignored) {
                defaultDpi = 320;
            }
        }
        try {
            context.startForegroundService(new Intent(context, ScreenCaptureService.class));
        } catch (Throwable t) {
            Consumer<Boolean> cb;
            synchronized (LOCK) {
                cb = pendingCallback;
                pendingCallback = null;
                pendingResultData = null;
            }
            if (cb != null) cb.accept(Boolean.FALSE);
        }
    }

    public static boolean hasActiveProjection() {
        synchronized (LOCK) {
            return activeProjection != null;
        }
    }

    /** Returns the live {@link MediaProjection} token for internal playback audio capture, or null. */
    public static MediaProjection getActiveProjection() {
        synchronized (LOCK) {
            return activeProjection;
        }
    }

    /**
     * Attaches (or reattaches after display resolution negotiation) an encoder input {@link Surface}
     * to the active {@link MediaProjection} via a single reused {@link VirtualDisplay}.
     */
    public static boolean attachSurface(Surface surface, int width, int height, ProbeSession.Log log) {
        if (surface == null || width <= 0 || height <= 0) {
            return false;
        }
        synchronized (LOCK) {
            if (activeProjection == null) {
                return false;
            }
            try {
                int dpi = defaultDpi > 0 ? defaultDpi : 320;
                if (activeDisplay == null) {
                    activeDisplay = activeProjection.createVirtualDisplay(
                        "CarBridge-Mirror",
                        width,
                        height,
                        dpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                        surface,
                        null,
                        new Handler(Looper.getMainLooper()));
                } else {
                    activeDisplay.resize(width, height, dpi);
                    activeDisplay.setSurface(surface);
                }
                attachedSurface = surface;
                if (log != null) {
                    log.event("SCREEN_CAPTURE_ATTACHED", "size=" + width + "x" + height + " dpi=" + dpi);
                }
                return activeDisplay != null;
            } catch (Throwable t) {
                if (log != null) {
                    log.event("SCREEN_CAPTURE_ATTACH_FAILED", "class=" + t.getClass().getSimpleName());
                }
                return false;
            }
        }
    }

    /** Dynamically resizes the active {@link VirtualDisplay} on live orientation shifts. */
    public static boolean resizeVirtualDisplay(int width, int height, ProbeSession.Log log) {
        if (width <= 0 || height <= 0) {
            return false;
        }
        synchronized (LOCK) {
            if (activeDisplay == null) {
                return false;
            }
            try {
                int dpi = defaultDpi > 0 ? defaultDpi : 320;
                activeDisplay.resize(width, height, dpi);
                if (log != null) {
                    log.event("SCREEN_CAPTURE_RESIZED", "size=" + width + "x" + height + " dpi=" + dpi);
                }
                return true;
            } catch (Throwable t) {
                if (log != null) {
                    log.event("SCREEN_CAPTURE_RESIZE_WARN", "class=" + t.getClass().getSimpleName());
                }
                return false;
            }
        }
    }

    /** Detaches an encoder surface without destroying the single-use MediaProjection session. */
    public static void detachSurface(Surface surface) {
        if (surface == null) return;
        synchronized (LOCK) {
            if (activeDisplay != null && attachedSurface == surface) {
                try {
                    activeDisplay.setSurface(null);
                } catch (Throwable ignored) {}
                attachedSurface = null;
            }
        }
    }

    /** Stops the active VirtualDisplay and MediaProjection and terminates this foreground service. */
    public static void stopCapture(Context context) {
        synchronized (LOCK) {
            pendingCallback = null;
            pendingResultData = null;
            releaseProjectionLocked();
        }
        if (context != null) {
            try {
                context.stopService(new Intent(context, ScreenCaptureService.class));
            } catch (Throwable ignored) {}
        }
    }

    private static void releaseProjectionLocked() {
        attachedSurface = null;
        if (activeDisplay != null) {
            try { activeDisplay.setSurface(null); } catch (Throwable ignored) {}
            try { activeDisplay.release(); } catch (Throwable ignored) {}
            activeDisplay = null;
        }
        if (activeProjection != null) {
            if (activeProjectionCallback != null) {
                try { activeProjection.unregisterCallback(activeProjectionCallback); } catch (Throwable ignored) {}
            }
            try { activeProjection.stop(); } catch (Throwable ignored) {}
            activeProjection = null;
            activeProjectionCallback = null;
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        appContext = getApplicationContext();
        activeService = this;
        Consumer<Boolean> cb;
        int code;
        Intent data;
        synchronized (LOCK) {
            cb = pendingCallback;
            pendingCallback = null;
            code = pendingResultCode;
            data = pendingResultData;
            pendingResultData = null;
        }

        boolean ready = false;
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "车联实时投屏", NotificationManager.IMPORTANCE_LOW);
                nm.createNotificationChannel(channel);
            }
            Notification notification = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("车联实时投屏运行中")
                .setContentText("正在向宝马 CarPlay 传输手机画面")
                .setOngoing(true)
                .build();
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);

            MediaProjectionManager mgr = getSystemService(MediaProjectionManager.class);
            if (mgr != null && data != null) {
                MediaProjection projection = mgr.getMediaProjection(code, data);
                if (projection != null) {
                    Handler mainHandler = new Handler(Looper.getMainLooper());
                    MediaProjection.Callback projCb = new MediaProjection.Callback() {
                        @Override
                        public void onStop() {
                            synchronized (LOCK) {
                                releaseProjectionLocked();
                            }
                            try {
                                stopForeground(STOP_FOREGROUND_REMOVE);
                            } catch (Throwable ignored) {}
                            stopSelf();
                        }
                    };
                    projection.registerCallback(projCb, mainHandler);
                    synchronized (LOCK) {
                        activeProjection = projection;
                        activeProjectionCallback = projCb;
                    }
                    ready = true;
                }
            }
        } catch (Throwable ignored) {
            synchronized (LOCK) {
                releaseProjectionLocked();
            }
            ready = false;
        }

        if (!ready) {
            try {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } catch (Throwable ignored) {}
            stopSelf();
        }
        if (cb != null) {
            cb.accept(ready);
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        if (activeService == this) {
            activeService = null;
        }
        synchronized (LOCK) {
            releaseProjectionLocked();
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
