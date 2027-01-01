// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Pure-Java coordinator for instrument-cluster ({@code type=111}) altScreen classification,
 * {@code suggestUI} URL selection, peer-close recovery gating, UI context restoration, and
 * {@code TEARDOWN}-before-close lifecycle management.
 */
public final class ClusterStreamCoordinator {

    /** Maximum continuous {@code stopUI} keepalive before gracefully tearing down {@code type=111}. */
    public static final long CLUSTER_STOP_UI_MAX_KEEPALIVE_MS = 180_000L;

    /**
     * Post-{@code SETUP 200 OK} settle hold before writing the first live {@code VideoConfig + IDR}
     * when reopening a BMW iDrive 8.5 instrument-cluster stream after {@code stopUI} or peer close.
     */
    public static final long BMW_ID85_MAP_RETURN_HOLD_MS = 500L;

    /**
     * Returns true when a cluster {@code type=111} reopen should wait for BMW iDrive 8.5 decoder
     * readiness after {@code SETUP 200 OK} before emitting {@code VideoConfig + IDR}.
     */
    public static boolean shouldApplyBmwReturnHold(
            boolean isReopen,
            boolean returningAfterStopOrTake,
            String altDisplayUuid,
            boolean altDisplayIsBmwCluster) {
        return isReopen
            && returningAfterStopOrTake
            && isBmwInstrumentCluster(altDisplayUuid, altDisplayIsBmwCluster);
    }

    /**
     * Returns the remaining post-{@code SETUP 200 OK} return hold in milliseconds, clamped to
     * {@code [0, BMW_ID85_MAP_RETURN_HOLD_MS]}.
     */
    public static long computeBmwReturnHoldRemainingMs(long setupAckMs, long nowMs) {
        if (setupAckMs <= 0L) {
            return 0L;
        }
        if (nowMs < setupAckMs) {
            return BMW_ID85_MAP_RETURN_HOLD_MS;
        }
        long elapsed = nowMs - setupAckMs;
        return Math.max(0L, Math.min(BMW_ID85_MAP_RETURN_HOLD_MS, BMW_ID85_MAP_RETURN_HOLD_MS - elapsed));
    }

    /**
     * Returns true when an active cluster stream has remained paused by {@code stopUI} long enough
     * that gracefully tearing it down prevents stale head-unit decoder desync on later {@code showUI}.
     */
    public static boolean shouldTeardownClusterAfterLongStopUi(
            boolean altActive, boolean altPaused, long pausedSinceMs, long nowMs) {
        return altActive && altPaused && pausedSinceMs > 0L
            && nowMs >= pausedSinceMs
            && (nowMs - pausedSinceMs) >= CLUSTER_STOP_UI_MAX_KEEPALIVE_MS;
    }

    /**
     * BMW-aware overload: sending CarBridge's {@code TEARDOWN type=111} poisons BMW IC for the
     * rest of the session, so BMW instrument clusters stay in {@code keepAlive} indefinitely.
     */
    public static boolean shouldTeardownClusterAfterLongStopUi(
            boolean altActive,
            boolean altPaused,
            long pausedSinceMs,
            long nowMs,
            String altDisplayUuid,
            boolean altDisplayIsBmwCluster) {
        if (isBmwInstrumentCluster(altDisplayUuid, altDisplayIsBmwCluster)) {
            return false;
        }
        return shouldTeardownClusterAfterLongStopUi(altActive, altPaused, pausedSinceMs, nowMs);
    }

    private ClusterStreamCoordinator() {}

    /**
     * Returns true when {@code altDisplayUuid} represents a BMW instrument-cluster map surface
     * (either the known MGU IC UUID or an IDC23 cluster surface confirmed by
     * {@link InfoDescriptorParser#parseDisplayInfo(byte[], ProbeSession.Log)}), strictly excluding
     * the BMW Stage display.
     */
    public static boolean isBmwInstrumentCluster(String altDisplayUuid, boolean altDisplayIsBmwCluster) {
        if (altDisplayUuid == null || altDisplayUuid.trim().isEmpty()) {
            return false;
        }
        String trimmed = altDisplayUuid.trim();
        if (InfoDescriptorParser.BMW_STAGE_UUID.equalsIgnoreCase(trimmed)) {
            return false;
        }
        return InfoDescriptorParser.BMW_IC_UUID.equalsIgnoreCase(trimmed) || altDisplayIsBmwCluster;
    }

    /** Returns the ordered {@code suggestUI} URL list for the target cluster display. */
    public static List<String> suggestUiUrlsForCluster(
            String altDisplayUuid, boolean altDisplayIsBmwCluster) {
        if (isBmwInstrumentCluster(altDisplayUuid, altDisplayIsBmwCluster)) {
            return Arrays.asList("maps:/car/instrumentcluster", "maps:/car/instrumentcluster/map");
        }
        return Collections.singletonList("maps:/car/instrumentcluster/map");
    }

    /**
     * Returns true only when an alt-screen cluster reopen can safely skip {@code suggestUI}:
     * both {@code suggestUI} and {@code showUI} were already completed for the current BMW IC
     * cluster lifecycle.
     */
    public static boolean shouldSkipSuggestUiOnReopen(
            boolean isReopen,
            boolean suggestUiSent,
            boolean showUiReceived,
            String altDisplayUuid,
            boolean altDisplayIsBmwCluster) {
        return isReopen
            && suggestUiSent
            && showUiReceived
            && isBmwInstrumentCluster(altDisplayUuid, altDisplayIsBmwCluster);
    }

    /**
     * Returns true when a peer-closed BMW cluster stream should re-suggest {@code maps:} and
     * wait for an explicit {@code showUI} instead of opening an unsolicited {@code type=111} stream.
     */
    public static boolean shouldWaitForShowUiAfterPeerClose(
            String altDisplayUuid, boolean showUiReceived, boolean altDisplayIsBmwCluster) {
        return shouldWaitForShowUiAfterPeerClose(altDisplayUuid, showUiReceived, altDisplayIsBmwCluster, false);
    }

    /**
     * Overload preserving cluster visibility when the head unit silently closed TCP {@code 6031}
     * (e.g. during main-screen {@code take(1)}) without sending {@code stopUI}.
     */
    public static boolean shouldWaitForShowUiAfterPeerClose(
            String altDisplayUuid,
            boolean showUiReceived,
            boolean altDisplayIsBmwCluster,
            boolean visibleBeforePeerClose) {
        return !showUiReceived
            && !visibleBeforePeerClose
            && isBmwInstrumentCluster(altDisplayUuid, altDisplayIsBmwCluster);
    }

    /**
     * Returns true when a pre-SETUP {@code showUI} cluster reopen should fire a second live IDR
     * pulse (~300ms after SETUP) to lock head-unit decoding cleanly.
     */
    public static boolean shouldScheduleSecondPostShowUiIdr(
            boolean hadShowUiAtInitial, int remainingPulses) {
        return hadShowUiAtInitial && remainingPulses > 0;
    }

    /**
     * Returns true when a peer-closed cluster stream is allowed to auto-reopen: only when the
     * primary screen is currently showing a map app, turn-by-turn navigation is active, or the
     * head unit has explicitly sent {@code showUI} for the cluster.
     */
    public static boolean shouldAutoReopenPeerClosedAltScreen(
            boolean primaryIsMapApp,
            boolean turnByTurnActive,
            boolean showUiReceived) {
        return shouldAutoReopenPeerClosedAltScreen(primaryIsMapApp, turnByTurnActive, showUiReceived, false);
    }

    /**
     * Overload that also authorizes reopen when the cluster was visibly open before peer-close
     * (no {@code stopUI} was sent).
     */
    public static boolean shouldAutoReopenPeerClosedAltScreen(
            boolean primaryIsMapApp,
            boolean turnByTurnActive,
            boolean showUiReceived,
            boolean visibleBeforePeerClose) {
        return primaryIsMapApp || turnByTurnActive || showUiReceived || visibleBeforePeerClose;
    }

    /**
     * Returns true when a cluster {@code forceKeyFrame} request should emit {@code VideoConfig (opcode=1)}
     * before the IDR frame.
     */
    public static boolean shouldSendAltScreenConfigOnKeyFrame(
            boolean configAlreadySent,
            boolean avccChanged,
            boolean idrSentAfterShowUi,
            boolean showUiNow) {
        if (!configAlreadySent || avccChanged) {
            return true;
        }
        return !idrSentAfterShowUi && showUiNow;
    }

    /**
     * Returns true when cluster altScreen ({@code type=111}) setup or reopen may run.
     */
    public static boolean shouldAttemptAltScreenSetup(
            boolean videoPortConfirmed, boolean showUiReceived, boolean reopenRequested) {
        return videoPortConfirmed || showUiReceived || reopenRequested;
    }

    /**
     * Returns true when an inbound cluster {@code forceKeyFrame} request should trigger an immediate
     * SPS/PPS + IDR refresh, bypassing the 150ms burst throttle for the first post-{@code showUI} IDR.
     */
    public static boolean shouldAllowAltScreenKeyFrame(
            boolean idrSentAfterShowUi, boolean showUiReceived, long elapsedSinceLastIdrMs) {
        if (!idrSentAfterShowUi && showUiReceived) {
            return true;
        }
        return elapsedSinceLastIdrMs >= 150L;
    }

    /**
     * Returns true when a peer-closed cluster stream must send a stream-scoped
     * {@code TEARDOWN type=111} before re-suggesting or issuing a fresh {@code SETUP type=111}.
     * BMW instrument clusters are excluded because CarBridge's {@code TEARDOWN type=111}
     * permanently poisons subsequent {@code SETUP type=111} streams on BMW MGU22.
     */
    public static boolean shouldSendPreSetupTeardownAfterPeerClose(
            boolean peerCloseTeardownPending, String altDisplayUuid, boolean controlClosed) {
        return shouldSendPreSetupTeardownAfterPeerClose(
            peerCloseTeardownPending, altDisplayUuid, false, controlClosed);
    }

    /**
     * Overload excluding confirmed BMW instrument clusters (including IDC23 clusters) from
     * pre-setup peer-close {@code TEARDOWN type=111}.
     */
    public static boolean shouldSendPreSetupTeardownAfterPeerClose(
            boolean peerCloseTeardownPending,
            String altDisplayUuid,
            boolean altDisplayIsBmwCluster,
            boolean controlClosed) {
        return peerCloseTeardownPending
            && !controlClosed
            && altDisplayUuid != null
            && !altDisplayUuid.trim().isEmpty()
            && !isBmwInstrumentCluster(altDisplayUuid, altDisplayIsBmwCluster);
    }

    public static int sendPeerCloseTeardownIfPending(
            InputStream in,
            OutputStream out,
            RtspRunState st,
            String targetHost,
            String sessionUuid,
            ProbeSession.Log log,
            int cseq,
            String reason) {
        if (st == null || st.controlClosed.get()) {
            return cseq;
        }
        if (isBmwInstrumentCluster(st.altDisplayUuid, st.altDisplayIsBmwCluster)) {
            st.altScreenPeerCloseTeardownPending.set(false);
            return cseq;
        }
        if (!shouldSendPreSetupTeardownAfterPeerClose(
                st.altScreenPeerCloseTeardownPending.get(),
                st.altDisplayUuid,
                st.altDisplayIsBmwCluster,
                st.controlClosed.get())) {
            return cseq;
        }
        if (!st.altScreenPeerCloseTeardownPending.compareAndSet(true, false)) {
            return cseq;
        }
        try {
            int tdCSeq = cseq++;
            st.lastCSeq = tdCSeq;
            byte[] tdBody = RtspMessage.buildAltScreenTeardownBinaryPlist(st.altDisplayUuid, 0L);
            byte[] tdReq = RtspMessage.teardownStream(tdCSeq, targetHost, sessionUuid, tdBody, st.userAgent);
            out.write(tdReq);
            out.flush();
            log.event("RTSP_ALT_SCREEN_TEARDOWN_SENT",
                "cseq=" + tdCSeq + " type=111 uuid=" + st.altDisplayUuid + " reason=" + reason);
            RtspMessage.Response tdRsp = RtspMessage.readResponse(in);
            log.event("RTSP_ALT_SCREEN_TEARDOWN_RESPONSE",
                "status=" + (tdRsp != null ? tdRsp.statusCode + " " + tdRsp.statusMessage : "null")
                    + " cseq=" + (tdRsp != null ? tdRsp.getCSeq() : -1)
                    + " reason=" + reason);
        } catch (Exception ex) {
            if (RtspMessage.isConnectionClosed(ex)) {
                st.controlClosed.set(true);
                log.event("RTSP_CONTROL_CHANNEL_CLOSED", "车机已关闭 RTSP 控制连接（副屏断连前置 TEARDOWN 读取返回流结束）");
            } else {
                log.event("RTSP_ALT_SCREEN_TEARDOWN_WARN",
                    "reason=" + reason + " exception=" + ex.getClass().getSimpleName());
            }
        }
        return cseq;
    }

    static int sendRestoreMapsUiContextIfNeeded(
            InputStream in,
            OutputStream out,
            RtspRunState st,
            String sessionUuid,
            ProbeSession.Log log,
            int cseq,
            String reason) {
        long curMainConnId = st != null ? st.videoStreamConnectionId : -1L;
        if (st == null || st.controlClosed.get()
                || !StreamSetupProbe.shouldRestoreMapsUiContext(
                    st.uiContextFeatureNegotiated, st.lastSentUiContextUrl,
                    st.lastSentUiContextMainConnId, curMainConnId)) {
            return cseq;
        }
        try {
            int uiCSeq = cseq++;
            st.lastCSeq = uiCSeq;
            byte[] uiPlist = AirplayPlistBuilders.buildChangeUIContextPlist("maps:");
            byte[] uiCmd = RtspMessage.postCommand(uiCSeq, sessionUuid, uiPlist, st.userAgent);
            out.write(uiCmd);
            out.flush();
            log.event("RTSP_CHANGE_UI_CONTEXT_SENT", "cseq=" + uiCSeq
                + " (恢复 maps 上下文 reason=" + reason + " mainConnId=" + curMainConnId + "，URL，长度=5) len=" + uiCmd.length);
            RtspMessage.Response uiRsp = RtspMessage.readResponse(in);
            if (uiRsp != null && uiRsp.statusCode == 200) {
                st.lastSentUiContextUrl = "maps:";
                st.lastSentUiContextMainConnId = curMainConnId;
            }
            if (uiRsp != null) {
                log.event("RTSP_CHANGE_UI_CONTEXT_RESPONSE",
                    "status=" + uiRsp.statusCode + " " + uiRsp.statusMessage + " cseq=" + uiRsp.getCSeq());
            }
        } catch (Exception ex) {
            if (RtspMessage.isConnectionClosed(ex)) {
                st.controlClosed.set(true);
                log.event("RTSP_CONTROL_CHANNEL_CLOSED", "车机已关闭 RTSP 控制连接（恢复 maps changeUIContext 时读取返回流结束）");
            } else {
                log.event("RTSP_CHANGE_UI_CONTEXT_WARN", "exception=" + ex.getClass().getSimpleName());
            }
        }
        return cseq;
    }

    static int handleAltScreenTeardownRequest(
            InputStream in,
            OutputStream out,
            RtspRunState st,
            String targetHost,
            String sessionUuid,
            ProbeSession.Log log,
            int cseq) {
        if (st == null || st.controlClosed.get()) {
            return cseq;
        }
        st.altScreenPaused.set(false);
        st.altScreenIdrResetRequested.set(false);
        st.altScreenPeerCloseTeardownPending.set(false);
        st.altScreenStopRequested.set(true);
        st.altScreenActive.set(false);
        st.activeAltVideoCipher.set(null);
        final java.net.Socket oldSock = st.activeAltVideoTcp.getAndSet(null);
        final VideoFrameSource oldSrc = st.altVideoSource;
        st.altVideoSource = null;
        CountDownLatch exitLatch = st.activeAltPumpExitLatch.getAndSet(null);
        if (exitLatch != null) {
            try {
                exitLatch.await(250L, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
        if (!st.altScreenReopenRequested.get()) {
            st.altScreenShowUiReceived.set(false);
        }
        st.altScreenSetupAttempted.set(true);
        try {
            int tdCSeq = cseq++;
            st.lastCSeq = tdCSeq;
            byte[] tdBody = RtspMessage.buildAltScreenTeardownBinaryPlist(st.altDisplayUuid, 0L);
            byte[] tdReq = RtspMessage.teardownStream(tdCSeq, targetHost, sessionUuid, tdBody, st.userAgent);
            out.write(tdReq);
            out.flush();
            log.event("RTSP_ALT_SCREEN_TEARDOWN_SENT",
                "cseq=" + tdCSeq + " type=111 uuid=" + st.altDisplayUuid);
            RtspMessage.Response tdRsp = RtspMessage.readResponse(in);
            int tdBodyLen = (tdRsp != null && tdRsp.body != null) ? tdRsp.body.length : 0;
            String tdKeys = "none";
            if (tdRsp != null && tdRsp.body != null && tdRsp.body.length >= 8
                    && tdRsp.body[0] == 'b' && tdRsp.body[1] == 'p') {
                Map<String, Object> tdDict = BinaryPlistReader.parseRootDict(tdRsp.body);
                if (tdDict != null && !tdDict.isEmpty()) {
                    tdKeys = tdDict.keySet().toString();
                }
            }
            log.event("RTSP_ALT_SCREEN_TEARDOWN_RESPONSE",
                "status=" + (tdRsp != null ? tdRsp.statusCode + " " + tdRsp.statusMessage : "null")
                    + " cseq=" + (tdRsp != null ? tdRsp.getCSeq() : -1)
                    + " bodyLen=" + tdBodyLen
                    + " keys=" + tdKeys);
        } catch (Exception ex) {
            if (RtspMessage.isConnectionClosed(ex)) {
                st.controlClosed.set(true);
                log.event("RTSP_CONTROL_CHANNEL_CLOSED", "车机已关闭 RTSP 控制连接（副屏 TEARDOWN 读取返回流结束）");
            } else {
                log.event("RTSP_ALT_SCREEN_TEARDOWN_WARN", "exception=" + ex.getClass().getSimpleName());
            }
        } finally {
            if (oldSock != null) {
                try { oldSock.close(); } catch (Exception ignored) {}
            }
            if (oldSrc != null) {
                try { oldSrc.release(); } catch (Exception ignored) {}
            }
            log.event("RTSP_ALT_SCREEN_SOCKET_CLOSED_POST_TEARDOWN",
                "closedSock=" + (oldSock != null) + " closedSrc=" + (oldSrc != null));
        }
        return cseq;
    }
}
