// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Pure Java inverse coordinate mapper and touch/hardkey stroke tracker for mapping CarPlay HID
 * reports onto the mirrored Android phone display. Contains zero {@code android.*} imports.
 */
public final class CarPlayTouchMapper {

    public static final int MAX_STROKE_POINTS = 64;
    public static final float SMART_LANDSCAPE_MAX_STRETCH = 1.18f;
    public static final float DOCK_WIDTH_RATIO = 0.11f;

    /** Screen mirroring aspect / crop policy between phone display and CarPlay head-unit surface. */
    public enum ScaleMode {
        SMART_DOCK,
        FILL_FULLSCREEN,
        FIT_CENTER,
        CENTER_CROP
    }

    /** Interactive sidebar actions on the left CarPlay Dock in {@link ScaleMode#SMART_DOCK}. */
    public enum DockAction {
        NONE,
        HOME,
        BACK,
        RECENTS,
        TOGGLE_LANDSCAPE
    }

    /** Normalized texture UV crop (inside VirtualDisplay) and destination NDC quad bounds. */
    public static final class RenderRect {
        public final float u0;
        public final float v0;
        public final float u1;
        public final float v1;
        public final float ndcLeft;
        public final float ndcBottom;
        public final float ndcRight;
        public final float ndcTop;

        public RenderRect(
                float u0,
                float v0,
                float u1,
                float v1,
                float ndcLeft,
                float ndcBottom,
                float ndcRight,
                float ndcTop) {
            this.u0 = u0;
            this.v0 = v0;
            this.u1 = u1;
            this.v1 = v1;
            this.ndcLeft = ndcLeft;
            this.ndcBottom = ndcBottom;
            this.ndcRight = ndcRight;
            this.ndcTop = ndcTop;
        }
    }

    /** Projected touch point in phone display pixels plus whether it fell inside the mirrored area. */
    public static final class MappedPoint {
        public final float phoneX;
        public final float phoneY;
        public final boolean insideContent;

        public MappedPoint(float phoneX, float phoneY, boolean insideContent) {
            this.phoneX = phoneX;
            this.phoneY = phoneY;
            this.insideContent = insideContent;
        }
    }

    /** Completed gesture path emitted on touch-up (or immediate micro-tap) ready for Accessibility dispatch. */
    public static final class CompletedStroke {
        public final List<float[]> points;
        public final long durationMs;
        public final boolean isTap;

        public CompletedStroke(List<float[]> points, long durationMs, boolean isTap) {
            this.points = points != null ? Collections.unmodifiableList(points) : Collections.emptyList();
            this.durationMs = durationMs;
            this.isTap = isTap;
        }
    }

    /** Normalized discrete navigation action decoded from an iDrive / hardkey HID report. */
    public static final class HardKeyAction {
        public enum Type {
            BACK,
            SELECT,
            SCROLL_UP,
            SCROLL_DOWN,
            SWIPE_LEFT,
            SWIPE_RIGHT,
            SWIPE_UP,
            SWIPE_DOWN
        }

        public final Type type;
        public final int magnitude;

        public HardKeyAction(Type type, int magnitude) {
            this.type = type;
            this.magnitude = magnitude;
        }
    }

    /** Returns pixel width of the left CarPlay Dock when {@code mode == ScaleMode.SMART_DOCK}, else 0. */
    public static int computeDockWidth(int carW, ScaleMode mode) {
        if (mode != ScaleMode.SMART_DOCK || carW <= 0) {
            return 0;
        }
        int w = Math.max(120, Math.min(340, Math.round(carW * DOCK_WIDTH_RATIO)));
        return w & ~1;
    }

    /**
     * Preserves the live phone orientation while capping the long side to {@code maxLongEdge} in
     * even pixel counts so SurfaceFlinger does not shrink portrait UI into a tiny landscape strip.
     */
    public static int[] computeOrientationCaptureSize(int phoneW, int phoneH, int maxLongEdge) {
        if (phoneW <= 0 || phoneH <= 0) {
            return new int[] { 1920, 1080 };
        }
        int cap = maxLongEdge > 0 ? maxLongEdge : 2400;
        int w = phoneW;
        int h = phoneH;
        int longSide = Math.max(w, h);
        if (longSide > cap) {
            double scale = (double) cap / (double) longSide;
            if (w >= h) {
                w = cap;
                h = Math.max(240, (int) Math.round(h * scale));
            } else {
                h = cap;
                w = Math.max(240, (int) Math.round(w * scale));
            }
        }
        w = Math.max(240, w & ~1);
        h = Math.max(240, h & ~1);
        return new int[] { w, h };
    }

    /** Hit-tests CarPlay left Dock controls in {@code (carX, carY)} within {@code (carMaxX, carMaxY)}. */
    public static DockAction hitTestDock(int carX, int carY, int carMaxX, int carMaxY, ScaleMode mode) {
        if (mode != ScaleMode.SMART_DOCK || carMaxX <= 0 || carMaxY <= 0) {
            return DockAction.NONE;
        }
        int dockW = computeDockWidth(carMaxX, mode);
        if (carX < 0 || carX >= dockW) {
            return DockAction.NONE;
        }
        float ny = (float) carY / (float) carMaxY;
        if (ny >= 0.24f && ny <= 0.40f) {
            return DockAction.HOME;
        }
        if (ny >= 0.43f && ny <= 0.59f) {
            return DockAction.BACK;
        }
        if (ny >= 0.62f && ny <= 0.78f) {
            return DockAction.RECENTS;
        }
        if (ny >= 0.81f && ny <= 0.97f) {
            return DockAction.TOGGLE_LANDSCAPE;
        }
        return DockAction.NONE;
    }

    /**
     * Computes source VirtualDisplay UV crop and target CarPlay NDC quad coordinates for {@code mode}.
     * Android SurfaceFlinger center-fits the live phone display into {@code (vdW, vdH)}; extracting that
     * active sub-rect first removes SurfaceFlinger pillarbox/letterbox bars before applying {@code mode}.
     */
    public static RenderRect computeRenderRect(
            int vdW,
            int vdH,
            int phoneW,
            int phoneH,
            int carW,
            int carH,
            ScaleMode mode) {
        if (vdW <= 0 || vdH <= 0 || phoneW <= 0 || phoneH <= 0 || carW <= 0 || carH <= 0) {
            return new RenderRect(0f, 0f, 1f, 1f, -1f, -1f, 1f, 1f);
        }
        ScaleMode effMode = mode != null ? mode : ScaleMode.SMART_DOCK;

        float srcScale = Math.min((float) vdW / (float) phoneW, (float) vdH / (float) phoneH);
        float srcDrawW = phoneW * srcScale;
        float srcDrawH = phoneH * srcScale;
        float baseU0 = clamp((vdW - srcDrawW) / (2f * vdW), 0f, 0.49f);
        float baseU1 = 1f - baseU0;
        float baseV0 = clamp((vdH - srcDrawH) / (2f * vdH), 0f, 0.49f);
        float baseV1 = 1f - baseV0;

        if (effMode == ScaleMode.SMART_DOCK) {
            int dockW = computeDockWidth(carW, ScaleMode.SMART_DOCK);
            float vpX = dockW;
            float vpW = Math.max(1f, (float) carW - dockW);
            float vpH = (float) carH;
            float fitScale = Math.min(vpW / (float) phoneW, vpH / (float) phoneH);
            float drawW = phoneW * fitScale;
            float drawH = phoneH * fitScale;
            if (phoneW >= phoneH) {
                drawW = Math.min(vpW, drawW * SMART_LANDSCAPE_MAX_STRETCH);
            }
            float leftPx = vpX + (vpW - drawW) * 0.5f;
            float topPx = (vpH - drawH) * 0.5f;
            float ndcLeft = (leftPx / (float) carW) * 2f - 1f;
            float ndcRight = ((leftPx + drawW) / (float) carW) * 2f - 1f;
            float ndcTop = 1f - (topPx / (float) carH) * 2f;
            float ndcBottom = 1f - ((topPx + drawH) / (float) carH) * 2f;
            return new RenderRect(baseU0, baseV0, baseU1, baseV1, ndcLeft, ndcBottom, ndcRight, ndcTop);
        }
        if (effMode == ScaleMode.FILL_FULLSCREEN) {
            return new RenderRect(baseU0, baseV0, baseU1, baseV1, -1f, -1f, 1f, 1f);
        }
        if (effMode == ScaleMode.FIT_CENTER || (effMode == ScaleMode.CENTER_CROP && phoneW < phoneH)) {
            float dstScale = Math.min((float) carW / (float) phoneW, (float) carH / (float) phoneH);
            float halfW = clamp((phoneW * dstScale) / (float) carW, 0.01f, 1f);
            float halfH = clamp((phoneH * dstScale) / (float) carH, 0.01f, 1f);
            return new RenderRect(baseU0, baseV0, baseU1, baseV1, -halfW, -halfH, halfW, halfH);
        }

        // CENTER_CROP (landscape): fill 100% of CarPlay screen while keeping 1:1 aspect ratio via symmetric UV crop.
        float dstScale = Math.max((float) carW / (float) phoneW, (float) carH / (float) phoneH);
        float visFracX = clamp(((float) carW / dstScale) / (float) phoneW, 0.01f, 1f);
        float visFracY = clamp(((float) carH / dstScale) / (float) phoneH, 0.01f, 1f);
        float spanU = baseU1 - baseU0;
        float spanV = baseV1 - baseV0;
        float padU = spanU * (1f - visFracX) * 0.5f;
        float padV = spanV * (1f - visFracY) * 0.5f;
        return new RenderRect(
            baseU0 + padU,
            baseV0 + padV,
            baseU1 - padU,
            baseV1 - padV,
            -1f, -1f, 1f, 1f);
    }

    /**
     * Inverts VirtualDisplay center-fit scaling (letterbox / pillarbox) from car touch coordinates
     * {@code (carX, carY)} within {@code (carMaxX, carMaxY)} into phone screen pixels {@code (phoneW, phoneH)}.
     */
    public static MappedPoint mapToPhone(
            int carX,
            int carY,
            int carMaxX,
            int carMaxY,
            int phoneW,
            int phoneH) {
        return mapToPhone(carX, carY, carMaxX, carMaxY, phoneW, phoneH, ScaleMode.FIT_CENTER);
    }

    /**
     * Inverts {@link ScaleMode} projection from car touch coordinates {@code (carX, carY)} within
     * {@code (carMaxX, carMaxY)} into phone screen pixels {@code (phoneW, phoneH)}.
     */
    public static MappedPoint mapToPhone(
            int carX,
            int carY,
            int carMaxX,
            int carMaxY,
            int phoneW,
            int phoneH,
            ScaleMode mode) {
        if (carMaxX <= 0 || carMaxY <= 0 || phoneW <= 0 || phoneH <= 0) {
            return new MappedPoint(0f, 0f, false);
        }
        ScaleMode effMode = mode != null ? mode : ScaleMode.FIT_CENTER;
        if (effMode == ScaleMode.SMART_DOCK) {
            int dockW = computeDockWidth(carMaxX, ScaleMode.SMART_DOCK);
            float vpX = dockW;
            float vpW = Math.max(1f, (float) carMaxX - dockW);
            float vpH = (float) carMaxY;
            float fitScale = Math.min(vpW / (float) phoneW, vpH / (float) phoneH);
            if (fitScale <= 0f) {
                return new MappedPoint(0f, 0f, false);
            }
            float drawW = phoneW * fitScale;
            float drawH = phoneH * fitScale;
            if (phoneW >= phoneH) {
                drawW = Math.min(vpW, drawW * SMART_LANDSCAPE_MAX_STRETCH);
            }
            float leftPx = vpX + (vpW - drawW) * 0.5f;
            float topPx = (vpH - drawH) * 0.5f;
            boolean inside = carX >= leftPx && carX <= leftPx + drawW
                && carY >= topPx && carY <= topPx + drawH;
            float px = clamp(((carX - leftPx) / drawW) * phoneW, 0f, Math.max(0f, phoneW - 1f));
            float py = clamp(((carY - topPx) / drawH) * phoneH, 0f, Math.max(0f, phoneH - 1f));
            return new MappedPoint(px, py, inside);
        }
        if (effMode == ScaleMode.FILL_FULLSCREEN) {
            float px = clamp(((float) carX / (float) carMaxX) * phoneW, 0f, Math.max(0f, phoneW - 1f));
            float py = clamp(((float) carY / (float) carMaxY) * phoneH, 0f, Math.max(0f, phoneH - 1f));
            return new MappedPoint(px, py, true);
        }
        if (effMode == ScaleMode.CENTER_CROP && phoneW >= phoneH) {
            float scale = Math.max((float) carMaxX / (float) phoneW, (float) carMaxY / (float) phoneH);
            if (scale <= 0f) {
                return new MappedPoint(0f, 0f, false);
            }
            float offsetX = (carMaxX - phoneW * scale) * 0.5f;
            float offsetY = (carMaxY - phoneH * scale) * 0.5f;
            float px = clamp((carX - offsetX) / scale, 0f, Math.max(0f, phoneW - 1f));
            float py = clamp((carY - offsetY) / scale, 0f, Math.max(0f, phoneH - 1f));
            return new MappedPoint(px, py, true);
        }
        float scale = Math.min((float) carMaxX / (float) phoneW, (float) carMaxY / (float) phoneH);
        if (scale <= 0f) {
            return new MappedPoint(0f, 0f, false);
        }
        float drawW = phoneW * scale;
        float drawH = phoneH * scale;
        float offsetX = (carMaxX - drawW) * 0.5f;
        float offsetY = (carMaxY - drawH) * 0.5f;
        boolean inside = carX >= offsetX && carX <= offsetX + drawW
            && carY >= offsetY && carY <= offsetY + drawH;
        float px = clamp((carX - offsetX) / scale, 0f, Math.max(0f, phoneW - 1f));
        float py = clamp((carY - offsetY) / scale, 0f, Math.max(0f, phoneH - 1f));
        return new MappedPoint(px, py, inside);
    }

    /**
     * Cross-checks window bounds against physical display mode dimensions and live display rotation
     * so landscape/portrait shifts cannot briefly report stale orientation dimensions.
     */
    public static int[] resolveRotatedDimensions(
            int boundsW,
            int boundsH,
            int physW,
            int physH,
            int rotationQuarterTurns) {
        if (boundsW <= 0 || boundsH <= 0) {
            return (physW > 0 && physH > 0) ? new int[] { physW, physH } : new int[] { 1080, 2340 };
        }
        int w = boundsW;
        int h = boundsH;
        if (physW > 0 && physH > 0 && rotationQuarterTurns >= 0) {
            boolean naturalLandscape = physW > physH;
            boolean rotated90 = (rotationQuarterTurns & 1) == 1;
            boolean expectLandscape = naturalLandscape ^ rotated90;
            if ((expectLandscape && w < h) || (!expectLandscape && w > h)) {
                int tmp = w;
                w = h;
                h = tmp;
            }
        }
        return new int[] { w, h };
    }

    private static float clamp(float val, float min, float max) {
        if (val < min) return min;
        if (val > max) return max;
        return val;
    }

    /** Stateful, thread-safe stroke and hardkey tracker converting HID report streams into gestures. */
    public static final class TouchStrokeTracker {
        private boolean strokeActive;
        private long downTimeMs;
        private float startX;
        private float startY;
        private float lastX;
        private float lastY;
        private float totalTravelPx;
        private final List<float[]> points = new ArrayList<>();
        private boolean lastBackDown;
        private boolean lastSelectDown;

        public synchronized CompletedStroke onTouch(float x, float y, boolean down, long nowMs) {
            if (down) {
                if (!strokeActive) {
                    strokeActive = true;
                    downTimeMs = nowMs;
                    startX = x;
                    startY = y;
                    lastX = x;
                    lastY = y;
                    totalTravelPx = 0f;
                    points.clear();
                    points.add(new float[] { x, y });
                } else {
                    float dx = x - lastX;
                    float dy = y - lastY;
                    float dist = (float) Math.hypot(dx, dy);
                    if (dist >= 3f && points.size() < MAX_STROKE_POINTS) {
                        points.add(new float[] { x, y });
                        totalTravelPx += dist;
                        lastX = x;
                        lastY = y;
                    }
                }
                return null;
            }

            if (!strokeActive) {
                return null;
            }
            float dx = x - lastX;
            float dy = y - lastY;
            float dist = (float) Math.hypot(dx, dy);
            if (dist >= 2f && points.size() < MAX_STROKE_POINTS) {
                points.add(new float[] { x, y });
                totalTravelPx += dist;
            }
            long rawDur = Math.max(0L, nowMs - downTimeMs);
            boolean isTap = totalTravelPx < 24f && rawDur < 400L;

            List<float[]> outPoints = new ArrayList<>();
            long durationMs;
            if (isTap) {
                outPoints.add(new float[] { startX, startY });
                outPoints.add(new float[] { startX + 0.5f, startY + 0.5f });
                durationMs = 50L;
            } else {
                outPoints.addAll(points);
                if (outPoints.size() == 1) {
                    outPoints.add(new float[] { x + 0.5f, y + 0.5f });
                }
                durationMs = Math.max(35L, Math.min(1500L, rawDur));
            }

            strokeActive = false;
            points.clear();
            totalTravelPx = 0f;
            return new CompletedStroke(outPoints, durationMs, isTap);
        }

        public synchronized List<HardKeyAction> onHardKey(CarPlayHidDecoder.DecodedReport report) {
            if (report == null || !"hardkey".equals(report.kind)) {
                return Collections.emptyList();
            }
            List<HardKeyAction> actions = new ArrayList<>();
            if (report.backDown && !lastBackDown) {
                actions.add(new HardKeyAction(HardKeyAction.Type.BACK, 1));
            }
            if (report.selectDown && !lastSelectDown) {
                actions.add(new HardKeyAction(HardKeyAction.Type.SELECT, 1));
            }
            if (report.wheelDelta > 0) {
                actions.add(new HardKeyAction(HardKeyAction.Type.SCROLL_DOWN, report.wheelDelta));
            } else if (report.wheelDelta < 0) {
                actions.add(new HardKeyAction(HardKeyAction.Type.SCROLL_UP, -report.wheelDelta));
            }
            if (report.tiltX > 0) {
                actions.add(new HardKeyAction(HardKeyAction.Type.SWIPE_RIGHT, report.tiltX));
            } else if (report.tiltX < 0) {
                actions.add(new HardKeyAction(HardKeyAction.Type.SWIPE_LEFT, -report.tiltX));
            }
            if (report.tiltY > 0) {
                actions.add(new HardKeyAction(HardKeyAction.Type.SWIPE_DOWN, report.tiltY));
            } else if (report.tiltY < 0) {
                actions.add(new HardKeyAction(HardKeyAction.Type.SWIPE_UP, -report.tiltY));
            }
            lastBackDown = report.backDown;
            lastSelectDown = report.selectDown;
            return actions;
        }

        public synchronized void reset() {
            strokeActive = false;
            points.clear();
            totalTravelPx = 0f;
            lastBackDown = false;
            lastSelectDown = false;
        }
    }

    /** Single live accessibility stroke segment emitted progressively while the finger moves. */
    public static final class LiveTouchSegment {
        public final float x0;
        public final float y0;
        public final float x1;
        public final float y1;
        public final long durationMs;
        public final boolean willContinue;
        public final boolean isContinuation;
        public final boolean isTap;

        public LiveTouchSegment(
                float x0,
                float y0,
                float x1,
                float y1,
                long durationMs,
                boolean willContinue,
                boolean isContinuation,
                boolean isTap) {
            this.x0 = x0;
            this.y0 = y0;
            this.x1 = x1;
            this.y1 = y1;
            this.durationMs = durationMs;
            this.willContinue = willContinue;
            this.isContinuation = isContinuation;
            this.isTap = isTap;
        }
    }

    /**
     * Thread-safe incremental touch planner chaining 35ms continued Accessibility strokes live as
     * finger coordinates stream in, eliminating touch-up buffering delay on interactive map drags.
     */
    public static final class LiveTouchPlanner {
        public static final float LIVE_DRAG_START_PX = 8f;
        public static final long LIVE_SEG_DUR_MS = 50L;
        public static final long LIVE_FINAL_DUR_MS = 25L;
        public static final long TAP_DUR_MS = 35L;
        public static final long HOLD_START_DELAY_MS = 85L;

        private boolean active;
        private boolean streamStarted;
        private boolean inFlight;
        private boolean upPending;
        private long downTimeMs;
        private float downX;
        private float downY;
        private float latestX;
        private float latestY;
        private float dispatchedX;
        private float dispatchedY;
        private float totalTravelPx;
        private float stationaryNudgeSign = 1f;
        private LiveTouchSegment queuedSingleShot;

        public synchronized LiveTouchSegment onTouch(float x, float y, boolean down, long nowMs) {
            if (down) {
                if (!active) {
                    active = true;
                    streamStarted = false;
                    upPending = false;
                    downTimeMs = nowMs;
                    downX = x;
                    downY = y;
                    latestX = x;
                    latestY = y;
                    dispatchedX = x;
                    dispatchedY = y;
                    totalTravelPx = 0f;
                    stationaryNudgeSign = 1f;
                    return null;
                }
                totalTravelPx += (float) Math.hypot(x - latestX, y - latestY);
                latestX = x;
                latestY = y;
                if (!streamStarted && !inFlight) {
                    float fromDown = (float) Math.hypot(x - downX, y - downY);
                    if (fromDown >= LIVE_DRAG_START_PX) {
                        streamStarted = true;
                        inFlight = true;
                        dispatchedX = x;
                        dispatchedY = y;
                        return new LiveTouchSegment(
                            downX, downY, x, y, LIVE_SEG_DUR_MS, true, false, false);
                    }
                }
                return null;
            }

            if (!active) {
                return null;
            }
            totalTravelPx += (float) Math.hypot(x - latestX, y - latestY);
            latestX = x;
            latestY = y;
            active = false;

            if (!streamStarted) {
                long rawDur = Math.max(0L, nowMs - downTimeMs);
                boolean isTap = totalTravelPx < 24f && rawDur < 400L;
                long dur = isTap ? TAP_DUR_MS : Math.max(LIVE_SEG_DUR_MS, Math.min(250L, rawDur));
                LiveTouchSegment shot = new LiveTouchSegment(
                    downX, downY, x, y, dur, false, false, isTap);
                if (!inFlight) {
                    inFlight = true;
                    return shot;
                }
                queuedSingleShot = shot;
                return null;
            }

            if (inFlight) {
                upPending = true;
                return null;
            }
            streamStarted = false;
            upPending = false;
            inFlight = true;
            float sx = dispatchedX;
            float sy = dispatchedY;
            dispatchedX = x;
            dispatchedY = y;
            return new LiveTouchSegment(sx, sy, x, y, LIVE_FINAL_DUR_MS, false, true, false);
        }

        public synchronized LiveTouchSegment onHoldTimeout(long nowMs) {
            if (!active || streamStarted || inFlight) {
                return null;
            }
            streamStarted = true;
            inFlight = true;
            float ex = applyStationaryNudgeX(downX, downY, latestX, latestY);
            float ey = latestY;
            dispatchedX = ex;
            dispatchedY = ey;
            return new LiveTouchSegment(
                downX, downY, ex, ey, LIVE_SEG_DUR_MS, true, false, false);
        }

        public synchronized LiveTouchSegment onSegmentCompleted() {
            inFlight = false;
            if (queuedSingleShot != null) {
                LiveTouchSegment shot = queuedSingleShot;
                queuedSingleShot = null;
                inFlight = true;
                return shot;
            }
            if (!streamStarted) {
                return null;
            }
            float sx = dispatchedX;
            float sy = dispatchedY;
            float ex = latestX;
            float ey = latestY;
            if (upPending || !active) {
                streamStarted = false;
                upPending = false;
                inFlight = true;
                dispatchedX = ex;
                dispatchedY = ey;
                return new LiveTouchSegment(sx, sy, ex, ey, LIVE_FINAL_DUR_MS, false, true, false);
            }
            ex = applyStationaryNudgeX(sx, sy, ex, ey);
            dispatchedX = ex;
            dispatchedY = ey;
            inFlight = true;
            return new LiveTouchSegment(sx, sy, ex, ey, LIVE_SEG_DUR_MS, true, true, false);
        }

        private float applyStationaryNudgeX(float sx, float sy, float ex, float ey) {
            if (Math.hypot(ex - sx, ey - sy) < 0.25d) {
                float nx = sx + 0.5f * stationaryNudgeSign;
                if (nx < 1f) {
                    nx = sx + 0.5f;
                }
                stationaryNudgeSign = -stationaryNudgeSign;
                return nx;
            }
            return ex;
        }

        public synchronized void onSegmentCancelled() {
            active = false;
            streamStarted = false;
            inFlight = false;
            upPending = false;
            stationaryNudgeSign = 1f;
            queuedSingleShot = null;
        }

        public synchronized void reset() {
            onSegmentCancelled();
            totalTravelPx = 0f;
        }
    }

    private CarPlayTouchMapper() {}
}
