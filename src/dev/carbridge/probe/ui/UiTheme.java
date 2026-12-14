// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.ui;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

import dev.carbridge.probe.data.AppPreferences;

/**
 * Pure Android SDK Material 3 design system helpers (no {@code androidx} dependency).
 * Supports dark night-driving palette (default), system follow, and light theme.
 */
public final class UiTheme {

    public final boolean dark;
    public final int bg;
    public final int card;
    public final int elevated;
    public final int primary;
    public final int onPrimary;
    public final int heroBg;
    public final int heroBgEnd;
    public final int heroStreamingBg;
    public final int heroStreamingBgEnd;
    public final int heroStreamingStroke;
    public final int onHero;
    public final int heroStroke;
    public final int success;
    public final int successBg;
    public final int warn;
    public final int warnBg;
    public final int danger;
    public final int dangerBg;
    public final int textPrimary;
    public final int textSecondary;
    public final int border;
    public final int divider;
    public final int navBg;
    public final int navActivePill;
    public final int ripple;

    private UiTheme(boolean dark) {
        this.dark = dark;
        if (dark) {
            bg = 0xFF060911;
            card = 0xFF101826;
            elevated = 0xFF172235;
            primary = 0xFF1890FF;
            onPrimary = 0xFFFFFFFF;
            heroBg = 0xFF0E233F;
            heroBgEnd = 0xFF0A1424;
            heroStreamingBg = 0xFF0A2E22;
            heroStreamingBgEnd = 0xFF071A16;
            heroStreamingStroke = 0xFF178A62;
            onHero = 0xFFF2F7FF;
            heroStroke = 0xFF1D4E89;
            success = 0xFF00E599;
            successBg = 0xFF0D2E23;
            warn = 0xFFFFB300;
            warnBg = 0xFF332609;
            danger = 0xFFFF5252;
            dangerBg = 0xFF38161A;
            textPrimary = 0xFFF8FAFC;
            textSecondary = 0xFF94A3B8;
            border = 0xFF1F2D42;
            divider = 0x1AFFFFFF;
            navBg = 0xF20B111C;
            navActivePill = 0xFF153154;
            ripple = 0x331890FF;
        } else {
            bg = 0xFFF3F4F7;
            card = 0xFFFFFFFF;
            elevated = 0xFFEAEFF6;
            primary = 0xFF1265E8;
            onPrimary = 0xFFFFFFFF;
            heroBg = 0xFFEAF3FF;
            heroBgEnd = 0xFFDCEBFF;
            heroStreamingBg = 0xFFE7FAEE;
            heroStreamingBgEnd = 0xFFD6F5E3;
            heroStreamingStroke = 0xFF86EFAC;
            onHero = 0xFF0B1F3A;
            heroStroke = 0xFFB8D4FA;
            success = 0xFF16A34A;
            successBg = 0xFFDCFCE7;
            warn = 0xFFD97706;
            warnBg = 0xFFFEF3C7;
            danger = 0xFFDC2626;
            dangerBg = 0xFFFEE2E2;
            textPrimary = 0xFF0F172A;
            textSecondary = 0xFF606571;
            border = 0xFFDFE2E8;
            divider = 0x140F172A;
            navBg = 0xFFFFFFFF;
            navActivePill = 0xFFDCEBFF;
            ripple = 0x221265E8;
        }
    }

    public static UiTheme resolve(Context ctx) {
        int mode = AppPreferences.loadThemeMode(ctx);
        boolean useDark;
        if (mode == AppPreferences.THEME_DARK) {
            useDark = true;
        } else if (mode == AppPreferences.THEME_LIGHT) {
            useDark = false;
        } else {
            int night = ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
            useDark = night == Configuration.UI_MODE_NIGHT_YES;
        }
        return new UiTheme(useDark);
    }

    public static int dp(Context ctx, int value) {
        return Math.round(value * ctx.getResources().getDisplayMetrics().density);
    }

    public void applySystemBars(Activity activity) {
        if (activity == null) return;
        Window w = activity.getWindow();
        if (w == null) return;
        w.setStatusBarColor(bg);
        w.setNavigationBarColor(navBg);
        View decor = w.getDecorView();
        if (decor != null) {
            decor.post(() -> {
                WindowInsetsController ic = decor.getWindowInsetsController();
                if (ic != null) {
                    int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                    ic.setSystemBarsAppearance(dark ? 0 : mask, mask);
                }
            });
        }
    }

    public GradientDrawable roundedBg(Context ctx, int fillColor, int strokeColor, int strokeDp, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fillColor);
        d.setCornerRadius(dp(ctx, radiusDp));
        if (strokeDp > 0 && strokeColor != Color.TRANSPARENT) {
            d.setStroke(Math.max(1, dp(ctx, strokeDp)), strokeColor);
        }
        return d;
    }

    public GradientDrawable gradientRoundedBg(
            Context ctx, int startColor, int endColor, int strokeColor, int strokeDp, int radiusDp) {
        GradientDrawable d = new GradientDrawable(
            GradientDrawable.Orientation.TL_BR, new int[]{startColor, endColor});
        d.setCornerRadius(dp(ctx, radiusDp));
        if (strokeDp > 0 && strokeColor != Color.TRANSPARENT) {
            d.setStroke(Math.max(1, dp(ctx, strokeDp)), strokeColor);
        }
        return d;
    }

    public Drawable rippleBg(Context ctx, int fillColor, int strokeColor, int strokeDp, int radiusDp) {
        GradientDrawable content = roundedBg(ctx, fillColor, strokeColor, strokeDp, radiusDp);
        GradientDrawable mask = roundedBg(ctx, Color.WHITE, Color.TRANSPARENT, 0, radiusDp);
        return new RippleDrawable(ColorStateList.valueOf(ripple), content, mask);
    }

    public Drawable gradientRippleBg(
            Context ctx, int startColor, int endColor, int strokeColor, int strokeDp, int radiusDp) {
        GradientDrawable content = gradientRoundedBg(ctx, startColor, endColor, strokeColor, strokeDp, radiusDp);
        GradientDrawable mask = roundedBg(ctx, Color.WHITE, Color.TRANSPARENT, 0, radiusDp);
        return new RippleDrawable(ColorStateList.valueOf(ripple), content, mask);
    }

    public LinearLayout card(Context ctx, int paddingDp) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(roundedBg(ctx, card, border, 1, 22));
        int p = dp(ctx, paddingDp);
        box.setPadding(p, p, p, p);
        return box;
    }

    public TextView label(Context ctx, String text, int sp, int color, boolean bold) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(sp);
        tv.setTextColor(color);
        if (bold) {
            tv.getPaint().setFakeBoldText(true);
        }
        return tv;
    }

    public TextView sectionTitle(Context ctx, String text) {
        TextView tv = label(ctx, text, 13, textSecondary, true);
        tv.setPadding(dp(ctx, 6), dp(ctx, 14), dp(ctx, 6), dp(ctx, 7));
        return tv;
    }

    public Button actionButton(Context ctx, String text, int fillColor, int textColor, int heightDp, int radiusDp) {
        Button b = new Button(ctx);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setTextColor(textColor);
        b.getPaint().setFakeBoldText(true);
        b.setStateListAnimator(null);
        b.setBackground(rippleBg(ctx, fillColor, Color.TRANSPARENT, 0, radiusDp));
        b.setMinimumHeight(dp(ctx, heightDp));
        b.setPadding(dp(ctx, 16), 0, dp(ctx, 16), 0);
        return b;
    }

    public Button primaryButton(Context ctx, String text) {
        Button b = actionButton(ctx, text, primary, onPrimary, 54, 18);
        int endCol = dark ? 0xFF0066D6 : 0xFF0062CC;
        b.setBackground(gradientRippleBg(ctx, primary, endCol, Color.TRANSPARENT, 0, 18));
        return b;
    }

    public Button tonalButton(Context ctx, String text) {
        return actionButton(ctx, text, elevated, textPrimary, 48, 16);
    }

    public Button dangerButton(Context ctx, String text) {
        return actionButton(ctx, text, danger, Color.WHITE, 54, 18);
    }

    /** Pill-shaped capsule CTA button matching hypercar's floating action controls. */
    public Button capsuleButton(Context ctx, String text, int fillColor, int strokeColor, int textColor, int heightDp) {
        Button b = new Button(ctx);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setTextColor(textColor);
        b.getPaint().setFakeBoldText(true);
        b.setStateListAnimator(null);
        int strokeDp = strokeColor != Color.TRANSPARENT ? 1 : 0;
        b.setBackground(rippleBg(ctx, fillColor, strokeColor, strokeDp, 99));
        b.setMinimumHeight(dp(ctx, heightDp));
        b.setPadding(dp(ctx, 18), 0, dp(ctx, 18), 0);
        return b;
    }

    public Switch createStyledSwitch(Context ctx, boolean initial) {
        Switch sw = new Switch(ctx);
        sw.setChecked(initial);
        sw.setThumbTintList(new ColorStateList(
            new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}},
            new int[]{Color.WHITE, dark ? 0xFFCBD5E1 : 0xFFFFFFFF}
        ));
        sw.setTrackTintList(new ColorStateList(
            new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}},
            new int[]{primary, dark ? 0xFF2D394F : 0xFFCBD5E1}
        ));
        return sw;
    }

    public TextView badge(Context ctx, String text, int fillColor, int textColor) {
        TextView tv = label(ctx, text, 12, textColor, true);
        tv.setBackground(roundedBg(ctx, fillColor, Color.TRANSPARENT, 0, 99));
        tv.setPadding(dp(ctx, 10), dp(ctx, 4), dp(ctx, 10), dp(ctx, 4));
        return tv;
    }

    public View divider(Context ctx) {
        View v = new View(ctx);
        v.setBackgroundColor(divider);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, Math.max(1, dp(ctx, 1)));
        lp.setMargins(dp(ctx, 4), dp(ctx, 2), dp(ctx, 4), dp(ctx, 2));
        v.setLayoutParams(lp);
        return v;
    }

    public static final class SwitchRow {
        public final LinearLayout root;
        public final TextView titleView;
        public final TextView subtitleView;
        public final Switch toggle;

        SwitchRow(LinearLayout root, TextView titleView, TextView subtitleView, Switch toggle) {
            this.root = root;
            this.titleView = titleView;
            this.subtitleView = subtitleView;
            this.toggle = toggle;
        }
    }

    public SwitchRow createSwitchRow(Context ctx, String title, String subtitle, boolean initial) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(ctx, 56));
        row.setPadding(dp(ctx, 4), dp(ctx, 10), dp(ctx, 4), dp(ctx, 10));

        LinearLayout texts = new LinearLayout(ctx);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView t = label(ctx, title, 15, textPrimary, true);
        TextView sub = label(ctx, subtitle, 12, textSecondary, false);
        sub.setPadding(0, dp(ctx, 2), 0, 0);
        texts.addView(t);
        texts.addView(sub);
        row.addView(texts, new LinearLayout.LayoutParams(0, -2, 1f));

        Switch sw = createStyledSwitch(ctx, initial);
        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(-2, -2);
        swLp.leftMargin = dp(ctx, 12);
        row.addView(sw, swLp);

        row.setBackground(rippleBg(ctx, Color.TRANSPARENT, Color.TRANSPARENT, 0, 12));
        row.setOnClickListener(v -> sw.toggle());
        return new SwitchRow(row, t, sub, sw);
    }

    public static final class NavRow {
        public final LinearLayout root;
        public final TextView titleView;
        public final TextView subtitleView;
        public final TextView valueBadge;

        NavRow(LinearLayout root, TextView titleView, TextView subtitleView, TextView valueBadge) {
            this.root = root;
            this.titleView = titleView;
            this.subtitleView = subtitleView;
            this.valueBadge = valueBadge;
        }
    }

    public NavRow createNavRow(Context ctx, String title, String subtitle, String badgeText,
                               int badgeBg, int badgeFg, Runnable onClick) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(ctx, 56));
        row.setPadding(dp(ctx, 6), dp(ctx, 10), dp(ctx, 6), dp(ctx, 10));
        row.setBackground(rippleBg(ctx, Color.TRANSPARENT, Color.TRANSPARENT, 0, 12));

        LinearLayout texts = new LinearLayout(ctx);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView t = label(ctx, title, 15, textPrimary, true);
        TextView sub = label(ctx, subtitle, 12, textSecondary, false);
        sub.setPadding(0, dp(ctx, 2), 0, 0);
        texts.addView(t);
        texts.addView(sub);
        row.addView(texts, new LinearLayout.LayoutParams(0, -2, 1f));

        TextView b = badge(ctx, badgeText, badgeBg, badgeFg);
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(-2, -2);
        bLp.leftMargin = dp(ctx, 10);
        row.addView(b, bLp);

        TextView chevron = label(ctx, "›", 20, textSecondary, false);
        chevron.setPadding(dp(ctx, 8), 0, dp(ctx, 2), 0);
        row.addView(chevron);

        if (onClick != null) {
            row.setOnClickListener(v -> onClick.run());
        }
        return new NavRow(row, t, sub, b);
    }
}
