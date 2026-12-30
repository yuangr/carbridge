// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

public final class PostCallRestore {
    private boolean pending;
    private boolean waitReported;
    private long startedMs;
    private long normalSinceMs;
    private long nextAttemptMs;
    private int attempts;

    public void start(long nowMs, int mode) {
        startedMs = nowMs;
        normalSinceMs = mode == DaemonRecoveryPolicy.AUDIO_MODE_NORMAL ? nowMs : 0L;
        nextAttemptMs = nowMs;
        attempts = 0;
        waitReported = false;
        pending = true;
    }

    public void cancel() { pending = false; }
    public boolean isPending() { return pending; }
    public long elapsed(long nowMs) { return Math.max(0L, nowMs - startedMs); }

    public boolean ready(long nowMs, int mode, boolean blocked) {
        if (!pending) return false;
        if (blocked || mode != DaemonRecoveryPolicy.AUDIO_MODE_NORMAL) {
            normalSinceMs = 0L;
            return false;
        }
        if (normalSinceMs == 0L) normalSinceMs = nowMs;
        return nowMs >= nextAttemptMs && !DaemonRecoveryPolicy.shouldDeferPostTelephonyAudioRestore(
            mode, normalSinceMs, startedMs, nowMs);
    }

    public boolean shouldReportWait(long nowMs) {
        if (!pending || waitReported || elapsed(nowMs) < 2500L) return false;
        waitReported = true;
        return true;
    }

    public void completeAttempt(long nowMs, boolean incomplete) {
        attempts++;
        pending = incomplete && attempts < 3;
        nextAttemptMs = nowMs + attempts * 500L;
    }
}
