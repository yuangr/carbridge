// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * Pure-Java compressed H.264/HEVC access-unit delay buffer for main-screen ({@code type=110})
 * audio-video lip-sync alignment.
 *
 * <ul>
 *   <li>Buffers complete encoded access units ({@code List<byte[]>}) so frame ordering and
 *       multi-NAL slices remain intact.</li>
 *   <li>On overflow, never drops a lone P-frame while leaving dependent P-frames behind: either
 *       clears up to a newer IDR inside the queue or clears the queue and asks the encoder for an
 *       immediate sync frame.</li>
 *   <li>On user HID touch, temporarily bypasses delay with paced catch-up and ramps back smoothly
 *       after the touch window ends so there is no abrupt 350ms freeze or TCP burst spike.</li>
 * </ul>
 */
public final class VideoSyncDelayBuffer {
    public static final int MODE_OFF = 0;
    public static final int MODE_VIDEO_APPS_AUTO = 1;
    public static final int MODE_ALWAYS = 2;

    public static final int DEFAULT_VIDEO_DELAY_MS = 180;
    public static final int MAX_VIDEO_DELAY_MS = 500;
    public static final int MAX_BUFFERED_FRAMES = 36;
    public static final int MAX_BUFFERED_BYTES = 8 * 1024 * 1024;
    public static final long TOUCH_BYPASS_WINDOW_NS = 1_200_000_000L;
    public static final double RAMP_BACK_MS_PER_SEC = 160.0;
    private boolean waitingForIdr;
    public static final long CATCHUP_MIN_INTERVAL_NS = 6_000_000L;

    public static final class OfferResult {
        public final int droppedFrames;
        public final boolean needsSyncFrame;

        public OfferResult(int droppedFrames, boolean needsSyncFrame) {
            this.droppedFrames = droppedFrames;
            this.needsSyncFrame = needsSyncFrame;
        }
    }

    private static final class TimedAccessUnit {
        final List<byte[]> nals;
        final int byteCount;
        final long enqueueNs;
        final boolean isIdr;

        TimedAccessUnit(List<byte[]> nals, int byteCount, long enqueueNs, boolean isIdr) {
            this.nals = nals;
            this.byteCount = byteCount;
            this.enqueueNs = enqueueNs;
            this.isIdr = isIdr;
        }
    }

    private final ArrayDeque<TimedAccessUnit> queue = new ArrayDeque<>(MAX_BUFFERED_FRAMES);
    private final LongSupplier nanoClock;
    private int bufferedBytes = 0;
    private volatile int targetDelayMs = 0;
    private volatile long lastTouchNs = 0L;
    private long lastCatchupReleaseNs = 0L;
    private long lastReleaseAgeMs = -1L;

    public VideoSyncDelayBuffer() {
        this(System::nanoTime);
    }

    public VideoSyncDelayBuffer(LongSupplier nanoClock) {
        this.nanoClock = nanoClock != null ? nanoClock : System::nanoTime;
    }

    public static int clampDelayMs(int delayMs) {
        return Math.max(0, Math.min(MAX_VIDEO_DELAY_MS, delayMs));
    }

    public static int resolveEffectiveTargetDelayMs(int mode, int configuredDelayMs, String foregroundPkg) {
        int clamped = clampDelayMs(configuredDelayMs);
        if (clamped <= 0 || mode == MODE_OFF) {
            return 0;
        }
        if (mode == MODE_ALWAYS) {
            return clamped;
        }
        return AppCatalog.isKnownVideoPackage(foregroundPkg) ? clamped : 0;
    }

    public static boolean isIdrAccessUnit(List<byte[]> nals, boolean isHevc) {
        if (nals == null || nals.isEmpty()) {
            return false;
        }
        for (int i = 0; i < nals.size(); i++) {
            byte[] nal = nals.get(i);
            if (nal == null) {
                continue;
            }
            if (isHevc) {
                if (nal.length < 6) {
                    continue;
                }
                int nalType = (nal[4] >>> 1) & 0x3F;
                if (nalType == 19 || nalType == 20) {
                    return true;
                }
            } else {
                if (nal.length <= 4) {
                    continue;
                }
                int nalType = nal[4] & 0x1F;
                if (nalType == 5) {
                    return true;
                }
            }
        }
        return false;
    }

    public void setTargetDelayMs(int delayMs) {
        this.targetDelayMs = clampDelayMs(delayMs);
    }

    public int getTargetDelayMs() {
        return targetDelayMs;
    }

    public void notifyUserTouch() {
        this.lastTouchNs = nanoClock.getAsLong();
    }

    public long effectiveDelayNs(long nowNs) {
        long target = targetDelayMs * 1_000_000L;
        long touch = lastTouchNs;
        if (touch == 0L || nowNs < touch) return target;
        long ramp = Math.max(0L, nowNs - touch - TOUCH_BYPASS_WINDOW_NS);
        return Math.min(target, (long) (ramp * RAMP_BACK_MS_PER_SEC / 1000.0));
    }

    public boolean isCatchingUp() {
        return isCatchingUp(nanoClock.getAsLong());
    }

    public boolean isCatchingUp(long nowNs) {
        return effectiveDelayNs(nowNs) < targetDelayMs * 1_000_000L;
    }

    public synchronized boolean isEmpty() {
        return queue.isEmpty();
    }

    public synchronized int size() {
        return queue.size();
    }

    public synchronized int bufferedBytes() {
        return bufferedBytes;
    }

    public synchronized long lastReleaseAgeMs() {
        return lastReleaseAgeMs;
    }

    public synchronized OfferResult offer(List<byte[]> nals, boolean isHevc) {
        if (nals == null || nals.isEmpty()) {
            return new OfferResult(0, false);
        }
        int auBytes = 0;
        for (int i = 0; i < nals.size(); i++) {
            byte[] nal = nals.get(i);
            if (nal != null) {
                auBytes += nal.length;
            }
        }
        if (auBytes <= 0) {
            return new OfferResult(0, false);
        }
        long nowNs = nanoClock.getAsLong();
        boolean isIdr = isIdrAccessUnit(nals, isHevc);
        if (auBytes > MAX_BUFFERED_BYTES) {
            int discarded = queue.size() + 1;
            queue.clear();
            bufferedBytes = 0;
            waitingForIdr = true;
            return new OfferResult(discarded, true);
        }
        if (waitingForIdr && !isIdr) return new OfferResult(1, false);
        waitingForIdr = false;
        int dropped = 0;
        boolean needsSync = false;

        if (!queue.isEmpty()
                && (queue.size() >= MAX_BUFFERED_FRAMES
                    || (bufferedBytes + auBytes) > MAX_BUFFERED_BYTES)) {
            if (isIdr) {
                dropped = queue.size();
                queue.clear();
                bufferedBytes = 0;
            } else {
                int nextIdrIndex = findLatestIdrIndexAfterHead();
                if (nextIdrIndex > 0) {
                    for (int i = 0; i < nextIdrIndex; i++) {
                        TimedAccessUnit old = queue.pollFirst();
                        if (old != null) {
                            bufferedBytes -= old.byteCount;
                            dropped++;
                        }
                    }
                }
                if (queue.size() >= MAX_BUFFERED_FRAMES
                        || (bufferedBytes + auBytes) > MAX_BUFFERED_BYTES) {
                    dropped += queue.size();
                    queue.clear();
                    bufferedBytes = 0;
                    needsSync = true;
                }
            }
        }

        if (needsSync) {
            waitingForIdr = true;
            return new OfferResult(dropped + 1, true);
        }
        queue.offerLast(new TimedAccessUnit(nals, auBytes, nowNs, isIdr));
        bufferedBytes += auBytes;
        return new OfferResult(dropped, needsSync);
    }

    private int findLatestIdrIndexAfterHead() {
        int idx = 0;
        int found = -1;
        Iterator<TimedAccessUnit> it = queue.iterator();
        while (it.hasNext()) {
            TimedAccessUnit au = it.next();
            if (idx > 0 && au.isIdr) {
                found = idx;
            }
            idx++;
        }
        return found;
    }

    public synchronized List<byte[]> pollReadyFrame() {
        TimedAccessUnit head = queue.peekFirst();
        if (head == null) {
            return null;
        }
        long nowNs = nanoClock.getAsLong();
        long delayNs = effectiveDelayNs(nowNs);
        if ((nowNs - head.enqueueNs) < delayNs) {
            return null;
        }
        if (isCatchingUp(nowNs) && lastCatchupReleaseNs != 0L
                && nowNs - lastCatchupReleaseNs < CATCHUP_MIN_INTERVAL_NS) return null;
        queue.pollFirst();
        bufferedBytes = Math.max(0, bufferedBytes - head.byteCount);
        lastReleaseAgeMs = (nowNs - head.enqueueNs) / 1_000_000L;
        if (isCatchingUp(nowNs)) {
            lastCatchupReleaseNs = nowNs;
        } else {
            lastCatchupReleaseNs = 0L;
        }
        return head.nals;
    }

    public synchronized long millisUntilNextReady() {
        TimedAccessUnit head = queue.peekFirst();
        if (head == null) {
            return -1L;
        }
        long nowNs = nanoClock.getAsLong();
        long delayNs = effectiveDelayNs(nowNs);
        long remainNs = (head.enqueueNs + delayNs) - nowNs;
        if (remainNs <= 0L) {
            boolean inTouchBypass = targetDelayMs > 0
                && lastTouchNs != 0L
                && (nowNs - lastTouchNs) >= 0L
                && (nowNs - lastTouchNs) < TOUCH_BYPASS_WINDOW_NS;
            if (inTouchBypass && queue.size() > 1 && lastCatchupReleaseNs > 0L) {
                long paceRemainNs = (lastCatchupReleaseNs + CATCHUP_MIN_INTERVAL_NS) - nowNs;
                if (paceRemainNs > 0L) {
                    return (paceRemainNs + 999_999L) / 1_000_000L;
                }
            }
            return 0L;
        }
        return (remainNs + 999_999L) / 1_000_000L;
    }

    public synchronized void clear() {
        waitingForIdr = false;
        queue.clear();
        bufferedBytes = 0;
        lastCatchupReleaseNs = 0L;
        lastReleaseAgeMs = -1L;
    }
}
