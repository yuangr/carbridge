// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;

/**
 * Community edition no-op vendor PSTN uplink stub.
 */
final class ProSamsungVoiceTxUplink {

    private ProSamsungVoiceTxUplink() {}

    static boolean applyVendorCallRedirectParams(AudioManager am, StringBuilder detail) {
        return false;
    }

    static void restoreVendorCallRedirectParams(AudioManager am, boolean applied) {}

    static boolean shouldPreferVendorUplink() {
        return false;
    }

    static AudioTrack openVendorUplinkTrack(
            Context shellContext, AudioFormat fmt, int minBuf, StringBuilder detail) {
        return null;
    }
}
