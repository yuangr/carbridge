// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

/**
 * Pure Java bounded recovery state machine for virtual-display frame stalls across phone screen lock
 * and unlock transitions. Zero {@code android.*} dependencies.
 */
public final class MapLockRecoveryPolicy {

    public static final long STALE_FRAME_THRESHOLD_MS = 2000L;
    public static final long RECOVERY_COOLDOWN_MS = 5000L;
    public static final long[] STEP_DELAYS_MS = new long[] { 300L, 1200L, 2800L };

    public enum RecoveryAction {
        NONE,
        REPAINT_AND_IDR,
        WAKE_VDISPLAY_AND_IDR,
        RELAUNCH_TOP_APP_AND_IDR
    }

    private long lastFrameMs = 0L;
    private long lastUnlockTriggeredMs = 0L;
    private long unlockAtMs = 0L;
    private int recoveryGeneration = 0;
    private boolean inProgress = false;

    public synchronized void onScreenLocked(long nowMs) {
        inProgress = false;
        recoveryGeneration++;
    }

    public synchronized void onFrameArrived(long nowMs) {
        if (nowMs > lastFrameMs) {
            lastFrameMs = nowMs;
        }
        if (inProgress) {
            inProgress = false;
            recoveryGeneration++;
        }
    }

    /**
     * Evaluates whether unlocking requires recovery. Returns a positive generation ID when
     * bounded recovery steps should run, or {@code 0} when no recovery is needed.
     */
    public synchronized int onUserUnlocked(long nowMs, boolean vdActive) {
        if (!vdActive) {
            return 0;
        }
        if (lastUnlockTriggeredMs > 0L && (nowMs - lastUnlockTriggeredMs) < RECOVERY_COOLDOWN_MS) {
            return 0;
        }
        if (lastFrameMs > 0L && (nowMs - lastFrameMs) < STALE_FRAME_THRESHOLD_MS) {
            return 0;
        }
        lastUnlockTriggeredMs = nowMs;
        unlockAtMs = nowMs;
        inProgress = true;
        recoveryGeneration++;
        return recoveryGeneration;
    }

    /** Returns the bounded action for {@code stepIndex} (0..2), or {@link RecoveryAction#NONE}. */
    public synchronized RecoveryAction actionForStep(int gen, int stepIndex, long nowMs) {
        if (gen <= 0 || gen != recoveryGeneration || !inProgress) {
            return RecoveryAction.NONE;
        }
        if (lastFrameMs >= unlockAtMs) {
            inProgress = false;
            return RecoveryAction.NONE;
        }
        if (stepIndex == 0) {
            return RecoveryAction.REPAINT_AND_IDR;
        }
        if (stepIndex == 1) {
            return RecoveryAction.WAKE_VDISPLAY_AND_IDR;
        }
        if (stepIndex == 2) {
            inProgress = false;
            return RecoveryAction.RELAUNCH_TOP_APP_AND_IDR;
        }
        inProgress = false;
        return RecoveryAction.NONE;
    }

    public synchronized void cancelPendingRecovery() {
        inProgress = false;
        recoveryGeneration++;
    }

    public synchronized void reset() {
        lastFrameMs = 0L;
        lastUnlockTriggeredMs = 0L;
        unlockAtMs = 0L;
        recoveryGeneration++;
        inProgress = false;
    }
}
