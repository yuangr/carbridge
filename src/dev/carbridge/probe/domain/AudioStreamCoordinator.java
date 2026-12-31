// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

/**
 * Pure-Java audio stream policy coordinator extracted from {@link StreamSetupProbe}:
 * video low-latency hotswap debouncing, AV-sync delay suppression, BMW iD7
 * {@code nbtAudioFirst} sequencing, and BMW iD9 ({@code IDC23}) {@code type=103}
 * buffered-audio + {@code GETANCHOR} fallback state machine.
 */
public final class AudioStreamCoordinator {

    static final long AUDIO_HOTSWAP_EXIT_DEBOUNCE_MS = 6_000L;
    static final long AUDIO_HOTSWAP_MUSIC_EXIT_DEBOUNCE_MS = 1_500L;
    static final long AUDIO_HOTSWAP_SAME_VIDEO_APP_EXIT_DEBOUNCE_MS = 25_000L;

    public enum BufferedAudioFallbackAction {
        SKIP_TO_102,
        USE_103_GETANCHOR,
        USE_103_DEFERRED_ANCHOR,
        TEARDOWN_103_THEN_102
    }

    private AudioStreamCoordinator() {}

    public static long resolveVideoAudioExitDebounceMs(String foregroundPkg) {
        if (AppCatalog.isKnownVideoPackage(foregroundPkg)) {
            return AUDIO_HOTSWAP_SAME_VIDEO_APP_EXIT_DEBOUNCE_MS;
        }
        if (AppCatalog.isKnownMediaPackage(foregroundPkg)) {
            return AUDIO_HOTSWAP_MUSIC_EXIT_DEBOUNCE_MS;
        }
        return AUDIO_HOTSWAP_EXIT_DEBOUNCE_MS;
    }

    public static boolean shouldUseLowLatencyMainAudio(RtspRunState st, String foregroundPkg) {
        if (st == null) return false;
        if (CarPlayAudioStreamer.resolveLowLatencyMainAudioSpec(st.lowLatencyMainAudioOutputFormats) == null) {
            return false;
        }
        if (RtspRunState.lowLatencyMainAudioEnabled) {
            return true;
        }
        return RtspRunState.autoVideoLowLatencyAudioEnabled
            && !st.audioHotSwapDisabledForSession
            && AppCatalog.isKnownVideoPackage(foregroundPkg);
    }

    /**
     * Suppresses video AV-sync delay buffering whenever low-latency {@code type=100} main audio is
     * already active or about to be hot-swapped in, avoiding the startup {@code 0 -> 180ms -> 0}
     * stall/catch-up glitch when launching a video app.
     */
    public static int resolveEffectiveAvSyncDelayMs(
            boolean lowLatencyAudioActiveOrPending,
            int avSyncMode,
            int configuredAvSyncDelayMs,
            String activeFrontVideoPkg) {
        if (lowLatencyAudioActiveOrPending) {
            return 0;
        }
        return VideoSyncDelayBuffer.resolveEffectiveTargetDelayMs(
            avSyncMode, configuredAvSyncDelayMs, activeFrontVideoPkg);
    }

    public static boolean shouldDeferUnborrowType102RebuildForVideoHotSwap(
            boolean videoPlayingInFront,
            boolean autoVideoLowLatencyEnabled,
            boolean alwaysLowLatencyEnabled,
            boolean hotSwapDisabledForSession,
            boolean supportsLowLatencyFormat) {
        return videoPlayingInFront
            && autoVideoLowLatencyEnabled
            && !alwaysLowLatencyEnabled
            && !hotSwapDisabledForSession
            && supportsLowLatencyFormat;
    }

    /** BMW iD7 (NBT Evo) strategy: establish main audio before Track 1 screen SETUP after RECORD. */
    public static boolean shouldSetupMainAudioBeforeVideo(
            HeadunitProfileRegistry.HeadunitProfile profile,
            boolean recordOk,
            boolean preRecordAttempted,
            boolean videoPortConfirmed,
            boolean wifiAudioEnabled) {
        return profile != null
            && profile.nbtAudioFirst
            && recordOk
            && !preRecordAttempted
            && !videoPortConfirmed
            && wifiAudioEnabled;
    }

    /** BMW iD9 (IDC23) buffered-audio ({@code type=103}) preflight gate honoring model quirks. */
    public static boolean shouldAttemptBuffered103Preflight(
            HeadunitProfileRegistry.HeadunitProfile profile,
            String headunitModel,
            boolean buffered103Offered,
            boolean wantLowLatency) {
        return profile != null
            && profile.id9ScreenBootstrap
            && buffered103Offered
            && !wantLowLatency
            && !HeadunitProfileRegistry.shouldPreferType102OverType103(headunitModel);
    }

    /** Evaluates buffered {@code type=103} SETUP / TCP / {@code GETANCHOR} outcome and picks fallback. */
    public static BufferedAudioFallbackAction evaluateBufferedAudioFallback(
            String headunitProfileId,
            String headunitModel,
            boolean buffered103Offered,
            int setupStatus,
            boolean tcpConnected,
            int getAnchorStatus,
            boolean hasAnchorClock) {
        if (!buffered103Offered
                || HeadunitProfileRegistry.shouldPreferType102OverType103(headunitModel)
                || setupStatus != 200) {
            return BufferedAudioFallbackAction.SKIP_TO_102;
        }
        if (!tcpConnected) {
            return BufferedAudioFallbackAction.TEARDOWN_103_THEN_102;
        }
        if (getAnchorStatus == 200 && hasAnchorClock) {
            return BufferedAudioFallbackAction.USE_103_GETANCHOR;
        }
        if (getAnchorStatus == 501 && HeadunitProfileRegistry.PROFILE_BMW_ID9.equals(headunitProfileId)) {
            return BufferedAudioFallbackAction.USE_103_DEFERRED_ANCHOR;
        }
        return BufferedAudioFallbackAction.TEARDOWN_103_THEN_102;
    }

    /** Returns true when a {@code modesChanged} RTSP reply accepted the ownership change. */
    public static boolean isModesChangedAccepted(int statusCode, byte[] body) {
        if (statusCode != 200) return false;
        if (body == null || body.length == 0) return true;
        java.util.Map<String, Object> dict = BinaryPlistReader.parseRootDict(body);
        if (dict == null) return true;
        Object statusObj = dict.get("status");
        if (statusObj instanceof Number) {
            return ((Number) statusObj).longValue() == 0L;
        }
        return true;
    }

    /**
     * Clears {@code mainAudioBorrowedByCar} when an outgoing {@code modesChanged} that claimed
     * {@code MainAudio=Controller} is accepted by the head unit and no newer car-side
     * {@code changeModes(mainAudio)} event arrived while the request was in flight.
     */
    public static boolean commitMainAudioControllerClaim(
            RtspRunState st,
            boolean claimedMainAudio,
            long epochBeforeSend,
            int statusCode,
            byte[] body,
            String reason,
            ProbeSession.Log log) {
        if (st == null || !claimedMainAudio || !isModesChangedAccepted(statusCode, body)) {
            return false;
        }
        if (st.mainAudioOwnershipEpoch.get() != epochBeforeSend) {
            return false;
        }
        boolean wasBorrowed = st.mainAudioBorrowedByCar.getAndSet(false);
        st.mainAudioBorrowedSinceMs = 0L;
        if (wasBorrowed) {
            if (st.carPlayWifiAudioActive) {
                st.mainAudioResyncRequested.set(true);
            }
            if (log != null) {
                log.event("RTSP_MAIN_AUDIO_RECLAIMED",
                    "reason=" + reason
                        + " streamActive=" + st.carPlayWifiAudioActive
                        + " epoch=" + epochBeforeSend);
            }
            return true;
        }
        return false;
    }

    /** Turn-by-turn status updates must not steal main audio currently held by the head unit. */
    public static boolean shouldClaimMainAudioForTurnByTurn(
            boolean carPlayWifiAudioActive,
            boolean mainAudioBorrowedByCar) {
        return carPlayWifiAudioActive && !mainAudioBorrowedByCar;
    }
}
