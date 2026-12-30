// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import dev.carbridge.probe.domain.AdbPairingParser;
import dev.carbridge.probe.domain.CarPlayHidDecoder;
import dev.carbridge.probe.domain.CarPlayTouchMapper;
import dev.carbridge.probe.domain.KnobFocusNavigator;
import dev.carbridge.probe.domain.ProbeSession;

/**
 * Translates decoded CarPlay HID touch and iDrive hardkey/knob reports into Android gestures and
 * navigation actions via {@link AccessibilityService#dispatchGesture}.
 */
public final class CarPlayAccessibilityService extends AccessibilityService {

    private static final int MAX_GESTURE_LOGS = 20;
    private static final int MAX_HARDKEY_GESTURE_LOGS = 40;
    private static final int MAX_PAIRING_SCAN_NODES = 64;
    private static final int MAX_PAIRING_SCAN_DEPTH = 16;
    private static volatile CarPlayAccessibilityService activeInstance;

    static boolean scrollPage(int displayId, boolean up) {
        CarPlayAccessibilityService service = activeInstance;
        if (service == null || displayId <= 0) return false;
        try {
            List<AccessibilityWindowInfo> windows = service.getWindowsOnAllDisplays().get(displayId);
            if (windows == null) return false;
            int action = up ? AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD : AccessibilityNodeInfo.ACTION_SCROLL_FORWARD;
            for (AccessibilityWindowInfo window : windows) {
                if (window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                java.util.ArrayDeque<AccessibilityNodeInfo> queue = new java.util.ArrayDeque<>();
                AccessibilityNodeInfo root = window.getRoot();
                if (root == null) continue;
                queue.add(root);
                AccessibilityNodeInfo best = null;
                long largest = 0;
                android.graphics.Rect rect = new android.graphics.Rect();
                int budget = 120;
                while (!queue.isEmpty() && budget-- > 0) {
                    AccessibilityNodeInfo node = queue.remove();
                    if (node.isVisibleToUser() && node.isScrollable() && (node.getActions() & action) != 0) {
                        node.getBoundsInScreen(rect);
                        long area = (long) rect.width() * rect.height();
                        if (area > largest) {
                            largest = area;
                            best = node;
                        }
                    }
                    for (int index = 0; index < node.getChildCount() && queue.size() < budget; index++) {
                        AccessibilityNodeInfo child = node.getChild(index);
                        if (child != null) queue.add(child);
                    }
                }
                if (best != null) return best.performAction(action);
            }
        } catch (RuntimeException ignored) {}
        return false;
    }

    /** Finds and clicks a visible voice-assistant button on {@code displayId} (e.g. Amap mic icon). */
    public static boolean tryClickVoiceAssistNodeOnDisplay(int displayId) {
        CarPlayAccessibilityService service = activeInstance;
        if (service == null || displayId <= 0) return false;
        try {
            List<AccessibilityWindowInfo> windows = service.getWindowsOnAllDisplays().get(displayId);
            if (windows == null) return false;
            for (AccessibilityWindowInfo window : windows) {
                if (window == null || window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                AccessibilityNodeInfo root = window.getRoot();
                if (root == null) continue;
                java.util.ArrayDeque<AccessibilityNodeInfo> queue = new java.util.ArrayDeque<>();
                queue.add(root);
                int budget = 140;
                while (!queue.isEmpty() && budget-- > 0) {
                    AccessibilityNodeInfo node = queue.remove();
                    if (node == null) continue;
                    if (node.isVisibleToUser()) {
                        CharSequence cd = node.getContentDescription();
                        CharSequence tx = node.getText();
                        String combined = ((cd != null ? cd.toString() : "") + " "
                            + (tx != null ? tx.toString() : "")).trim();
                        if (!combined.isEmpty() && (combined.contains("语音")
                                || combined.contains("小德")
                                || combined.contains("说话"))) {
                            AccessibilityNodeInfo clickTarget = node;
                            for (int depth = 0; depth < 3 && clickTarget != null; depth++) {
                                if (clickTarget.isClickable()) {
                                    if (clickTarget.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                                        return true;
                                    }
                                    break;
                                }
                                clickTarget = clickTarget.getParent();
                            }
                        }
                    }
                    int count = node.getChildCount();
                    for (int i = 0; i < count && queue.size() < 140; i++) {
                        AccessibilityNodeInfo child = node.getChild(i);
                        if (child != null) queue.add(child);
                    }
                }
            }
        } catch (RuntimeException ignored) {}
        return false;
    }
    private static volatile boolean desiredForceLandscape;
    private static volatile long pairingAutoReadDeadlineMs = 0L;
    private static volatile String lastAutoSubmittedKey = "";
    private static volatile long lastAutoScanMs = 0L;
    private static final CarPlayTouchMapper.TouchStrokeTracker TRACKER =
        new CarPlayTouchMapper.TouchStrokeTracker();
    private static final CarPlayTouchMapper.LiveTouchPlanner LIVE_PLANNER =
        new CarPlayTouchMapper.LiveTouchPlanner();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final AtomicBoolean SKIPPED_LOGGED = new AtomicBoolean(false);
    private static final AtomicInteger DISPATCH_LOG_COUNT = new AtomicInteger(0);
    private static final AtomicInteger HARDKEY_LOG_COUNT = new AtomicInteger(0);
    private static final AtomicInteger CANCEL_LOG_COUNT = new AtomicInteger(0);
    private static volatile CarPlayTouchMapper.DockAction pendingDockAction = CarPlayTouchMapper.DockAction.NONE;
    private static volatile boolean dockTouchConsumed;
    private static GestureDescription.StrokeDescription activeLiveStroke;
    private static Runnable pendingHoldRunnable;
    private View orientationOverlayView;
    private View touchBlankOverlay;
    private WindowManager touchBlankWindowManager;

    public static boolean isServiceEnabled() {
        return activeInstance != null;
    }

    /**
     * Silently re-enables this accessibility service via {@code WRITE_SECURE_SETTINGS} when Android
     * cleared it after a force-stop or {@code adb install -r} update, preserving all other enabled
     * accessibility services (e.g. GKD).
     */
    public static boolean tryEnsureEnabledViaSecureSettings(Context context) {
        if (context == null) return false;
        if (isServiceEnabled()) return true;
        try {
            Context appCtx = context.getApplicationContext();
            if (appCtx.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS)
                    != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
            ContentResolver cr = appCtx.getContentResolver();
            String pkg = appCtx.getPackageName();
            String fullComp = pkg + "/" + CarPlayAccessibilityService.class.getName();
            String shortComp = pkg + "/.data.CarPlayAccessibilityService";
            String existing = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            boolean present = false;
            if (existing != null && !existing.isEmpty()) {
                String[] parts = existing.split(":");
                for (String part : parts) {
                    if (fullComp.equals(part) || shortComp.equals(part)) {
                        present = true;
                        break;
                    }
                }
            }
            if (!present) {
                String nextVal = (existing == null || existing.trim().isEmpty())
                    ? fullComp
                    : existing + ":" + fullComp;
                Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, nextVal);
            }
            Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Collects visible clickable/focusable UI nodes on {@code displayId} for BMW iDrive rotary
     * focus traversal. Uses {@link #getWindowsOnAllDisplays()} (API 30+) with strict depth/node caps.
     */
    public static List<KnobFocusNavigator.FocusNode> collectFocusableNodesOnDisplay(
            int displayId,
            int displayW,
            int displayH) {
        CarPlayAccessibilityService svc = activeInstance;
        if (svc == null || displayId <= 0 || displayW <= 0 || displayH <= 0) {
            return java.util.Collections.emptyList();
        }
        List<KnobFocusNavigator.FocusNode> raw = new ArrayList<>();
        try {
            android.util.SparseArray<List<AccessibilityWindowInfo>> allWindows = svc.getWindowsOnAllDisplays();
            if (allWindows == null) return java.util.Collections.emptyList();
            List<AccessibilityWindowInfo> displayWindows = allWindows.get(displayId);
            if (displayWindows == null || displayWindows.isEmpty()) {
                return java.util.Collections.emptyList();
            }
            int[] budget = new int[] { 600 };
            for (AccessibilityWindowInfo win : displayWindows) {
                if (win == null) continue;
                if (win.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                AccessibilityNodeInfo root = win.getRoot();
                if (root == null) continue;
                try {
                    collectNodesRecursive(root, 0, budget, raw);
                } finally {
                    try { root.recycle(); } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {}
        return KnobFocusNavigator.sortAndFilterNodes(raw, displayW, displayH);
    }

    private static void collectNodesRecursive(
            AccessibilityNodeInfo node,
            int depth,
            int[] budget,
            List<KnobFocusNavigator.FocusNode> out) {
        if (node == null || depth > 24 || budget[0] <= 0 || out.size() >= 80) return;
        budget[0]--;
        if (!node.isVisibleToUser() || !node.isEnabled()) return;
        if (node.isClickable()) {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            if (!r.isEmpty()) {
                CharSequence desc = node.getContentDescription();
                CharSequence txt = node.getText();
                String label = desc != null ? desc.toString() : (txt != null ? txt.toString() : "");
                out.add(new KnobFocusNavigator.FocusNode(r.left, r.top, r.right, r.bottom, label));
            }
        }
        int childCount = node.getChildCount();
        for (int i = 0; i < childCount && budget[0] > 0; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                try {
                    collectNodesRecursive(child, depth + 1, budget, out);
                } finally {
                    try { child.recycle(); } catch (Throwable ignored) {}
                }
            }
        }
    }

    /** Attempts {@code ACTION_CLICK} on the Accessibility node matching {@code target}'s bounds. */
    public static boolean performClickOnNode(int displayId, KnobFocusNavigator.FocusNode target) {
        CarPlayAccessibilityService svc = activeInstance;
        if (svc == null || displayId <= 0 || target == null) return false;
        try {
            android.util.SparseArray<List<AccessibilityWindowInfo>> allWindows = svc.getWindowsOnAllDisplays();
            if (allWindows == null) return false;
            List<AccessibilityWindowInfo> displayWindows = allWindows.get(displayId);
            if (displayWindows == null) return false;
            int[] budget = new int[] { 600 };
            for (AccessibilityWindowInfo win : displayWindows) {
                if (win == null || win.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                AccessibilityNodeInfo root = win.getRoot();
                if (root == null) continue;
                try {
                    if (clickMatchingNodeRecursive(root, target, 0, budget)) {
                        return true;
                    }
                } finally {
                    try { root.recycle(); } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static boolean clickMatchingNodeRecursive(
            AccessibilityNodeInfo node,
            KnobFocusNavigator.FocusNode target,
            int depth,
            int[] budget) {
        if (node == null || depth > 24 || budget[0] <= 0) return false;
        budget[0]--;
        if (!node.isVisibleToUser() || !node.isEnabled()) return false;
        if (node.isClickable()) {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            KnobFocusNavigator.FocusNode cand =
                new KnobFocusNavigator.FocusNode(r.left, r.top, r.right, r.bottom, "");
            if (cand.nearlySameBounds(target)) {
                return node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            }
        }
        int childCount = node.getChildCount();
        for (int i = 0; i < childCount && budget[0] > 0; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                try {
                    if (clickMatchingNodeRecursive(child, target, depth + 1, budget)) {
                        return true;
                    }
                } finally {
                    try { child.recycle(); } catch (Throwable ignored) {}
                }
            }
        }
        return false;
    }

    public static void armPairingAutoRead(long durationMs) {
        long clamped = Math.max(5_000L, Math.min(300_000L, durationMs));
        pairingAutoReadDeadlineMs = SystemClock.elapsedRealtime() + clamped;
        lastAutoSubmittedKey = "";
        lastAutoScanMs = 0L;
    }

    public static void disarmPairingAutoRead() {
        pairingAutoReadDeadlineMs = 0L;
    }

    public static boolean isForceLandscapeActive() {
        return desiredForceLandscape;
    }

    public static void setForceLandscape(final boolean enable, final ProbeSession.Log log) {
        desiredForceLandscape = enable;
        final CarPlayAccessibilityService svc = activeInstance;
        if (svc == null) {
            return;
        }
        MAIN.post(() -> applyForceLandscapeOnMain(svc, enable, log));
    }

    private static void applyForceLandscapeOnMain(
            CarPlayAccessibilityService svc,
            boolean enable,
            ProbeSession.Log log) {
        if (svc == null) return;
        if (enable) {
            if (svc.orientationOverlayView != null) return;
            try {
                WindowManager wm = svc.getSystemService(WindowManager.class);
                if (wm == null) return;
                View overlay = new View(svc);
                WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    0, 0,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
                lp.screenOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE;
                wm.addView(overlay, lp);
                svc.orientationOverlayView = overlay;
                if (log != null) {
                    log.event("ORIENTATION_FORCE_LANDSCAPE", "active=true");
                }
            } catch (Throwable t) {
                if (log != null) {
                    log.event("ORIENTATION_FORCE_LANDSCAPE_WARN", "class=" + t.getClass().getSimpleName());
                }
            }
        } else {
            removeOverlayOnMain(svc, log);
        }
    }

    static boolean showTouchBlankOverlay(Runnable onDoubleTap, String reason) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.atomic.AtomicBoolean result = new java.util.concurrent.atomic.AtomicBoolean();
            MAIN.post(() -> {
                result.set(showTouchBlankOverlay(onDoubleTap, reason));
                latch.countDown();
            });
            try {
                return latch.await(350L, java.util.concurrent.TimeUnit.MILLISECONDS) && result.get();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        CarPlayAccessibilityService svc = activeInstance;
        if (svc == null) return false;
        if (svc.touchBlankOverlay != null) return true;
        try {
            WindowManager manager = svc.getSystemService(WindowManager.class);
            if (manager == null || manager.getDefaultDisplay().getDisplayId() != android.view.Display.DEFAULT_DISPLAY) return false;
            View cover = new View(svc);
            cover.setBackgroundColor(android.graphics.Color.BLACK);
            android.view.GestureDetector detector = new android.view.GestureDetector(svc,
                new android.view.GestureDetector.SimpleOnGestureListener() {
                    @Override public boolean onDown(android.view.MotionEvent event) { return true; }
                    @Override public boolean onDoubleTap(android.view.MotionEvent event) {
                        onDoubleTap.run();
                        return true;
                    }
                });
            cover.setOnTouchListener((view, event) -> {
                detector.onTouchEvent(event);
                return true;
            });
            WindowManager.LayoutParams params = new WindowManager.LayoutParams(-1, -1,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_SECURE,
                PixelFormat.OPAQUE);
            params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            params.setFitInsetsTypes(0);
            params.screenBrightness = 0.01f;
            manager.addView(cover, params);
            svc.touchBlankOverlay = cover;
            svc.touchBlankWindowManager = manager;
            CarDisplayController.logSessionEvent("TOUCH_BLANK_SHOW",
                "reason=" + (reason == null ? "unknown" : reason) + " overlayVisible=true");
            return true;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    static void hideTouchBlankOverlay(String reason) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            MAIN.post(() -> hideTouchBlankOverlay(reason));
            return;
        }
        CarPlayAccessibilityService svc = activeInstance;
        if (svc == null || svc.touchBlankOverlay == null) return;
        try {
            svc.touchBlankWindowManager.removeViewImmediate(svc.touchBlankOverlay);
        } catch (RuntimeException unavailable) {
        } finally {
            svc.touchBlankOverlay = null;
            svc.touchBlankWindowManager = null;
            CarDisplayController.logSessionEvent("TOUCH_BLANK_HIDE",
                "reason=" + (reason == null ? "unknown" : reason) + " overlayVisible=false");
        }
    }

    private static void removeOverlayOnMain(CarPlayAccessibilityService svc, ProbeSession.Log log) {
        if (svc == null || svc.orientationOverlayView == null) return;
        View overlay = svc.orientationOverlayView;
        svc.orientationOverlayView = null;
        try {
            WindowManager wm = svc.getSystemService(WindowManager.class);
            if (wm != null) {
                wm.removeViewImmediate(overlay);
            }
            if (log != null) {
                log.event("ORIENTATION_FORCE_LANDSCAPE", "active=false");
            }
        } catch (Throwable ignored) {}
    }

    public static void resetSessionState() {
        TRACKER.reset();
        LIVE_PLANNER.reset();
        clearLiveTouchUiState();
        SKIPPED_LOGGED.set(false);
        DISPATCH_LOG_COUNT.set(0);
        HARDKEY_LOG_COUNT.set(0);
        CANCEL_LOG_COUNT.set(0);
        pendingDockAction = CarPlayTouchMapper.DockAction.NONE;
        dockTouchConsumed = false;
    }

    private static void clearLiveTouchUiState() {
        MAIN.post(() -> {
            if (pendingHoldRunnable != null) {
                MAIN.removeCallbacks(pendingHoldRunnable);
                pendingHoldRunnable = null;
            }
            activeLiveStroke = null;
        });
    }

    public static void dispatchHidReport(CarPlayHidDecoder.DecodedReport report, ProbeSession.Log log) {
        if (report == null) return;
        final CarPlayAccessibilityService svc = activeInstance;
        if (svc == null) {
            if (SKIPPED_LOGGED.compareAndSet(false, true) && log != null) {
                log.event("HID_INJECT_SKIPPED", "reason=accessibility_disabled");
            }
            return;
        }

        int[] dims = resolvePhoneDimensions(svc);
        final int phoneW = dims[0];
        final int phoneH = dims[1];
        if (phoneW <= 0 || phoneH <= 0) return;

        if ("touch".equals(report.kind)) {
            CarPlayTouchMapper.ScaleMode effMode = ScreenCaptureService.getEffectiveScaleMode();
            int dockW = CarPlayTouchMapper.computeDockWidth(report.maxX, effMode);
            if (dockW > 0 && report.touchDown && !dockTouchConsumed && report.x < dockW) {
                dockTouchConsumed = true;
                pendingDockAction = CarPlayTouchMapper.hitTestDock(
                    report.x, report.y, report.maxX, report.maxY, effMode);
                return;
            }
            if (dockTouchConsumed) {
                if (report.touchDown) {
                    return;
                }
                final CarPlayTouchMapper.DockAction action = pendingDockAction;
                dockTouchConsumed = false;
                pendingDockAction = CarPlayTouchMapper.DockAction.NONE;
                if (action != null && action != CarPlayTouchMapper.DockAction.NONE) {
                    MAIN.post(() -> performDockActionOnMain(svc, action, log));
                }
                return;
            }
            CarPlayTouchMapper.MappedPoint mp = CarPlayTouchMapper.mapToPhone(
                report.x, report.y, report.maxX, report.maxY, phoneW, phoneH, effMode);
            float cx = clampCoord(mp.phoneX, phoneW);
            float cy = clampCoord(mp.phoneY, phoneH);
            CarPlayTouchMapper.LiveTouchSegment seg = LIVE_PLANNER.onTouch(
                cx, cy, report.touchDown, SystemClock.uptimeMillis());
            if (seg != null) {
                dispatchLiveSegmentAsync(svc, seg, mp.insideContent, log);
            } else if (!report.touchDown) {
                MAIN.post(CarPlayAccessibilityService::cancelPendingHoldOnMain);
            } else {
                MAIN.post(() -> schedulePendingHoldOnMain(svc, mp.insideContent, log));
            }
            return;
        }

        if ("hardkey".equals(report.kind)) {
            List<CarPlayTouchMapper.HardKeyAction> actions = TRACKER.onHardKey(report);
            if (!actions.isEmpty()) {
                dispatchHardKeyActionsAsync(svc, actions, phoneW, phoneH, log);
            }
        }
    }

    private static int[] resolvePhoneDimensions(CarPlayAccessibilityService svc) {
        int boundsW = 0;
        int boundsH = 0;
        try {
            WindowManager wm = svc.getSystemService(WindowManager.class);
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
                DisplayMetrics dm = svc.getResources().getDisplayMetrics();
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
            DisplayManager dm = svc.getSystemService(DisplayManager.class);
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

    private static void cancelPendingHoldOnMain() {
        if (pendingHoldRunnable != null) {
            MAIN.removeCallbacks(pendingHoldRunnable);
            pendingHoldRunnable = null;
        }
    }

    private static void schedulePendingHoldOnMain(
            final CarPlayAccessibilityService svc,
            final boolean inside,
            final ProbeSession.Log log) {
        if (pendingHoldRunnable != null) {
            return;
        }
        pendingHoldRunnable = new Runnable() {
            @Override
            public void run() {
                if (pendingHoldRunnable == this) {
                    pendingHoldRunnable = null;
                }
                CarPlayTouchMapper.LiveTouchSegment seg = LIVE_PLANNER.onHoldTimeout(SystemClock.uptimeMillis());
                if (seg != null) {
                    dispatchLiveSegmentOnMain(svc, seg, inside, log);
                }
            }
        };
        MAIN.postDelayed(pendingHoldRunnable, CarPlayTouchMapper.LiveTouchPlanner.HOLD_START_DELAY_MS);
    }

    private static void dispatchLiveSegmentAsync(
            final CarPlayAccessibilityService svc,
            final CarPlayTouchMapper.LiveTouchSegment seg,
            final boolean inside,
            final ProbeSession.Log log) {
        MAIN.post(() -> {
            cancelPendingHoldOnMain();
            dispatchLiveSegmentOnMain(svc, seg, inside, log);
        });
    }

    private static void dispatchLiveSegmentOnMain(
            final CarPlayAccessibilityService svc,
            final CarPlayTouchMapper.LiveTouchSegment seg,
            final boolean inside,
            final ProbeSession.Log log) {
        if (svc == null || seg == null) return;
        try {
            Path path = new Path();
            path.moveTo(seg.x0, seg.y0);
            float x1 = seg.x1;
            float y1 = seg.y1;
            if (!seg.willContinue && Math.abs(x1 - seg.x0) < 0.1f && Math.abs(y1 - seg.y0) < 0.1f) {
                x1 = seg.x0 + 0.5f;
                y1 = seg.y0 + 0.5f;
            }
            path.lineTo(x1, y1);

            final GestureDescription.StrokeDescription sd;
            if (seg.isContinuation && activeLiveStroke != null) {
                sd = activeLiveStroke.continueStroke(path, 0L, Math.max(15L, seg.durationMs), seg.willContinue);
            } else {
                sd = new GestureDescription.StrokeDescription(path, 0L, Math.max(15L, seg.durationMs), seg.willContinue);
            }
            activeLiveStroke = seg.willContinue ? sd : null;

            GestureResultCallback cb = new GestureResultCallback() {
                @Override
                public void onCompleted(GestureDescription gestureDescription) {
                    CarPlayTouchMapper.LiveTouchSegment next = LIVE_PLANNER.onSegmentCompleted();
                    if (next != null) {
                        dispatchLiveSegmentOnMain(svc, next, inside, log);
                    }
                }

                @Override
                public void onCancelled(GestureDescription gestureDescription) {
                    activeLiveStroke = null;
                    LIVE_PLANNER.onSegmentCancelled();
                    if (log != null && CANCEL_LOG_COUNT.getAndIncrement() < MAX_GESTURE_LOGS) {
                        log.event("HID_GESTURE_CANCELLED", String.format(Locale.ROOT,
                            "kind=touch cancelled=true live=%s cont=%s", seg.willContinue, seg.isContinuation));
                    }
                }
            };

            boolean ok = svc.dispatchGesture(new GestureDescription.Builder().addStroke(sd).build(), cb, MAIN);
            if (!ok) {
                activeLiveStroke = null;
                LIVE_PLANNER.onSegmentCancelled();
            }
            if (!seg.isContinuation || !seg.willContinue) {
                logBounded(log, String.format(Locale.ROOT,
                    "kind=touch live=%s cont=%s tap=%s dur=%dms start=%.0f,%.0f inside=%s ok=%s",
                    seg.willContinue, seg.isContinuation, seg.isTap, seg.durationMs,
                    seg.x0, seg.y0, inside, ok));
            }
        } catch (Throwable t) {
            activeLiveStroke = null;
            LIVE_PLANNER.onSegmentCancelled();
            logBounded(log, "kind=touch err=" + t.getClass().getSimpleName());
        }
    }

    private static void dispatchStrokeAsync(
            final CarPlayAccessibilityService svc,
            final CarPlayTouchMapper.CompletedStroke stroke,
            final int phoneW,
            final int phoneH,
            final boolean inside,
            final ProbeSession.Log log) {
        MAIN.post(() -> {
            try {
                Path path = new Path();
                List<float[]> pts = stroke.points;
                float x0 = clampCoord(pts.get(0)[0], phoneW);
                float y0 = clampCoord(pts.get(0)[1], phoneH);
                path.moveTo(x0, y0);
                for (int i = 1; i < pts.size(); i++) {
                    path.lineTo(clampCoord(pts.get(i)[0], phoneW), clampCoord(pts.get(i)[1], phoneH));
                }
                GestureDescription.StrokeDescription sd =
                    new GestureDescription.StrokeDescription(path, 0L, Math.max(20L, stroke.durationMs));
                boolean ok = svc.dispatchGesture(
                    new GestureDescription.Builder().addStroke(sd).build(), null, null);
                logBounded(log, String.format(Locale.ROOT,
                    "kind=touch tap=%s pts=%d dur=%dms start=%.0f,%.0f inside=%s ok=%s",
                    stroke.isTap, pts.size(), stroke.durationMs, x0, y0, inside, ok));
            } catch (Throwable t) {
                logBounded(log, "kind=touch err=" + t.getClass().getSimpleName());
            }
        });
    }

    private static void dispatchHardKeyActionsAsync(
            final CarPlayAccessibilityService svc,
            final List<CarPlayTouchMapper.HardKeyAction> actions,
            final int phoneW,
            final int phoneH,
            final ProbeSession.Log log) {
        MAIN.post(() -> {
            float cx = phoneW * 0.5f;
            float cy = phoneH * 0.5f;
            for (CarPlayTouchMapper.HardKeyAction action : actions) {
                try {
                    if (action.type == CarPlayTouchMapper.HardKeyAction.Type.BACK) {
                        boolean ok = svc.performGlobalAction(GLOBAL_ACTION_BACK);
                        logHardKeyBounded(log, "kind=hardkey action=BACK ok=" + ok);
                    } else if (action.type == CarPlayTouchMapper.HardKeyAction.Type.SELECT) {
                        dispatchSimpleSegment(svc, cx, cy, cx + 0.5f, cy + 0.5f, 50L, "SELECT", log);
                    } else if (action.type == CarPlayTouchMapper.HardKeyAction.Type.SCROLL_DOWN) {
                        float span = Math.min(phoneH * 0.42f, 340f * Math.max(1, action.magnitude));
                        dispatchSimpleSegment(svc, cx, cy + span * 0.5f, cx, cy - span * 0.5f, 140L, "SCROLL_DOWN", log);
                    } else if (action.type == CarPlayTouchMapper.HardKeyAction.Type.SCROLL_UP) {
                        float span = Math.min(phoneH * 0.42f, 340f * Math.max(1, action.magnitude));
                        dispatchSimpleSegment(svc, cx, cy - span * 0.5f, cx, cy + span * 0.5f, 140L, "SCROLL_UP", log);
                    } else if (action.type == CarPlayTouchMapper.HardKeyAction.Type.SWIPE_LEFT) {
                        dispatchSimpleSegment(svc, cx + 130f, cy, cx - 130f, cy, 140L, "SWIPE_LEFT", log);
                    } else if (action.type == CarPlayTouchMapper.HardKeyAction.Type.SWIPE_RIGHT) {
                        dispatchSimpleSegment(svc, cx - 130f, cy, cx + 130f, cy, 140L, "SWIPE_RIGHT", log);
                    } else if (action.type == CarPlayTouchMapper.HardKeyAction.Type.SWIPE_UP) {
                        dispatchSimpleSegment(svc, cx, cy + 130f, cx, cy - 130f, 140L, "SWIPE_UP", log);
                    } else if (action.type == CarPlayTouchMapper.HardKeyAction.Type.SWIPE_DOWN) {
                        dispatchSimpleSegment(svc, cx, cy - 130f, cx, cy + 130f, 140L, "SWIPE_DOWN", log);
                    }
                } catch (Throwable t) {
                    logHardKeyBounded(log, "kind=hardkey err=" + t.getClass().getSimpleName());
                }
            }
        });
    }

    private static void dispatchSimpleSegment(
            CarPlayAccessibilityService svc,
            float x1,
            float y1,
            float x2,
            float y2,
            long durMs,
            String label,
            ProbeSession.Log log) {
        Path path = new Path();
        path.moveTo(Math.max(1f, x1), Math.max(1f, y1));
        path.lineTo(Math.max(1f, x2), Math.max(1f, y2));
        GestureDescription.StrokeDescription sd = new GestureDescription.StrokeDescription(path, 0L, durMs);
        boolean ok = svc.dispatchGesture(new GestureDescription.Builder().addStroke(sd).build(), null, null);
        logHardKeyBounded(log, "kind=hardkey action=" + label + " ok=" + ok);
    }

    /** Dispatches system GLOBAL_ACTION_BACK via AccessibilityService as a fallback for video players. */
    public static boolean performGlobalBack() {
        CarPlayAccessibilityService svc = activeInstance;
        if (svc == null) return false;
        try {
            return svc.performGlobalAction(GLOBAL_ACTION_BACK);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void performDockActionOnMain(
            CarPlayAccessibilityService svc,
            CarPlayTouchMapper.DockAction action,
            ProbeSession.Log log) {
        if (svc == null || action == null) return;
        try {
            if (action == CarPlayTouchMapper.DockAction.HOME) {
                boolean ok = svc.performGlobalAction(GLOBAL_ACTION_HOME);
                if (log != null) log.event("HID_DOCK_ACTION", "action=HOME ok=" + ok);
            } else if (action == CarPlayTouchMapper.DockAction.BACK) {
                boolean ok = svc.performGlobalAction(GLOBAL_ACTION_BACK);
                if (log != null) log.event("HID_DOCK_ACTION", "action=BACK ok=" + ok);
            } else if (action == CarPlayTouchMapper.DockAction.RECENTS) {
                boolean ok = svc.performGlobalAction(GLOBAL_ACTION_RECENTS);
                if (log != null) log.event("HID_DOCK_ACTION", "action=RECENTS ok=" + ok);
            } else if (action == CarPlayTouchMapper.DockAction.TOGGLE_LANDSCAPE) {
                boolean next = !desiredForceLandscape;
                setForceLandscape(next, log);
                if (log != null) log.event("HID_DOCK_ACTION", "action=TOGGLE_LANDSCAPE next=" + next);
            }
        } catch (Throwable t) {
            if (log != null) log.event("HID_DOCK_ACTION_WARN", "class=" + t.getClass().getSimpleName());
        }
    }

    private static float clampCoord(float val, int maxDim) {
        return Math.max(1f, Math.min(Math.max(1f, maxDim - 1f), val));
    }

    private static void logBounded(ProbeSession.Log log, String detail) {
        if (log != null && DISPATCH_LOG_COUNT.getAndIncrement() < MAX_GESTURE_LOGS) {
            log.event("HID_GESTURE_DISPATCHED", detail);
        }
    }

    private static void logHardKeyBounded(ProbeSession.Log log, String detail) {
        if (log != null && HARDKEY_LOG_COUNT.getAndIncrement() < MAX_HARDKEY_GESTURE_LOGS) {
            log.event("HID_GESTURE_DISPATCHED", detail);
        }
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        activeInstance = this;
        TRACKER.reset();
        LIVE_PLANNER.reset();
        clearLiveTouchUiState();
        if (desiredForceLandscape) {
            MAIN.post(() -> applyForceLandscapeOnMain(this, true, null));
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        long deadline = pairingAutoReadDeadlineMs;
        if (deadline <= 0L) return;
        long now = SystemClock.elapsedRealtime();
        if (now > deadline) {
            pairingAutoReadDeadlineMs = 0L;
            return;
        }
        if (event != null) {
            CharSequence pkgCs = event.getPackageName();
            if (pkgCs != null) {
                String pkg = pkgCs.toString();
                if (!"com.android.settings".equals(pkg) && !"com.android.systemui".equals(pkg)) {
                    return;
                }
            }
        }
        if (now - lastAutoScanMs < 150L) {
            return;
        }
        lastAutoScanMs = now;
        tryAutoReadPairingDialog();
    }

    private void tryAutoReadPairingDialog() {
        try {
            List<String> lines = new ArrayList<>();
            int[] visited = new int[] { 0 };
            AccessibilityNodeInfo activeRoot = getRootInActiveWindow();
            if (activeRoot != null && isSettingsOrSystemUi(activeRoot.getPackageName())) {
                collectNodeTexts(activeRoot, lines, 0, visited);
            }
            AdbPairingParser.ParsedPairing parsed = AdbPairingParser.parseFromTextLines(lines);
            if (parsed == null) {
                List<AccessibilityWindowInfo> windows = getWindows();
                if (windows != null) {
                    for (AccessibilityWindowInfo win : windows) {
                        if (win == null) continue;
                        AccessibilityNodeInfo root = win.getRoot();
                        if (root == null) continue;
                        if (!isSettingsOrSystemUi(root.getPackageName())) continue;
                        List<String> winLines = new ArrayList<>();
                        int[] winVisited = new int[] { 0 };
                        collectNodeTexts(root, winLines, 0, winVisited);
                        parsed = AdbPairingParser.parseFromTextLines(winLines);
                        if (parsed != null) break;
                    }
                }
            }
            if (parsed != null && !parsed.code.isEmpty()) {
                String key = parsed.code + "@" + parsed.host + ":" + parsed.port;
                if (!key.equals(lastAutoSubmittedKey)) {
                    lastAutoSubmittedKey = key;
                    pairingAutoReadDeadlineMs = 0L;
                    BuiltinAdbEngine.submitAutoReadPairing(getApplicationContext(), parsed);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static boolean isSettingsOrSystemUi(CharSequence pkgCs) {
        if (pkgCs == null) return true;
        String pkg = pkgCs.toString();
        return "com.android.settings".equals(pkg) || "com.android.systemui".equals(pkg);
    }

    private static void collectNodeTexts(
            AccessibilityNodeInfo node,
            List<String> out,
            int depth,
            int[] visited) {
        if (node == null || depth > MAX_PAIRING_SCAN_DEPTH || visited[0] >= MAX_PAIRING_SCAN_NODES) {
            return;
        }
        visited[0]++;
        CharSequence text = node.getText();
        if (text != null) {
            String s = text.toString().trim();
            if (!s.isEmpty()) out.add(s);
        }
        CharSequence desc = node.getContentDescription();
        if (desc != null) {
            String s = desc.toString().trim();
            if (!s.isEmpty()) out.add(s);
        }
        int childCount = node.getChildCount();
        for (int i = 0; i < childCount && visited[0] < MAX_PAIRING_SCAN_NODES; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                collectNodeTexts(child, out, depth + 1, visited);
            }
        }
    }

    @Override
    public void onInterrupt() {
        TRACKER.reset();
        LIVE_PLANNER.reset();
        clearLiveTouchUiState();
    }

    @Override
    public boolean onUnbind(Intent intent) {
        if (activeInstance == this) hideTouchBlankOverlay("accessibility_unbind");
        removeOverlayOnMain(this, null);
        if (activeInstance == this) {
            activeInstance = null;
        }
        TRACKER.reset();
        LIVE_PLANNER.reset();
        clearLiveTouchUiState();
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        if (activeInstance == this) hideTouchBlankOverlay("accessibility_destroy");
        removeOverlayOnMain(this, null);
        if (activeInstance == this) {
            activeInstance = null;
        }
        TRACKER.reset();
        LIVE_PLANNER.reset();
        clearLiveTouchUiState();
        super.onDestroy();
    }
}
