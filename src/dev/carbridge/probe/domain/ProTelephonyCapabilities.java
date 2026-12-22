// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

/**
 * Community edition no-op telephony capability stub. Zero {@code android.*} dependencies.
 */
public final class ProTelephonyCapabilities {

    public static final String SAMSUNG_VOICE_TX_TAG = "";

    private ProTelephonyCapabilities() {}

    public static boolean shouldPreferSamsungVoiceTxIncallMusic(String manufacturer, int sdkInt) {
        return false;
    }

    public static boolean isVendorUplinkTagValid() {
        return false;
    }
}
