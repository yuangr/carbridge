// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.ui;

import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Color;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import dev.carbridge.probe.domain.SelfCheckDiagnostics;

/**
 * Theme-aware bottom sheet presenting {@link SelfCheckDiagnostics.Report} items with one-tap
 * remediation actions and a sanitized Markdown copy button for community issue reports.
 */
public final class SelfCheckSheet {

    public interface ActionCallbacks {
        void onAction(SelfCheckDiagnostics.ActionKind kind);
        void onExportLog();
    }

    private SelfCheckSheet() {}

    public static Dialog show(
            Activity activity,
            UiTheme theme,
            SelfCheckDiagnostics.Report report,
            ActionCallbacks callbacks) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed() || report == null) {
            return null;
        }

        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);

        // Header row: icon + title + overall status badge
        LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        int overallColor = report.failCount > 0
            ? theme.danger
            : (report.warnCount > 0 ? theme.warn : theme.success);
        int overallBg = report.failCount > 0
            ? theme.dangerBg
            : (report.warnCount > 0 ? theme.warnBg : theme.successBg);

        ImageView headerIcon = new ImageView(activity);
        headerIcon.setImageDrawable(CarBridgeIcons.create(
            activity,
            report.failCount > 0 ? CarBridgeIcons.Kind.SHIELD : CarBridgeIcons.Kind.CHECK_CIRCLE,
            22, overallColor));
        LinearLayout.LayoutParams hiLp = new LinearLayout.LayoutParams(
            UiTheme.dp(activity, 22), UiTheme.dp(activity, 22));
        hiLp.rightMargin = UiTheme.dp(activity, 8);
        header.addView(headerIcon, hiLp);

        header.addView(theme.label(activity, "连接体检与自助排障", 17, theme.textPrimary, 700),
            new LinearLayout.LayoutParams(0, -2, 1f));

        String badgeText = report.failCount > 0
            ? (report.failCount + " 项待修")
            : (report.warnCount > 0 ? (report.warnCount + " 项建议") : "全部就绪");
        header.addView(theme.badge(activity, badgeText, overallBg, overallColor));
        body.addView(header);

        TextView summaryTitle = theme.label(activity, report.overallTitle, 14, overallColor, 600);
        summaryTitle.setPadding(0, UiTheme.dp(activity, 10), 0, UiTheme.dp(activity, 2));
        body.addView(summaryTitle);

        TextView summarySub = theme.label(activity, report.overallSubtitle, 12, theme.textSecondary, 400);
        summarySub.setPadding(0, 0, 0, UiTheme.dp(activity, 12));
        body.addView(summarySub);

        final Dialog[] holder = new Dialog[1];

        // Items card
        LinearLayout listCard = new LinearLayout(activity);
        listCard.setOrientation(LinearLayout.VERTICAL);
        listCard.setBackground(theme.roundedBg(activity, theme.surfaceLow, Color.TRANSPARENT, 0, 16));
        int cp = UiTheme.dp(activity, 6);
        listCard.setPadding(cp, cp, cp, cp);

        for (int i = 0; i < report.items.size(); i++) {
            final SelfCheckDiagnostics.CheckItem item = report.items.get(i);
            if (i > 0) {
                listCard.addView(theme.divider(activity));
            }
            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(
                UiTheme.dp(activity, 10), UiTheme.dp(activity, 10),
                UiTheme.dp(activity, 10), UiTheme.dp(activity, 10));

            int dotColor = item.severity == SelfCheckDiagnostics.Severity.ACTION_REQUIRED
                ? theme.danger
                : (item.severity == SelfCheckDiagnostics.Severity.WARN ? theme.warn : theme.success);
            View dot = new View(activity);
            dot.setBackground(theme.roundedBg(activity, dotColor, Color.TRANSPARENT, 0, 99));
            LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(
                UiTheme.dp(activity, 8), UiTheme.dp(activity, 8));
            dLp.rightMargin = UiTheme.dp(activity, 10);
            row.addView(dot, dLp);

            LinearLayout col = new LinearLayout(activity);
            col.setOrientation(LinearLayout.VERTICAL);
            col.addView(theme.label(activity, item.title, 13, theme.textPrimary, 600));
            TextView detailTv = theme.label(activity, item.detail, 12, theme.textSecondary, 400);
            detailTv.setLineSpacing(UiTheme.dp(activity, 2), 1f);
            detailTv.setPadding(0, UiTheme.dp(activity, 2), 0, 0);
            col.addView(detailTv);
            row.addView(col, new LinearLayout.LayoutParams(0, -2, 1f));

            if (item.actionKind != SelfCheckDiagnostics.ActionKind.NONE && !item.actionLabel.isEmpty()) {
                int pillBg = item.severity == SelfCheckDiagnostics.Severity.ACTION_REQUIRED
                    ? theme.dangerBg
                    : (item.severity == SelfCheckDiagnostics.Severity.WARN ? theme.warnBg : theme.secondaryContainer);
                int pillFg = item.severity == SelfCheckDiagnostics.Severity.ACTION_REQUIRED
                    ? theme.danger
                    : (item.severity == SelfCheckDiagnostics.Severity.WARN ? theme.warn : theme.onSecondaryContainer);
                TextView actionPill = theme.label(activity, item.actionLabel, 12, pillFg, 600);
                actionPill.setSingleLine(true);
                actionPill.setEllipsize(TextUtils.TruncateAt.END);
                actionPill.setBackground(theme.rippleBg(activity, pillBg, Color.TRANSPARENT, 0, 99));
                actionPill.setPadding(
                    UiTheme.dp(activity, 12), UiTheme.dp(activity, 6),
                    UiTheme.dp(activity, 12), UiTheme.dp(activity, 6));
                actionPill.setOnClickListener(v -> {
                    if (holder[0] != null) holder[0].dismiss();
                    if (callbacks != null) callbacks.onAction(item.actionKind);
                });
                LinearLayout.LayoutParams aLp = new LinearLayout.LayoutParams(-2, -2);
                aLp.leftMargin = UiTheme.dp(activity, 10);
                row.addView(actionPill, aLp);
            }

            listCard.addView(row, new LinearLayout.LayoutParams(-1, -2));
        }
        body.addView(listCard, new LinearLayout.LayoutParams(-1, -2));

        // Footer actions
        Button copyBtn = theme.primaryButton(activity, "复制脱敏体检报告（发 Issue）");
        copyBtn.setOnClickListener(v -> {
            try {
                ClipboardManager cm = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("CarBridge Self Check", report.sanitizedIssueText));
                    Toast.makeText(activity, "已复制脱敏体检报告", Toast.LENGTH_SHORT).show();
                }
            } catch (Throwable ignored) {}
        });
        LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(activity, 48));
        cbLp.topMargin = UiTheme.dp(activity, 14);
        body.addView(copyBtn, cbLp);

        LinearLayout footerRow = new LinearLayout(activity);
        footerRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams frLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(activity, 44));
        frLp.topMargin = UiTheme.dp(activity, 8);

        Button exportBtn = theme.tonalButton(activity, "导出最近日志");
        exportBtn.setOnClickListener(v -> {
            if (holder[0] != null) holder[0].dismiss();
            if (callbacks != null) callbacks.onExportLog();
        });
        LinearLayout.LayoutParams exLp = new LinearLayout.LayoutParams(0, -1, 1f);
        exLp.rightMargin = UiTheme.dp(activity, 8);
        footerRow.addView(exportBtn, exLp);

        Button closeBtn = theme.tonalButton(activity, "关闭");
        closeBtn.setOnClickListener(v -> {
            if (holder[0] != null) holder[0].dismiss();
        });
        footerRow.addView(closeBtn, new LinearLayout.LayoutParams(0, -1, 1f));
        body.addView(footerRow, frLp);

        holder[0] = BottomSheetDialogHelper.showCustom(activity, theme, body);
        return holder[0];
    }
}
