// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.content.Context;
import android.media.AudioDeviceInfo;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.AudioManager;

import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import android.os.Build;
import android.os.SystemClock;
import java.util.concurrent.atomic.AtomicInteger;
import dev.carbridge.probe.domain.AudioPcmProcessor;
import dev.carbridge.probe.domain.CarPlayAudioStreamer;
import dev.carbridge.probe.domain.CarPlayMicProtocol;
import dev.carbridge.probe.domain.CarPlayTelephonyProtocol;
import dev.carbridge.probe.domain.NtpTimingResponder;
import dev.carbridge.probe.domain.ProbeSession;
import dev.carbridge.probe.domain.RtspRunState;
import dev.carbridge.probe.domain.StreamSetupProbe;
import dev.carbridge.probe.domain.VoipCallAudioPolicy;

/**
 * Android-layer duplex telephony audio bridge ({@code type=100 audioType=telephony}).
 *
 * <p>Uses Android 12+ {@link AudioManager.OnModeChangedListener} (zero {@code READ_PHONE_STATE}
 * permission required) to detect {@link AudioManager#MODE_IN_CALL}, requests AirPlay
 * {@code type=100 telephony} stream setup, opens UID 2000 PSTN downlink/uplink PCM pipes via
 * {@link CarDisplayController#startPstnCallAudio}, and bridges Opus/PCM frames over
 * ChaCha20-Poly1305 encrypted UDP RTP. If either PSTN pipe fails to open on this OEM build,
 * immediately aborts and leaves native Bluetooth HFP untouched.
 */
public final class CarPlayTelephonyBridge {

    private static final Object MONITOR_LOCK = new Object();
    private static volatile AudioManager monitoredAudioManager;
    private static final AtomicInteger callEpoch = new AtomicInteger();

    static int currentCallEpoch() { return callEpoch.get(); }
    private static AudioManager.OnModeChangedListener modeListener;
    private static AudioManager.OnCommunicationDeviceChangedListener commDeviceListener;
    private static ExecutorService modeExecutor;
    private static volatile ProbeSession.Log monitorLog;
    private static volatile long suppressInCallUntilMs = 0L;
    private static volatile long suppressVoipUntilMs = 0L;
    private static volatile VoipCallAudioPolicy.CallKind activeOrPendingCallKind =
        VoipCallAudioPolicy.CallKind.NONE;
    private static volatile boolean hfpYieldedInCurrentCall = false;
    private static final AtomicInteger VOIP_WATCH_GEN = new AtomicInteger(0);
    private static final AtomicInteger PSTN_START_GEN = new AtomicInteger(0);

    private CarPlayTelephonyBridge() {}

    /** Starts monitoring {@link AudioManager#MODE_IN_CALL} for the active CarPlay session. */
    public static void startCallMonitor(Context context, ProbeSession.Log log) {
        if (context == null) return;
        synchronized (MONITOR_LOCK) {
            stopCallMonitorLocked();
            monitorLog = log;
            StreamSetupProbe.setCarTelephonyHandler(CarPlayTelephonyBridge::startBridge);
            StreamSetupProbe.setAudioModeSupplier(CarPlayTelephonyBridge::getCurrentAudioModeSafe);
            StreamSetupProbe.setTelephonySpecListener(spec -> {
                if (spec != null && spec.format != null) {
                    CarDisplayController.configureVoipCallBridge(
                        RtspRunState.voipCallBridgeEnabled, spec.format.sampleRateHz, log);
                } else {
                    CarDisplayController.configureVoipCallBridge(false, 0, null);
                }
            });
            CarPlayTelephonyProtocol.TelephonyStreamSpec existingSpec =
                StreamSetupProbe.getActiveTelephonyStreamSpec();
            if (existingSpec != null && existingSpec.format != null) {
                CarDisplayController.configureVoipCallBridge(
                    RtspRunState.voipCallBridgeEnabled, existingSpec.format.sampleRateHz, log);
            }
            try {
                AudioManager am = (AudioManager) context.getApplicationContext()
                    .getSystemService(Context.AUDIO_SERVICE);
                if (am == null) return;
                monitoredAudioManager = am;
                ExecutorService exec = Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "CarBridge-CallModeMonitor");
                    t.setDaemon(true);
                    return t;
                });
                AudioManager.OnModeChangedListener listener = mode -> {
                    int actualMode = mode;
                    try {
                        actualMode = am.getMode();
                    } catch (Throwable ignored) {}
                    handleAudioModeChanged(actualMode);
                };
                am.addOnModeChangedListener(exec, listener);
                modeListener = listener;
                modeExecutor = exec;
                try {
                    AudioManager.OnCommunicationDeviceChangedListener commListener =
                        device -> handleCommunicationDeviceChanged(device);
                    am.addOnCommunicationDeviceChangedListener(exec, commListener);
                    commDeviceListener = commListener;
                } catch (Throwable ignored) {}
                int curMode = am.getMode();
                if (curMode == AudioManager.MODE_IN_CALL
                        || curMode == AudioManager.MODE_IN_COMMUNICATION) {
                    handleAudioModeChanged(curMode);
                }
            } catch (Throwable t) {
                if (log != null) {
                    log.event("TELEPHONY_MONITOR_WARN", "exception=" + t.getClass().getSimpleName());
                }
            }
        }
    }

    /** Refreshes the daemon VoIP call-bridge toggle immediately when changed in Settings. */
    public static void refreshVoipConfig(Context ctx) {
        if (ctx == null) return;
        CarPlayTelephonyProtocol.TelephonyStreamSpec spec =
            StreamSetupProbe.getActiveTelephonyStreamSpec();
        int rate = (spec != null && spec.format != null) ? spec.format.sampleRateHz : 16000;
        CarDisplayController.configureVoipCallBridge(
            RtspRunState.voipCallBridgeEnabled && spec != null, rate, monitorLog);
    }

    /** Stops call-mode monitoring and tears down any active telephony bridge. */
    public static void stopCallMonitor() {
        VOIP_WATCH_GEN.incrementAndGet();
        activeOrPendingCallKind = VoipCallAudioPolicy.CallKind.NONE;
        hfpYieldedInCurrentCall = false;
        synchronized (MONITOR_LOCK) {
            stopCallMonitorLocked();
        }
        StreamSetupProbe.setTelephonySpecListener(null);
        StreamSetupProbe.setAudioModeSupplier(null);
        StreamSetupProbe.requestTelephonyCallEnd();
        CarDisplayController.configureVoipCallBridge(false, 0, null);
        CarDisplayController.stopPstnCallAudio();
        CarDisplayController.stopVoipCallAudio();
    }

    private static void stopCallMonitorLocked() {
        callEpoch.incrementAndGet();
        if (monitoredAudioManager != null && commDeviceListener != null) {
            try {
                monitoredAudioManager.removeOnCommunicationDeviceChangedListener(commDeviceListener);
            } catch (Throwable ignored) {}
        }
        if (monitoredAudioManager != null && modeListener != null) {
            try {
                monitoredAudioManager.removeOnModeChangedListener(modeListener);
            } catch (Throwable ignored) {}
        }
        if (modeExecutor != null) {
            try { modeExecutor.shutdownNow(); } catch (Throwable ignored) {}
        }
        monitoredAudioManager = null;
        modeListener = null;
        commDeviceListener = null;
        modeExecutor = null;
        monitorLog = null;
    }

    private static boolean isBluetoothScoDeviceType(int type) {
        return type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            || type == AudioDeviceInfo.TYPE_BLE_HEADSET;
    }

    static boolean isBluetoothHfpScoActiveNow() {
        return isBluetoothHfpScoActive(monitoredAudioManager);
    }

    static boolean isBluetoothScoDeviceAvailableNow() {
        return isBluetoothScoDeviceAvailable(monitoredAudioManager);
    }

    static boolean isInCallOrCommunicationModeNow() {
        AudioManager am = monitoredAudioManager;
        if (am == null) return false;
        try {
            int m = am.getMode();
            return m == AudioManager.MODE_IN_CALL || m == AudioManager.MODE_IN_COMMUNICATION;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isBluetoothHfpScoActive(AudioManager am) {
        if (am == null) return false;
        try {
            AudioDeviceInfo comm = am.getCommunicationDevice();
            if (comm != null && isBluetoothScoDeviceType(comm.getType())) {
                return true;
            }
        } catch (Throwable ignored) {}
        try {
            return am.isBluetoothScoOn();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isBluetoothScoDeviceAvailable(AudioManager am) {
        if (am == null) return false;
        try {
            List<AudioDeviceInfo> devs = am.getAvailableCommunicationDevices();
            if (devs != null) {
                for (AudioDeviceInfo dev : devs) {
                    if (dev != null && isBluetoothScoDeviceType(dev.getType())) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static void handleCommunicationDeviceChanged(AudioDeviceInfo device) {
        AudioManager am = monitoredAudioManager;
        boolean scoActiveNow = isBluetoothHfpScoActive(am);
        if (device == null || !isBluetoothScoDeviceType(device.getType())) {
            if (!scoActiveNow) {
                if (am != null) {
                    int modeNow = AudioManager.MODE_NORMAL;
                    try { modeNow = am.getMode(); } catch (Exception ignored) {}
                    if (VoipCallAudioPolicy.shouldReclaimFromHfpYield(
                            modeNow, AudioManager.MODE_IN_CALL,
                            hfpYieldedInCurrentCall, false,
                            RtspRunState.telephonyCallBridgeEnabled)
                            && !StreamSetupProbe.isTelephonyActive()) {
                        hfpYieldedInCurrentCall = false;
                        activeOrPendingCallKind = VoipCallAudioPolicy.CallKind.PSTN;
                        boolean queued = StreamSetupProbe.requestTelephonyCallStart();
                        ProbeSession.Log log = monitorLog;
                        if (log != null) {
                            log.event("TELEPHONY_HFP_RECLAIM_AFTER_SCO_EXIT", "queued=" + queued);
                        }
                    }
                }
                return;
            }
        }
        if (!StreamSetupProbe.isTelephonyActive()) {
            return;
        }
        ProbeSession.Log log = monitorLog;
        VoipCallAudioPolicy.CallKind prevKind = activeOrPendingCallKind;
        long cooldownUntil = SystemClock.elapsedRealtime() + 2000L;
        if (prevKind == VoipCallAudioPolicy.CallKind.VOIP_DUPLEX) {
            suppressVoipUntilMs = cooldownUntil;
        } else {
            suppressInCallUntilMs = cooldownUntil;
            hfpYieldedInCurrentCall = true;
        }
        PSTN_START_GEN.incrementAndGet();
        VOIP_WATCH_GEN.incrementAndGet();
        activeOrPendingCallKind = VoipCallAudioPolicy.CallKind.NONE;
        if (log != null) {
            String kindLabel = prevKind == VoipCallAudioPolicy.CallKind.VOIP_DUPLEX ? "voip" : "pstn";
            log.event("TELEPHONY_HFP_SCO_YIELD",
                "kind=" + kindLabel + " reason=mid_call_sco_active");
        }
        StreamSetupProbe.requestTelephonyCallEnd();
        CarDisplayController.stopPstnCallAudio();
        CarDisplayController.stopVoipCallAudio();
    }

    private static int getCurrentAudioModeSafe() {
        AudioManager am = monitoredAudioManager;
        if (am == null) {
            return -1;
        }
        try {
            return am.getMode();
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static String audioModeName(int mode) {
        switch (mode) {
            case AudioManager.MODE_NORMAL: return "MODE_NORMAL";
            case AudioManager.MODE_RINGTONE: return "MODE_RINGTONE";
            case AudioManager.MODE_IN_CALL: return "MODE_IN_CALL";
            case AudioManager.MODE_IN_COMMUNICATION: return "MODE_IN_COMMUNICATION";
            case 4: return "MODE_CALL_SCREENING";
            case 5: return "MODE_CALL_REDIRECT";
            case 6: return "MODE_COMMUNICATION_REDIRECT";
            default: return "MODE_" + mode;
        }
    }

    private static void handleAudioModeChanged(int mode) {
        if (mode != AudioManager.MODE_NORMAL) callEpoch.incrementAndGet();
        ProbeSession.Log log = monitorLog;
        if (mode == AudioManager.MODE_RINGTONE) {
            CarPlaySessionService.wakeScreenForIncomingCall("mode_ringtone");
            boolean hfpScoActive = isBluetoothHfpScoActive(monitoredAudioManager);
            boolean hfpScoAvail = isBluetoothScoDeviceAvailable(monitoredAudioManager);
            boolean allowAlert = VoipCallAudioPolicy.shouldAllowIncomingRingtoneAlert(
                false, RtspRunState.telephonyCallBridgeEnabled, RtspRunState.voipCallBridgeEnabled,
                hfpScoActive, hfpScoAvail);
            boolean queued = allowAlert
                && !StreamSetupProbe.isTelephonyActive()
                && StreamSetupProbe.requestIncomingRingtoneStart("mode_ringtone");
            if (log != null) {
                log.event("TELEPHONY_RINGTONE_DETECTED",
                    "mode=MODE_RINGTONE alertQueued=" + queued
                        + " hfpScoActive=" + hfpScoActive + " hfpScoAvail=" + hfpScoAvail);
            }
            return;
        }
        if (mode == AudioManager.MODE_IN_CALL) {
            CarPlaySessionService.wakeScreenForIncomingCall("mode_in_call");
            StreamSetupProbe.requestIncomingRingtoneStop("answered_in_call");
            if (!RtspRunState.telephonyCallBridgeEnabled) {
                if (log != null) {
                    log.event("TELEPHONY_CALL_MODE_IGNORED",
                        "mode=MODE_IN_CALL reason=pstn_pref_disabled");
                }
                return;
            }
            if (VoipCallAudioPolicy.shouldIgnorePstnInCallEvent(
                    RtspRunState.telephonyCallBridgeEnabled,
                    StreamSetupProbe.isTelephonyActive(),
                    activeOrPendingCallKind,
                    SystemClock.elapsedRealtime(),
                    suppressInCallUntilMs)) {
                if (log != null) {
                    String reason = (StreamSetupProbe.isTelephonyActive()
                            && activeOrPendingCallKind == VoipCallAudioPolicy.CallKind.PSTN)
                        ? "already_active"
                        : "post_teardown_cooldown";
                    log.event("TELEPHONY_CALL_MODE_IGNORED", "mode=MODE_IN_CALL reason=" + reason);
                }
                return;
            }
            VOIP_WATCH_GEN.incrementAndGet();
            final int myPstnGen = PSTN_START_GEN.incrementAndGet();
            if (activeOrPendingCallKind == VoipCallAudioPolicy.CallKind.VOIP_DUPLEX) {
                CarDisplayController.stopVoipCallAudio();
            }
            activeOrPendingCallKind = VoipCallAudioPolicy.CallKind.PSTN;
            final AudioManager am = monitoredAudioManager;
            if (VoipCallAudioPolicy.shouldYieldCallBridgeToBluetoothSco(isBluetoothHfpScoActive(am))) {
                activeOrPendingCallKind = VoipCallAudioPolicy.CallKind.NONE;
                hfpYieldedInCurrentCall = true;
                if (log != null) {
                    log.event("TELEPHONY_HFP_SCO_YIELD", "kind=pstn reason=sco_active");
                }
                return;
            }
            if (VoipCallAudioPolicy.shouldWaitForBluetoothScoGrace(false, isBluetoothScoDeviceAvailable(am))) {
                Thread grace = new Thread(() -> {
                    long deadlineMs = SystemClock.elapsedRealtime() + VoipCallAudioPolicy.HFP_SCO_GRACE_MS;
                    while (PSTN_START_GEN.get() == myPstnGen
                            && SystemClock.elapsedRealtime() < deadlineMs
                            && am != null) {
                        int curMode;
                        try {
                            curMode = am.getMode();
                        } catch (Exception ignored) {
                            return;
                        }
                        if (curMode != AudioManager.MODE_IN_CALL) {
                            return;
                        }
                        if (VoipCallAudioPolicy.shouldYieldCallBridgeToBluetoothSco(isBluetoothHfpScoActive(am))) {
                            if (activeOrPendingCallKind == VoipCallAudioPolicy.CallKind.PSTN) {
                                activeOrPendingCallKind = VoipCallAudioPolicy.CallKind.NONE;
                            }
                            if (log != null) {
                                log.event("TELEPHONY_HFP_SCO_YIELD",
                                    "kind=pstn reason=sco_connected_in_grace");
                            }
                            return;
                        }
                        try {
                            Thread.sleep(100L);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                    if (PSTN_START_GEN.get() != myPstnGen || am == null) {
                        return;
                    }
                    try {
                        if (am.getMode() != AudioManager.MODE_IN_CALL) {
                            return;
                        }
                    } catch (Exception ignored) {
                        return;
                    }
                    if (VoipCallAudioPolicy.shouldYieldCallBridgeToBluetoothSco(isBluetoothHfpScoActive(am))) {
                        if (activeOrPendingCallKind == VoipCallAudioPolicy.CallKind.PSTN) {
                            activeOrPendingCallKind = VoipCallAudioPolicy.CallKind.NONE;
                        }
                        if (log != null) {
                            log.event("TELEPHONY_HFP_SCO_YIELD", "kind=pstn reason=sco_connected_in_grace");
                        }
                        return;
                    }
                    boolean queued = StreamSetupProbe.requestTelephonyCallStart();
                    if (log != null) {
                        String detail = "mode=MODE_IN_CALL graceMs=" + VoipCallAudioPolicy.HFP_SCO_GRACE_MS
                            + " queued=" + queued
                            + (queued ? "" : (" reason=" + StreamSetupProbe.describeTelephonyStartBlockReason()));
                        log.event("TELEPHONY_CALL_MODE_DETECTED", detail);
                    }
                }, "CarBridge-PSTN-HfpGrace");
                grace.setDaemon(true);
                grace.start();
                return;
            }
            boolean queued = StreamSetupProbe.requestTelephonyCallStart();
            if (log != null) {
                String detail = "mode=MODE_IN_CALL queued=" + queued
                    + (queued ? "" : (" reason=" + StreamSetupProbe.describeTelephonyStartBlockReason()));
                log.event("TELEPHONY_CALL_MODE_DETECTED", detail);
            }
        } else if (mode == AudioManager.MODE_IN_COMMUNICATION) {
            CarPlaySessionService.wakeScreenForIncomingCall("mode_in_comm");
            StreamSetupProbe.requestIncomingRingtoneStop("mode_in_comm");
            if (log != null) {
                log.event("TELEPHONY_AUDIO_MODE_CHANGED", "mode=MODE_IN_COMMUNICATION code=3");
            }
            startVoipDuplexWatcher(log);
        } else if (mode == AudioManager.MODE_NORMAL) {
            PSTN_START_GEN.incrementAndGet();
            VOIP_WATCH_GEN.incrementAndGet();
            suppressInCallUntilMs = 0L;
            suppressVoipUntilMs = 0L;
            hfpYieldedInCurrentCall = false;
            activeOrPendingCallKind = VoipCallAudioPolicy.CallKind.NONE;
            StreamSetupProbe.requestIncomingRingtoneStop("mode_normal");
            StreamSetupProbe.requestTelephonyCallEnd();
            CarDisplayController.stopPstnCallAudio();
            CarDisplayController.stopVoipCallAudio();
            int epoch = currentCallEpoch();
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
                if (epoch == currentCallEpoch()
                        && StreamSetupProbe.canResumeCallMedia()
                        && !StreamSetupProbe.isPostCallAudioRestorePending()) {
                    CarDisplayController.lockFullScaleCarPlayVolume(monitorLog);
                }
            }, dev.carbridge.probe.domain.DaemonRecoveryPolicy.AUDIO_VOLUME_REVERIFY_DELAY_MS);
            if (log != null) {
                log.event("TELEPHONY_CALL_MODE_ENDED", "mode=MODE_NORMAL");
            }
        } else if (mode == 5) { // AudioManager.MODE_CALL_REDIRECT
            if (log != null) {
                log.event("TELEPHONY_CALL_MODE_REDIRECTED", "mode=MODE_CALL_REDIRECT");
            }
        } else if (log != null) {
            log.event("TELEPHONY_AUDIO_MODE_CHANGED", "mode=" + audioModeName(mode) + " code=" + mode);
        }
    }

    private static void startVoipDuplexWatcher(final ProbeSession.Log log) {
        final int myGen = VOIP_WATCH_GEN.incrementAndGet();
        if (!VoipCallAudioPolicy.supportsVoipDuplexRedirect(Build.VERSION.SDK_INT)) {
            if (log != null) {
                log.event("TELEPHONY_VOIP_FALLBACK_ANTI_ECHO",
                    "sdk=" + Build.VERSION.SDK_INT + " reason=sdk_below_37");
            }
            return;
        }
        if (SystemClock.elapsedRealtime() < suppressVoipUntilMs) {
            if (log != null) {
                log.event("TELEPHONY_VOIP_IGNORED", "reason=post_teardown_cooldown");
            }
            return;
        }
        if (!CarDisplayController.isDaemonConnected()) {
            if (log != null) {
                log.event("TELEPHONY_VOIP_FALLBACK_ANTI_ECHO", "reason=daemon_offline");
            }
            return;
        }
        if (!RtspRunState.voipCallBridgeEnabled) {
            if (log != null) {
                log.event("TELEPHONY_VOIP_FALLBACK_ANTI_ECHO", "reason=pref_disabled");
            }
            return;
        }
        if (!StreamSetupProbe.hasTelephonyStreamSpec()) {
            if (log != null) {
                log.event("TELEPHONY_VOIP_FALLBACK_ANTI_ECHO",
                    "reason=" + StreamSetupProbe.describeTelephonyStartBlockReason());
            }
            return;
        }
        final AudioManager am = monitoredAudioManager;
        if (VoipCallAudioPolicy.shouldYieldCallBridgeToBluetoothSco(isBluetoothHfpScoActive(am))) {
            if (log != null) {
                log.event("TELEPHONY_HFP_SCO_YIELD", "kind=voip reason=sco_active");
            }
            return;
        }
        Thread watch = new Thread(() -> {
            long watchStartMs = SystemClock.elapsedRealtime();
            long deadlineMs = watchStartMs + VoipCallAudioPolicy.VOIP_WATCH_TIMEOUT_MS;
            String lastStatus = "";
            String failReason = "duplex_not_matched";
            while (VOIP_WATCH_GEN.get() == myGen
                    && SystemClock.elapsedRealtime() < deadlineMs
                    && am != null
                    && !StreamSetupProbe.isTelephonyActive()) {
                int mode;
                try {
                    mode = am.getMode();
                } catch (Exception ignored) {
                    return;
                }
                if (mode != AudioManager.MODE_IN_COMMUNICATION) {
                    return;
                }
                if (VoipCallAudioPolicy.shouldYieldCallBridgeToBluetoothSco(isBluetoothHfpScoActive(am))) {
                    if (log != null) {
                        log.event("TELEPHONY_HFP_SCO_YIELD", "kind=voip reason=sco_active");
                    }
                    return;
                }
                StringBuilder statusSb = new StringBuilder();
                boolean ready = CarDisplayController.queryVoipCallAudioReady(statusSb);
                lastStatus = statusSb.toString();
                if (ready) {
                    if (VOIP_WATCH_GEN.get() != myGen) {
                        return;
                    }
                    if (VoipCallAudioPolicy.shouldYieldCallBridgeToBluetoothSco(isBluetoothHfpScoActive(am))) {
                        if (log != null) {
                            log.event("TELEPHONY_HFP_SCO_YIELD", "kind=voip reason=sco_active_pre_start");
                        }
                        return;
                    }
                    activeOrPendingCallKind = VoipCallAudioPolicy.CallKind.VOIP_DUPLEX;
                    boolean queued = StreamSetupProbe.requestTelephonyCallStart();
                    if (!queued && activeOrPendingCallKind == VoipCallAudioPolicy.CallKind.VOIP_DUPLEX) {
                        activeOrPendingCallKind = VoipCallAudioPolicy.CallKind.NONE;
                    }
                    if (log != null) {
                        long waitedMs = SystemClock.elapsedRealtime() - watchStartMs;
                        log.event("TELEPHONY_VOIP_DUPLEX_DETECTED",
                            "waitedMs=" + waitedMs + " queued=" + queued + " status=" + lastStatus);
                    }
                    return;
                }
                if (VoipCallAudioPolicy.isTerminalVoipPrepFailureStatus(lastStatus)) {
                    failReason = "prep_failed";
                    break;
                }
                try {
                    Thread.sleep(VoipCallAudioPolicy.VOIP_WATCH_POLL_INTERVAL_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            if (VOIP_WATCH_GEN.get() == myGen && am != null && !StreamSetupProbe.isTelephonyActive()) {
                try {
                    if (am.getMode() == AudioManager.MODE_IN_COMMUNICATION && log != null) {
                        long waitedMs = SystemClock.elapsedRealtime() - watchStartMs;
                        log.event("TELEPHONY_VOIP_FALLBACK_ANTI_ECHO",
                            "reason=" + failReason + " waitedMs=" + waitedMs + " status=" + lastStatus);
                    }
                } catch (Exception ignored) {}
            }
        }, "CarBridge-VoIP-Watch");
        watch.setDaemon(true);
        watch.start();
    }

    /**
     * {@link StreamSetupProbe.CarTelephonyHandler} entry point invoked after RTSP
     * {@code SETUP /1 type=100 audioType=telephony} returns {@code 200 OK}.
     */
    public static boolean startBridge(
            DatagramSocket udpSocket,
            DatagramSocket controlUdpSocket,
            CarPlayTelephonyProtocol.TelephonyStreamSpec spec,
            byte[] downlinkOutputKey,
            byte[] uplinkInputKey,
            String peerHost,
            int peerDataPort,
            int peerControlPort,
            AtomicBoolean activeFlag,
            BooleanSupplier canceled,
            Runnable onStopped,
            ProbeSession.Log log) {
        if (udpSocket == null || spec == null || spec.format == null
                || downlinkOutputKey == null || uplinkInputKey == null
                || peerHost == null || peerDataPort <= 0) {
            return false;
        }
        final int rate = spec.format.sampleRateHz;
        final int spf = spec.format.samplesPerFrame;
        final boolean isOpus = spec.format.opus;
        final AudioManager curAm = monitoredAudioManager;
        final boolean isVoip = (activeOrPendingCallKind == VoipCallAudioPolicy.CallKind.VOIP_DUPLEX)
            && (curAm == null || curAm.getMode() != AudioManager.MODE_IN_CALL);
        final CarDisplayController.PstnCallAudioSession pstn = isVoip
            ? CarDisplayController.attachVoipCallAudio(rate, log)
            : CarDisplayController.startPstnCallAudio(rate, log);
        if (isVoip) {
            if (pstn == null || !VoipCallAudioPolicy.shouldAcceptVoipDuplexSession(pstn.dlOk, pstn.ulOk)) {
                if (log != null) {
                    log.event("TELEPHONY_VOIP_UNAVAILABLE",
                        "detail=" + (pstn != null ? pstn.detail : "daemon_unavailable")
                            + " fallback=anti_echo");
                }
                if (pstn != null) pstn.close();
                CarDisplayController.stopVoipCallAudio();
                if (activeOrPendingCallKind == VoipCallAudioPolicy.CallKind.VOIP_DUPLEX) {
                    activeOrPendingCallKind = VoipCallAudioPolicy.CallKind.NONE;
                }
                return false;
            }
        } else if (pstn == null || (!pstn.dlOk && !pstn.ulOk)) {
            if (log != null) {
                log.event("TELEPHONY_PSTN_UNAVAILABLE",
                    "detail=" + (pstn != null ? pstn.detail : "daemon_unavailable") + " fallback=hfp");
            }
            if (pstn != null) pstn.close();
            return false;
        }
        if (log != null) {
            log.event("TELEPHONY_BRIDGE_STARTED",
                "kind=" + (isVoip ? "voip" : "pstn") + " "
                    + spec.summary() + " peer=" + peerHost + ":" + peerDataPort
                    + " ctrlPort=" + peerControlPort
                    + " dlOk=" + pstn.dlOk + " ulOk=" + pstn.ulOk + " " + pstn.detail);
        }

        final AtomicBoolean bridgeStopped = new AtomicBoolean(false);
        Runnable stopAll = () -> {
            if (bridgeStopped.compareAndSet(false, true)) {
                if (isVoip) {
                    suppressVoipUntilMs = SystemClock.elapsedRealtime() + 2000L;
                } else {
                    suppressInCallUntilMs = SystemClock.elapsedRealtime() + 2000L;
                }
                activeFlag.set(false);
                try { udpSocket.close(); } catch (Throwable ignored) {}
                if (controlUdpSocket != null) {
                    try { controlUdpSocket.close(); } catch (Throwable ignored) {}
                }
                pstn.close();
                if (isVoip) {
                    CarDisplayController.stopVoipCallAudio();
                    if (activeOrPendingCallKind == VoipCallAudioPolicy.CallKind.VOIP_DUPLEX) {
                        activeOrPendingCallKind = VoipCallAudioPolicy.CallKind.NONE;
                    }
                } else {
                    CarDisplayController.stopPstnCallAudio();
                    if (activeOrPendingCallKind == VoipCallAudioPolicy.CallKind.PSTN) {
                        activeOrPendingCallKind = VoipCallAudioPolicy.CallKind.NONE;
                    }
                }
                if (onStopped != null) onStopped.run();
            }
        };

        // Downlink pump: daemon PSTN AudioRecord -> (Opus encode / raw PCM) -> ChaCha20 RTP + RTCP Sync -> head unit
        if (pstn.dlOk && pstn.dlReadPfd != null) {
            Thread dlThread = new Thread(() -> runDownlinkLoop(
                pstn, udpSocket, controlUdpSocket, peerHost, peerDataPort, peerControlPort, downlinkOutputKey,
                rate, spf, isOpus, activeFlag, canceled, stopAll, log),
                "CarBridge-Tel-DL");
            dlThread.setDaemon(true);
            dlThread.start();
        }

        // Uplink pump: head unit mic RTP -> ChaCha20 decrypt -> (Opus decode / raw PCM) -> daemon PSTN AudioTrack
        if (pstn.ulOk && pstn.ulWritePfd != null) {
            Thread ulThread = new Thread(() -> runUplinkLoop(
                pstn, udpSocket, uplinkInputKey,
                rate, spf, isOpus, activeFlag, canceled, stopAll, log),
                "CarBridge-Tel-UL");
            ulThread.setDaemon(true);
            ulThread.start();
        }
        return true;
    }

    private static void runDownlinkLoop(
            CarDisplayController.PstnCallAudioSession pstn,
            DatagramSocket udpSocket,
            DatagramSocket controlUdpSocket,
            String peerHost,
            int peerDataPort,
            int peerControlPort,
            byte[] outputKey,
            int rate,
            int spf,
            boolean isOpus,
            AtomicBoolean activeFlag,
            BooleanSupplier canceled,
            Runnable stopAll,
            ProbeSession.Log log) {
        MediaCodec encoder = null;
        long txPackets = 0L;
        long pcmFrames = 0L;
        long nonZeroFrames = 0L;
        int maxPeak = 0;
        double lastRmsDbfs = Double.NEGATIVE_INFINITY;
        long syncCount = 0L;
        long lastSendMs = 0L;
        long maxInterSendMs = 0L;
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
        } catch (Throwable ignored) {}
        try {
            InetAddress peerAddr = InetAddress.getByName(peerHost);
            CarPlayTelephonyProtocol.RtpEncryptor encryptor =
                new CarPlayTelephonyProtocol.RtpEncryptor(outputKey);
            if (isOpus) {
                encoder = createOpusEncoder(rate);
            }
            int frameBytes = spf * 2; // 16-bit mono PCM
            byte[] pcmBuf = new byte[frameBytes];
            MediaCodec.BufferInfo outInfo = new MediaCodec.BufferInfo();
            CarPlayAudioStreamer.RtcpClockTracker clockTracker = new CarPlayAudioStreamer.RtcpClockTracker(rate);
            int latencySamples = CarPlayTelephonyProtocol.computeLatencySamples(rate);
            int seq = 1;
            long rtpTs = 65536L;
            long nonce = 0L;
            long ssrc = 0x4342544CL;
            long ptsUs = 0L;
            long frameUs = (spf * 1_000_000L) / rate;

            try (FileInputStream fis = new FileInputStream(pstn.dlReadPfd.getFileDescriptor())) {
                while (activeFlag.get() && (canceled == null || !canceled.getAsBoolean())) {
                    int off = 0;
                    while (off < frameBytes && activeFlag.get()) {
                        int n = fis.read(pcmBuf, off, frameBytes - off);
                        if (n <= 0) {
                            off = -1;
                            break;
                        }
                        off += n;
                    }
                    if (off < frameBytes) break;

                    pcmFrames++;
                    // Apply -3dB headroom + soft-knee limiter to prevent +/-32768 hard clipping
                    // that excites cabin speaker-to-mic acoustic echo on the far end.
                    AudioPcmProcessor.applySoftLimiterPcm16Le(pcmBuf, frameBytes, 0.707f);
                    long sumSq = 0L;
                    int framePeak = 0;
                    for (int i = 0; i + 1 < frameBytes; i += 2) {
                        int s = (short) ((pcmBuf[i] & 0xFF) | ((pcmBuf[i + 1] & 0xFF) << 8));
                        int abs = s < 0 ? -s : s;
                        if (abs > framePeak) framePeak = abs;
                        sumSq += (long) s * (long) s;
                    }
                    if (framePeak > maxPeak) maxPeak = framePeak;
                    if (framePeak > 8) nonZeroFrames++;
                    double rms = Math.sqrt(sumSq / (double) Math.max(1, spf));
                    lastRmsDbfs = rms > 0.0 ? (20.0 * Math.log10(rms / 32768.0)) : Double.NEGATIVE_INFINITY;

                    if (encoder != null) {
                        int inIdx = encoder.dequeueInputBuffer(20_000L);
                        if (inIdx >= 0) {
                            ByteBuffer inBuf = encoder.getInputBuffer(inIdx);
                            if (inBuf != null) {
                                inBuf.clear();
                                inBuf.put(pcmBuf, 0, frameBytes);
                            }
                            encoder.queueInputBuffer(inIdx, 0, frameBytes, ptsUs, 0);
                            ptsUs += frameUs;
                        }
                        int outIdx = encoder.dequeueOutputBuffer(outInfo, 20_000L);
                        while (outIdx >= 0) {
                            ByteBuffer outBuf = encoder.getOutputBuffer(outIdx);
                            if (outBuf != null && outInfo.size > 0
                                    && (outInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                byte[] encoded = new byte[outInfo.size];
                                outBuf.position(outInfo.offset);
                                outBuf.limit(outInfo.offset + outInfo.size);
                                outBuf.get(encoded);
                                boolean isFirst = (txPackets == 0L);
                                long nowNs = System.nanoTime();
                                long effTs = rtpTs;
                                boolean marker = isFirst;
                                if (controlUdpSocket != null && !controlUdpSocket.isClosed() && peerControlPort > 0) {
                                    double wallMs = NtpTimingResponder.currentMonotonicEpochMillis();
                                    CarPlayAudioStreamer.SyncDecision dec =
                                        clockTracker.evaluateBeforeSend(rtpTs, nowNs, wallMs, isFirst);
                                    effTs = rtpTs + dec.advanceSamples;
                                    marker = isFirst || dec.forceRtpMarker;
                                    boolean firstSync = isFirst || dec.forceFirstSync;
                                    boolean sendSync = firstSync || ((txPackets % CarPlayAudioStreamer.RTCP_SYNC_INTERVAL_FRAMES) == 0L);
                                    if (sendSync) {
                                        try {
                                            long rtpNow = (effTs - latencySamples) & 0xFFFFFFFFL;
                                            double syncWallMs = clockTracker.computeSyncNtpMillis(effTs, nowNs, !firstSync);
                                            long ntpNow = CarPlayAudioStreamer.ntpFromEpochMillisDouble(syncWallMs);
                                            byte[] syncPkt = CarPlayTelephonyProtocol.buildTelephonyRtcpSyncPacket(
                                                firstSync, rtpNow, ntpNow, effTs & 0xFFFFFFFFL);
                                            controlUdpSocket.send(new DatagramPacket(syncPkt, syncPkt.length, peerAddr, peerControlPort));
                                            syncCount++;
                                            if (log != null && (syncCount <= 3L || (syncCount % 20L) == 0L)) {
                                                log.event("TELEPHONY_RTCP_SYNC_SENT",
                                                    "controlPort=" + peerControlPort + " first=" + firstSync
                                                        + " count=" + syncCount + " rtpNow=" + rtpNow + " rtpNext=" + (effTs & 0xFFFFFFFFL));
                                            }
                                        } catch (Throwable ignored) {}
                                    }
                                }
                                byte[] wire = encryptor.encryptPacket(
                                    seq++ & 0xFFFF, effTs & 0xFFFFFFFFL, ssrc,
                                    marker, encoded, nonce++);
                                udpSocket.send(new DatagramPacket(wire, wire.length, peerAddr, peerDataPort));
                                long sendNowMs = nowNs / 1_000_000L;
                                if (lastSendMs > 0L) {
                                    long gapMs = sendNowMs - lastSendMs;
                                    if (gapMs > maxInterSendMs) maxInterSendMs = gapMs;
                                }
                                lastSendMs = sendNowMs;
                                rtpTs = effTs + spf;
                                txPackets++;
                                if (log != null && (txPackets == 1L || txPackets == 50L || (txPackets % 250L) == 0L)) {
                                    int nzPct = (int) Math.round((nonZeroFrames * 100.0) / Math.max(1L, pcmFrames));
                                    log.event("TELEPHONY_DL_PUMPING",
                                        "txPackets=" + txPackets + " encBytes=" + encoded.length
                                            + " nonZeroPct=" + nzPct
                                            + " rmsDbfs=" + (Double.isFinite(lastRmsDbfs)
                                                ? String.format(Locale.US, "%.1f", lastRmsDbfs) : "-inf")
                                            + " peak=" + maxPeak + " syncCount=" + syncCount);
                                }
                            }
                            encoder.releaseOutputBuffer(outIdx, false);
                            outIdx = encoder.dequeueOutputBuffer(outInfo, 0L);
                        }
                    } else {
                        boolean isFirst = (txPackets == 0L);
                        long nowNs = System.nanoTime();
                        long effTs = rtpTs;
                        boolean marker = isFirst;
                        if (controlUdpSocket != null && !controlUdpSocket.isClosed() && peerControlPort > 0) {
                            double wallMs = NtpTimingResponder.currentMonotonicEpochMillis();
                            CarPlayAudioStreamer.SyncDecision dec =
                                clockTracker.evaluateBeforeSend(rtpTs, nowNs, wallMs, isFirst);
                            effTs = rtpTs + dec.advanceSamples;
                            marker = isFirst || dec.forceRtpMarker;
                            boolean firstSync = isFirst || dec.forceFirstSync;
                            boolean sendSync = firstSync || ((txPackets % CarPlayAudioStreamer.RTCP_SYNC_INTERVAL_FRAMES) == 0L);
                            if (sendSync) {
                                try {
                                    long rtpNow = (effTs - latencySamples) & 0xFFFFFFFFL;
                                    double syncWallMs = clockTracker.computeSyncNtpMillis(effTs, nowNs, !firstSync);
                                    long ntpNow = CarPlayAudioStreamer.ntpFromEpochMillisDouble(syncWallMs);
                                    byte[] syncPkt = CarPlayTelephonyProtocol.buildTelephonyRtcpSyncPacket(
                                        firstSync, rtpNow, ntpNow, effTs & 0xFFFFFFFFL);
                                    controlUdpSocket.send(new DatagramPacket(syncPkt, syncPkt.length, peerAddr, peerControlPort));
                                    syncCount++;
                                } catch (Throwable ignored) {}
                            }
                        }
                        byte[] wire = encryptor.encryptPacket(
                            seq++ & 0xFFFF, effTs & 0xFFFFFFFFL, ssrc,
                            marker, pcmBuf, nonce++);
                        udpSocket.send(new DatagramPacket(wire, wire.length, peerAddr, peerDataPort));
                        long sendNowMs = nowNs / 1_000_000L;
                        if (lastSendMs > 0L) {
                            long gapMs = sendNowMs - lastSendMs;
                            if (gapMs > maxInterSendMs) maxInterSendMs = gapMs;
                        }
                        lastSendMs = sendNowMs;
                        rtpTs = effTs + spf;
                        txPackets++;
                    }
                }
            }
        } catch (Throwable t) {
            if (log != null && activeFlag.get()) {
                log.event("TELEPHONY_DL_WARN", "exception=" + t.getClass().getSimpleName() + " tx=" + txPackets);
            }
        } finally {
            if (encoder != null) {
                try { encoder.stop(); } catch (Throwable ignored) {}
                try { encoder.release(); } catch (Throwable ignored) {}
            }
            if (log != null) {
                int nzPct = (int) Math.round((nonZeroFrames * 100.0) / Math.max(1L, pcmFrames));
                log.event("TELEPHONY_DL_STOPPED",
                    "txPackets=" + txPackets + " pcmFrames=" + pcmFrames
                        + " nonZeroPct=" + nzPct + " maxPeak=" + maxPeak
                        + " syncCount=" + syncCount + " ctrlPort=" + peerControlPort
                        + " maxGapMs=" + maxInterSendMs);
            }
            stopAll.run();
        }
    }

    private static void runUplinkLoop(
            CarDisplayController.PstnCallAudioSession pstn,
            DatagramSocket udpSocket,
            byte[] inputKey,
            int rate,
            int spf,
            boolean isOpus,
            AtomicBoolean activeFlag,
            BooleanSupplier canceled,
            Runnable stopAll,
            ProbeSession.Log log) {
        MediaCodec decoder = null;
        long rxPackets = 0L;
        long decodedFrames = 0L;
        long nonZeroFrames = 0L;
        int maxPeak = 0;
        int decSampleRate = rate;
        int decChannels = 1;
        boolean decFormatLogged = false;
        CarPlayMicProtocol.RtpDecryptor decryptor = null;
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
        } catch (Throwable ignored) {}
        try {
            decryptor = new CarPlayMicProtocol.RtpDecryptor(inputKey);
            udpSocket.setSoTimeout(500);
            if (isOpus) {
                decoder = createOpusDecoder(rate);
            }
            byte[] rxBuf = new byte[2048];
            DatagramPacket pkt = new DatagramPacket(rxBuf, rxBuf.length);
            MediaCodec.BufferInfo outInfo = new MediaCodec.BufferInfo();
            long ptsUs = 0L;
            long frameUs = (spf * 1_000_000L) / rate;

            final java.util.concurrent.ArrayBlockingQueue<byte[]> ulQueue =
                new java.util.concurrent.ArrayBlockingQueue<>(10);
            final java.util.concurrent.atomic.AtomicBoolean writerAlive =
                new java.util.concurrent.atomic.AtomicBoolean(true);
            final java.util.concurrent.atomic.AtomicLong queueDrops =
                new java.util.concurrent.atomic.AtomicLong(0L);
            Thread writerThread = new Thread(() -> {
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
                } catch (Throwable ignored) {}
                try (FileOutputStream fos = new FileOutputStream(pstn.ulWritePfd.getFileDescriptor())) {
                    while (writerAlive.get() && activeFlag.get() && (canceled == null || !canceled.getAsBoolean())) {
                        byte[] frame = ulQueue.poll(100L, java.util.concurrent.TimeUnit.MILLISECONDS);
                        if (frame != null && frame.length > 0) {
                            fos.write(frame);
                        }
                    }
                } catch (Throwable t) {
                    boolean isExpectedEof = t instanceof java.io.IOException && !activeFlag.get();
                    if (!isExpectedEof && log != null && activeFlag.get() && writerAlive.get()) {
                        log.event("TELEPHONY_UL_WARN", "writerException=" + t.getClass().getSimpleName());
                    }
                }
            }, "CarBridge-Telephony-UL-Writer");
            writerThread.setDaemon(true);
            writerThread.start();
            try {
                while (activeFlag.get() && (canceled == null || !canceled.getAsBoolean())) {
                    try {
                        udpSocket.receive(pkt);
                    } catch (java.net.SocketTimeoutException ste) {
                        continue;
                    }
                    int wireLen = pkt.getLength();
                    byte[] payload = decryptor.decryptPacket(pkt.getData(), wireLen);
                    if (payload == null || payload.length == 0) continue;
                    rxPackets++;
                    if (decoder != null) {
                        int inIdx = decoder.dequeueInputBuffer(20_000L);
                        if (inIdx >= 0) {
                            ByteBuffer inBuf = decoder.getInputBuffer(inIdx);
                            if (inBuf != null) {
                                inBuf.clear();
                                inBuf.put(payload);
                            }
                            decoder.queueInputBuffer(inIdx, 0, payload.length, ptsUs, 0);
                            ptsUs += frameUs;
                        }
                        int outIdx = decoder.dequeueOutputBuffer(outInfo, 20_000L);
                        while (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED || outIdx >= 0) {
                            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                                MediaFormat outFmt = decoder.getOutputFormat();
                                if (outFmt != null) {
                                    if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                                        decSampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                                    }
                                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                                        decChannels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                                    }
                                }
                                if (log != null && !decFormatLogged) {
                                    decFormatLogged = true;
                                    log.event("TELEPHONY_UL_FORMAT",
                                        "decRate=" + decSampleRate + " decCh=" + decChannels
                                            + " targetRate=" + rate);
                                }
                                outIdx = decoder.dequeueOutputBuffer(outInfo, 20_000L);
                                continue;
                            }
                            ByteBuffer outBuf = decoder.getOutputBuffer(outIdx);
                            if (outBuf != null && outInfo.size > 0) {
                                byte[] pcm = new byte[outInfo.size];
                                outBuf.position(outInfo.offset);
                                outBuf.limit(outInfo.offset + outInfo.size);
                                outBuf.get(pcm);
                                // Defensive guard: Android C2SoftOpusDec always outputs 48 kHz PCM
                                // (1920 bytes per 20 ms mono frame). If format change wasn't signaled
                                // before the first buffer, infer 48 kHz from the exact frame ratio.
                                if (decSampleRate == rate && rate < 48000 && (48000 % rate) == 0
                                        && pcm.length == spf * 2 * decChannels * (48000 / rate)) {
                                    decSampleRate = 48000;
                                    if (log != null && !decFormatLogged) {
                                        decFormatLogged = true;
                                        log.event("TELEPHONY_UL_FORMAT",
                                            "decRate=" + decSampleRate + " decCh=" + decChannels
                                                + " targetRate=" + rate + " inferred=true");
                                    }
                                }
                                byte[] ulPcm = AudioPcmProcessor.resamplePcm16LeToMono(
                                    pcm, pcm.length, decSampleRate, decChannels, rate);
                                decodedFrames++;
                                int framePeak = measurePcmPeak(ulPcm);
                                if (framePeak > maxPeak) maxPeak = framePeak;
                                if (framePeak > 8) nonZeroFrames++;
                                if (decodedFrames == 1L && log != null) {
                                    log.event("TELEPHONY_UL_FIRST_PKT",
                                        "wireLen=" + wireLen + " payloadLen=" + payload.length
                                            + " decodedBytes=" + pcm.length
                                            + " outBytes=" + ulPcm.length
                                            + " decRate=" + decSampleRate
                                            + " decCh=" + decChannels
                                            + " peak=" + framePeak);
                                } else if (log != null && (decodedFrames == 50L || (decodedFrames % 250L) == 0L)) {
                                    int nzPct = (int) Math.round((nonZeroFrames * 100.0) / Math.max(1L, decodedFrames));
                                    log.event("TELEPHONY_UL_PUMPING",
                                        "rxPackets=" + rxPackets + " decodedFrames=" + decodedFrames
                                            + " outBytes=" + ulPcm.length
                                            + " nonZeroPct=" + nzPct + " peak=" + maxPeak
                                            + " qDrops=" + queueDrops.get());
                                }
                                if (ulPcm.length > 0 && !ulQueue.offer(ulPcm)) {
                                    ulQueue.poll();
                                    queueDrops.incrementAndGet();
                                    ulQueue.offer(ulPcm);
                                }
                            }
                            decoder.releaseOutputBuffer(outIdx, false);
                            outIdx = decoder.dequeueOutputBuffer(outInfo, 0L);
                        }
                    } else {
                        decodedFrames++;
                        int framePeak = measurePcmPeak(payload);
                        if (framePeak > maxPeak) maxPeak = framePeak;
                        if (framePeak > 8) nonZeroFrames++;
                        if (!ulQueue.offer(payload)) {
                            ulQueue.poll();
                            queueDrops.incrementAndGet();
                            ulQueue.offer(payload);
                        }
                    }
                }
            } finally {
                writerAlive.set(false);
                writerThread.interrupt();
            }
        } catch (Throwable t) {
            if (log != null && activeFlag.get()) {
                log.event("TELEPHONY_UL_WARN", "exception=" + t.getClass().getSimpleName() + " rx=" + rxPackets);
            }
        } finally {
            if (decoder != null) {
                try { decoder.stop(); } catch (Throwable ignored) {}
                try { decoder.release(); } catch (Throwable ignored) {}
            }
            if (log != null) {
                int nzPct = (int) Math.round((nonZeroFrames * 100.0) / Math.max(1L, decodedFrames));
                log.event("TELEPHONY_UL_STOPPED",
                    "rxPackets=" + rxPackets + " decodedFrames=" + decodedFrames
                        + " nonZeroPct=" + nzPct + " maxPeak=" + maxPeak
                        + " rxLost=" + (decryptor != null ? decryptor.lost : 0L)
                        + " rxRej=" + (decryptor != null ? decryptor.rejected : 0L));
            }
            stopAll.run();
        }
    }

    private static int measurePcmPeak(byte[] pcm) {
        if (pcm == null) return 0;
        int peak = 0;
        for (int i = 0; i + 1 < pcm.length; i += 2) {
            int s = (short) ((pcm[i] & 0xFF) | ((pcm[i + 1] & 0xFF) << 8));
            int abs = s < 0 ? -s : s;
            if (abs > peak) peak = abs;
        }
        return peak;
    }

    private static MediaCodec createOpusEncoder(int sampleRate) throws Exception {
        MediaCodec codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS);
        MediaFormat fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, sampleRate, 1);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, sampleRate >= 24000 ? 32000 : 24000);
        fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4096);
        codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        codec.start();
        return codec;
    }

    private static MediaCodec createOpusDecoder(int sampleRate) throws Exception {
        MediaCodec codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS);
        MediaFormat fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, sampleRate, 1);
        // Standard 19-byte RFC 7845 OpusHead CSD-0 (mono, 0 pre-skip, input sample rate)
        byte[] opusHead = new byte[] {
            'O', 'p', 'u', 's', 'H', 'e', 'a', 'd',
            1, 1, 0, 0,
            (byte) (sampleRate & 0xFF),
            (byte) ((sampleRate >>> 8) & 0xFF),
            (byte) ((sampleRate >>> 16) & 0xFF),
            (byte) ((sampleRate >>> 24) & 0xFF),
            0, 0, 0
        };
        fmt.setByteBuffer("csd-0", ByteBuffer.wrap(opusHead));
        fmt.setByteBuffer("csd-1", ByteBuffer.wrap(new byte[8]));
        fmt.setByteBuffer("csd-2", ByteBuffer.wrap(new byte[8]));
        codec.configure(fmt, null, null, 0);
        codec.start();
        return codec;
    }
}
