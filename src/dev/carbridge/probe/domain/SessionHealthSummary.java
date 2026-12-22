// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

/**
 * Pure-Java session health accumulator that distills key real-car diagnostic metrics from
 * {@link ProbeSession.Log} events into a compact one-line summary at session completion.
 */
public final class SessionHealthSummary {
    private int borrowCount;
    private int unborrowResumeCount;
    private int unborrowRebuildCount;
    private int altScreenStartedCount;
    private int altScreenExitCount;
    private int altScreenReopenCount;
    private int vfrActiveTicks;
    private int vfrCruiseTicks;
    private int vfrIdleTicks;
    private int staleDropEvents;
    private int tcpErrorEvents;

    public void record(String stage, String detail) {
        if (stage == null || stage.isEmpty()) return;
        switch (stage) {
            case "RTSP_CHANGE_MODES_BORROW_PAUSED":
                borrowCount++;
                break;
            case "RTSP_CHANGE_MODES_UNBORROW_RESUME":
                unborrowResumeCount++;
                break;
            case "RTSP_CHANGE_MODES_UNBORROW_REBUILD":
                unborrowRebuildCount++;
                break;
            case "RTSP_ALT_SCREEN_STARTED":
                altScreenStartedCount++;
                break;
            case "VIDEO_ALT_SCREEN_PUMP_EXIT":
                altScreenExitCount++;
                break;
            case "RTSP_ALT_SCREEN_AUTO_REOPEN_QUEUED":
            case "RTSP_ALT_SCREEN_BACKOFF_REOPEN_QUEUED":
                altScreenReopenCount++;
                break;
            case "VIDEO_STREAM_PUMPING":
                if (detail != null) {
                    if (detail.contains("vfr=ACTIVE/")) {
                        vfrActiveTicks++;
                    } else if (detail.contains("vfr=CRUISE/") || detail.contains("vfr=CRUISE_ECO/")) {
                        vfrCruiseTicks++;
                    } else if (detail.contains("vfr=IDLE/")) {
                        vfrIdleTicks++;
                    }
                }
                break;
            case "VIDEO_STALE_FRAMES_DROPPED":
                staleDropEvents++;
                break;
            case "RTSP_TCP_FAILED":
            case "VIDEO_TCP_EOF":
                tcpErrorEvents++;
                break;
            default:
                break;
        }
    }

    public int getBorrowCount() { return borrowCount; }
    public int getUnborrowResumeCount() { return unborrowResumeCount; }
    public int getUnborrowRebuildCount() { return unborrowRebuildCount; }
    public int getAltScreenStartedCount() { return altScreenStartedCount; }
    public int getAltScreenExitCount() { return altScreenExitCount; }
    public int getAltScreenReopenCount() { return altScreenReopenCount; }
    public int getVfrActiveTicks() { return vfrActiveTicks; }
    public int getVfrCruiseTicks() { return vfrCruiseTicks; }
    public int getVfrIdleTicks() { return vfrIdleTicks; }
    public int getStaleDropEvents() { return staleDropEvents; }
    public int getTcpErrorEvents() { return tcpErrorEvents; }

    public String formatSummary(long durationMs) {
        long durationSec = Math.max(0L, durationMs) / 1000L;
        return "durationSec=" + durationSec
            + " borrow=" + borrowCount
            + " unborrowResume=" + unborrowResumeCount
            + " unborrowRebuild=" + unborrowRebuildCount
            + " altStart=" + altScreenStartedCount
            + " altExit=" + altScreenExitCount
            + " altReopen=" + altScreenReopenCount
            + " vfr(A/C/I)=" + vfrActiveTicks + "/" + vfrCruiseTicks + "/" + vfrIdleTicks
            + " staleDrops=" + staleDropEvents
            + " tcpErr=" + tcpErrorEvents;
    }
}
