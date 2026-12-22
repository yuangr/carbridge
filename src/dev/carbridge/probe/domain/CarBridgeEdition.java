// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

/**
 * Community edition feature flags. Zero {@code android.*} dependencies.
 */
public final class CarBridgeEdition {

    public static final String EDITION = "community";

    private CarBridgeEdition() {}

    /** Disabled in the open-source Community edition. */
    public static boolean supportsVoipDuplexCallBridge() {
        return false;
    }

    /** Disabled in the open-source Community edition. */
    public static boolean supportsSamsungVoiceTxIncallMusic() {
        return false;
    }
}
