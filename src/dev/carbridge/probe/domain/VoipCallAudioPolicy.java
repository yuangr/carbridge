// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

/**
 * Pure-Java policy for VoIP (WeChat / third-party calling) anti-echo suspension and
 * Android 17+ UID-scoped duplex CarPlay ({@code type=100 audioType=telephony}) redirection.
 * Zero {@code android.*} dependencies.
 */
public final class VoipCallAudioPolicy {

    /** Active call arbitration category for the shared CarPlay {@code type=100} slot. */
    public enum CallKind {
        NONE,
        PSTN,
        VOIP_DUPLEX
    }

    /** Classified state of a WeChat call notification. */
    public enum WechatNotifState {
        NONE,
        INCOMING,
        ONGOING
    }

    public static final int AUDIO_MODE_NORMAL = 0;
    public static final int AUDIO_MODE_RINGTONE = 1;
    public static final int AUDIO_MODE_IN_CALL = 2;
    public static final int AUDIO_MODE_IN_COMMUNICATION = 3;

    public static final int AUDIO_SOURCE_MIC = 1;
    public static final int AUDIO_SOURCE_VOICE_UPLINK = 2;
    public static final int AUDIO_SOURCE_VOICE_CALL = 4;
    public static final int AUDIO_SOURCE_VOICE_RECOGNITION = 6;
    public static final int AUDIO_SOURCE_VOICE_COMMUNICATION = 7;

    public static final int MIN_SDK_VOIP_DUPLEX_REDIRECT = 37;
    public static final long RECORDING_RELEASE_GRACE_MS = 2000L;
    public static final long UNPAIRED_GRACE_MS = 1200L;
    public static final long COMM_OUT_PREP_TIMEOUT_MS = 1200L;
    public static final long HFP_SCO_GRACE_MS = 650L;
    public static final long VOIP_WATCH_TIMEOUT_MS = 90_000L;
    public static final long VOIP_WATCH_POLL_INTERVAL_MS = 200L;
    public static final long CALL_END_SETTLE_RECHECK_DELAY_MS = 650L;

    public static final int CALL_STYLE_INCOMING = 1;
    public static final int CALL_STYLE_ONGOING = 2;

    /**
     * Returns whether the daemon/bridge should schedule a delayed mode re-read after a call ends
     * so an AudioManager transition lag (e.g., CALL_STATE_IDLE arriving before MODE_NORMAL) cannot
     * leave {@code commPolicy} stuck in {@code suspended_voip}.
     */
    public static boolean shouldScheduleCallEndRecheck(int currentAudioMode, boolean commOverlaySuspended) {
        return commOverlaySuspended
            && (currentAudioMode == AUDIO_MODE_IN_CALL || currentAudioMode == AUDIO_MODE_NORMAL);
    }

    private VoipCallAudioPolicy() {}

    /** Returns whether a daemon VoIP prep status indicates a terminal failure rather than still waiting. */
    public static boolean isTerminalVoipPrepFailureStatus(String status) {
        if (status == null || status.isEmpty()) return false;
        return status.startsWith("unpaired_")
            || status.startsWith("dl_open_fail")
            || status.startsWith("ul_open_fail")
            || status.startsWith("dl_reg_")
            || status.startsWith("ul_reg_")
            || status.startsWith("dl_err_")
            || status.startsWith("ul_err_")
            || status.startsWith("dl_uninit")
            || status.startsWith("ul_uninit")
            || status.startsWith("worker_err_")
            || status.startsWith("no_am");
    }

    /** Returns whether a {@code MODE_IN_CALL} event should be ignored to prevent duplicate or unwanted PSTN setup. */
    public static boolean shouldIgnorePstnInCallEvent(
            boolean pstnEnabled,
            boolean telephonyActive,
            CallKind activeKind,
            long nowMs,
            long suppressUntilMs) {
        if (!pstnEnabled) return true;
        if (telephonyActive && activeKind == CallKind.PSTN) return true;
        return nowMs < suppressUntilMs;
    }

    /** Returns whether an active Bluetooth HFP/LE-Audio SCO call route should preempt CarPlay bridge. */
    public static boolean shouldYieldCallBridgeToBluetoothSco(boolean scoActive) {
        return scoActive;
    }

    /**
     * Returns whether incoming-call ringing may open CarPlay {@code type=100 alert}
     * (which pauses media/nav audio and claims {@code phoneCall=controller}).
     * Mirrors the foreign-telephony guard: when a car Bluetooth HFP device is available
     * (or PSTN bridge is disabled), PSTN ringing stays strictly on native HFP.
     */
    public static boolean shouldAllowIncomingRingtoneAlert(
            boolean isVoipPackage,
            boolean pstnBridgeEnabled,
            boolean voipBridgeEnabled,
            boolean hfpScoActive,
            boolean hfpScoDeviceAvailable) {
        if (hfpScoActive) return false;
        if (isVoipPackage) {
            return voipBridgeEnabled;
        }
        return pstnBridgeEnabled && !hfpScoDeviceAvailable;
    }

    /** Returns whether PSTN bridge startup should wait briefly for HFP SCO handoff before taking type=100. */
    public static boolean shouldWaitForBluetoothScoGrace(boolean scoActive, boolean scoDeviceAvailable) {
        return !scoActive && scoDeviceAvailable;
    }

    /**
     * Allows at most one {@code comm_out} VoIP redirection attempt per {@code MODE_IN_COMMUNICATION}
     * episode so outgoing calls never suffer periodic mute/retry glitches if streams do not re-route.
     */
    public static boolean shouldAttemptCommOutVoipPrep(
            int audioMode,
            boolean alreadyAttemptedInEpisode,
            boolean hasWechatTrigger) {
        return audioMode == AUDIO_MODE_IN_COMMUNICATION
            && !alreadyAttemptedInEpisode
            && hasWechatTrigger;
    }

    /** Returns whether the OS version and edition support UID-scoped call-redirection duplex AudioPolicy. */
    public static boolean supportsVoipDuplexRedirect(int sdkInt) {
        return CarBridgeEdition.supportsVoipDuplexCallBridge()
            && sdkInt >= MIN_SDK_VOIP_DUPLEX_REDIRECT;
    }

    /** Normalizes VoIP duplex sample rate to a supported narrow/wide/superwideband rate. */
    public static int normalizeVoipSampleRate(int requestedRateHz) {
        if (requestedRateHz == 8000 || requestedRateHz == 16000 || requestedRateHz == 24000) {
            return requestedRateHz;
        }
        return 16000;
    }

    /** Returns whether the capture preset qualifies for Android 17+ VoIP duplex redirection. */
    public static boolean isVoipRedirectCaptureSource(int source) {
        return source == AUDIO_SOURCE_VOICE_COMMUNICATION;
    }

    /** Returns whether an active microphone capture source poses echo risk under loopback capture. */
    public static boolean isVoipEchoRiskRecordingSource(int source) {
        return source == AUDIO_SOURCE_VOICE_COMMUNICATION
            || source == AUDIO_SOURCE_VOICE_CALL
            || source == AUDIO_SOURCE_VOICE_UPLINK
            || source == AUDIO_SOURCE_MIC
            || source == AUDIO_SOURCE_VOICE_RECOGNITION;
    }

    /**
     * Updates the VoIP duplex latch used to keep {@code commPolicy} suspended across brief
     * recording transitions (such as voice/video switching) while auto-releasing if an app leaves
     * {@code MODE_IN_COMMUNICATION} stuck after hangup.
     */
    public static boolean shouldUpdateVoipDuplexLatch(
            int audioMode,
            boolean hasActiveVoipRecording,
            boolean prevLatched,
            long nowMs,
            long lastRecordingSeenMs) {
        if (audioMode != AUDIO_MODE_IN_COMMUNICATION) {
            return false;
        }
        if (hasActiveVoipRecording) {
            return true;
        }
        if (!prevLatched) {
            return false;
        }
        return lastRecordingSeenMs > 0L
            && nowMs >= lastRecordingSeenMs
            && (nowMs - lastRecordingSeenMs) < RECORDING_RELEASE_GRACE_MS;
    }

    /**
     * Returns whether {@code activeCommAudioPolicy} ({@code USAGE_VOICE_COMMUNICATION} loopback
     * into {@code MainHighAudio}) must be suspended to prevent acoustic echo or mix contention.
     */
    public static boolean shouldSuspendCommOverlay(
            int audioMode,
            boolean hasActiveVoipRecording,
            boolean voipDuplexLatched,
            boolean voipRedirectArmedOrActive,
            long nowMs,
            long lastRecordingSeenMs) {
        if (voipRedirectArmedOrActive) {
            return true;
        }
        if (audioMode == AUDIO_MODE_IN_CALL) {
            return true;
        }
        if (audioMode == AUDIO_MODE_IN_COMMUNICATION) {
            return shouldUpdateVoipDuplexLatch(
                audioMode, hasActiveVoipRecording, voipDuplexLatched, nowMs, lastRecordingSeenMs);
        }
        return false;
    }

    /** Classifies whether a notification represents an incoming or ongoing WeChat VoIP call. */
    public static WechatNotifState classifyWechatCallNotification(
            String pkg,
            String category,
            String channelId,
            boolean ongoing,
            boolean insistent,
            int callStyleType) {
        return classifyVoipCallNotification(
            pkg,
            java.util.Collections.singleton(AppCatalog.PKG_WECHAT),
            category,
            channelId,
            ongoing,
            insistent,
            callStyleType);
    }

    /** Classifies incoming/ongoing call notifications for any user-enabled VoIP package. */
    public static WechatNotifState classifyVoipCallNotification(
            String pkg,
            java.util.Set<String> enabledVoipPackages,
            String category,
            String channelId,
            boolean ongoing,
            boolean insistent,
            int callStyleType) {
        if (pkg == null || enabledVoipPackages == null || !enabledVoipPackages.contains(pkg)) {
            return WechatNotifState.NONE;
        }
        if (callStyleType == CALL_STYLE_INCOMING) {
            return WechatNotifState.INCOMING;
        }
        if (callStyleType == CALL_STYLE_ONGOING) {
            return WechatNotifState.ONGOING;
        }
        boolean isVoipRingtoneChannel = false;
        if (channelId != null && !channelId.isEmpty()) {
            int hashIdx = channelId.lastIndexOf('#');
            String suffix = (hashIdx >= 0 && hashIdx + 1 < channelId.length())
                ? channelId.substring(hashIdx + 1)
                : channelId;
            isVoipRingtoneChannel = suffix.startsWith("voip_ringtone_channel");
        }
        if ("call".equals(category) && ongoing && insistent && isVoipRingtoneChannel) {
            return WechatNotifState.INCOMING;
        }
        if ("call".equals(category)) {
            if (!ongoing && insistent) {
                return WechatNotifState.INCOMING;
            }
            if (ongoing && !insistent) {
                return WechatNotifState.ONGOING;
            }
        }
        return WechatNotifState.NONE;
    }

    /** Returns true when a yielded PSTN call should reclaim CarPlay audio after BT HFP SCO disconnects. */
    public static boolean shouldReclaimFromHfpYield(
            int audioMode,
            int modeInCallConst,
            boolean hfpYielded,
            boolean scoNowActive,
            boolean telephonyBridgeEnabled) {
        return hfpYielded && !scoNowActive && telephonyBridgeEnabled && audioMode == modeInCallConst;
    }

    /** Selects the highest-priority VoIP target UID, honoring notification hint UID before defaults. */
    public static int selectTargetVoipUid(
            int activeRecUid,
            int ringPlayUid,
            int commPlayUid,
            int notifHintUid,
            int[] configuredVoipUids) {
        if (activeRecUid > 0) return activeRecUid;
        if (ringPlayUid > 0) return ringPlayUid;
        if (commPlayUid > 0) return commPlayUid;
        if (notifHintUid > 0) return notifHintUid;
        if (configuredVoipUids != null && configuredVoipUids.length > 0 && configuredVoipUids[0] > 0) {
            return configuredVoipUids[0];
        }
        return -1;
    }

    /** Returns true when an unattached VoIP prep targets the wrong UID while another VoIP app is recording. */
    public static boolean shouldAbortMismatchedVoipPrep(
            boolean prepRunning,
            boolean pipesAttached,
            int activePrepUid,
            int activeVoipRecUid) {
        return prepRunning && !pipesAttached && activePrepUid > 0
            && activeVoipRecUid > 0 && activeVoipRecUid != activePrepUid;
    }

    /** Returns whether two audio endpoints are paired on the same non-empty remote submix address. */
    public static boolean isPairedRemoteSubmixDevice(
            int aType,
            String aAddr,
            int bType,
            String bAddr,
            int remoteSubmixType) {
        return aType == remoteSubmixType
            && bType == remoteSubmixType
            && aAddr != null
            && !aAddr.isEmpty()
            && aAddr.equals(bAddr);
    }

    /** VoIP redirection must only run when both downlink and uplink endpoints are active. */
    public static boolean shouldAcceptVoipDuplexSession(boolean dlOk, boolean ulOk) {
        return dlOk && ulOk;
    }

    /**
     * Classifies whether a posted notification represents an active incoming call ringtone
     * rather than an ongoing/screening call notification updated in place.
     */
    public static boolean isIncomingCallNotification(
            String category,
            int callStyleType,
            boolean hasFullScreenIntent,
            boolean insistent,
            boolean ongoing,
            String channelId) {
        if (callStyleType == 2 || callStyleType == 3) {
            return false;
        }
        if (callStyleType == 1 && "call".equals(category)) {
            return true;
        }
        if (channelId != null && channelId.contains("voip_ringtone_channel")) {
            return !ongoing;
        }
        if (callStyleType == 0 && "call".equals(category)) {
            return !ongoing && (insistent || hasFullScreenIntent);
        }
        return false;
    }
}
