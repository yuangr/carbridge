// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

/**
 * Tracks whether the phone's physical screen has been blanked while keeping an active independent
 * CarPlay {@code VirtualDisplay} alive, with power-button transition debouncing.
 */
public final class HeadlessScreenState {

    public static final long DEFAULT_DEBOUNCE_MS = 900L;
    /** Matches {@code PowerManager.GO_TO_SLEEP_REASON_UNKNOWN / APPLICATION}. */
    public static final int SLEEP_REASON_UNKNOWN = 0;
    /** Matches {@code PowerManager.GO_TO_SLEEP_REASON_TIMEOUT}. */
    public static final int SLEEP_REASON_TIMEOUT = 2;
    /** Matches {@code PowerManager.GO_TO_SLEEP_REASON_POWER_BUTTON}. */
    public static final int SLEEP_REASON_POWER_BUTTON = 4;

    public enum Action {
        NONE,
        ENTER_HEADLESS_OFF,
        RESTORE_PHYSICAL_ON,
        /**
         * System screen-off timeout fired while already in headless-off mode: keep physical panel
         * blanked and re-assert keep-awake instead of turning the physical screen back ON.
         */
        REASSERT_HEADLESS_OFF
    }

    private final long debounceMs;
    private boolean physicalScreenOff;
    private boolean hasLastTransition;
    private long lastTransitionMs;

    public HeadlessScreenState() {
        this(DEFAULT_DEBOUNCE_MS);
    }

    public HeadlessScreenState(long debounceMs) {
        this.debounceMs = Math.max(0L, debounceMs);
    }

    /** Handles a system {@code ACTION_SCREEN_OFF} broadcast while casting (unknown sleep reason). */
    public synchronized Action onSystemScreenOff(boolean virtualDisplayActive, long nowMs) {
        return onSystemScreenOff(virtualDisplayActive, nowMs, SLEEP_REASON_UNKNOWN);
    }

    /**
     * Handles a system {@code ACTION_SCREEN_OFF} broadcast with an optional OS sleep reason
     * ({@link #SLEEP_REASON_TIMEOUT} vs {@link #SLEEP_REASON_POWER_BUTTON}).
     *
     * <p>When already in headless-off mode, a lockscreen/inactivity timeout must never be mistaken
     * for a second physical power-button press (which would create a periodic screen-flash loop).
     */
    public synchronized Action onSystemScreenOff(boolean virtualDisplayActive, long nowMs, int sleepReason) {
        if (!virtualDisplayActive) {
            return Action.NONE;
        }
        if (hasLastTransition && (nowMs - lastTransitionMs) < debounceMs) {
            return Action.NONE;
        }
        lastTransitionMs = nowMs;
        hasLastTransition = true;
        if (!physicalScreenOff) {
            physicalScreenOff = true;
            return Action.ENTER_HEADLESS_OFF;
        }
        if (sleepReason == SLEEP_REASON_TIMEOUT) {
            return Action.REASSERT_HEADLESS_OFF;
        }
        physicalScreenOff = false;
        return Action.RESTORE_PHYSICAL_ON;
    }

    /**
     * Records a native physical display wake-up (used when the virtual display runs in an
     * independent PowerGroup and Display 0 slept/woke natively without HWC blanking).
     */
    public synchronized void onNativePhysicalScreenWake(long nowMs) {
        physicalScreenOff = false;
        hasLastTransition = true;
        lastTransitionMs = nowMs;
    }

    /**
     * Parses {@code dumpsys power} lines containing {@code mLastSleepReason=...} into
     * {@link #SLEEP_REASON_TIMEOUT}, {@link #SLEEP_REASON_POWER_BUTTON}, or {@link #SLEEP_REASON_UNKNOWN}.
     */
    public static int parseLastSleepReason(String dumpsysPowerSnippet) {
        if (dumpsysPowerSnippet == null || dumpsysPowerSnippet.isEmpty()) {
            return SLEEP_REASON_UNKNOWN;
        }
        String[] lines = dumpsysPowerSnippet.split("\\r?\\n");
        for (String raw : lines) {
            int idx = raw.indexOf("mLastSleepReason=");
            if (idx < 0) continue;
            String val = raw.substring(idx + "mLastSleepReason=".length()).trim();
            int sp = val.indexOf(' ');
            if (sp > 0) val = val.substring(0, sp).trim();
            String lower = val.toLowerCase(java.util.Locale.ROOT);
            if ("timeout".equals(lower) || "2".equals(lower)) {
                return SLEEP_REASON_TIMEOUT;
            }
            if ("power_button".equals(lower) || "4".equals(lower)) {
                return SLEEP_REASON_POWER_BUTTON;
            }
        }
        return SLEEP_REASON_UNKNOWN;
    }

    /** Handles an explicit in-app or notification button toggle of the physical panel. */
    public synchronized Action onManualToggle(boolean virtualDisplayActive, long nowMs) {
        if (!virtualDisplayActive) {
            return Action.NONE;
        }
        lastTransitionMs = nowMs;
        hasLastTransition = true;
        if (!physicalScreenOff) {
            physicalScreenOff = true;
            return Action.ENTER_HEADLESS_OFF;
        }
        physicalScreenOff = false;
        return Action.RESTORE_PHYSICAL_ON;
    }

    /** Resets state on session stop/destroy; returns {@code true} if panel restoration is needed. */
    public synchronized boolean onSessionStopped() {
        boolean wasOff = physicalScreenOff;
        physicalScreenOff = false;
        hasLastTransition = false;
        lastTransitionMs = 0L;
        return wasOff;
    }

    public synchronized boolean isPhysicalScreenOff() {
        return physicalScreenOff;
    }
}
