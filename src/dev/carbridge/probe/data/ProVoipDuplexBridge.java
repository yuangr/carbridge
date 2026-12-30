// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.content.Context;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.media.AudioRecordingConfiguration;

import java.util.List;

/**
 * Community edition no-op VoIP duplex redirection stub.
 */
final class ProVoipDuplexBridge {

    interface Host {
        Context getShellContext();
        AudioManager getShellAudioManager();
        void applyCommOverlayVoipSuspension(boolean suspend);
        void scheduleVoipEval(String reason);
        void unregisterAudioPolicySyncQuiet(Object audioPolicy);
        int[] resolveInstalledPackageUids(String... pkgs);
        int getPlaybackConfigUid(AudioPlaybackConfiguration cfg);
        boolean isPlaybackConfigActive(AudioPlaybackConfiguration cfg);
        AudioDeviceInfo getPlaybackConfigDevice(AudioPlaybackConfiguration cfg);
        int getRecordingConfigUid(AudioRecordingConfiguration cfg);
        String inspectClassMethodCount(String className, String methodName);
    }

    ProVoipDuplexBridge(Host host) {}

    boolean isEnabled() {
        return false;
    }

    boolean isPrepRunning() {
        return false;
    }

    boolean isReadyToAttach() {
        return false;
    }

    int getActiveRate() {
        return 0;
    }

    String getLastStatus() {
        return "community_disabled";
    }

    boolean configure(boolean enabled, int sampleRate) {
        return false;
    }

    boolean configure(boolean enabled, int sampleRate, String[] packages) {
        return false;
    }

    void setWechatCallHint(boolean incoming, boolean ongoing) {}

    void setWechatCallHint(boolean incoming, boolean ongoing, String hintPkg) {}

    void onModeNormal() {}

    void onMonitorStopped() {}

    String describeProbeFlag() {
        return " voip_redirect_api=false";
    }

    void evaluateAndTrigger(
            AudioManager am,
            int mode,
            boolean hasAnyVoipRec,
            List<AudioRecordingConfiguration> recs) {}

    CarDisplayDaemon.PstnBridgeResult attach(int requestedRate) {
        return new CarDisplayDaemon.PstnBridgeResult(
            false, false, null, null, "voip_disabled_community");
    }

    void stop() {}
}
