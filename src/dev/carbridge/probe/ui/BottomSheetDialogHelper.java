// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.ui;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * Pure Android SDK theme-aware rounded bottom sheet dialog (zero AndroidX / Material dependency).
 * Replaces platform-inconsistent {@code AlertDialog.Builder} across Dashboard, Apps, and Settings.
 */
public final class BottomSheetDialogHelper {

    private BottomSheetDialogHelper() {}

    public static Dialog showCustom(Context ctx, UiTheme theme, View content) {
        Dialog dialog = new Dialog(ctx);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(true);

        LinearLayout sheet = new LinearLayout(ctx);
        sheet.setOrientation(LinearLayout.VERTICAL);
        int r = UiTheme.dp(ctx, 28);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(theme.card);
        bg.setCornerRadii(new float[]{r, r, r, r, 0f, 0f, 0f, 0f});
        sheet.setBackground(bg);
        int padH = UiTheme.dp(ctx, 20);
        int padB = UiTheme.dp(ctx, 22);
        sheet.setPadding(padH, UiTheme.dp(ctx, 10), padH, padB);

        // Drag handle indicator (36dp x 4dp)
        View handle = new View(ctx);
        handle.setBackground(theme.roundedBg(ctx, theme.border, Color.TRANSPARENT, 0, 99));
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(
            UiTheme.dp(ctx, 36), UiTheme.dp(ctx, 4));
        hLp.gravity = Gravity.CENTER_HORIZONTAL;
        hLp.bottomMargin = UiTheme.dp(ctx, 14);
        sheet.addView(handle, hLp);

        ScrollView scroll = new ScrollView(ctx);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.addView(content, new ScrollView.LayoutParams(-1, -2));
        sheet.addView(scroll, new LinearLayout.LayoutParams(-1, -2));

        dialog.setContentView(sheet);

        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setGravity(Gravity.BOTTOM);
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT);
            w.setDimAmount(0.55f);
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        }
        dialog.show();
        return dialog;
    }

    public static Dialog showSingleChoice(
            Context ctx,
            UiTheme theme,
            String title,
            String subtitle,
            String[] items,
            int selectedIndex,
            IntConsumer onSelect) {
        LinearLayout body = new LinearLayout(ctx);
        body.setOrientation(LinearLayout.VERTICAL);

        TextView titleTv = theme.label(ctx, title, 17, theme.textPrimary, 700);
        body.addView(titleTv);
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView subTv = theme.label(ctx, subtitle, 12, theme.textSecondary, 400);
            subTv.setPadding(0, UiTheme.dp(ctx, 4), 0, UiTheme.dp(ctx, 10));
            body.addView(subTv);
        } else {
            titleTv.setPadding(0, 0, 0, UiTheme.dp(ctx, 10));
        }

        final Dialog[] holder = new Dialog[1];
        LinearLayout listCard = new LinearLayout(ctx);
        listCard.setOrientation(LinearLayout.VERTICAL);
        listCard.setBackground(theme.roundedBg(ctx, theme.surfaceLow, Color.TRANSPARENT, 0, 16));
        int cp = UiTheme.dp(ctx, 6);
        listCard.setPadding(cp, cp, cp, cp);

        for (int i = 0; i < items.length; i++) {
            final int idx = i;
            boolean selected = (idx == selectedIndex);
            if (i > 0) {
                listCard.addView(theme.divider(ctx));
            }
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(UiTheme.dp(ctx, 48));
            row.setPadding(UiTheme.dp(ctx, 12), UiTheme.dp(ctx, 10), UiTheme.dp(ctx, 12), UiTheme.dp(ctx, 10));
            row.setBackground(theme.rippleBg(
                ctx, selected ? theme.navActivePill : Color.TRANSPARENT, Color.TRANSPARENT, 0, 12));

            TextView label = theme.label(
                ctx, items[i], 14, selected ? theme.primary : theme.textPrimary, selected ? 700 : 500);
            row.addView(label, new LinearLayout.LayoutParams(0, -2, 1f));

            TextView mark = theme.label(ctx, selected ? "●" : "", 14, theme.primary, 700);
            row.addView(mark);

            row.setOnClickListener(v -> {
                if (holder[0] != null) holder[0].dismiss();
                if (onSelect != null) onSelect.accept(idx);
            });
            listCard.addView(row, new LinearLayout.LayoutParams(-1, -2));
        }
        body.addView(listCard, new LinearLayout.LayoutParams(-1, -2));

        Button cancelBtn = theme.tonalButton(ctx, "取消");
        cancelBtn.setOnClickListener(v -> {
            if (holder[0] != null) holder[0].dismiss();
        });
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(ctx, 46));
        cLp.topMargin = UiTheme.dp(ctx, 12);
        body.addView(cancelBtn, cLp);

        holder[0] = showCustom(ctx, theme, body);
        return holder[0];
    }

    public static Dialog showActionList(
            Context ctx,
            UiTheme theme,
            String title,
            String subtitle,
            String[] labels,
            Runnable[] actions) {
        LinearLayout body = new LinearLayout(ctx);
        body.setOrientation(LinearLayout.VERTICAL);

        TextView titleTv = theme.label(ctx, title, 17, theme.textPrimary, 700);
        body.addView(titleTv);
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView subTv = theme.label(ctx, subtitle, 12, theme.textSecondary, 400);
            subTv.setPadding(0, UiTheme.dp(ctx, 4), 0, UiTheme.dp(ctx, 12));
            body.addView(subTv);
        } else {
            titleTv.setPadding(0, 0, 0, UiTheme.dp(ctx, 12));
        }

        final Dialog[] holder = new Dialog[1];
        for (int i = 0; i < labels.length; i++) {
            final Runnable act = (actions != null && i < actions.length) ? actions[i] : null;
            Button btn = (i == 0) ? theme.primaryButton(ctx, labels[i]) : theme.tonalButton(ctx, labels[i]);
            btn.setOnClickListener(v -> {
                if (holder[0] != null) holder[0].dismiss();
                if (act != null) act.run();
            });
            LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(ctx, 46));
            if (i > 0) bLp.topMargin = UiTheme.dp(ctx, 8);
            body.addView(btn, bLp);
        }

        holder[0] = showCustom(ctx, theme, body);
        return holder[0];
    }

    public static Dialog showMessage(
            Context ctx,
            UiTheme theme,
            String title,
            String message,
            String primaryText,
            Runnable onPrimary,
            String secondaryText,
            Runnable onSecondary) {
        LinearLayout body = new LinearLayout(ctx);
        body.setOrientation(LinearLayout.VERTICAL);

        body.addView(theme.label(ctx, title, 17, theme.textPrimary, 700));
        TextView msgTv = theme.label(ctx, message, 13, theme.textSecondary, 400);
        msgTv.setLineSpacing(UiTheme.dp(ctx, 3), 1f);
        msgTv.setPadding(0, UiTheme.dp(ctx, 10), 0, UiTheme.dp(ctx, 16));
        body.addView(msgTv);

        final Dialog[] holder = new Dialog[1];
        if (primaryText != null && !primaryText.isEmpty()) {
            Button primaryBtn = theme.primaryButton(ctx, primaryText);
            primaryBtn.setOnClickListener(v -> {
                if (holder[0] != null) holder[0].dismiss();
                if (onPrimary != null) onPrimary.run();
            });
            body.addView(primaryBtn, new LinearLayout.LayoutParams(-1, UiTheme.dp(ctx, 48)));
        }
        if (secondaryText != null && !secondaryText.isEmpty()) {
            Button secBtn = theme.tonalButton(ctx, secondaryText);
            secBtn.setOnClickListener(v -> {
                if (holder[0] != null) holder[0].dismiss();
                if (onSecondary != null) onSecondary.run();
            });
            LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(ctx, 46));
            sLp.topMargin = UiTheme.dp(ctx, 8);
            body.addView(secBtn, sLp);
        }

        holder[0] = showCustom(ctx, theme, body);
        return holder[0];
    }

    public static Dialog showInput(
            Context ctx,
            UiTheme theme,
            String title,
            String message,
            String initialValue,
            String hint,
            String positiveText,
            Consumer<String> onConfirm,
            String neutralText,
            Runnable onNeutral) {
        LinearLayout body = new LinearLayout(ctx);
        body.setOrientation(LinearLayout.VERTICAL);

        body.addView(theme.label(ctx, title, 17, theme.textPrimary, 700));
        if (message != null && !message.isEmpty()) {
            TextView msgTv = theme.label(ctx, message, 12, theme.textSecondary, 400);
            msgTv.setLineSpacing(UiTheme.dp(ctx, 2), 1f);
            msgTv.setPadding(0, UiTheme.dp(ctx, 6), 0, UiTheme.dp(ctx, 12));
            body.addView(msgTv);
        }

        EditText input = new EditText(ctx);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setHint(hint);
        input.setHintTextColor(theme.textSecondary);
        input.setTextColor(theme.textPrimary);
        input.setTextSize(14);
        input.setTypeface(theme.typefaceMedium);
        theme.applyTabularNums(input);
        input.setBackground(theme.roundedBg(ctx, theme.elevated, theme.border, 1, 14));
        input.setPadding(UiTheme.dp(ctx, 14), UiTheme.dp(ctx, 12), UiTheme.dp(ctx, 14), UiTheme.dp(ctx, 12));
        if (initialValue != null) {
            input.setText(initialValue);
            input.setSelection(initialValue.length());
        }
        LinearLayout.LayoutParams iLp = new LinearLayout.LayoutParams(-1, -2);
        iLp.bottomMargin = UiTheme.dp(ctx, 14);
        body.addView(input, iLp);

        final Dialog[] holder = new Dialog[1];
        Button saveBtn = theme.primaryButton(ctx, positiveText != null ? positiveText : "保存");
        saveBtn.setOnClickListener(v -> {
            String text = input.getText() != null ? input.getText().toString().trim() : "";
            if (holder[0] != null) holder[0].dismiss();
            if (onConfirm != null) onConfirm.accept(text);
        });
        body.addView(saveBtn, new LinearLayout.LayoutParams(-1, UiTheme.dp(ctx, 48)));

        if (neutralText != null && !neutralText.isEmpty()) {
            Button neutralBtn = theme.tonalButton(ctx, neutralText);
            neutralBtn.setOnClickListener(v -> {
                if (holder[0] != null) holder[0].dismiss();
                if (onNeutral != null) onNeutral.run();
            });
            LinearLayout.LayoutParams nLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(ctx, 46));
            nLp.topMargin = UiTheme.dp(ctx, 8);
            body.addView(neutralBtn, nLp);
        }

        Button cancelBtn = theme.capsuleButton(
            ctx, "取消", Color.TRANSPARENT, Color.TRANSPARENT, theme.textSecondary, 40);
        cancelBtn.setOnClickListener(v -> {
            if (holder[0] != null) holder[0].dismiss();
        });
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(ctx, 40));
        cLp.topMargin = UiTheme.dp(ctx, 4);
        body.addView(cancelBtn, cLp);

        holder[0] = showCustom(ctx, theme, body);
        return holder[0];
    }

    public static Dialog showMultiChoice(
            Context ctx,
            UiTheme theme,
            String title,
            String subtitle,
            String[] items,
            boolean[] initialChecked,
            String positiveText,
            Consumer<boolean[]> onConfirm) {
        LinearLayout body = new LinearLayout(ctx);
        body.setOrientation(LinearLayout.VERTICAL);

        TextView titleTv = theme.label(ctx, title, 17, theme.textPrimary, 700);
        body.addView(titleTv);
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView subTv = theme.label(ctx, subtitle, 12, theme.textSecondary, 400);
            subTv.setPadding(0, UiTheme.dp(ctx, 4), 0, UiTheme.dp(ctx, 10));
            body.addView(subTv);
        } else {
            titleTv.setPadding(0, 0, 0, UiTheme.dp(ctx, 10));
        }

        boolean[] state = new boolean[items.length];
        for (int i = 0; i < items.length; i++) {
            state[i] = initialChecked != null && i < initialChecked.length && initialChecked[i];
        }

        LinearLayout listCard = new LinearLayout(ctx);
        listCard.setOrientation(LinearLayout.VERTICAL);
        listCard.setBackground(theme.roundedBg(ctx, theme.surfaceLow, Color.TRANSPARENT, 0, 16));
        int cp = UiTheme.dp(ctx, 6);
        listCard.setPadding(cp, cp, cp, cp);

        for (int i = 0; i < items.length; i++) {
            final int idx = i;
            if (i > 0) {
                listCard.addView(theme.divider(ctx));
            }
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(UiTheme.dp(ctx, 48));
            row.setPadding(UiTheme.dp(ctx, 12), UiTheme.dp(ctx, 8), UiTheme.dp(ctx, 10), UiTheme.dp(ctx, 8));
            row.setBackground(theme.rippleBg(ctx, Color.TRANSPARENT, Color.TRANSPARENT, 0, 12));

            TextView label = theme.label(ctx, items[i], 14, theme.textPrimary, 500);
            row.addView(label, new LinearLayout.LayoutParams(0, -2, 1f));

            Switch sw = new Switch(ctx);
            sw.setChecked(state[idx]);
            sw.setOnCheckedChangeListener((btn, checked) -> state[idx] = checked);
            row.addView(sw);

            row.setOnClickListener(v -> sw.setChecked(!sw.isChecked()));
            listCard.addView(row, new LinearLayout.LayoutParams(-1, -2));
        }
        body.addView(listCard, new LinearLayout.LayoutParams(-1, -2));

        final Dialog[] holder = new Dialog[1];
        Button saveBtn = theme.primaryButton(ctx, positiveText != null ? positiveText : "保存");
        saveBtn.setOnClickListener(v -> {
            if (holder[0] != null) holder[0].dismiss();
            if (onConfirm != null) onConfirm.accept(state.clone());
        });
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(ctx, 48));
        sLp.topMargin = UiTheme.dp(ctx, 14);
        body.addView(saveBtn, sLp);

        Button cancelBtn = theme.tonalButton(ctx, "取消");
        cancelBtn.setOnClickListener(v -> {
            if (holder[0] != null) holder[0].dismiss();
        });
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(ctx, 44));
        cLp.topMargin = UiTheme.dp(ctx, 8);
        body.addView(cancelBtn, cLp);

        holder[0] = showCustom(ctx, theme, body);
        return holder[0];
    }
}
