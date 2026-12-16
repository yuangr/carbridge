// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.ui;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

import dev.carbridge.probe.data.CarBridgeEngine;
import dev.carbridge.probe.data.RemoteProfileUpdater;
import dev.carbridge.probe.domain.HeadunitProfileRegistry;

/**
 * Theme-aware bottom sheet allowing the user to pick Auto-Detect or a specific wireless CarPlay
 * headunit brand/model profile without breaking BMW verified defaults.
 */
public final class HeadunitProfilePickerSheet {

    private HeadunitProfilePickerSheet() {}

    public static void show(Activity host, UiTheme theme, CarBridgeEngine engine, Runnable onChanged) {
        if (host == null || host.isFinishing() || host.isDestroyed() || engine == null) return;

        final String selectedPref = engine.getSelectedHeadunitProfileId();
        final boolean isAutoSelected = HeadunitProfileRegistry.PROFILE_AUTO.equalsIgnoreCase(selectedPref);
        final HeadunitProfileRegistry.HeadunitProfile effective = engine.getEffectiveHeadunitProfile();

        LinearLayout body = new LinearLayout(host);
        body.setOrientation(LinearLayout.VERTICAL);

        body.addView(theme.label(host, "选择车型适配方案", 18, theme.textPrimary, 700));
        TextView intro = theme.label(host,
            "默认「自动识别」会根据车辆蓝牙名称自动匹配合适方案；家里有多台车时会自动分开保存记录。",
            12, theme.textSecondary, 400);
        intro.setLineSpacing(UiTheme.dp(host, 2), 1f);
        intro.setPadding(0, UiTheme.dp(host, 4), 0, UiTheme.dp(host, 12));
        body.addView(intro);

        final Dialog[] holder = new Dialog[1];

        // Auto-detect card at top
        LinearLayout autoCard = new LinearLayout(host);
        autoCard.setOrientation(LinearLayout.HORIZONTAL);
        autoCard.setGravity(Gravity.CENTER_VERTICAL);
        autoCard.setBackground(theme.rippleBg(
            host,
            isAutoSelected ? theme.primaryContainer : theme.surfaceLow,
            Color.TRANSPARENT,
            0, 16));
        autoCard.setPadding(UiTheme.dp(host, 14), UiTheme.dp(host, 12), UiTheme.dp(host, 14), UiTheme.dp(host, 12));

        LinearLayout autoTexts = new LinearLayout(host);
        autoTexts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout autoTitleRow = new LinearLayout(host);
        autoTitleRow.setOrientation(LinearLayout.HORIZONTAL);
        autoTitleRow.setGravity(Gravity.CENTER_VERTICAL);
        autoTitleRow.addView(theme.label(host, "自动识别（推荐）", 14,
            isAutoSelected ? theme.primary : theme.textPrimary, 700));
        TextView recBadge = theme.badge(host, "智能匹配", theme.successBg, theme.success);
        LinearLayout.LayoutParams rbLp = new LinearLayout.LayoutParams(-2, -2);
        rbLp.leftMargin = UiTheme.dp(host, 6);
        autoTitleRow.addView(recBadge, rbLp);
        autoTexts.addView(autoTitleRow);

        TextView autoSub = theme.label(host,
            "当前生效：" + effective.displayName + (effective.verified ? "（已实测）" : ""),
            11, theme.textSecondary, 400);
        autoSub.setPadding(0, UiTheme.dp(host, 3), 0, 0);
        autoTexts.addView(autoSub);
        autoCard.addView(autoTexts, new LinearLayout.LayoutParams(0, -2, 1f));
        autoCard.addView(theme.label(host, isAutoSelected ? "●" : "", 14, theme.primary, 700));

        autoCard.setOnClickListener(v -> {
            engine.setSelectedHeadunitProfileId(HeadunitProfileRegistry.PROFILE_AUTO);
            if (holder[0] != null) holder[0].dismiss();
            Toast.makeText(host, "已切换为：自动识别车机型号", Toast.LENGTH_SHORT).show();
            if (onChanged != null) onChanged.run();
        });

        LinearLayout.LayoutParams acLp = new LinearLayout.LayoutParams(-1, -2);
        acLp.bottomMargin = UiTheme.dp(host, 12);
        body.addView(autoCard, acLp);

        // Built-in profiles list card
        LinearLayout listCard = new LinearLayout(host);
        listCard.setOrientation(LinearLayout.VERTICAL);
        listCard.setBackground(theme.roundedBg(host, theme.surfaceLow, Color.TRANSPARENT, 0, 16));
        int cp = UiTheme.dp(host, 6);
        listCard.setPadding(cp, cp, cp, cp);

        List<HeadunitProfileRegistry.HeadunitProfile> profiles = HeadunitProfileRegistry.loadBuiltInProfiles();
        for (int i = 0; i < profiles.size(); i++) {
            final HeadunitProfileRegistry.HeadunitProfile p = profiles.get(i);
            boolean selected = !isAutoSelected && p.id.equalsIgnoreCase(selectedPref);
            if (i > 0) {
                listCard.addView(theme.divider(host));
            }

            LinearLayout row = new LinearLayout(host);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(UiTheme.dp(host, 54));
            row.setPadding(UiTheme.dp(host, 10), UiTheme.dp(host, 8), UiTheme.dp(host, 10), UiTheme.dp(host, 8));
            row.setBackground(theme.rippleBg(
                host, selected ? theme.navActivePill : Color.TRANSPARENT, Color.TRANSPARENT, 0, 12));

            LinearLayout texts = new LinearLayout(host);
            texts.setOrientation(LinearLayout.VERTICAL);

            LinearLayout titleRow = new LinearLayout(host);
            titleRow.setOrientation(LinearLayout.HORIZONTAL);
            titleRow.setGravity(Gravity.CENTER_VERTICAL);
            TextView nameTv = theme.label(host, p.displayName, 13,
                selected ? theme.primary : theme.textPrimary, selected ? 700 : 600);
            titleRow.addView(nameTv, new LinearLayout.LayoutParams(0, -2, 1f));

            TextView badge = theme.badge(host,
                p.verified ? "已实测" : "社区适配",
                p.verified ? theme.successBg : theme.card,
                p.verified ? theme.success : theme.textSecondary);
            LinearLayout.LayoutParams bgLp = new LinearLayout.LayoutParams(-2, -2);
            bgLp.leftMargin = UiTheme.dp(host, 6);
            titleRow.addView(badge, bgLp);
            texts.addView(titleRow);

            if (!p.modelSubtitle.isEmpty()) {
                TextView subTv = theme.label(host, p.modelSubtitle, 11, theme.textSecondary, 400);
                subTv.setPadding(0, UiTheme.dp(host, 2), 0, 0);
                texts.addView(subTv);
            }

            row.addView(texts, new LinearLayout.LayoutParams(0, -2, 1f));
            TextView dot = theme.label(host, selected ? "●" : "", 14, theme.primary, 700);
            LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(-2, -2);
            dLp.leftMargin = UiTheme.dp(host, 8);
            row.addView(dot, dLp);

            row.setOnClickListener(v -> {
                engine.setSelectedHeadunitProfileId(p.id);
                if (holder[0] != null) holder[0].dismiss();
                Toast.makeText(host, "已切换车型配置：" + p.displayName, Toast.LENGTH_SHORT).show();
                if (onChanged != null) onChanged.run();
            });
            listCard.addView(row, new LinearLayout.LayoutParams(-1, -2));
        }

        LinearLayout.LayoutParams lcLp = new LinearLayout.LayoutParams(-1, -2);
        lcLp.bottomMargin = UiTheme.dp(host, 12);
        body.addView(listCard, lcLp);

        Button syncBtn = theme.tonalButton(host,
            HeadunitProfileRegistry.isUsingRemoteProfiles()
                ? ("在线更新车机档案（已同步 " + profiles.size() + " 套）")
                : ("在线更新车机档案（当前内置 " + profiles.size() + " 套）"));
        syncBtn.setOnClickListener(v -> {
            syncBtn.setEnabled(false);
            syncBtn.setText("正在拉取最新车机档案...");
            RemoteProfileUpdater.fetchAndApplyAsync(host, res -> {
                if (host.isFinishing() || host.isDestroyed()) return;
                Toast.makeText(host, res.message, Toast.LENGTH_SHORT).show();
                if (res.ok) {
                    if (holder[0] != null) holder[0].dismiss();
                    if (onChanged != null) onChanged.run();
                    show(host, theme, engine, onChanged);
                } else {
                    syncBtn.setEnabled(true);
                    syncBtn.setText("在线更新车机档案");
                }
            });
        });
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(host, 44));
        sbLp.bottomMargin = UiTheme.dp(host, 8);
        body.addView(syncBtn, sbLp);

        Button closeBtn = theme.capsuleButton(
            host, "关闭", Color.TRANSPARENT, Color.TRANSPARENT, theme.textSecondary, 42);
        closeBtn.setOnClickListener(v -> {
            if (holder[0] != null) holder[0].dismiss();
        });
        body.addView(closeBtn, new LinearLayout.LayoutParams(-1, UiTheme.dp(host, 42)));

        holder[0] = BottomSheetDialogHelper.showCustom(host, theme, body);
    }
}
