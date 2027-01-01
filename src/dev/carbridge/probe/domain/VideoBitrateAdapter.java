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

    public static final int HIGH_FPS_TARGET_BITRATE_BPS = 8_500_000;
    public static final int LOW_FPS_TARGET_BITRATE_BPS = 6_000_000;
    public static final int MIN_BITRATE_BPS = 1_800_000;
    public static final int HIGH_FPS_HEVC_TARGET_BITRATE_BPS = 6_000_000;
    public static final int LOW_FPS_HEVC_TARGET_BITRATE_BPS = 5_000_000;
    public static final int MIN_HEVC_BITRATE_BPS = 1_200_000;
    public static final int CLUSTER_TARGET_BITRATE_BPS = 2_000_000;
    public static final int CLUSTER_HEVC_TARGET_BITRATE_BPS = 1_500_000;
    public static final int CLUSTER_MIN_BITRATE_BPS = 1_000_000;
    public static final int CLUSTER_FPS = 24;
    public static final int DUAL_SCREEN_MAIN_CAP_AVC_BPS = 4_500_000;
    public static final int DUAL_SCREEN_MAIN_CAP_HEVC_BPS = 3_800_000;
    public static final int DUAL_SCREEN_VIDEO_MAIN_CAP_AVC_BPS = 3_800_000;
    public static final int DUAL_SCREEN_VIDEO_MAIN_CAP_HEVC_BPS = 3_200_000;
    public static final int VIDEO_PLAYBACK_MAIN_CAP_AVC_BPS = 5_000_000;
    public static final int VIDEO_PLAYBACK_MAIN_CAP_HEVC_BPS = 3_800_000;
    public static final long SEVERE_CONGESTION_CEILING_WRITE_MS = 500L;
    public static final long CONGESTION_CEILING_HOLD_MS = 90_000L;
    public static final long CONGESTION_CEILING_STEP_COOLDOWN_MS = 15_000L;
    public static final int CONGESTION_CEILING_STEP_PCT = 75;
    public static final int CLUSTER_VIDEO_BG_BITRATE_AVC_BPS = 1_200_000;
    public static final int CLUSTER_VIDEO_BG_BITRATE_HEVC_BPS = 900_000;
    public static final long POST_SEVERE_RAMP_UP_HOLD_MS = 10_000L;
    public static final int POST_SEVERE_RAMP_UP_STEP_BPS = 350_000;
    public static final long SEVERE_COOLDOWN_WINDOW_MS = 30_000L;
    public static final long MODERATE_STALL_WRITE_MS = 60L;
    public static final long SEVERE_STALL_WRITE_MS = 250L;
    public static final long CLEAN_WRITE_MS = 25L;
    public static final long SOFT_IDR_TOLERANCE_WRITE_MS = 45L;
    public static final long STEP_DOWN_COOLDOWN_MS = 1_200L;
    public static final long RAMP_UP_HOLD_MS = 4_000L;
    public static final int RAMP_UP_STEP_BPS = 700_000;

    private int targetBitrateBps;
    private final int minBitrateBps;
    private final boolean adaptiveSevereBackoff;
    private int currentBitrateBps;
    private int congestionCeilingBps;
    private long congestionCeilingUntilMs = -1L;
    private long lastCeilingStepDownMs = -1L;
    private long lastStepDownMs = -1L;
    private long lastSevereStallMs = -1L;
    private long cleanSinceMs = -1L;
    private int consecutiveSoftMisses = 0;

    public static int resolveEffectiveMainTargetBps(int nominalBps, boolean altScreenActive, boolean isHevc) {
        return resolveEffectiveMainTargetBps(nominalBps, altScreenActive, false, isHevc);
    }

    public static int resolveEffectiveMainTargetBps(
            int nominalBps, boolean altScreenActive, boolean mainVideoActive, boolean isHevc) {
        if (nominalBps <= 0) return 0;
        if (altScreenActive && mainVideoActive) {
            int cap = isHevc ? DUAL_SCREEN_VIDEO_MAIN_CAP_HEVC_BPS : DUAL_SCREEN_VIDEO_MAIN_CAP_AVC_BPS;
            return Math.min(nominalBps, cap);
        }
        if (mainVideoActive) {
            int cap = isHevc ? VIDEO_PLAYBACK_MAIN_CAP_HEVC_BPS : VIDEO_PLAYBACK_MAIN_CAP_AVC_BPS;
            return Math.min(nominalBps, cap);
        }
        if (altScreenActive) {
            int cap = isHevc ? DUAL_SCREEN_MAIN_CAP_HEVC_BPS : DUAL_SCREEN_MAIN_CAP_AVC_BPS;
            return Math.min(nominalBps, cap);
        }
        return nominalBps;
    }

    public static int resolveEffectiveClusterTargetBps(int nominalClusterBps, boolean mainVideoActive, boolean isHevc) {
        if (nominalClusterBps <= 0) return 0;
        if (!mainVideoActive) return nominalClusterBps;
        int videoBgBps = isHevc ? CLUSTER_VIDEO_BG_BITRATE_HEVC_BPS : CLUSTER_VIDEO_BG_BITRATE_AVC_BPS;
        return Math.min(nominalClusterBps, videoBgBps);
    }

    public VideoBitrateAdapter(int initialBitrateBps) {
        this(initialBitrateBps, MIN_BITRATE_BPS, false);
    }

    public VideoBitrateAdapter(int initialBitrateBps, int minBitrateBps) {
        this(initialBitrateBps, minBitrateBps, false);
    }

    public VideoBitrateAdapter(int initialBitrateBps, int minBitrateBps, boolean adaptiveSevereBackoff) {
        this.minBitrateBps = Math.max(500_000, minBitrateBps);
        this.targetBitrateBps = Math.max(this.minBitrateBps, initialBitrateBps);
        this.adaptiveSevereBackoff = adaptiveSevereBackoff;
        this.currentBitrateBps = this.targetBitrateBps;
        this.congestionCeilingBps = this.targetBitrateBps;
    }

    /** Returns the active bitrate ramp-up ceiling honoring any unexpired severe-congestion clamp. */
    public synchronized int getEffectiveCeilingBps(long nowMs) {
        if (!adaptiveSevereBackoff || congestionCeilingUntilMs < 0L || nowMs >= congestionCeilingUntilMs) {
            return targetBitrateBps;
        }
        return Math.max(minBitrateBps, Math.min(targetBitrateBps, congestionCeilingBps));
    }

    public synchronized int setTargetBitrateBps(int newTargetBps) {
        int clampedTarget = Math.max(minBitrateBps, newTargetBps);
        if (clampedTarget == targetBitrateBps) {
            return -1;
        }
        targetBitrateBps = clampedTarget;
        if (congestionCeilingUntilMs < 0L) {
            congestionCeilingBps = targetBitrateBps;
        } else {
            congestionCeilingBps = Math.max(minBitrateBps, Math.min(targetBitrateBps, congestionCeilingBps));
        }
        if (currentBitrateBps > targetBitrateBps) {
            currentBitrateBps = targetBitrateBps;
            cleanSinceMs = -1L;
            consecutiveSoftMisses = 0;
            return currentBitrateBps;
        }
        return -1;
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
            consecutiveSoftMisses = 0;
            lastSevereStallMs = nowMs;
            if (adaptiveSevereBackoff && writeMs >= SEVERE_CONGESTION_CEILING_WRITE_MS) {
                congestionCeilingUntilMs = nowMs + CONGESTION_CEILING_HOLD_MS;
                if (lastCeilingStepDownMs < 0L || (nowMs - lastCeilingStepDownMs) >= CONGESTION_CEILING_STEP_COOLDOWN_MS) {
                    int baseCeiling = (lastCeilingStepDownMs >= 0L && congestionCeilingBps < targetBitrateBps)
                        ? congestionCeilingBps
                        : targetBitrateBps;
                    congestionCeilingBps = clampAndAlign50Kbps(
                        (int) ((baseCeiling * (long) CONGESTION_CEILING_STEP_PCT) / 100L));
                    lastCeilingStepDownMs = nowMs;
                }
            }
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
            consecutiveSoftMisses = 0;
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
            consecutiveSoftMisses = 0;
            int effectiveCeiling = getEffectiveCeilingBps(nowMs);
            if (currentBitrateBps >= effectiveCeiling) {
                cleanSinceMs = nowMs;
                return -1;
            }
            if (cleanSinceMs < 0L) {
                cleanSinceMs = nowMs;
                return -1;
            }
            boolean inSevereCooldown = adaptiveSevereBackoff
                && lastSevereStallMs >= 0L
                && nowMs >= lastSevereStallMs
                && (nowMs - lastSevereStallMs) < SEVERE_COOLDOWN_WINDOW_MS;
            long holdMs = inSevereCooldown ? POST_SEVERE_RAMP_UP_HOLD_MS : RAMP_UP_HOLD_MS;
            int stepBps = inSevereCooldown ? POST_SEVERE_RAMP_UP_STEP_BPS : RAMP_UP_STEP_BPS;
            if ((nowMs - cleanSinceMs) >= holdMs) {
                int next = Math.min(effectiveCeiling, currentBitrateBps + stepBps);
                cleanSinceMs = nowMs;
                if (next != currentBitrateBps) {
                    currentBitrateBps = next;
                    return next;
                }
            }
            return -1;
        }
        if (cleanSinceMs >= 0L && writeMs <= SOFT_IDR_TOLERANCE_WRITE_MS && consecutiveSoftMisses == 0) {
            consecutiveSoftMisses = 1;
            return -1;
        }
        cleanSinceMs = -1L;
        consecutiveSoftMisses = 0;
        return -1;
    }

    private int clampAndAlign50Kbps(int bps) {
        int rounded = ((bps + 25_000) / 50_000) * 50_000;
        return Math.max(minBitrateBps, Math.min(targetBitrateBps, rounded));
    }
}
