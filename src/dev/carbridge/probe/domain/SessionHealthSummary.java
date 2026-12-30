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
    private int altScreenReopenRequests;
    private long mainDrops;
    private long clusterDrops;
    private int vfrActiveTicks;
    private int vfrCruiseTicks;
    private int vfrIdleTicks;
    private int staleDropEvents;
    private int tcpErrorEvents;
    private int clusterGlErrors;
    private int audioRestoreFailures;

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
                if (detail != null && detail.contains("reopen=true")) altScreenReopenCount++;
                break;
            case "VIDEO_ALT_SCREEN_PUMP_EXIT":
                altScreenExitCount++;
                break;
            case "RTSP_ALT_SCREEN_SETUP_SENT":
                if (detail != null && detail.contains("reopen=true")) altScreenReopenRequests++;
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
                long skipped = detail == null ? 0L : parseLongMetric(detail, "skipped=");
                if (detail != null && detail.contains("stream=cluster")) clusterDrops += skipped;
                else mainDrops += skipped;
                break;
            case "CLUSTER_GL_FAILURE":
                clusterGlErrors++;
                break;
            case "RTSP_AUDIO_RESTORE_RESULT":
                if (detail != null && detail.contains("pending=true") && detail.contains("retry=false")) {
                    audioRestoreFailures++;
                }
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
            + " altReopenRequests=" + altScreenReopenRequests
            + " altReopenIncomplete=" + Math.max(0, altScreenReopenRequests - altScreenReopenCount)
            + " vfr(A/C/I)=" + vfrActiveTicks + "/" + vfrCruiseTicks + "/" + vfrIdleTicks
            + " staleDrops=" + (mainDrops + clusterDrops)
            + " mainDrops=" + mainDrops + " clusterDrops=" + clusterDrops + " dropEvents=" + staleDropEvents
            + " glErr=" + clusterGlErrors + " audioRestoreErr=" + audioRestoreFailures
            + " tcpErr=" + tcpErrorEvents;
    }

    /** Compact display model for showing the last session health summary on the Home screen. */
    public static final class CardDisplay {
        public final long durationSec;
        public final String headline;
        public final String subtitle;
        public final String detailLine;
        public final boolean healthy;

        public CardDisplay(long durationSec, String headline, String subtitle, String detailLine, boolean healthy) {
            this.durationSec = durationSec;
            this.headline = headline;
            this.subtitle = subtitle;
            this.detailLine = detailLine;
            this.healthy = healthy;
        }
    }

    /** Parses a persisted {@code SESSION_HEALTH_SUMMARY} line into a Home-screen card display model. */
    public static CardDisplay parseForHomeCard(String summaryLine) {
        if (summaryLine == null || summaryLine.trim().isEmpty()) {
            return null;
        }
        long durationSec = parseLongMetric(summaryLine, "durationSec=");
        long borrow = parseLongMetric(summaryLine, "borrow=");
        long unborrowResume = parseLongMetric(summaryLine, "unborrowResume=");
        long unborrowRebuild = parseLongMetric(summaryLine, "unborrowRebuild=");
        long altStart = parseLongMetric(summaryLine, "altStart=");
        long altReopen = parseLongMetric(summaryLine, "altReopen=");
        long staleDrops = parseLongMetric(summaryLine, "staleDrops=");
        long tcpErr = parseLongMetric(summaryLine, "tcpErr=");
        String vfr = parseTokenMetric(summaryLine, "vfr(A/C/I)=");
        if (vfr.isEmpty()) vfr = "0/0/0";

        String durLabel = formatDurationChinese(durationSec);
        long glErrors = parseLongMetric(summaryLine, "glErr=");
        long restoreErrors = parseLongMetric(summaryLine, "audioRestoreErr=");
        long incomplete = parseLongMetric(summaryLine, "altReopenIncomplete=");
        boolean degraded = glErrors + restoreErrors + incomplete > 0L;
        boolean healthy = !degraded && tcpErr == 0L && unborrowRebuild == 0L && altReopen == 0L;
        String stateWord = degraded ? "需检查" : healthy ? "稳定" : "有重连";
        String headline = "最近驾驶 · " + durLabel + " · " + stateWord;
        String subtitle = "借屏恢复 " + unborrowResume + " 次 · 仪表盘重连 " + altReopen + " 次";
        String detail = "时长 " + durLabel
            + " · VFR(高/巡航/待机) " + vfr
            + " · 借屏/恢复/重建 " + borrow + "/" + unborrowResume + "/" + unborrowRebuild
            + " · 仪表盘启动/重连 " + altStart + "/" + altReopen
            + (degraded ? " · 未完成重连/画面异常/音频恢复失败 " + incomplete + "/" + glErrors + "/" + restoreErrors : "")
            + " · 丢帧 " + staleDrops
            + " · TCP异常 " + tcpErr;
        return new CardDisplay(durationSec, headline, subtitle, detail, healthy);
    }

    private static String formatDurationChinese(long totalSec) {
        long s = Math.max(0L, totalSec);
        long h = s / 3600L;
        long m = (s % 3600L) / 60L;
        long rem = s % 60L;
        if (h > 0L) {
            return h + "小时" + m + "分";
        }
        if (m > 0L) {
            return m + "分" + rem + "秒";
        }
        return rem + "秒";
    }

    private static long parseLongMetric(String text, String key) {
        String raw = parseTokenMetric(text, key);
        if (raw.isEmpty()) return 0L;
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    private static String parseTokenMetric(String text, String key) {
        int idx = text.indexOf(key);
        if (idx < 0) return "";
        int start = idx + key.length();
        int end = start;
        while (end < text.length() && text.charAt(end) != ' ' && text.charAt(end) != '\n' && text.charAt(end) != '\r') {
            end++;
        }
        return text.substring(start, end).trim();
    }
}
