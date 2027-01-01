// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.ui;

import android.Manifest;
import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import dev.carbridge.probe.data.BuiltinAdbEngine;
import dev.carbridge.probe.data.BuiltinAdbKeyStore;
import dev.carbridge.probe.data.CarDisplayController;
import dev.carbridge.probe.data.CarDisplayProtocol;
import dev.carbridge.probe.data.CarPlayAccessibilityService;
import dev.carbridge.probe.data.ShizukuClient;
import dev.carbridge.probe.data.WifiEndpointManager;

/**
 * Unified consumer wizard for CarBridge's VirtualDisplay privilege engine:
 * Apple CarPlay Minimalist state-aware progressive disclosure prioritizing the built-in
 * zero-Shizuku Wireless ADB pairing &amp; auto-recovery flow, with collapsible manual/fallback options.
 */
public final class ShizukuWizardDialog {

    private ShizukuWizardDialog() {}

    public static void show(Activity activity, UiTheme theme) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;

        boolean daemon = CarDisplayController.isDaemonConnected();
        boolean daemonOutdated = daemon && CarDisplayController.isDaemonProtocolOutdated();
        boolean daemonReady = daemon && !daemonOutdated;
        boolean canSelfUpgrade = daemonOutdated && CarDisplayController.supportsDaemonSelfUpgrade();
        boolean paired = BuiltinAdbEngine.isPaired(activity);
        boolean hasSecure = BuiltinAdbEngine.hasWriteSecureSettings(activity);
        boolean wifiOn = WifiEndpointManager.inspectWifi(activity).isConnected;
        boolean adbWifiOn = BuiltinAdbEngine.isAdbWifiCurrentlyOn(activity);

        boolean shzInstalled = ShizukuClient.isShizukuInstalled(activity);
        boolean shzRunning = ShizukuClient.isBinderAlive();
        boolean shzPerm = shzRunning && (ShizukuClient.isPermissionGranted() || ShizukuClient.checkSelfPermission());

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.TRANSPARENT);
        int pad = UiTheme.dp(activity, 2);
        root.setPadding(pad, UiTheme.dp(activity, 4), pad, pad);

        // Header with vector icon
        LinearLayout headerRow = new LinearLayout(activity);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);
        ImageView heroIcon = new ImageView(activity);
        heroIcon.setImageDrawable(CarBridgeIcons.create(
            activity, CarBridgeIcons.Kind.DISPLAY, 22,
            daemonReady ? theme.success : (daemonOutdated ? theme.warn : theme.primary)));
        LinearLayout iconPill = new LinearLayout(activity);
        iconPill.setGravity(Gravity.CENTER);
        iconPill.setBackground(theme.roundedBg(
            activity, daemonReady ? theme.successBg : (daemonOutdated ? theme.warnBg : theme.heroBg),
            Color.TRANSPARENT, 0, 12));
        iconPill.addView(heroIcon, new LinearLayout.LayoutParams(UiTheme.dp(activity, 22), UiTheme.dp(activity, 22)));
        LinearLayout.LayoutParams ipLp = new LinearLayout.LayoutParams(UiTheme.dp(activity, 40), UiTheme.dp(activity, 40));
        ipLp.rightMargin = UiTheme.dp(activity, 12);
        headerRow.addView(iconPill, ipLp);

        LinearLayout headerTexts = new LinearLayout(activity);
        headerTexts.setOrientation(LinearLayout.VERTICAL);
        headerTexts.addView(theme.label(activity, "独立虚拟屏引擎", 19, theme.textPrimary, true));
        headerTexts.addView(theme.label(activity, "免 Shizuku · 一次无线调试配对即可自动唤醒", 12, theme.textSecondary, false));
        headerRow.addView(headerTexts, new LinearLayout.LayoutParams(0, -2, 1f));
        LinearLayout.LayoutParams hrLp = new LinearLayout.LayoutParams(-1, -2);
        hrLp.bottomMargin = UiTheme.dp(activity, 14);
        root.addView(headerRow, hrLp);

        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(-1, -2);
        cardLp.bottomMargin = UiTheme.dp(activity, 12);

        // --- Card 1: Engine Status Overview ---
        boolean autoReadReady = CarPlayAccessibilityService.isServiceEnabled();
        LinearLayout statusCard = theme.card(activity, 14);
        statusCard.addView(createStatusRow(
            activity, theme, "无障碍自动读码（前置）",
            autoReadReady ? "已开启" : "建议先开启",
            autoReadReady ? theme.successBg : theme.warnBg,
            autoReadReady ? theme.success : theme.warn));
        statusCard.addView(theme.divider(activity));
        statusCard.addView(createStatusRow(
            activity, theme, "无线调试配对",
            paired ? "已配对" : "未配对",
            paired ? theme.successBg : theme.warnBg,
            paired ? theme.success : theme.warn));
        statusCard.addView(theme.divider(activity));
        statusCard.addView(createStatusRow(
            activity, theme, "自启权限 (WRITE_SECURE)",
            hasSecure ? "已持有" : "激活后授予",
            hasSecure ? theme.successBg : theme.elevated,
            hasSecure ? theme.success : theme.textSecondary));
        statusCard.addView(theme.divider(activity));
        statusCard.addView(createStatusRow(
            activity, theme, "虚拟屏引擎状态",
            daemonReady
                ? ("运行中 · UID " + CarDisplayController.getDaemonUid()
                    + " (v" + CarDisplayController.getDaemonProtocolVersion() + ")")
                : (daemonOutdated
                    ? ("旧版待升级 (v" + CarDisplayController.getDaemonProtocolVersion()
                        + " → v" + CarDisplayProtocol.PROTOCOL_VERSION + ")")
                    : "未启动"),
            daemonReady ? theme.successBg : theme.warnBg,
            daemonReady ? theme.success : theme.warn));

        if (!wifiOn && !daemonReady && !canSelfUpgrade) {
            String wifiMsg = daemonOutdated
                ? "当前未连接 Wi-Fi：本次从旧版引擎升级需要先连一下任意 Wi-Fi（家中 Wi-Fi 或车机热点均可，无需外网）。升级到新版后，今后更新 App 将支持无 Wi-Fi 静默自升级。"
                : "当前未连接 Wi-Fi：Android 系统要求连接任意 Wi-Fi（家中 Wi-Fi 或车机无线热点均可，无需外网）后才能开启无线调试。";
            TextView wifiWarn = theme.label(activity,
                wifiMsg,
                12, theme.warn, false);
            wifiWarn.setBackground(theme.roundedBg(activity, theme.warnBg, Color.TRANSPARENT, 0, 12));
            wifiWarn.setPadding(UiTheme.dp(activity, 12), UiTheme.dp(activity, 8), UiTheme.dp(activity, 12), UiTheme.dp(activity, 8));
            LinearLayout.LayoutParams wwLp = new LinearLayout.LayoutParams(-1, -2);
            wwLp.topMargin = UiTheme.dp(activity, 10);
            statusCard.addView(wifiWarn, wwLp);

            Button wifiSettingsBtn = theme.tonalButton(activity, "前往连接 Wi-Fi");
            wifiSettingsBtn.setOnClickListener(v -> {
                try {
                    activity.startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS));
                } catch (Throwable ignored) {}
            });
            LinearLayout.LayoutParams wsLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(activity, 42));
            wsLp.topMargin = UiTheme.dp(activity, 8);
            statusCard.addView(wifiSettingsBtn, wsLp);
        }

        String lastNote = !daemonReady ? BuiltinAdbKeyStore.getLastStatusNote(activity) : "";
        TextView feedbackTv = theme.label(activity, lastNote, 12, theme.warn, false);
        feedbackTv.setPadding(UiTheme.dp(activity, 2), UiTheme.dp(activity, 8), UiTheme.dp(activity, 2), 0);
        feedbackTv.setVisibility(lastNote.isEmpty() ? View.GONE : View.VISIBLE);
        statusCard.addView(feedbackTv);

        boolean isSamsungDevice = android.os.Build.MANUFACTURER != null
            && "samsung".equalsIgnoreCase(android.os.Build.MANUFACTURER.trim());
        boolean isAndroid16Plus = android.os.Build.VERSION.SDK_INT >= 36;
        if (isSamsungDevice || isAndroid16Plus) {
            StringBuilder oemTip = new StringBuilder();
            if (isSamsungDevice) {
                oemTip.append("三星 OneUI 稳定建议：请在系统设置中关闭「自动拦截程序 (Auto Blocker)」，开发者选项默认 USB 配置设为「仅充电」，并将本应用加入电池「从不休眠的应用」，防止息屏或切网时无线调试守护进程被回收。");
            }
            if (isAndroid16Plus) {
                if (oemTip.length() > 0) oemTip.append("\n");
                oemTip.append("Android 16/17 提示：若无线配对无响应，请在系统应用权限中确认已允许「本地网络访问 (Local Network Access)」。");
            }
            TextView oemTipTv = theme.label(activity, oemTip.toString(), 11, theme.textSecondary, false);
            oemTipTv.setBackground(theme.roundedBg(activity, theme.elevated, Color.TRANSPARENT, 0, 10));
            oemTipTv.setPadding(UiTheme.dp(activity, 10), UiTheme.dp(activity, 8), UiTheme.dp(activity, 10), UiTheme.dp(activity, 8));
            LinearLayout.LayoutParams tipLp = new LinearLayout.LayoutParams(-1, -2);
            tipLp.topMargin = UiTheme.dp(activity, 8);
            statusCard.addView(oemTipTv, tipLp);
        }

        root.addView(statusCard, cardLp);

        final Dialog[] holder = new Dialog[1];

        // --- Card 2: Built-in Zero-Shizuku Activation & Guided Pairing ---
        LinearLayout primaryCard = theme.card(activity, 14);
        String primaryTitle;
        if (daemonReady) {
            primaryTitle = hasSecure ? "引擎已在线 · 可按需重新配对" : "引擎已在线 · 建议补全自启权限";
        } else if (canSelfUpgrade) {
            primaryTitle = "一键静默升级虚拟屏引擎";
        } else if (paired) {
            primaryTitle = daemonOutdated ? "一键升级虚拟屏引擎" : "一键唤醒内置引擎";
        } else {
            primaryTitle = "首次无线调试配对（约 15 秒）";
        }
        primaryCard.addView(theme.label(
            activity,
            primaryTitle,
            15, theme.textPrimary, true));

        if (daemonOutdated && !paired && !canSelfUpgrade) {
            TextView outdatedHint = theme.label(activity,
                "后台仍在运行旧版引擎，且本机尚未保存无线调试配对。请按下方步骤完成一次约 15 秒的无线配对（若用电脑或备用 Shizuku 也可在最下方卡片直接升级），完成后今后更新 App 将自动升级，无需再次配对。",
                12, theme.textSecondary, false);
            outdatedHint.setPadding(0, UiTheme.dp(activity, 6), 0, UiTheme.dp(activity, 4));
            primaryCard.addView(outdatedHint);
        }

        if (canSelfUpgrade) {
            Button selfUpgradeBtn = theme.primaryButton(activity, "一键静默升级虚拟屏引擎");
            selfUpgradeBtn.setCompoundDrawablesRelativeWithIntrinsicBounds(
                CarBridgeIcons.create(activity, CarBridgeIcons.Kind.BOLT, 18, theme.onPrimary), null, null, null);
            selfUpgradeBtn.setCompoundDrawablePadding(UiTheme.dp(activity, 8));
            selfUpgradeBtn.setOnClickListener(v -> {
                selfUpgradeBtn.setEnabled(false);
                selfUpgradeBtn.setText("正在静默升级虚拟屏引擎...");
                CarDisplayController.selfUpgradeDaemonAsync(activity, true, ok -> {
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    selfUpgradeBtn.setEnabled(true);
                    selfUpgradeBtn.setText("一键静默升级虚拟屏引擎");
                    if (ok) {
                        Toast.makeText(activity, "虚拟屏引擎已升级至新版", Toast.LENGTH_SHORT).show();
                        if (holder[0] != null) holder[0].dismiss();
                    } else {
                        String msg = "静默升级未完成，可尝试连 Wi-Fi 后通过下方无线调试或备用 Shizuku 升级";
                        Toast.makeText(activity, msg, Toast.LENGTH_LONG).show();
                        feedbackTv.setText(msg);
                        feedbackTv.setVisibility(View.VISIBLE);
                    }
                });
            });
            LinearLayout.LayoutParams suLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(activity, 48));
            suLp.topMargin = UiTheme.dp(activity, 10);
            suLp.bottomMargin = UiTheme.dp(activity, 10);
            primaryCard.addView(selfUpgradeBtn, suLp);
        } else if (paired && !daemonReady) {
            final String autoBtnText = daemonOutdated
                ? ("一键自动升级虚拟屏引擎 (v" + CarDisplayController.getDaemonProtocolVersion()
                    + " → v" + CarDisplayProtocol.PROTOCOL_VERSION + ")")
                : "一键自动激活虚拟屏引擎";
            Button autoBtn = theme.primaryButton(activity, autoBtnText);
            autoBtn.setCompoundDrawablesRelativeWithIntrinsicBounds(
                CarBridgeIcons.create(activity, CarBridgeIcons.Kind.BOLT, 18, theme.onPrimary), null, null, null);
            autoBtn.setCompoundDrawablePadding(UiTheme.dp(activity, 8));
            autoBtn.setOnClickListener(v -> {
                autoBtn.setEnabled(false);
                autoBtn.setText(daemonOutdated ? "正在升级虚拟屏引擎至新版..." : "正在静默唤醒并启动引擎...");
                BuiltinAdbEngine.autoActivateDaemonAsync(activity, true, res -> {
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    autoBtn.setEnabled(true);
                    autoBtn.setText(autoBtnText);
                    Toast.makeText(activity, res.message, Toast.LENGTH_LONG).show();
                    if (res.daemonConnected && !CarDisplayController.isDaemonProtocolOutdated() && holder[0] != null) {
                        holder[0].dismiss();
                    } else {
                        feedbackTv.setText(res.message);
                        feedbackTv.setVisibility(View.VISIBLE);
                    }
                });
            });
            LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(activity, 48));
            btnLp.topMargin = UiTheme.dp(activity, 10);
            btnLp.bottomMargin = UiTheme.dp(activity, 10);
            primaryCard.addView(autoBtn, btnLp);

            if (!hasSecure && !adbWifiOn) {
                Button adbSwitchBtn = theme.tonalButton(activity, "前往开启系统「无线调试」开关");
                adbSwitchBtn.setOnClickListener(v -> {
                    Toast.makeText(activity,
                        "请在「开发者选项」中开启「无线调试」开关后返回点击一键升级/激活",
                        Toast.LENGTH_LONG).show();
                    openDevSettings(activity);
                });
                LinearLayout.LayoutParams asLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(activity, 42));
                asLp.bottomMargin = UiTheme.dp(activity, 10);
                primaryCard.addView(adbSwitchBtn, asLp);
            }
        } else if (daemonReady && !hasSecure) {
            Button grantBtn = theme.primaryButton(activity, "立即授予自启权限并读取蓝牙");
            grantBtn.setOnClickListener(v -> {
                if (holder[0] != null) holder[0].dismiss();
                ProjectionModeHelper.runOneClickSilentGrant(activity, theme, null);
            });
            LinearLayout.LayoutParams gLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(activity, 46));
            gLp.topMargin = UiTheme.dp(activity, 10);
            gLp.bottomMargin = UiTheme.dp(activity, 10);
            primaryCard.addView(grantBtn, gLp);
        }

        if (!autoReadReady && !daemonReady) {
            LinearLayout accPreBox = new LinearLayout(activity);
            accPreBox.setOrientation(LinearLayout.VERTICAL);
            accPreBox.setBackground(theme.roundedBg(activity, theme.surfaceLow, Color.TRANSPARENT, 0, 12));
            int ap = UiTheme.dp(activity, 12);
            accPreBox.setPadding(ap, ap, ap, ap);
            accPreBox.addView(theme.label(activity,
                "前置推荐 · 先开启无障碍（自动读 6 位配对码）", 13, theme.textPrimary, true));
            TextView apSub = theme.label(activity,
                "开启后无线配对可自动识别弹窗里的 6 位码；若开关呈灰色，点下方按钮进应用详情右上角 ⋮ 允许受限设置。",
                12, theme.textSecondary, false);
            apSub.setPadding(0, UiTheme.dp(activity, 4), 0, UiTheme.dp(activity, 8));
            accPreBox.addView(apSub);

            Button accFirstBtn = theme.tonalButton(activity, "去开启无障碍（CarBridge 触控服务）");
            accFirstBtn.setOnClickListener(v -> {
                Toast.makeText(activity,
                    "请开启【CarBridge 触控服务】后返回继续无线配对",
                    Toast.LENGTH_LONG).show();
                try {
                    activity.startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                } catch (Throwable ignored) {}
            });
            accPreBox.addView(accFirstBtn, new LinearLayout.LayoutParams(-1, UiTheme.dp(activity, 44)));

            Button accUnlockBtn = theme.capsuleButton(
                activity, "开关灰显？打开应用详情「允许受限设置」",
                Color.TRANSPARENT, Color.TRANSPARENT, theme.primary, 36);
            accUnlockBtn.setTextSize(12);
            accUnlockBtn.setOnClickListener(v -> {
                Toast.makeText(activity,
                    "请点右上角 ⋮ →「允许受限设置」，验证后返回即可开启无障碍",
                    Toast.LENGTH_LONG).show();
                try {
                    Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", activity.getPackageName(), null));
                    activity.startActivity(i);
                } catch (Throwable ignored) {}
            });
            LinearLayout.LayoutParams auLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(activity, 36));
            auLp.topMargin = UiTheme.dp(activity, 4);
            accPreBox.addView(accUnlockBtn, auLp);

            LinearLayout.LayoutParams abLp = new LinearLayout.LayoutParams(-1, -2);
            abLp.topMargin = UiTheme.dp(activity, 8);
            abLp.bottomMargin = UiTheme.dp(activity, 8);
            primaryCard.addView(accPreBox, abLp);
        }

        boolean collapsePairing = paired || daemonReady;
        LinearLayout pairingContainer = new LinearLayout(activity);
        pairingContainer.setOrientation(LinearLayout.VERTICAL);
        if (collapsePairing) {
            pairingContainer.setVisibility(View.GONE);
            primaryCard.addView(theme.divider(activity));
            String pairingToggleTitle = daemonReady
                ? (paired ? "重新无线调试配对（按需）" : "完成无线调试配对（断连后可自动唤醒）")
                : "若无法自动唤醒/升级，点此重新配对";
            primaryCard.addView(createCollapseHeader(
                activity, theme, pairingToggleTitle, false, pairingContainer));
        }

        // Clean 4-step numbered guide (foreground mDNS port auto-capture + optional Accessibility auto-read)
        if (autoReadReady && !daemonReady) {
            TextView autoTag = theme.label(activity,
                "已开启无障碍自动识别：打开系统配对弹窗后将自动尝试读取 6 位配对码与端口（若系统屏蔽则自动退回通知栏仅输 6 位码）",
                12, theme.success, false);
            autoTag.setBackground(theme.roundedBg(activity, theme.successBg, Color.TRANSPARENT, 0, 12));
            autoTag.setPadding(UiTheme.dp(activity, 12), UiTheme.dp(activity, 8), UiTheme.dp(activity, 12), UiTheme.dp(activity, 8));
            LinearLayout.LayoutParams atLp = new LinearLayout.LayoutParams(-1, -2);
            atLp.topMargin = UiTheme.dp(activity, 8);
            pairingContainer.addView(autoTag, atLp);
        }

        LinearLayout stepsBox = new LinearLayout(activity);
        stepsBox.setOrientation(LinearLayout.VERTICAL);
        stepsBox.setPadding(0, UiTheme.dp(activity, 8), 0, UiTheme.dp(activity, 10));
        stepsBox.addView(createStepLine(activity, theme, "1", "点下方按钮启动后台端口监听并跳转「开发者选项」"));
        stepsBox.addView(createStepLine(activity, theme, "2",
            "【推荐】先将「默认 USB 配置」设为「仅充电」（如有「仅调试」也可），避免切换 Wi-Fi 或连接电脑后需重新授权"));
        stepsBox.addView(createStepLine(activity, theme, "3", "打开「无线调试」→「使用配对码配对设备」（保持弹窗）"));
        stepsBox.addView(createStepLine(activity, theme, "4",
            autoReadReady
                ? "等待自动配对完成；若未自动触发则下拉通知仅输入 6 位码（免填端口）"
                : "下拉通知栏点「输入 6 位配对码」发送即可（端口自动捕获，免记端口）"));
        pairingContainer.addView(stepsBox);

        Button guidedPairBtn = paired
            ? theme.tonalButton(activity, "重新无线调试配对（通知栏填码）")
            : theme.primaryButton(activity, "开始无线调试配对（通知栏填码）");
        guidedPairBtn.setOnClickListener(v -> {
            if (Build.VERSION.SDK_INT >= 33
                    && activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(activity, "请先允许通知权限，以便在通知栏填写配对码", Toast.LENGTH_LONG).show();
                activity.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 12);
                return;
            }
            BuiltinAdbEngine.startPairingAssistant(activity);
            Toast.makeText(activity,
                "通知栏助手已就绪！请打开「无线调试 → 使用配对码配对」并下拉通知填码",
                Toast.LENGTH_LONG).show();
            openDevSettings(activity);
        });
        LinearLayout.LayoutParams gpLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(activity, 46));
        gpLp.bottomMargin = UiTheme.dp(activity, 8);
        pairingContainer.addView(guidedPairBtn, gpLp);

        // Collapsible manual/split-screen pairing form
        pairingContainer.addView(theme.divider(activity));
        LinearLayout manualBody = new LinearLayout(activity);
        manualBody.setOrientation(LinearLayout.VERTICAL);
        manualBody.setVisibility(View.GONE);
        manualBody.setPadding(0, UiTheme.dp(activity, 6), 0, 0);

        LinearLayout manualHeader = createCollapseHeader(
            activity, theme, "分屏 / 手动输入配对码", false, manualBody);
        pairingContainer.addView(manualHeader);

        LinearLayout manualRow = new LinearLayout(activity);
        manualRow.setOrientation(LinearLayout.HORIZONTAL);

        EditText codeEt = createStyledInput(activity, theme, "6位配对码");
        EditText portEt = createStyledInput(activity, theme, "端口(可空)");
        BuiltinAdbEngine.Endpoint ep = BuiltinAdbEngine.getLastDiscoveredPairingEndpoint();
        if (ep != null) {
            portEt.setText(String.valueOf(ep.port));
        }

        LinearLayout.LayoutParams codeLp = new LinearLayout.LayoutParams(0, UiTheme.dp(activity, 44), 1.3f);
        codeLp.rightMargin = UiTheme.dp(activity, 8);
        manualRow.addView(codeEt, codeLp);
        manualRow.addView(portEt, new LinearLayout.LayoutParams(0, UiTheme.dp(activity, 44), 1f));
        manualBody.addView(manualRow);

        Button manualPairBtn = theme.tonalButton(activity, "提交配对并激活");
        manualPairBtn.setOnClickListener(v -> {
            String code = codeEt.getText().toString().trim();
            String portStr = portEt.getText().toString().trim();
            int manualPort = 0;
            if (!portStr.isEmpty()) {
                try { manualPort = Integer.parseInt(portStr); } catch (NumberFormatException ignored) {}
            }
            String localIp = WifiEndpointManager.inspectWifi(activity).localIp;
            String manualHost = manualPort > 0
                ? ((localIp != null && !localIp.isEmpty()) ? localIp : "127.0.0.1")
                : null;
            manualPairBtn.setEnabled(false);
            manualPairBtn.setText("正在握手配对并启动引擎...");
            BuiltinAdbEngine.pairAsync(activity, code, manualHost, manualPort, res -> {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                manualPairBtn.setEnabled(true);
                manualPairBtn.setText("提交配对并激活");
                Toast.makeText(activity, res.message, Toast.LENGTH_LONG).show();
                if (res.success && res.daemonConnected
                        && !CarDisplayController.isDaemonProtocolOutdated()
                        && holder[0] != null) {
                    holder[0].dismiss();
                } else {
                    feedbackTv.setText(res.message);
                    feedbackTv.setVisibility(View.VISIBLE);
                }
            });
        });
        LinearLayout.LayoutParams mpLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(activity, 42));
        mpLp.topMargin = UiTheme.dp(activity, 8);
        manualBody.addView(manualPairBtn, mpLp);
        pairingContainer.addView(manualBody);
        primaryCard.addView(pairingContainer);

        root.addView(primaryCard, cardLp);

        // --- Card 3: Collapsible Fallback (External Shizuku / PC USB ADB) ---
        boolean expandFallbackByDefault = !daemonReady && shzRunning;
        LinearLayout fallbackCard = theme.card(activity, 14);
        LinearLayout fallbackBody = new LinearLayout(activity);
        fallbackBody.setOrientation(LinearLayout.VERTICAL);
        fallbackBody.setVisibility(expandFallbackByDefault ? View.VISIBLE : View.GONE);

        LinearLayout fbHeader = createCollapseHeader(
            activity, theme, "备用方式 · 外部 Shizuku / 电脑 ADB", expandFallbackByDefault, fallbackBody);
        fallbackCard.addView(fbHeader);

        String shzStateDesc = daemonReady
            ? "当前虚拟屏引擎已在线运行。"
            : (daemonOutdated
                ? (shzRunning
                    ? (shzPerm ? "检测到 Shizuku 正在运行且已授权，可直接升级为新版引擎。" : "检测到 Shizuku 运行中，点击授权即可升级为新版引擎。")
                    : (shzInstalled ? "已安装备用 Shizuku，亦可手动从 Shizuku 升级。" : "如暂不便用无线配对/Wi-Fi，也可通过电脑 USB ADB 命令升级。"))
                : (shzRunning
                    ? (shzPerm ? "检测到 Shizuku 正在运行且已授权，可直接拉起。" : "检测到 Shizuku 运行中，点击授权即可拉起。")
                    : (shzInstalled ? "已安装备用 Shizuku，亦可手动从 Shizuku 启动。" : "如暂不便用无线配对，也支持通过电脑 USB ADB 命令拉起。")));
        TextView fbDesc = theme.label(activity, shzStateDesc, 12, theme.textSecondary, false);
        fbDesc.setPadding(0, UiTheme.dp(activity, 4), 0, UiTheme.dp(activity, 10));
        fallbackBody.addView(fbDesc);

        if (!daemonReady && shzRunning) {
            Button shzSpawnBtn = theme.tonalButton(activity,
                shzPerm
                    ? (daemonOutdated ? "通过备用 Shizuku 升级" : "通过备用 Shizuku 激活")
                    : (daemonOutdated ? "授权备用 Shizuku 并升级" : "授权备用 Shizuku 并激活"));
            shzSpawnBtn.setOnClickListener(v -> {
                if (ShizukuClient.isPermissionGranted() || ShizukuClient.checkSelfPermission()) {
                    if (daemonOutdated) {
                        shzSpawnBtn.setEnabled(false);
                        CarDisplayController.shutdownDaemon();
                        v.postDelayed(() -> {
                            if (activity.isFinishing() || activity.isDestroyed()) return;
                            shzSpawnBtn.setEnabled(true);
                            boolean ok = ShizukuClient.spawnCarDisplayDaemon(activity);
                            Toast.makeText(activity,
                                ok ? "正在通过 Shizuku 升级虚拟屏引擎..." : "Shizuku 启动失败",
                                Toast.LENGTH_SHORT).show();
                            if (ok && holder[0] != null) holder[0].dismiss();
                        }, 180L);
                    } else {
                        boolean ok = ShizukuClient.spawnCarDisplayDaemon(activity);
                        Toast.makeText(activity, ok ? "正在激活虚拟屏引擎..." : "Shizuku 启动失败", Toast.LENGTH_SHORT).show();
                        if (ok && holder[0] != null) holder[0].dismiss();
                    }
                } else {
                    ShizukuClient.requestPermission(1001);
                    Toast.makeText(activity, "请在系统弹窗点击【始终允许】", Toast.LENGTH_LONG).show();
                }
            });
            LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(activity, 42));
            sbLp.bottomMargin = UiTheme.dp(activity, 8);
            fallbackBody.addView(shzSpawnBtn, sbLp);
        }

        if (!daemonReady && shzInstalled && !shzRunning) {
            Button launchShzBtn = theme.tonalButton(activity, "打开备用 Shizuku");
            launchShzBtn.setOnClickListener(v -> launchShizuku(activity));
            LinearLayout.LayoutParams lsLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(activity, 42));
            lsLp.bottomMargin = UiTheme.dp(activity, 8);
            fallbackBody.addView(launchShzBtn, lsLp);
        }

        Button copyAdbBtn = theme.tonalButton(activity, "复制电脑端 USB ADB 备用命令");
        copyAdbBtn.setOnClickListener(v -> copyAdbCommand(activity));
        fallbackBody.addView(copyAdbBtn, new LinearLayout.LayoutParams(-1, UiTheme.dp(activity, 42)));

        if (!shzInstalled && !paired) {
            Button getShzBtn = theme.tonalButton(activity, "前往 GitHub 下载 Shizuku（可选）");
            getShzBtn.setOnClickListener(v -> openUrl(activity, "https://github.com/RikkaApps/Shizuku/releases"));
            LinearLayout.LayoutParams gsLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(activity, 40));
            gsLp.topMargin = UiTheme.dp(activity, 8);
            fallbackBody.addView(getShzBtn, gsLp);
        }

        fallbackCard.addView(fallbackBody);
        root.addView(fallbackCard);

        Button closeBtn = theme.tonalButton(activity, "关闭");
        closeBtn.setOnClickListener(v -> {
            if (holder[0] != null) holder[0].dismiss();
        });
        LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(activity, 44));
        closeLp.topMargin = UiTheme.dp(activity, 12);
        root.addView(closeBtn, closeLp);

        holder[0] = BottomSheetDialogHelper.showCustom(activity, theme, root);
    }

    private static LinearLayout createStatusRow(
            Context ctx, UiTheme theme, String label, String badgeText, int badgeBg, int badgeFg) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(UiTheme.dp(ctx, 2), UiTheme.dp(ctx, 7), UiTheme.dp(ctx, 2), UiTheme.dp(ctx, 7));
        row.addView(theme.label(ctx, label, 13, theme.textPrimary, true),
            new LinearLayout.LayoutParams(0, -2, 1f));
        row.addView(theme.badge(ctx, badgeText, badgeBg, badgeFg));
        return row;
    }

    private static LinearLayout createStepLine(Context ctx, UiTheme theme, String num, String text) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, UiTheme.dp(ctx, 3), 0, UiTheme.dp(ctx, 3));

        TextView dot = theme.label(ctx, num, 11, theme.primary, true);
        dot.setGravity(Gravity.CENTER);
        dot.setBackground(theme.roundedBg(ctx, theme.heroBg, Color.TRANSPARENT, 0, 99));
        int sz = UiTheme.dp(ctx, 20);
        LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(sz, sz);
        dLp.rightMargin = UiTheme.dp(ctx, 8);
        row.addView(dot, dLp);
        row.addView(theme.label(ctx, text, 12, theme.textSecondary, false),
            new LinearLayout.LayoutParams(0, -2, 1f));
        return row;
    }

    private static LinearLayout createCollapseHeader(
            Context ctx, UiTheme theme, String title, boolean initiallyExpanded, View targetBody) {
        LinearLayout header = new LinearLayout(ctx);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setMinimumHeight(UiTheme.dp(ctx, 40));
        header.setPadding(UiTheme.dp(ctx, 2), UiTheme.dp(ctx, 4), UiTheme.dp(ctx, 2), UiTheme.dp(ctx, 4));
        header.setBackground(theme.rippleBg(ctx, Color.TRANSPARENT, Color.TRANSPARENT, 0, 10));

        header.addView(theme.label(ctx, title, 13, theme.textPrimary, true),
            new LinearLayout.LayoutParams(0, -2, 1f));

        ImageView chevron = new ImageView(ctx);
        chevron.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        chevron.setImageDrawable(CarBridgeIcons.create(
            ctx,
            initiallyExpanded ? CarBridgeIcons.Kind.CHEVRON_UP : CarBridgeIcons.Kind.CHEVRON_DOWN,
            16, theme.textSecondary));
        header.addView(chevron, new LinearLayout.LayoutParams(UiTheme.dp(ctx, 18), UiTheme.dp(ctx, 18)));

        header.setOnClickListener(v -> {
            boolean next = targetBody.getVisibility() != View.VISIBLE;
            targetBody.setVisibility(next ? View.VISIBLE : View.GONE);
            chevron.setImageDrawable(CarBridgeIcons.create(
                ctx,
                next ? CarBridgeIcons.Kind.CHEVRON_UP : CarBridgeIcons.Kind.CHEVRON_DOWN,
                16, theme.textSecondary));
        });
        return header;
    }

    private static EditText createStyledInput(Context ctx, UiTheme theme, String hint) {
        EditText et = new EditText(ctx);
        et.setSingleLine(true);
        et.setInputType(InputType.TYPE_CLASS_NUMBER);
        et.setHint(hint);
        et.setTextSize(14);
        et.setTextColor(theme.textPrimary);
        et.setHintTextColor(theme.textSecondary);
        et.setBackground(theme.roundedBg(ctx, theme.elevated, theme.border, 1, 12));
        et.setPadding(UiTheme.dp(ctx, 12), 0, UiTheme.dp(ctx, 12), 0);
        return et;
    }

    private static void openUrl(Context ctx, String url) {
        try {
            ctx.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Throwable t) {
            Toast.makeText(ctx, "无法打开链接，请手动浏览器查看", Toast.LENGTH_SHORT).show();
        }
    }

    private static void openDevSettings(Context ctx) {
        try {
            ctx.startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
        } catch (Throwable t) {
            try {
                ctx.startActivity(new Intent(Settings.ACTION_DEVICE_INFO_SETTINGS));
                Toast.makeText(ctx, "请在【关于手机】连续点击版本号 7 次解锁开发者选项", Toast.LENGTH_LONG).show();
            } catch (Throwable ignored) {}
        }
    }

    private static void launchShizuku(Context ctx) {
        try {
            Intent i = ctx.getPackageManager().getLaunchIntentForPackage(ShizukuClient.SHIZUKU_MANAGER_PACKAGE);
            if (i != null) {
                ctx.startActivity(i);
            } else {
                Toast.makeText(ctx, "未找到 Shizuku 应用", Toast.LENGTH_SHORT).show();
            }
        } catch (Throwable ignored) {}
    }

    private static void copyAdbCommand(Context ctx) {
        String apkPath;
        try {
            apkPath = ctx.getPackageCodePath();
        } catch (Throwable t) {
            apkPath = "/data/app/.../base.apk";
        }
        String adbCmd = "adb shell app_process -Djava.class.path=" + apkPath
            + " / dev.carbridge.probe.data.CarDisplayDaemon dev.carbridge.probe.shizuku &";
        try {
            ClipboardManager cb = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cb != null) {
                cb.setPrimaryClip(ClipData.newPlainText("CarBridge Daemon", adbCmd));
                Toast.makeText(ctx, "ADB 启动命令已复制", Toast.LENGTH_SHORT).show();
            }
        } catch (Throwable ignored) {}
    }
}
