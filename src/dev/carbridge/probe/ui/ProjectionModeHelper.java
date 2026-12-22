// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.ui;

import android.Manifest;
import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import dev.carbridge.probe.data.AppPreferences;
import dev.carbridge.probe.data.BuiltinAdbEngine;
import dev.carbridge.probe.data.CarDisplayController;
import dev.carbridge.probe.data.CarMediaSessionTracker;
import dev.carbridge.probe.data.CarPlayAccessibilityService;
import dev.carbridge.probe.data.WifiEndpointManager;

/**
 * Shared guard &amp; actions for switching between Pure Mirroring and Independent Virtual Display,
 * plus invoking the v15 UID 2000 one-click silent environment grant &amp; BT MAC auto-detection.
 */
public final class ProjectionModeHelper {

    private ProjectionModeHelper() {}

    /**
     * Enforces the user-required sequence:
     * - If the Virtual Display daemon is already online &amp; up-to-date, switches immediately.
     * - Otherwise intercepts the switch from Pure Mirror -> Virtual Display with a mandatory
     *   Wireless Debugging authorization BottomSheet (live Wi-Fi check + guidance + quick jump).
     */
    public static void requestSwitchToVirtualMode(
            Activity host,
            UiTheme theme,
            Runnable onModeSwitched,
            Runnable onOpenWirelessGuide) {
        if (host == null || host.isFinishing() || host.isDestroyed()) return;

        boolean daemonOn = CarDisplayController.isDaemonConnected();
        boolean daemonOutdated = daemonOn && CarDisplayController.isDaemonProtocolOutdated();
        if (daemonOn && !daemonOutdated) {
            CarDisplayController.setVirtualDisplayModeEnabled(true);
            if (onModeSwitched != null) onModeSwitched.run();
            return;
        }

        // If daemon is online and supports zero-Wi-Fi self-upgrade, offer seamless upgrade right away
        if (daemonOutdated && CarDisplayController.supportsDaemonSelfUpgrade()) {
            Toast.makeText(host, "正在静默升级虚拟屏引擎并切换...", Toast.LENGTH_SHORT).show();
            CarDisplayController.selfUpgradeDaemonAsync(host, true, ok -> {
                if (host.isFinishing() || host.isDestroyed()) return;
                if (ok) {
                    CarDisplayController.setVirtualDisplayModeEnabled(true);
                    Toast.makeText(host, "引擎已升级并切换至独立虚拟屏", Toast.LENGTH_SHORT).show();
                    if (onModeSwitched != null) onModeSwitched.run();
                } else {
                    showMandatoryWirelessDebugSheet(host, theme, onModeSwitched, onOpenWirelessGuide);
                }
            });
            return;
        }

        showMandatoryWirelessDebugSheet(host, theme, onModeSwitched, onOpenWirelessGuide);
    }

    public static void showMandatoryWirelessDebugSheet(
            Activity host,
            UiTheme theme,
            Runnable onModeSwitched,
            Runnable onOpenWirelessGuide) {
        if (host == null || host.isFinishing() || host.isDestroyed()) return;
        boolean wifiOn = WifiEndpointManager.inspectWifi(host).isConnected;
        boolean paired = BuiltinAdbEngine.isPaired(host);

        LinearLayout body = new LinearLayout(host);
        body.setOrientation(LinearLayout.VERTICAL);

        LinearLayout titleRow = new LinearLayout(host);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView badge = theme.badge(host, "需连接一次 Wi-Fi", theme.warnBg, theme.warn);
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(-2, -2);
        bLp.rightMargin = UiTheme.dp(host, 8);
        titleRow.addView(badge, bLp);
        titleRow.addView(theme.label(host, "开启独立车机屏", 17, theme.textPrimary, 700));
        body.addView(titleRow);

        TextView desc = theme.label(host,
            "开启后车机可独立显示导航和音乐，手机也能放心锁屏省电。首次使用前，只需连上任意 Wi-Fi 完成一次 6 位码配对即可长期自动生效。",
            13, theme.textSecondary, 400);
        desc.setLineSpacing(UiTheme.dp(host, 3), 1f);
        desc.setPadding(0, UiTheme.dp(host, 8), 0, UiTheme.dp(host, 12));
        body.addView(desc);

        // Live Wi-Fi + 3-step summary card (borderless M3 tonal surfaceLow)
        LinearLayout stepCard = new LinearLayout(host);
        stepCard.setOrientation(LinearLayout.VERTICAL);
        stepCard.setBackground(theme.roundedBg(host, theme.surfaceLow, Color.TRANSPARENT, 0, 16));
        int sp = UiTheme.dp(host, 14);
        stepCard.setPadding(sp, sp, sp, sp);

        LinearLayout wifiRow = new LinearLayout(host);
        wifiRow.setOrientation(LinearLayout.HORIZONTAL);
        wifiRow.setGravity(Gravity.CENTER_VERTICAL);
        wifiRow.addView(theme.label(host, "第 1 步 · 连接任意 Wi-Fi", 13, theme.textPrimary, 600),
            new LinearLayout.LayoutParams(0, -2, 1f));
        wifiRow.addView(theme.label(host,
            wifiOn ? "● 已连接" : "● 未连接",
            12, wifiOn ? theme.success : theme.warn, 700));
        stepCard.addView(wifiRow);

        TextView steps = theme.label(host,
            "第 2 步 · 【推荐】在「开发者选项 → 默认 USB 配置」设为「仅充电」（或「仅调试」），避免切 Wi-Fi 或连电脑后需重新授权\n第 3 步 · 打开「无线调试 → 使用配对码配对」，下拉通知栏输入 6 位数字即可自动切换",
            12, theme.textSecondary, 400);
        steps.setLineSpacing(UiTheme.dp(host, 3), 1f);
        steps.setPadding(0, UiTheme.dp(host, 6), 0, 0);
        stepCard.addView(steps);

        LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(-1, -2);
        scLp.bottomMargin = UiTheme.dp(host, 12);
        body.addView(stepCard, scLp);

        final Dialog[] holder = new Dialog[1];

        if (!wifiOn) {
            Button wifiBtn = theme.primaryButton(host, "第 1 步：前往连接 Wi-Fi");
            wifiBtn.setOnClickListener(v -> {
                if (holder[0] != null) holder[0].dismiss();
                try {
                    host.startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS));
                } catch (Throwable ignored) {}
            });
            body.addView(wifiBtn, new LinearLayout.LayoutParams(-1, UiTheme.dp(host, 48)));
        }

        Button authBtn = wifiOn
            ? theme.primaryButton(host, paired ? "一键开启独立车机屏" : "开始 6 位码配对向导")
            : theme.tonalButton(host, "我已连好 Wi-Fi，打开配对向导");
        authBtn.setOnClickListener(v -> {
            if (holder[0] != null) holder[0].dismiss();
            if (paired && wifiOn) {
                Toast.makeText(host, "正在唤醒无线调试引擎并切换...", Toast.LENGTH_SHORT).show();
                BuiltinAdbEngine.autoActivateDaemonAsync(host, true, res -> {
                    if (host.isFinishing() || host.isDestroyed()) return;
                    if (res.daemonConnected && !CarDisplayController.isDaemonProtocolOutdated()) {
                        CarDisplayController.setVirtualDisplayModeEnabled(true);
                        Toast.makeText(host, "已激活引擎并切换至独立虚拟屏", Toast.LENGTH_SHORT).show();
                        if (onModeSwitched != null) onModeSwitched.run();
                    } else {
                        Toast.makeText(host, res.message, Toast.LENGTH_LONG).show();
                        ShizukuWizardDialog.show(host, theme);
                    }
                });
            } else {
                // Enable target virtual mode once user activates daemon via wizard
                CarDisplayController.setVirtualDisplayModeEnabled(true);
                ShizukuWizardDialog.show(host, theme);
                if (onModeSwitched != null) onModeSwitched.run();
            }
        });
        LinearLayout.LayoutParams aLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(host, 48));
        if (!wifiOn) aLp.topMargin = UiTheme.dp(host, 8);
        body.addView(authBtn, aLp);

        if (onOpenWirelessGuide != null) {
            Button guideBtn = theme.tonalButton(host, "查看带图详细无线调试指引");
            guideBtn.setOnClickListener(v -> {
                if (holder[0] != null) holder[0].dismiss();
                onOpenWirelessGuide.run();
            });
            LinearLayout.LayoutParams gLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(host, 44));
            gLp.topMargin = UiTheme.dp(host, 8);
            body.addView(guideBtn, gLp);
        }

        Button stayBtn = theme.capsuleButton(
            host, "暂不开启（继续使用直接投屏）", Color.TRANSPARENT, Color.TRANSPARENT, theme.textSecondary, 40);
        stayBtn.setOnClickListener(v -> {
            if (holder[0] != null) holder[0].dismiss();
        });
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(host, 40));
        stLp.topMargin = UiTheme.dp(host, 6);
        body.addView(stayBtn, stLp);

        holder[0] = BottomSheetDialogHelper.showCustom(host, theme, body);
    }

    /**
     * Runs the v15 UID 2000 one-click silent environment grant &amp; local BT MAC auto-detection,
     * showing a crisp BottomSheet summary of every item granted.
     */
    public static void runOneClickSilentGrant(Activity host, UiTheme theme, Runnable onDone) {
        if (host == null || host.isFinishing() || host.isDestroyed()) return;

        if (!CarDisplayController.isDaemonConnected()) {
            showMandatoryWirelessDebugSheet(host, theme, onDone, null);
            return;
        }
        if (!CarDisplayController.supportsOneClickGrant()) {
            if (CarDisplayController.supportsDaemonSelfUpgrade()) {
                Toast.makeText(host, "正在升级虚拟屏引擎以支持一键授权...", Toast.LENGTH_SHORT).show();
                CarDisplayController.selfUpgradeDaemonAsync(host, true, ok -> {
                    if (host.isFinishing() || host.isDestroyed()) return;
                    if (ok && CarDisplayController.supportsOneClickGrant()) {
                        runOneClickSilentGrant(host, theme, onDone);
                    } else {
                        Toast.makeText(host, "引擎升级未完成，请重新打开无线调试向导", Toast.LENGTH_LONG).show();
                        ShizukuWizardDialog.show(host, theme);
                    }
                });
            } else {
                ShizukuWizardDialog.show(host, theme);
            }
            return;
        }

        Toast.makeText(host, "正在自动开启常用权限，请稍候...", Toast.LENGTH_SHORT).show();
        CarDisplayController.grantAllAppPermissionsAndDetectMacAsync(host, res -> {
            if (host.isFinishing() || host.isDestroyed()) return;
            if (onDone != null) onDone.run();
            if (!res.supported) {
                BottomSheetDialogHelper.showMessage(
                    host,
                    theme,
                    "自动授权未能完成",
                    "与虚拟屏引擎通信失败或引擎版本过旧（需 v24 及以上），请先在「独立虚拟屏引擎」中升级引擎后再试。",
                    "去检查引擎",
                    () -> ShizukuWizardDialog.show(host, theme),
                    "关闭",
                    null);
                return;
            }
            boolean secureOk = res.writeSecureOk || BuiltinAdbEngine.hasWriteSecureSettings(host);
            boolean runtimeOk = res.runtimePermsOk || hasBaseRuntimePerms(host);
            boolean batteryOk = res.batteryOk || isBatteryUnrestricted(host);
            boolean notifListenerOk = res.notificationListenerOk
                || CarMediaSessionTracker.isNotificationAccessEnabled(host);
            boolean accOk = res.accessibilityOk || CarPlayAccessibilityService.isServiceEnabled();
            int okCount = (secureOk ? 1 : 0) + (runtimeOk ? 1 : 0) + (batteryOk ? 1 : 0)
                + (notifListenerOk ? 1 : 0) + (accOk ? 1 : 0);

            String savedMac = AppPreferences.loadControllerBtMac(host);
            String macLine = !savedMac.isEmpty()
                ? ("✓ 手机蓝牙识别码已自动识别 (" + savedMac + ")")
                : "• 手机蓝牙识别码：系统未公开，可按需手动填写";
            String msg = macLine + "\n"
                + (secureOk ? "✓ " : "✗ ") + "开机自动恢复服务权限 (WRITE_SECURE)\n"
                + (runtimeOk ? "✓ " : "✗ ") + "蓝牙、通知与语音基础权限\n"
                + (batteryOk ? "✓ " : "✗ ") + "允许后台持续运行（锁屏不断连）\n"
                + (notifListenerOk ? "✓ " : "✗ ") + "同步音乐封面与切歌控制\n"
                + (accOk ? "✓ " : "✗ ") + "车机旋钮与触控反控辅助";
            if (!secureOk) {
                msg += "\n\n提示：若「开机自动恢复权限」仍未开启，请先确认虚拟屏引擎已升级至 v24，或检查手机「开发者选项」中的「USB 调试（安全设置）」/「禁止权限监控」。";
            }
            BottomSheetDialogHelper.showMessage(
                host,
                theme,
                okCount == 5 ? "全部权限已就绪" : ("已完成部分权限开启（" + okCount + "/5）"),
                msg,
                "完成",
                null,
                null,
                null);
        });
    }

    private static boolean hasBaseRuntimePerms(Context ctx) {
        if (ctx == null) return false;
        boolean btConnect = ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
            == PackageManager.PERMISSION_GRANTED;
        boolean btScan = ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN)
            == PackageManager.PERMISSION_GRANTED;
        boolean notif = Build.VERSION.SDK_INT < 33
            || ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED;
        return btConnect && btScan && notif;
    }

    private static boolean isBatteryUnrestricted(Context ctx) {
        if (ctx == null) return false;
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(ctx.getPackageName());
        } catch (Exception ignored) {
            return false;
        }
    }
}
