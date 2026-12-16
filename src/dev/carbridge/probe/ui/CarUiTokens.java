// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.ui;

/**
 * Shared visual design tokens for CarPlay headunit surfaces (GL compositor, cluster HUD,
 * and fallback {@code CarPlayHomeActivity} / {@code CarPlayMediaCardActivity}).
 * Pure constants only — zero business logic.
 */
public final class CarUiTokens {

    public static final int MIN_TOUCH_TARGET_DP = 76;
    public static final int CARD_RADIUS_DP = 24;
    public static final float CARD_CORNER_RADIUS_PX = 26f;

    // Shared iDrive knob focus halo blue (#2EB8FF)
    public static final int FOCUS_RING_BLUE = 0xFF2EB8FF;
    public static final int FOCUS_GLOW_BLUE = 0x5C2EB8FF;

    // Night-driving CarPlay cockpit palette
    public static final int NIGHT_BG = 0xFF0A0D14;
    public static final int NIGHT_CARD = 0xFF131924;
    public static final int NIGHT_ELEVATED = 0xFF1D2636;
    public static final int NIGHT_HAIRLINE = 0x26FFFFFF;
    public static final int NIGHT_TEXT_PRIMARY = 0xFFF8FAFC;
    public static final int NIGHT_TEXT_SECONDARY = 0xFFA3B1C6;
    public static final int NIGHT_ACCENT = 0xFF0A84FF;
    public static final int NIGHT_SUCCESS = 0xFF30D158;
    public static final int NIGHT_DANGER = 0xFFFF453A;
    public static final int NIGHT_WARN = 0xFFFF9500;

    // Daylight anti-glare CarPlay cockpit palette
    public static final int DAY_BG = 0xFFECF0F6;
    public static final int DAY_CARD = 0xFFFFFFFF;
    public static final int DAY_ELEVATED = 0xFFE5ECF5;
    public static final int DAY_HAIRLINE = 0x240F172A;
    public static final int DAY_TEXT_PRIMARY = 0xFF0F172A;
    public static final int DAY_TEXT_SECONDARY = 0xFF475569;
    public static final int DAY_ACCENT = 0xFF007AFF;
    public static final int DAY_SUCCESS = 0xFF16A34A;
    public static final int DAY_DANGER = 0xFFDC2626;
    public static final int DAY_WARN = 0xFFD97706;

    // GL clear / outer card fill RGB matching NIGHT_BG and DAY_BG
    public static final float NIGHT_BG_R = 0.039f;
    public static final float NIGHT_BG_G = 0.051f;
    public static final float NIGHT_BG_B = 0.078f;

    public static final float DAY_BG_R = 0.925f;
    public static final float DAY_BG_G = 0.941f;
    public static final float DAY_BG_B = 0.965f;

    private CarUiTokens() {}

    public static int bg(boolean night) { return night ? NIGHT_BG : DAY_BG; }
    public static int card(boolean night) { return night ? NIGHT_CARD : DAY_CARD; }
    public static int elevated(boolean night) { return night ? NIGHT_ELEVATED : DAY_ELEVATED; }
    public static int hairline(boolean night) { return night ? NIGHT_HAIRLINE : DAY_HAIRLINE; }
    public static int textPrimary(boolean night) { return night ? NIGHT_TEXT_PRIMARY : DAY_TEXT_PRIMARY; }
    public static int textSecondary(boolean night) { return night ? NIGHT_TEXT_SECONDARY : DAY_TEXT_SECONDARY; }
    public static int accent(boolean night) { return night ? NIGHT_ACCENT : DAY_ACCENT; }
    public static int success(boolean night) { return night ? NIGHT_SUCCESS : DAY_SUCCESS; }
    public static int danger(boolean night) { return night ? NIGHT_DANGER : DAY_DANGER; }
    public static int warn(boolean night) { return night ? NIGHT_WARN : DAY_WARN; }
}
