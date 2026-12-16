// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.ui;

import android.app.Activity;
import android.app.Dialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import dev.carbridge.probe.Version;
import dev.carbridge.probe.data.AppPreferences;
import dev.carbridge.probe.domain.UpdateCheckerPolicy;

/**
 * Pure Android SDK Material 3 update prompt dialog (28dp container radius, tonal surface hierarchy,
 * "稍后" + "去下载" buttons) without requiring AndroidX or Material Components.
 */
public final class UpdateDialogHelper {

    private UpdateDialogHelper() {}

    public static Dialog show(Activity host, UiTheme theme, UpdateCheckerPolicy.ReleaseInfo info) {
        if (host == null || host.isFinishing() || host.isDestroyed() || info == null) {
            return null;
        }

        Dialog dialog = new Dialog(host);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(true);

        LinearLayout card = new LinearLayout(host);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(theme.roundedBg(host, theme.card, Color.TRANSPARENT, 0, 28));
        card.setElevation(UiTheme.dp(host, 8));
        int p = UiTheme.dp(host, 24);
        card.setPadding(p, p, p, UiTheme.dp(host, 20));

        // Top M3 icon tile + Title
        LinearLayout head = new LinearLayout(host);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout iconBox = new LinearLayout(host);
        iconBox.setGravity(Gravity.CENTER);
        iconBox.setBackground(theme.roundedBg(host, theme.primaryContainer, Color.TRANSPARENT, 0, 14));
        ImageView icon = new ImageView(host);
        icon.setImageDrawable(CarBridgeIcons.create(
            host, CarBridgeIcons.Kind.UPDATE, 22, theme.onPrimaryContainer));
        iconBox.addView(icon, new LinearLayout.LayoutParams(UiTheme.dp(host, 22), UiTheme.dp(host, 22)));
        LinearLayout.LayoutParams iLp = new LinearLayout.LayoutParams(UiTheme.dp(host, 44), UiTheme.dp(host, 44));
        iLp.rightMargin = UiTheme.dp(host, 14);
        head.addView(iconBox, iLp);

        LinearLayout titleCol = new LinearLayout(host);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        titleCol.addView(theme.label(host, "发现新版本", 20, theme.textPrimary, 700));
        TextView verSub = theme.label(
            host, "v" + Version.NAME + "  →  v" + info.version, 13, theme.primary, 600);
        verSub.setPadding(0, UiTheme.dp(host, 2), 0, 0);
        titleCol.addView(verSub);
        head.addView(titleCol, new LinearLayout.LayoutParams(0, -2, 1f));
        card.addView(head);

        // Release notes surface container
        ScrollView notesScroll = new ScrollView(host);
        notesScroll.setVerticalScrollBarEnabled(false);
        notesScroll.setBackground(theme.roundedBg(host, theme.surfaceLow, Color.TRANSPARENT, 0, 16));
        int np = UiTheme.dp(host, 14);
        notesScroll.setPadding(np, np, np, np);

        String notesText = UpdateCheckerPolicy.formatReleaseNotesPreview(info.releaseNotes, 10, 480);
        TextView notesTv = theme.label(host, notesText, 13, theme.textSecondary, 400);
        notesTv.setLineSpacing(UiTheme.dp(host, 4), 1f);
        notesScroll.addView(notesTv, new ScrollView.LayoutParams(-1, -2));

        LinearLayout.LayoutParams nsLp = new LinearLayout.LayoutParams(-1, -2);
        nsLp.topMargin = UiTheme.dp(host, 16);
        nsLp.bottomMargin = UiTheme.dp(host, 20);
        card.addView(notesScroll, nsLp);
        notesScroll.post(() -> {
            int maxH = UiTheme.dp(host, 220);
            if (notesScroll.getHeight() > maxH) {
                LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) notesScroll.getLayoutParams();
                lp.height = maxH;
                notesScroll.setLayoutParams(lp);
            }
        });

        // Bottom M3 Actions: 稍后 / 去下载
        LinearLayout actions = new LinearLayout(host);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);

        Button laterBtn = theme.capsuleButton(
            host, "稍后", Color.TRANSPARENT, Color.TRANSPARENT, theme.textSecondary, 42);
        laterBtn.setMinWidth(UiTheme.dp(host, 76));
        laterBtn.setPadding(UiTheme.dp(host, 18), 0, UiTheme.dp(host, 18), 0);
        laterBtn.setOnClickListener(v -> {
            AppPreferences.saveDismissedUpdateVersion(host, info.version);
            dialog.dismiss();
        });
        LinearLayout.LayoutParams lLp = new LinearLayout.LayoutParams(-2, UiTheme.dp(host, 42));
        lLp.rightMargin = UiTheme.dp(host, 10);
        actions.addView(laterBtn, lLp);

        Button downloadBtn = theme.primaryButton(host, "去下载");
        downloadBtn.setMinWidth(UiTheme.dp(host, 108));
        downloadBtn.setPadding(UiTheme.dp(host, 22), 0, UiTheme.dp(host, 22), 0);
        downloadBtn.setOnClickListener(v -> {
            dialog.dismiss();
            openUrl(host, info.preferredDownloadUrl());
        });
        actions.addView(downloadBtn, new LinearLayout.LayoutParams(-2, UiTheme.dp(host, 42)));

        card.addView(actions);

        LinearLayout outer = new LinearLayout(host);
        outer.setOrientation(LinearLayout.VERTICAL);
        int margin = UiTheme.dp(host, 24);
        outer.setPadding(margin, margin, margin, margin);
        outer.addView(card, new LinearLayout.LayoutParams(-1, -2));

        dialog.setContentView(outer);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setGravity(Gravity.CENTER);
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT);
            w.setDimAmount(0.45f);
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        }
        dialog.show();
        return dialog;
    }

    public static void openUrl(Activity host, String url) {
        if (host == null || url == null || url.trim().isEmpty()) return;
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url.trim()));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            host.startActivity(intent);
        } catch (Throwable t) {
            Toast.makeText(host, "无法打开浏览器，请访问：" + url, Toast.LENGTH_LONG).show();
        }
    }
}
