// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.ui;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

import dev.carbridge.probe.data.AppPreferences;

/**
 * Pure Android SDK Material 3 tonal design system helpers (zero {@code androidx} dependency).
 * Follows Material 3 tonal surface hierarchy (Light &amp; Dark) with borderless tonal cards,
 * clean two-line list items, and pill-shaped primary buttons.
 */
public final class UiTheme {

    public final boolean dark;
    public final int bg;
    public final int card;
    public final int surfaceLow;
    public final int elevated;
    public final int primary;
    public final int onPrimary;
    public final int primaryContainer;
    public final int onPrimaryContainer;
    public final int secondaryContainer;
    public final int onSecondaryContainer;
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

    public final Typeface typefaceRegular;
    public final Typeface typefaceMedium;
    public final Typeface typefaceBold;

    private static final Typeface CACHED_REGULAR = Typeface.create(Typeface.SANS_SERIF, 400, false);
    private static final Typeface CACHED_MEDIUM = Typeface.create(Typeface.SANS_SERIF, 600, false);
    private static final Typeface CACHED_BOLD = Typeface.create(Typeface.SANS_SERIF, 700, false);

    public static Typeface font(int weight) {
        if (weight >= 700) return CACHED_BOLD;
        if (weight >= 500) return CACHED_MEDIUM;
        return CACHED_REGULAR;
    }

    private UiTheme(boolean dark) {
        this.dark = dark;
        this.typefaceRegular = CACHED_REGULAR;
        this.typefaceMedium = CACHED_MEDIUM;
        this.typefaceBold = CACHED_BOLD;
        if (dark) {
            bg = 0xFF111318;
            card = 0xFF191D24;
            surfaceLow = 0xFF1D222B;
            elevated = 0xFF242A35;
            primary = 0xFFA6C8FF;
            onPrimary = 0xFF002F65;
            primaryContainer = 0xFF143F7D;
            onPrimaryContainer = 0xFFD8E7FF;
            secondaryContainer = 0xFF263244;
            onSecondaryContainer = 0xFFD8E2F2;
            heroBg = 0xFF172C4D;
            heroBgEnd = 0xFF13233E;
            heroStreamingBg = 0xFF123426;
            heroStreamingBgEnd = 0xFF0E291E;
            heroStreamingStroke = Color.TRANSPARENT;
            onHero = 0xFFE3EEFF;
            heroStroke = Color.TRANSPARENT;
            success = 0xFF6EE7B7;
            successBg = 0xFF133629;
            warn = 0xFFFCD34D;
            warnBg = 0xFF382A0E;
            danger = 0xFFF87171;
            dangerBg = 0xFF3B181A;
            textPrimary = 0xFFE6EBF2;
            textSecondary = 0xFF9BA5B4;
            border = 0xFF2E3746;
            divider = 0x1AFFFFFF;
            navBg = 0xFF191D24;
            navActivePill = 0xFF1F3B66;
            ripple = 0x29A6C8FF;
        } else {
            // Palette A: Porcelain Ice Blue — airy mist-gray canvas with pure white cards and cobalt accents
            bg = 0xFFF1F5F9;
            card = 0xFFFFFFFF;
            surfaceLow = 0xFFE8EEF5;
            elevated = 0xFFDFE7F1;
            primary = 0xFF0066FF;
            onPrimary = 0xFFFFFFFF;
            primaryContainer = 0xFFE0F2FE;
            onPrimaryContainer = 0xFF002B66;
            secondaryContainer = 0xFFE2E8F0;
            onSecondaryContainer = 0xFF0F172A;
            heroBg = 0xFFE0F2FE;
            heroBgEnd = 0xFFCDE9FE;
            heroStreamingBg = 0xFFDCFCE7;
            heroStreamingBgEnd = 0xFFBBF7D0;
            heroStreamingStroke = Color.TRANSPARENT;
            onHero = 0xFF002B66;
            heroStroke = Color.TRANSPARENT;
            success = 0xFF16794B;
            successBg = 0xFFDCFCE7;
            warn = 0xFF9A5B00;
            warnBg = 0xFFFEF0D5;
            danger = 0xFFC62828;
            dangerBg = 0xFFFDE2E2;
            textPrimary = 0xFF0F172A;
            textSecondary = 0xFF64748B;
            border = 0xFFDCE4EE;
            divider = 0x120F172A;
            navBg = 0xFFFFFFFF;
            navActivePill = 0xFFE0F2FE;
            ripple = 0x1F0066FF;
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

    /** Clean borderless Material 3 tonal surface card. */
    public LinearLayout card(Context ctx, int paddingDp) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(roundedBg(ctx, card, Color.TRANSPARENT, 0, 20));
        if (!dark) {
            box.setElevation(dp(ctx, 1));
        }
        int p = dp(ctx, paddingDp);
        box.setPadding(p, p, p, p);
        return box;
    }

    /** Clean borderless tonal container for grouped M3 list items. */
    public LinearLayout m3ListCard(Context ctx) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(roundedBg(ctx, card, Color.TRANSPARENT, 0, 20));
        if (!dark) {
            box.setElevation(dp(ctx, 1));
        }
        int ph = dp(ctx, 8);
        int pv = dp(ctx, 6);
        box.setPadding(ph, pv, ph, pv);
        return box;
    }

    public TextView label(Context ctx, String text, int sp, int color, boolean bold) {
        return label(ctx, text, sp, color, bold ? 600 : 400);
    }

    public TextView label(Context ctx, String text, int sp, int color, int weight) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(sp);
        tv.setTextColor(color);
        if (weight >= 700) {
            tv.setTypeface(typefaceBold);
        } else if (weight >= 500) {
            tv.setTypeface(typefaceMedium);
        } else {
            tv.setTypeface(typefaceRegular);
        }
        return tv;
    }

    public static void applyTabularNums(TextView tv) {
        if (tv != null) {
            tv.setFontFeatureSettings("tnum");
        }
    }

    public TextView betaBadge(Context ctx) {
        TextView tv = label(ctx, "Beta", 10, onPrimaryContainer, 700);
        tv.setBackground(roundedBg(ctx, primaryContainer, Color.TRANSPARENT, 0, 99));
        tv.setPadding(dp(ctx, 6), dp(ctx, 2), dp(ctx, 6), dp(ctx, 2));
        return tv;
    }

    public static final class StatusPill {
        public final LinearLayout root;
        public final View dot;
        public final TextView text;

        StatusPill(LinearLayout root, View dot, TextView text) {
            this.root = root;
            this.dot = dot;
            this.text = text;
        }

        public void update(Context ctx, UiTheme theme, String labelText, int dotColor) {
            text.setText(labelText);
            dot.setBackground(theme.roundedBg(ctx, dotColor, Color.TRANSPARENT, 0, 99));
        }
    }

    public StatusPill statusPill(Context ctx, String text, int dotColor) {
        LinearLayout pill = new LinearLayout(ctx);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setMinimumHeight(dp(ctx, 28));
        pill.setBackground(rippleBg(ctx, card, Color.TRANSPARENT, 0, 99));
        pill.setPadding(dp(ctx, 10), dp(ctx, 4), dp(ctx, 12), dp(ctx, 4));

        View dot = new View(ctx);
        dot.setBackground(roundedBg(ctx, dotColor, Color.TRANSPARENT, 0, 99));
        LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(dp(ctx, 7), dp(ctx, 7));
        dLp.rightMargin = dp(ctx, 6);
        pill.addView(dot, dLp);

        TextView tv = label(ctx, text, 12, textPrimary, 600);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        applyTabularNums(tv);
        pill.addView(tv);
        return new StatusPill(pill, dot, tv);
    }

    public TextView sectionTitle(Context ctx, String text) {
        TextView tv = label(ctx, text, 13, primary, 600);
        tv.setPadding(dp(ctx, 8), dp(ctx, 16), dp(ctx, 8), dp(ctx, 8));
        return tv;
    }

    public Button actionButton(Context ctx, String text, int fillColor, int textColor, int heightDp, int radiusDp) {
        Button b = new Button(ctx);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setTextColor(textColor);
        b.setTypeface(typefaceMedium);
        b.setStateListAnimator(null);
        b.setBackground(rippleBg(ctx, fillColor, Color.TRANSPARENT, 0, radiusDp));
        b.setMinimumHeight(dp(ctx, heightDp));
        b.setPadding(dp(ctx, 20), 0, dp(ctx, 20), 0);
        return b;
    }

    /** Material 3 Filled Pill Button. */
    public Button primaryButton(Context ctx, String text) {
        return actionButton(ctx, text, primary, onPrimary, 52, 99);
    }

    /** Material 3 Filled Tonal Pill Button. */
    public Button tonalButton(Context ctx, String text) {
        return actionButton(ctx, text, secondaryContainer, onSecondaryContainer, 46, 99);
    }

    public Button dangerButton(Context ctx, String text) {
        return actionButton(ctx, text, danger, Color.WHITE, 52, 99);
    }

    public Button capsuleButton(Context ctx, String text, int fillColor, int strokeColor, int textColor, int heightDp) {
        Button b = new Button(ctx);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(14);
        b.setTextColor(textColor);
        b.setTypeface(typefaceMedium);
        b.setStateListAnimator(null);
        int strokeDp = strokeColor != Color.TRANSPARENT ? 1 : 0;
        b.setBackground(rippleBg(ctx, fillColor, strokeColor, strokeDp, 99));
        b.setMinimumHeight(dp(ctx, heightDp));
        b.setPadding(dp(ctx, 16), 0, dp(ctx, 16), 0);
        return b;
    }

    public Switch createStyledSwitch(Context ctx, boolean initial) {
        Switch sw = new Switch(ctx);
        sw.setChecked(initial);
        sw.setThumbTintList(new ColorStateList(
            new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}},
            new int[]{dark ? onPrimary : Color.WHITE, dark ? 0xFFCBD5E1 : 0xFFFFFFFF}
        ));
        sw.setTrackTintList(new ColorStateList(
            new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}},
            new int[]{primary, dark ? 0xFF3A4354 : 0xFFCBD5E1}
        ));
        return sw;
    }

    public TextView badge(Context ctx, String text, int fillColor, int textColor) {
        TextView tv = label(ctx, text, 12, textColor, 600);
        tv.setBackground(roundedBg(ctx, fillColor, Color.TRANSPARENT, 0, 99));
        tv.setPadding(dp(ctx, 10), dp(ctx, 4), dp(ctx, 10), dp(ctx, 4));
        return tv;
    }

    public View divider(Context ctx) {
        View v = new View(ctx);
        v.setBackgroundColor(divider);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, Math.max(1, dp(ctx, 1)));
        lp.setMargins(dp(ctx, 12), 0, dp(ctx, 12), 0);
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
        return createSwitchRow(ctx, title, subtitle, initial, false);
    }

    public SwitchRow createSwitchRow(
            Context ctx, String title, String subtitle, boolean initial, boolean isBeta) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(ctx, 58));
        row.setPadding(dp(ctx, 8), dp(ctx, 12), dp(ctx, 8), dp(ctx, 12));

        LinearLayout texts = new LinearLayout(ctx);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView t = label(ctx, title, 15, textPrimary, 600);
        if (isBeta) {
            LinearLayout titleLine = new LinearLayout(ctx);
            titleLine.setOrientation(LinearLayout.HORIZONTAL);
            titleLine.setGravity(Gravity.CENTER_VERTICAL);
            titleLine.addView(t);
            TextView beta = betaBadge(ctx);
            LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(-2, -2);
            bLp.leftMargin = dp(ctx, 7);
            titleLine.addView(beta, bLp);
            texts.addView(titleLine);
        } else {
            texts.addView(t);
        }
        TextView sub = label(ctx, subtitle, 12, textSecondary, 400);
        sub.setPadding(0, dp(ctx, 3), 0, 0);
        sub.setLineSpacing(dp(ctx, 2), 1f);
        texts.addView(sub);
        row.addView(texts, new LinearLayout.LayoutParams(0, -2, 1f));

        Switch sw = createStyledSwitch(ctx, initial);
        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(-2, -2);
        swLp.leftMargin = dp(ctx, 12);
        row.addView(sw, swLp);

        row.setBackground(rippleBg(ctx, Color.TRANSPARENT, Color.TRANSPARENT, 0, 14));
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
        row.setPadding(dp(ctx, 8), dp(ctx, 11), dp(ctx, 8), dp(ctx, 11));
        row.setBackground(rippleBg(ctx, Color.TRANSPARENT, Color.TRANSPARENT, 0, 14));

        LinearLayout texts = new LinearLayout(ctx);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView t = label(ctx, title, 15, textPrimary, 600);
        TextView sub = label(ctx, subtitle, 12, textSecondary, 400);
        sub.setPadding(0, dp(ctx, 2), 0, 0);
        texts.addView(t);
        texts.addView(sub);
        row.addView(texts, new LinearLayout.LayoutParams(0, -2, 1f));

        TextView b = badge(ctx, badgeText, badgeBg, badgeFg);
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(-2, -2);
        bLp.leftMargin = dp(ctx, 10);
        row.addView(b, bLp);

        TextView chevron = label(ctx, "›", 20, textSecondary, 400);
        chevron.setPadding(dp(ctx, 8), 0, dp(ctx, 2), 0);
        row.addView(chevron);

        if (onClick != null) {
            row.setOnClickListener(v -> onClick.run());
        }
        return new NavRow(row, t, sub, b);
    }

    /** Clean Material 3 Two-Line ListItem (leading tonal icon + title/subtitle + quiet trailing text + chevron). */
    public static final class M3ListRow {
        public final LinearLayout root;
        public final LinearLayout iconBox;
        public final ImageView iconView;
        public final TextView titleView;
        public final TextView subtitleView;
        public final TextView trailingText;
        public final TextView chevronView;

        M3ListRow(
                LinearLayout root,
                LinearLayout iconBox,
                ImageView iconView,
                TextView titleView,
                TextView subtitleView,
                TextView trailingText,
                TextView chevronView) {
            this.root = root;
            this.iconBox = iconBox;
            this.iconView = iconView;
            this.titleView = titleView;
            this.subtitleView = subtitleView;
            this.trailingText = trailingText;
            this.chevronView = chevronView;
        }
    }

    public M3ListRow createM3ListRow(
            Context ctx,
            CarBridgeIcons.Kind iconKind,
            int iconBg,
            int iconTint,
            String title,
            String subtitle,
            String trailing,
            boolean showChevron,
            Runnable onClick) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(ctx, 62));
        row.setPadding(dp(ctx, 10), dp(ctx, 10), dp(ctx, 10), dp(ctx, 10));
        row.setBackground(rippleBg(ctx, Color.TRANSPARENT, Color.TRANSPARENT, 0, 14));

        LinearLayout iconBox = new LinearLayout(ctx);
        iconBox.setGravity(Gravity.CENTER);
        iconBox.setBackground(roundedBg(ctx, iconBg, Color.TRANSPARENT, 0, 12));
        ImageView iv = new ImageView(ctx);
        iv.setImageDrawable(CarBridgeIcons.create(ctx, iconKind, 19, iconTint));
        iconBox.addView(iv, new LinearLayout.LayoutParams(dp(ctx, 19), dp(ctx, 19)));
        LinearLayout.LayoutParams iLp = new LinearLayout.LayoutParams(dp(ctx, 40), dp(ctx, 40));
        iLp.rightMargin = dp(ctx, 14);
        row.addView(iconBox, iLp);

        LinearLayout texts = new LinearLayout(ctx);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView t = label(ctx, title, 15, textPrimary, 600);
        TextView sub = label(ctx, subtitle, 12, textSecondary, 400);
        sub.setPadding(0, dp(ctx, 2), 0, 0);
        sub.setMaxLines(2);
        sub.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(t);
        texts.addView(sub);
        row.addView(texts, new LinearLayout.LayoutParams(0, -2, 1f));

        TextView trailingTv = label(ctx, trailing != null ? trailing : "", 12, textSecondary, 600);
        trailingTv.setVisibility(trailing != null && !trailing.isEmpty() ? View.VISIBLE : View.GONE);
        LinearLayout.LayoutParams trLp = new LinearLayout.LayoutParams(-2, -2);
        trLp.leftMargin = dp(ctx, 8);
        row.addView(trailingTv, trLp);

        TextView chevron = label(ctx, "›", 20, textSecondary, 400);
        chevron.setPadding(dp(ctx, 6), 0, dp(ctx, 2), 0);
        chevron.setVisibility(showChevron ? View.VISIBLE : View.GONE);
        row.addView(chevron);

        if (onClick != null) {
            row.setOnClickListener(v -> onClick.run());
        }
        return new M3ListRow(row, iconBox, iv, t, sub, trailingTv, chevron);
    }

    /** Material 3 2-column Quick Action Tile used on Home. */
    public static final class QuickTile {
        public final LinearLayout root;
        public final LinearLayout iconBox;
        public final ImageView iconView;
        public final TextView titleView;
        public final TextView subtitleView;

        QuickTile(LinearLayout root, LinearLayout iconBox, ImageView iconView,
                  TextView titleView, TextView subtitleView) {
            this.root = root;
            this.iconBox = iconBox;
            this.iconView = iconView;
            this.titleView = titleView;
            this.subtitleView = subtitleView;
        }
    }

    public QuickTile createQuickTile(
            Context ctx,
            CarBridgeIcons.Kind iconKind,
            int iconBg,
            int iconTint,
            String title,
            String subtitle,
            Runnable onClick) {
        LinearLayout tile = new LinearLayout(ctx);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setBackground(rippleBg(ctx, card, Color.TRANSPARENT, 0, 20));
        if (!dark) {
            tile.setElevation(dp(ctx, 1));
        }
        int p = dp(ctx, 16);
        tile.setPadding(p, p, p, p);

        LinearLayout iconBox = new LinearLayout(ctx);
        iconBox.setGravity(Gravity.CENTER);
        iconBox.setBackground(roundedBg(ctx, iconBg, Color.TRANSPARENT, 0, 12));
        ImageView iv = new ImageView(ctx);
        iv.setImageDrawable(CarBridgeIcons.create(ctx, iconKind, 19, iconTint));
        iconBox.addView(iv, new LinearLayout.LayoutParams(dp(ctx, 19), dp(ctx, 19)));
        LinearLayout.LayoutParams iLp = new LinearLayout.LayoutParams(dp(ctx, 38), dp(ctx, 38));
        iLp.bottomMargin = dp(ctx, 12);
        tile.addView(iconBox, iLp);

        TextView t = label(ctx, title, 15, textPrimary, 600);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        tile.addView(t);

        TextView sub = label(ctx, subtitle, 12, textSecondary, 400);
        sub.setPadding(0, dp(ctx, 3), 0, 0);
        sub.setSingleLine(true);
        sub.setEllipsize(TextUtils.TruncateAt.END);
        tile.addView(sub);

        if (onClick != null) {
            tile.setOnClickListener(v -> onClick.run());
        }
        return new QuickTile(tile, iconBox, iv, t, sub);
    }
}
