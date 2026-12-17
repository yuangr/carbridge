// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

/**
 * Pure-Java closed-loop TCP video bitrate controller reacting to socket send latency
 * ({@link VideoStreamCipher#getLastWriteMs()}). Zero {@code android.*} dependencies.
 *
 * <p>When Wi-Fi link contention causes {@code out.write()/flush()} stalls ({@code >=60ms} moderate,
 * {@code >=250ms} severe), bitrate steps down immediately with cooldown gating until reaching
 * {@link #MIN_BITRATE_BPS}. Sustained clean writes ({@code <=15ms} for {@code 4s}) step bitrate back
 * toward the encoder's configured target.
 */
public final class VideoBitrateAdapter {

    public static final int HIGH_FPS_TARGET_BITRATE_BPS = 4_200_000;
    public static final int LOW_FPS_TARGET_BITRATE_BPS = 3_000_000;
    public static final int MIN_BITRATE_BPS = 1_800_000;
    public static final int HIGH_FPS_HEVC_TARGET_BITRATE_BPS = 3_200_000;
    public static final int LOW_FPS_HEVC_TARGET_BITRATE_BPS = 2_200_000;
    public static final int MIN_HEVC_BITRATE_BPS = 1_200_000;
    public static final int CLUSTER_TARGET_BITRATE_BPS = 2_000_000;
    public static final int CLUSTER_HEVC_TARGET_BITRATE_BPS = 1_500_000;
    public static final int CLUSTER_MIN_BITRATE_BPS = 1_000_000;
    public static final int CLUSTER_FPS = 24;
    public static final long MODERATE_STALL_WRITE_MS = 60L;
    public static final long SEVERE_STALL_WRITE_MS = 250L;
    public static final long CLEAN_WRITE_MS = 15L;
    public static final long STEP_DOWN_COOLDOWN_MS = 1_200L;
    public static final long RAMP_UP_HOLD_MS = 4_000L;
    public static final int RAMP_UP_STEP_BPS = 350_000;

    private final int targetBitrateBps;
    private final int minBitrateBps;
    private int currentBitrateBps;
    private long lastStepDownMs = -1L;
    private long cleanSinceMs = -1L;

    public VideoBitrateAdapter(int initialBitrateBps) {
        this(initialBitrateBps, MIN_BITRATE_BPS);
    }

    public VideoBitrateAdapter(int initialBitrateBps, int minBitrateBps) {
        this.minBitrateBps = Math.max(500_000, minBitrateBps);
        this.targetBitrateBps = Math.max(this.minBitrateBps, initialBitrateBps);
        this.currentBitrateBps = this.targetBitrateBps;
    }

    public synchronized int getTargetBitrateBps() {
        return targetBitrateBps;
    }

    public synchronized int getCurrentBitrateBps() {
        return currentBitrateBps;
    }

    /**
     * Feeds one TCP write duration sample and returns a new target bitrate in bps when adjustment
     * is warranted, or {@code -1} if the bitrate remains unchanged.
     */
    public synchronized int onTcpWriteSample(long writeMs, long nowMs) {
        if (writeMs < 0L) {
            return -1;
        }
        if (writeMs >= SEVERE_STALL_WRITE_MS) {
            cleanSinceMs = -1L;
            if (lastStepDownMs < 0L || (nowMs - lastStepDownMs) >= STEP_DOWN_COOLDOWN_MS) {
                lastStepDownMs = nowMs;
                int next = clampAndAlign50Kbps((int) ((currentBitrateBps * 60L) / 100L));
                if (next != currentBitrateBps) {
                    currentBitrateBps = next;
                    return next;
                }
            }
            return -1;
        }
        if (writeMs >= MODERATE_STALL_WRITE_MS) {
            cleanSinceMs = -1L;
            if (lastStepDownMs < 0L || (nowMs - lastStepDownMs) >= STEP_DOWN_COOLDOWN_MS) {
                lastStepDownMs = nowMs;
                int next = clampAndAlign50Kbps((int) ((currentBitrateBps * 78L) / 100L));
                if (next != currentBitrateBps) {
                    currentBitrateBps = next;
                    return next;
                }
            }
            return -1;
        }
        if (writeMs <= CLEAN_WRITE_MS) {
            if (currentBitrateBps >= targetBitrateBps) {
                cleanSinceMs = nowMs;
                return -1;
            }
            if (cleanSinceMs < 0L) {
                cleanSinceMs = nowMs;
                return -1;
            }
            if ((nowMs - cleanSinceMs) >= RAMP_UP_HOLD_MS) {
                int next = Math.min(targetBitrateBps, currentBitrateBps + RAMP_UP_STEP_BPS);
                cleanSinceMs = nowMs;
                if (next != currentBitrateBps) {
                    currentBitrateBps = next;
                    return next;
                }
            }
            return -1;
        }
        cleanSinceMs = -1L;
        return -1;
    }

    private int clampAndAlign50Kbps(int bps) {
        int rounded = ((bps + 25_000) / 50_000) * 50_000;
        return Math.max(minBitrateBps, Math.min(targetBitrateBps, rounded));
    }
}
