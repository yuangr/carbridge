// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.NotificationManager;
import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

import dev.carbridge.probe.Version;
import dev.carbridge.probe.data.AppPreferences;
import dev.carbridge.probe.data.BuiltinAdbEngine;
import dev.carbridge.probe.data.CarBridgeEngine;
import dev.carbridge.probe.data.CarDisplayController;
import dev.carbridge.probe.data.CarMediaSessionTracker;
import dev.carbridge.probe.data.CarPlayAccessibilityService;
import dev.carbridge.probe.data.CarPlaySessionService;
import dev.carbridge.probe.data.ShizukuClient;
import dev.carbridge.probe.data.WifiEndpointManager;
import dev.carbridge.probe.domain.OnboardingEvaluator;

/**
 * Tab 1 (车联): hypercar-inspired Hero status card with live duration timer, 2+1 channel strip,
 * smart auto-collapsing 6-step setup checklist, and vehicle/apps summary.
 */
public final class DashboardTabView extends ScrollView {

    public interface HostActions {
        void onRequestConnectWithCapture(Runnable connectAction);
        void onRequestBluetoothPermission();
        void onRequestNotificationPermission();
        void onNavigateToAppsTab();
        void onOpenDeveloperLab();
        void onExportDiagnosticLog();
    }

    private static final class HealthTile {
        final LinearLayout root;
        final ImageView iconView;
        final View statusDot;
        final TextView titleView;
        final TextView subView;

        HealthTile(LinearLayout root, ImageView iconView, View statusDot, TextView titleView, TextView subView) {
            this.root = root;
            this.iconView = iconView;
            this.statusDot = statusDot;
            this.titleView = titleView;
            this.subView = subView;
        }
    }

    private final Activity host;
    private final CarBridgeEngine engine;
    private final UiTheme theme;
    private final HostActions hostActions;

    private final LinearLayout devChip;
    private final LinearLayout exportChip;
    private final LinearLayout heroCard;
    private final TextView heroBadge;
    private final TextView heroMetaChip;
    private final TextView heroTimerBadge;
    private final TextView heroTitle;
    private final TextView heroDetail;
    private final Button primaryBtn;
    private final Button finishEarlyBtn;
    private final Button screenOffBtn;

    private final TextView videoChipSub;
    private final TextView audioChipSub;
    private final LinearLayout engineChipBox;
    private final View engineChipDot;
    private final TextView engineChipSub;

    private final LinearLayout checklistHeader;
    private final TextView checklistTitle;
    private final TextView checklistBadge;
    private final ImageView checklistChevron;
    private final LinearLayout checklistBody;
    private boolean checklistUserToggled = false;
    private boolean checklistExpanded = true;

    private final HealthTile tileNotif;
    private final HealthTile tileBattery;
    private final HealthTile tileAccessibility;
    private final HealthTile tileMediaAccess;
    private final HealthTile tileEngine;
    private final HealthTile tileBt;

    private final UiTheme.NavRow vehicleRow;
    private final UiTheme.NavRow appsSummaryRow;
    private final TextView guideSubLabel;
    private String currentTipText = "";

    private boolean attachedToWindow = false;
    private boolean timerTickScheduled = false;
    private final Handler timerHandler = new Handler(Looper.getMainLooper());
    private final Runnable timerTickRunnable = new Runnable() {
        @Override
        public void run() {
            timerTickScheduled = false;
            if (!attachedToWindow || engine == null) return;
            long sec = engine.getStreamingElapsedSec();
            if (sec >= 0L) {
                heroTimerBadge.setText(formatDurationMmSs(sec));
                heroTimerBadge.setVisibility(View.VISIBLE);
                timerTickScheduled = true;
                timerHandler.postDelayed(this, 1000L);
            } else {
                heroTimerBadge.setVisibility(View.GONE);
            }
        }
    };

    public DashboardTabView(Activity host, CarBridgeEngine engine, UiTheme theme, HostActions hostActions) {
        super(host);
        this.host = host;
        this.engine = engine;
        this.theme = theme;
        this.hostActions = hostActions;
        setFillViewport(true);
        setVerticalScrollBarEnabled(false);

        LinearLayout root = new LinearLayout(host);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = UiTheme.dp(host, 16);
        root.setPadding(pad, UiTheme.dp(host, 12), pad, UiTheme.dp(host, 20));

        // Top Header
        LinearLayout header = new LinearLayout(host);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(UiTheme.dp(host, 2), 0, UiTheme.dp(host, 2), UiTheme.dp(host, 14));

        try {
            Drawable appIcon = host.getApplicationInfo().loadIcon(host.getPackageManager());
            if (appIcon != null) {
                ImageView iconView = new ImageView(host);
                iconView.setImageDrawable(appIcon);
                iconView.setScaleType(ImageView.ScaleType.FIT_CENTER);
                LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(
                    UiTheme.dp(host, 40), UiTheme.dp(host, 40));
                iconLp.rightMargin = UiTheme.dp(host, 12);
                header.addView(iconView, iconLp);
            }
        } catch (Throwable ignored) {}

        LinearLayout titleGroup = new LinearLayout(host);
        titleGroup.setOrientation(LinearLayout.VERTICAL);
        titleGroup.addView(theme.label(host, "CarBridge", 23, theme.textPrimary, true));
        titleGroup.addView(theme.label(host, "无线 CarPlay 桥接 · v" + Version.NAME, 12, theme.textSecondary, false));
        header.addView(titleGroup, new LinearLayout.LayoutParams(0, -2, 1f));

        devChip = new LinearLayout(host);
        devChip.setOrientation(LinearLayout.HORIZONTAL);
        devChip.setGravity(Gravity.CENTER_VERTICAL);
        devChip.setBackground(theme.rippleBg(host, theme.elevated, Color.TRANSPARENT, 0, 99));
        devChip.setPadding(UiTheme.dp(host, 10), UiTheme.dp(host, 6), UiTheme.dp(host, 12), UiTheme.dp(host, 6));
        ImageView devIcon = new ImageView(host);
        devIcon.setImageDrawable(CarBridgeIcons.create(host, CarBridgeIcons.Kind.WRENCH, 14, theme.primary));
        LinearLayout.LayoutParams diLp = new LinearLayout.LayoutParams(UiTheme.dp(host, 14), UiTheme.dp(host, 14));
        diLp.rightMargin = UiTheme.dp(host, 5);
        devChip.addView(devIcon, diLp);
        devChip.addView(theme.label(host, "诊断", 12, theme.primary, true));
        devChip.setOnClickListener(v -> {
            if (hostActions != null) hostActions.onOpenDeveloperLab();
        });
        LinearLayout.LayoutParams devLp = new LinearLayout.LayoutParams(-2, -2);
        devLp.rightMargin = UiTheme.dp(host, 6);
        header.addView(devChip, devLp);

        exportChip = new LinearLayout(host);
        exportChip.setOrientation(LinearLayout.HORIZONTAL);
        exportChip.setGravity(Gravity.CENTER_VERTICAL);
        exportChip.setBackground(theme.rippleBg(host, theme.heroBg, theme.border, 1, 99));
        exportChip.setPadding(UiTheme.dp(host, 10), UiTheme.dp(host, 6), UiTheme.dp(host, 12), UiTheme.dp(host, 6));
        exportChip.addView(theme.label(host, "导出日志", 12, theme.primary, true));
        exportChip.setOnClickListener(v -> {
            if (hostActions != null) hostActions.onExportDiagnosticLog();
        });
        header.addView(exportChip);
        root.addView(header);

        // Hero Status Card (CarPlay Minimalist Day & Night dual-state gradient card)
        heroCard = new LinearLayout(host);
        heroCard.setOrientation(LinearLayout.VERTICAL);
        heroCard.setBackground(theme.gradientRoundedBg(host, theme.heroBg, theme.heroBgEnd, theme.heroStroke, 1, 24));
        int heroPad = UiTheme.dp(host, 20);
        heroCard.setPadding(heroPad, heroPad, heroPad, heroPad);

        LinearLayout badgeRow = new LinearLayout(host);
        badgeRow.setOrientation(LinearLayout.HORIZONTAL);
        badgeRow.setGravity(Gravity.CENTER_VERTICAL);
        heroBadge = theme.badge(host, "● 待连接", theme.elevated, theme.onHero);
        badgeRow.addView(heroBadge, new LinearLayout.LayoutParams(-2, -2));

        heroMetaChip = theme.badge(host, "", theme.elevated, theme.textSecondary);
        heroMetaChip.setVisibility(View.GONE);
        LinearLayout.LayoutParams metaLp = new LinearLayout.LayoutParams(-2, -2);
        metaLp.leftMargin = UiTheme.dp(host, 8);
        badgeRow.addView(heroMetaChip, metaLp);

        badgeRow.addView(new View(host), new LinearLayout.LayoutParams(0, 1, 1f));

        heroTimerBadge = theme.badge(host, "00:00", theme.elevated, theme.success);
        heroTimerBadge.setVisibility(View.GONE);
        badgeRow.addView(heroTimerBadge, new LinearLayout.LayoutParams(-2, -2));
        heroCard.addView(badgeRow);

        heroTitle = theme.label(host, "准备就绪", 22, theme.onHero, true);
        heroTitle.setPadding(0, UiTheme.dp(host, 12), 0, UiTheme.dp(host, 4));
        heroCard.addView(heroTitle);

        heroDetail = theme.label(host, "", 13, theme.textSecondary, false);
        heroDetail.setPadding(0, 0, 0, UiTheme.dp(host, 18));
        heroCard.addView(heroDetail);

        primaryBtn = theme.capsuleButton(host, "一键连接 CarPlay", theme.primary, Color.TRANSPARENT, theme.onPrimary, 54);
        primaryBtn.setCompoundDrawablePadding(UiTheme.dp(host, 8));
        primaryBtn.setGravity(Gravity.CENTER);
        primaryBtn.setOnClickListener(v -> onPrimaryActionClick());
        heroCard.addView(primaryBtn, new LinearLayout.LayoutParams(-1, UiTheme.dp(host, 54)));

        finishEarlyBtn = theme.capsuleButton(host, "已连车机 Wi-Fi，立即进入画面", theme.elevated, theme.border, theme.textPrimary, 48);
        finishEarlyBtn.setCompoundDrawablesWithIntrinsicBounds(
            CarBridgeIcons.create(host, CarBridgeIcons.Kind.BOLT, 18, theme.primary), null, null, null);
        finishEarlyBtn.setCompoundDrawablePadding(UiTheme.dp(host, 8));
        finishEarlyBtn.setOnClickListener(v -> engine.finishPhase1Early(host, true, true));
        LinearLayout.LayoutParams earlyLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(host, 48));
        earlyLp.topMargin = UiTheme.dp(host, 10);
        heroCard.addView(finishEarlyBtn, earlyLp);

        screenOffBtn = theme.capsuleButton(host, "仅熄灭手机屏（车机保持常亮）", theme.elevated, theme.border, theme.textPrimary, 48);
        screenOffBtn.setCompoundDrawablePadding(UiTheme.dp(host, 8));
        screenOffBtn.setOnClickListener(v -> CarPlaySessionService.togglePhoneScreenOff(host));
        LinearLayout.LayoutParams offLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(host, 48));
        offLp.topMargin = UiTheme.dp(host, 10);
        heroCard.addView(screenOffBtn, offLp);

        LinearLayout.LayoutParams heroLp = new LinearLayout.LayoutParams(-1, -2);
        heroLp.bottomMargin = UiTheme.dp(host, 14);
        root.addView(heroCard, heroLp);

        // 2+1 Channel Status Card (hypercar StatGrid style)
        LinearLayout statPanel = theme.card(host, 12);
        LinearLayout statTopRow = new LinearLayout(host);
        statTopRow.setOrientation(LinearLayout.HORIZONTAL);

        LinearLayout videoChip = buildInsetChip("视频通路", "H.264/HEVC");
        videoChipSub = (TextView) videoChip.getChildAt(1);
        LinearLayout audioChip = buildInsetChip("音频与语音", "Wi-Fi 独占");
        audioChipSub = (TextView) audioChip.getChildAt(1);
        statTopRow.addView(videoChip, tileLayoutParams(host, true));
        statTopRow.addView(audioChip, tileLayoutParams(host, false));
        statPanel.addView(statTopRow);

        engineChipBox = new LinearLayout(host);
        engineChipBox.setOrientation(LinearLayout.HORIZONTAL);
        engineChipBox.setGravity(Gravity.CENTER_VERTICAL);
        engineChipBox.setBackground(theme.rippleBg(host, theme.elevated, theme.border, 1, 14));
        engineChipBox.setPadding(UiTheme.dp(host, 12), UiTheme.dp(host, 10), UiTheme.dp(host, 12), UiTheme.dp(host, 10));
        engineChipDot = new View(host);
        engineChipDot.setBackground(theme.roundedBg(host, theme.success, Color.TRANSPARENT, 0, 99));
        LinearLayout.LayoutParams eDotLp = new LinearLayout.LayoutParams(UiTheme.dp(host, 8), UiTheme.dp(host, 8));
        eDotLp.rightMargin = UiTheme.dp(host, 8);
        engineChipBox.addView(engineChipDot, eDotLp);
        LinearLayout eTextWrap = new LinearLayout(host);
        eTextWrap.setOrientation(LinearLayout.VERTICAL);
        eTextWrap.addView(theme.label(host, "独立虚拟屏引擎", 12, theme.textSecondary, true));
        engineChipSub = theme.label(host, "检查中", 13, theme.textPrimary, true);
        engineChipSub.setSingleLine(true);
        eTextWrap.addView(engineChipSub);
        engineChipBox.addView(eTextWrap, new LinearLayout.LayoutParams(0, -2, 1f));
        engineChipBox.addView(theme.label(host, "›", 18, theme.textSecondary, false));
        LinearLayout.LayoutParams eBoxLp = new LinearLayout.LayoutParams(-1, -2);
        eBoxLp.topMargin = UiTheme.dp(host, 8);
        statPanel.addView(engineChipBox, eBoxLp);

        LinearLayout.LayoutParams statLp = new LinearLayout.LayoutParams(-1, -2);
        statLp.bottomMargin = UiTheme.dp(host, 14);
        root.addView(statPanel, statLp);

        // Collapsible 3x2 Ordered Setup & Health Status Grid (1 -> 6)
        checklistHeader = new LinearLayout(host);
        checklistHeader.setOrientation(LinearLayout.HORIZONTAL);
        checklistHeader.setGravity(Gravity.CENTER_VERTICAL);
        checklistHeader.setBackground(theme.rippleBg(host, theme.card, theme.border, 1, 18));
        checklistHeader.setPadding(UiTheme.dp(host, 14), UiTheme.dp(host, 11), UiTheme.dp(host, 14), UiTheme.dp(host, 11));
        checklistTitle = theme.label(host, "首次准备与运行检查", 14, theme.textPrimary, true);
        checklistHeader.addView(checklistTitle, new LinearLayout.LayoutParams(0, -2, 1f));
        checklistBadge = theme.badge(host, "0/6", theme.warnBg, theme.warn);
        LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(-2, -2);
        cbLp.rightMargin = UiTheme.dp(host, 8);
        checklistHeader.addView(checklistBadge, cbLp);
        checklistChevron = new ImageView(host);
        checklistChevron.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        checklistHeader.addView(checklistChevron, new LinearLayout.LayoutParams(UiTheme.dp(host, 18), UiTheme.dp(host, 18)));
        checklistHeader.setOnClickListener(v -> {
            checklistUserToggled = true;
            checklistExpanded = !checklistExpanded;
            updateChecklistVisibility();
        });
        LinearLayout.LayoutParams chLp = new LinearLayout.LayoutParams(-1, -2);
        chLp.bottomMargin = UiTheme.dp(host, 10);
        root.addView(checklistHeader, chLp);

        checklistBody = new LinearLayout(host);
        checklistBody.setOrientation(LinearLayout.VERTICAL);

        LinearLayout gridRow1 = new LinearLayout(host);
        gridRow1.setOrientation(LinearLayout.HORIZONTAL);
        tileNotif = buildHealthTile("1. 状态栏通知");
        tileBattery = buildHealthTile("2. 后台防杀");
        gridRow1.addView(tileNotif.root, tileLayoutParams(host, true));
        gridRow1.addView(tileBattery.root, tileLayoutParams(host, false));
        LinearLayout.LayoutParams gr1Lp = new LinearLayout.LayoutParams(-1, -2);
        gr1Lp.bottomMargin = UiTheme.dp(host, 10);
        checklistBody.addView(gridRow1, gr1Lp);

        LinearLayout gridRow2 = new LinearLayout(host);
        gridRow2.setOrientation(LinearLayout.HORIZONTAL);
        tileAccessibility = buildHealthTile("3. 无障碍服务");
        tileMediaAccess = buildHealthTile("4. 媒体通知读取");
        gridRow2.addView(tileAccessibility.root, tileLayoutParams(host, true));
        gridRow2.addView(tileMediaAccess.root, tileLayoutParams(host, false));
        LinearLayout.LayoutParams gr2Lp = new LinearLayout.LayoutParams(-1, -2);
        gr2Lp.bottomMargin = UiTheme.dp(host, 10);
        checklistBody.addView(gridRow2, gr2Lp);

        LinearLayout gridRow3 = new LinearLayout(host);
        gridRow3.setOrientation(LinearLayout.HORIZONTAL);
        tileEngine = buildHealthTile("5. 虚拟屏引擎");
        tileBt = buildHealthTile("6. 蓝牙车机");
        gridRow3.addView(tileEngine.root, tileLayoutParams(host, true));
        gridRow3.addView(tileBt.root, tileLayoutParams(host, false));
        LinearLayout.LayoutParams gr3Lp = new LinearLayout.LayoutParams(-1, -2);
        gr3Lp.bottomMargin = UiTheme.dp(host, 14);
        checklistBody.addView(gridRow3, gr3Lp);
        root.addView(checklistBody);

        // Vehicle & Apps Card
        root.addView(theme.sectionTitle(host, "车辆与车机桌面"));
        LinearLayout summaryCard = theme.card(host, 12);
        vehicleRow = theme.createNavRow(
            host, "当前目标车机", "点击切换车机，或开启 CarPlay 广播配对新/重连车机",
            "未选择", theme.elevated, theme.textPrimary, this::showVehiclePickerDialog);
        appsSummaryRow = theme.createNavRow(
            host, "车机桌面应用白名单", "勾选车载应用，前 2 项固定在左侧 Dock",
            "0 个", theme.elevated, theme.primary,
            () -> { if (hostActions != null) hostActions.onNavigateToAppsTab(); });
        summaryCard.addView(vehicleRow.root);
        summaryCard.addView(theme.divider(host));
        summaryCard.addView(appsSummaryRow.root);
        LinearLayout.LayoutParams sumLp = new LinearLayout.LayoutParams(-1, -2);
        sumLp.bottomMargin = UiTheme.dp(host, 12);
        root.addView(summaryCard, sumLp);

        // Compact Expandable Quick Guide Row (keeps first screen clean & uncluttered)
        LinearLayout guideCard = new LinearLayout(host);
        guideCard.setOrientation(LinearLayout.HORIZONTAL);
        guideCard.setGravity(Gravity.CENTER_VERTICAL);
        guideCard.setBackground(theme.rippleBg(host, theme.card, theme.border, 1, 18));
        guideCard.setPadding(UiTheme.dp(host, 14), UiTheme.dp(host, 12), UiTheme.dp(host, 14), UiTheme.dp(host, 12));
        ImageView guideIcon = new ImageView(host);
        guideIcon.setImageDrawable(CarBridgeIcons.create(host, CarBridgeIcons.Kind.BOOK, 18, theme.primary));
        LinearLayout.LayoutParams giLp = new LinearLayout.LayoutParams(UiTheme.dp(host, 18), UiTheme.dp(host, 18));
        giLp.rightMargin = UiTheme.dp(host, 10);
        guideCard.addView(guideIcon, giLp);

        LinearLayout guideTexts = new LinearLayout(host);
        guideTexts.setOrientation(LinearLayout.VERTICAL);
        guideTexts.addView(theme.label(host, "上车连接与边连边上网指南", 14, theme.textPrimary, true));
        guideSubLabel = theme.label(host, "点击查看当前模式下的推荐步骤", 12, theme.textSecondary, false);
        guideSubLabel.setSingleLine(true);
        guideTexts.addView(guideSubLabel);
        guideCard.addView(guideTexts, new LinearLayout.LayoutParams(0, -2, 1f));
        guideCard.addView(theme.label(host, "›", 20, theme.textSecondary, false));
        guideCard.setOnClickListener(v -> showQuickGuideDialog());
        root.addView(guideCard);

        addView(root);
        refresh();
    }

    private LinearLayout buildInsetChip(String title, String sub) {
        LinearLayout box = new LinearLayout(host);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(theme.roundedBg(host, theme.elevated, theme.border, 1, 14));
        box.setPadding(UiTheme.dp(host, 12), UiTheme.dp(host, 10), UiTheme.dp(host, 12), UiTheme.dp(host, 10));
        TextView t = theme.label(host, title, 11, theme.textSecondary, true);
        t.setSingleLine(true);
        box.addView(t);
        TextView s = theme.label(host, sub, 13, theme.textPrimary, true);
        s.setSingleLine(true);
        s.setPadding(0, UiTheme.dp(host, 3), 0, 0);
        box.addView(s);
        return box;
    }

    private void updateChecklistVisibility() {
        checklistBody.setVisibility(checklistExpanded ? View.VISIBLE : View.GONE);
        checklistChevron.setImageDrawable(CarBridgeIcons.create(
            host,
            checklistExpanded ? CarBridgeIcons.Kind.CHEVRON_UP : CarBridgeIcons.Kind.CHEVRON_DOWN,
            18, theme.textSecondary));
    }

    private static String formatDurationMmSs(long totalSec) {
        long m = Math.max(0L, totalSec) / 60L;
        long s = Math.max(0L, totalSec) % 60L;
        return String.format(java.util.Locale.ROOT, "%02d:%02d", m, s);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        attachedToWindow = true;
        refreshStreamingTimer();
    }

    @Override
    protected void onDetachedFromWindow() {
        attachedToWindow = false;
        timerTickScheduled = false;
        timerHandler.removeCallbacks(timerTickRunnable);
        super.onDetachedFromWindow();
    }

    private void refreshStreamingTimer() {
        if (engine == null) return;
        long sec = engine.getStreamingElapsedSec();
        if (sec >= 0L) {
            heroTimerBadge.setText(formatDurationMmSs(sec));
            heroTimerBadge.setVisibility(View.VISIBLE);
            if (attachedToWindow && !timerTickScheduled) {
                timerTickScheduled = true;
                timerHandler.postDelayed(timerTickRunnable, 1000L);
            }
        } else {
            timerTickScheduled = false;
            timerHandler.removeCallbacks(timerTickRunnable);
            heroTimerBadge.setVisibility(View.GONE);
        }
    }

    private HealthTile buildHealthTile(String title) {
        LinearLayout box = new LinearLayout(host);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(theme.rippleBg(host, theme.card, theme.border, 1, 18));
        int p = UiTheme.dp(host, 13);
        box.setPadding(p, UiTheme.dp(host, 12), p, UiTheme.dp(host, 12));

        LinearLayout top = new LinearLayout(host);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        ImageView iv = new ImageView(host);
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(UiTheme.dp(host, 18), UiTheme.dp(host, 18));
        ivLp.rightMargin = UiTheme.dp(host, 8);
        top.addView(iv, ivLp);

        TextView titleTv = theme.label(host, title, 14, theme.textPrimary, true);
        titleTv.setSingleLine(true);
        top.addView(titleTv, new LinearLayout.LayoutParams(0, -2, 1f));

        View dot = new View(host);
        dot.setBackground(theme.roundedBg(host, theme.success, Color.TRANSPARENT, 0, 99));
        top.addView(dot, new LinearLayout.LayoutParams(UiTheme.dp(host, 8), UiTheme.dp(host, 8)));
        box.addView(top);

        TextView subTv = theme.label(host, "检查中", 12, theme.textSecondary, false);
        subTv.setSingleLine(true);
        subTv.setPadding(0, UiTheme.dp(host, 6), 0, 0);
        box.addView(subTv);
        return new HealthTile(box, iv, dot, titleTv, subTv);
    }

    private static LinearLayout.LayoutParams tileLayoutParams(Context ctx, boolean rightMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);
        if (rightMargin) lp.rightMargin = UiTheme.dp(ctx, 10);
        return lp;
    }

    private void showQuickGuideDialog() {
        new AlertDialog.Builder(host)
            .setTitle("上车连接与边连边上网指南")
            .setMessage(currentTipText)
            .setPositiveButton("知道了", null)
            .show();
    }

    public void refresh() {
        boolean devMode = AppPreferences.isDeveloperModeEnabled(host);
        devChip.setVisibility(devMode ? View.VISIBLE : View.GONE);
        boolean canExport = !engine.isBusy() && engine.hasReport();
        exportChip.setAlpha(canExport ? 1.0f : 0.55f);

        boolean btPerm = engine.hasBluetoothPermissions();
        boolean btOn = engine.isBluetoothEnabled();
        BluetoothDevice sel = engine.getSelectedDevice();
        boolean hasCar = btPerm && btOn && sel != null;
        boolean vdEnabled = CarDisplayController.isVirtualDisplayModeEnabled();
        boolean daemonOn = CarDisplayController.isDaemonConnected();
        boolean shzInstalled = ShizukuClient.isShizukuInstalled(host);
        boolean shzRunning = ShizukuClient.isBinderAlive();
        boolean shzPerm = shzRunning && (ShizukuClient.isPermissionGranted() || ShizukuClient.checkSelfPermission());
        boolean notifOn = isNotificationsEnabled();
        boolean batteryFree = isBatteryOptimizationIgnored();
        boolean accOn = CarPlayAccessibilityService.isServiceEnabled();
        boolean mediaOn = CarMediaSessionTracker.isNotificationAccessEnabled(host);
        boolean wifiOn = WifiEndpointManager.inspectWifi(host).isConnected;

        OnboardingEvaluator.ReadinessReport report = OnboardingEvaluator.evaluate(
            new OnboardingEvaluator.HealthInput(
                btPerm, btOn, hasCar,
                shzInstalled, shzRunning, shzPerm, daemonOn,
                vdEnabled, notifOn, batteryFree, wifiOn));
        boolean adbPaired = BuiltinAdbEngine.isPaired(host);
        boolean daemonOutdated = daemonOn && CarDisplayController.isDaemonProtocolOutdated();
        boolean engineReady = report.displayEngineReady && !daemonOutdated;
        OnboardingEvaluator.SetupChecklist checklist = OnboardingEvaluator.evaluateSetupChecklist(
            notifOn, batteryFree, accOn, mediaOn, engineReady, report.btReady);

        // Update Hero card
        boolean active = engine.isSessionActive();
        boolean vdActive = CarDisplayController.isVirtualDisplayActive();
        boolean phoneOff = CarPlaySessionService.isPhysicalScreenOff();
        OnboardingEvaluator.ConnectionPhase phase = engine.getPhase();

        String headline = OnboardingEvaluator.resolveHeroHeadline(phase, daemonOn, vdEnabled, phoneOff);
        heroTitle.setText(headline);
        if (!active && phase != OnboardingEvaluator.ConnectionPhase.STREAMING
                && checklist.nextStepNumber > 0
                && engine.getStatusTone() != CarBridgeEngine.StatusTone.ERROR
                && engine.getStatusTone() != CarBridgeEngine.StatusTone.WARN) {
            heroDetail.setText(checklist.nextStepHint);
        } else {
            heroDetail.setText(engine.getStatusText());
        }

        if (phase == OnboardingEvaluator.ConnectionPhase.STREAMING) {
            heroCard.setBackground(theme.gradientRoundedBg(
                host, theme.heroStreamingBg, theme.heroStreamingBgEnd, theme.heroStreamingStroke, 1, 24));
            heroBadge.setText("● 正在投屏中");
            heroBadge.setBackground(theme.roundedBg(host, theme.successBg, Color.TRANSPARENT, 0, 99));
            heroBadge.setTextColor(theme.success);
            String modeSummary = vdActive
                ? (CarDisplayController.isSplitModeActive() ? "双卡分屏" : "独立全屏")
                    + (AppPreferences.loadHighFpsMode(host) ? " · 60fps" : " · 30fps")
                : "整机镜像";
            heroMetaChip.setText(modeSummary);
            heroMetaChip.setVisibility(View.VISIBLE);
        } else {
            heroCard.setBackground(theme.gradientRoundedBg(
                host, theme.heroBg, theme.heroBgEnd, theme.heroStroke, 1, 24));
            heroMetaChip.setVisibility(View.GONE);
            if (active) {
                heroBadge.setText("● 连接进行中");
                heroBadge.setBackground(theme.roundedBg(host, theme.warnBg, Color.TRANSPARENT, 0, 99));
                heroBadge.setTextColor(theme.warn);
            } else if (checklist.readyCount == checklist.totalCount) {
                heroBadge.setText("● 就绪 6/6");
                heroBadge.setBackground(theme.roundedBg(host, theme.successBg, Color.TRANSPARENT, 0, 99));
                heroBadge.setTextColor(theme.success);
            } else {
                heroBadge.setText("● 待配置 " + checklist.readyCount + "/" + checklist.totalCount);
                heroBadge.setBackground(theme.roundedBg(host, theme.warnBg, Color.TRANSPARENT, 0, 99));
                heroBadge.setTextColor(theme.warn);
            }
        }

        if (active) {
            primaryBtn.setText("结束投屏 / 停止连接");
            primaryBtn.setTextColor(0xFFFFFFFF);
            primaryBtn.setBackground(theme.rippleBg(host, theme.danger, Color.TRANSPARENT, 0, 99));
            primaryBtn.setCompoundDrawablesWithIntrinsicBounds(
                CarBridgeIcons.create(host, CarBridgeIcons.Kind.STOP, 18, Color.WHITE), null, null, null);
        } else if (engine.isLoopbackDebugConfigured()) {
            primaryBtn.setText("连接本地控制台 (127.0.0.1)");
            primaryBtn.setTextColor(theme.onPrimary);
            int endCol = theme.dark ? 0xFF0066D6 : 0xFF0062CC;
            primaryBtn.setBackground(theme.gradientRippleBg(host, theme.primary, endCol, Color.TRANSPARENT, 0, 99));
            primaryBtn.setCompoundDrawablesWithIntrinsicBounds(
                CarBridgeIcons.create(host, CarBridgeIcons.Kind.WRENCH, 18, theme.onPrimary), null, null, null);
        } else {
            primaryBtn.setText("一键连接 CarPlay");
            primaryBtn.setTextColor(theme.onPrimary);
            int endCol = theme.dark ? 0xFF0066D6 : 0xFF0062CC;
            primaryBtn.setBackground(theme.gradientRippleBg(host, theme.primary, endCol, Color.TRANSPARENT, 0, 99));
            primaryBtn.setCompoundDrawablesWithIntrinsicBounds(
                CarBridgeIcons.create(host, CarBridgeIcons.Kind.CAR, 20, theme.onPrimary), null, null, null);
        }
        refreshStreamingTimer();

        // Update 2+1 Channel Status Card
        boolean hevcPref = AppPreferences.loadPreferHevc(host);
        boolean altClusterPref = AppPreferences.loadClusterMapAltScreen(host);
        String fpsTag = AppPreferences.loadHighFpsMode(host) ? "60fps" : "30fps";
        videoChipSub.setText((hevcPref ? "HEVC" : "H.264") + " · " + fpsTag + (altClusterPref ? " · 副屏开" : ""));

        boolean wifiAud = AppPreferences.loadCarPlayWifiAudio(host);
        boolean micUplink = AppPreferences.loadCarMicUplink(host);
        audioChipSub.setText((wifiAud ? "Wi-Fi 独占" : "蓝牙路由") + (micUplink ? " · 车机麦" : ""));

        String engChipLabel = !vdEnabled ? "整机镜像模式（未用虚拟屏）"
            : (daemonOutdated ? "引擎版本旧 · 点击升级"
                : (daemonOn ? "免 Shizuku 已运行 · 状态正常"
                    : (adbPaired ? "已配对 · 点击自动唤醒" : "未激活 · 点击打开配对向导")));
        engineChipSub.setText(engChipLabel);
        engineChipDot.setBackground(theme.roundedBg(host,
            engineReady ? theme.success : theme.warn, Color.TRANSPARENT, 0, 99));
        engineChipBox.setOnClickListener(v -> fixDisplayEngine(vdEnabled, daemonOn, shzRunning, shzPerm));

        boolean allReady = checklist.readyCount == checklist.totalCount;
        if (!checklistUserToggled) {
            checklistExpanded = !allReady;
        }
        checklistTitle.setText(allReady ? "运行环境已全部就绪（点击展开详情）" : "首次运行准备（按 1→6 顺序完成）");
        checklistBadge.setText(checklist.readyCount + "/" + checklist.totalCount);
        checklistBadge.setBackground(theme.roundedBg(host, allReady ? theme.successBg : theme.warnBg, Color.TRANSPARENT, 0, 99));
        checklistBadge.setTextColor(allReady ? theme.success : theme.warn);
        updateChecklistVisibility();

        boolean waitingInbound = engine.isWaitingInbound();
        finishEarlyBtn.setVisibility(waitingInbound ? View.VISIBLE : View.GONE);

        boolean canTogglePhoneScreen = engine.isBusy() && vdActive;
        screenOffBtn.setVisibility(canTogglePhoneScreen ? View.VISIBLE : View.GONE);
        screenOffBtn.setText(phoneOff
            ? "点亮手机屏幕（车机仍在运行）"
            : "仅熄灭手机屏（车机保持常亮）");
        screenOffBtn.setCompoundDrawablesWithIntrinsicBounds(
            CarBridgeIcons.create(host, phoneOff ? CarBridgeIcons.Kind.SUN : CarBridgeIcons.Kind.MOON,
                18, theme.textPrimary), null, null, null);

        // Update 3x2 ordered setup tiles (1 -> 6)
        String btSub = !btPerm ? "点击授权蓝牙" : (!btOn ? "蓝牙未开启" : (sel != null ? engine.formatDeviceTitle(sel) : "点此广播配对"));
        String engSub = !vdEnabled ? "整机镜像模式"
            : (daemonOutdated ? "旧版引擎·点此升级"
                : (daemonOn ? "免Shizuku已运行" : (adbPaired ? "已配对·点此唤醒" : "点此无线配对")));
        styleHealthTile(tileNotif, CarBridgeIcons.Kind.BELL,
            notifOn ? "已开启" : "点此允许通知", notifOn, v -> fixNotifications());
        styleHealthTile(tileBattery, CarBridgeIcons.Kind.SHIELD,
            batteryFree ? "不受限制" : "点此加白名单", batteryFree, v -> openBatteryOptimizationSettings());
        styleHealthTile(tileAccessibility, CarBridgeIcons.Kind.BOLT,
            accOn ? "已开启·支持读码" : "点此开启（前置）", accOn, v -> openAccessibilitySettings());
        styleHealthTile(tileMediaAccess, CarBridgeIcons.Kind.SWAP,
            mediaOn ? "已开启·同步歌曲" : "点此开启（推荐）", mediaOn, v -> openMediaAccessSettings());
        styleHealthTile(tileEngine, CarBridgeIcons.Kind.DISPLAY, engSub,
            engineReady, v -> fixDisplayEngine(vdEnabled, daemonOn, shzRunning, shzPerm));
        styleHealthTile(tileBt, CarBridgeIcons.Kind.BLUETOOTH, btSub,
            report.btReady, v -> fixBluetooth(btPerm, btOn));

        // Update summary rows
        vehicleRow.valueBadge.setText(sel != null ? engine.formatDeviceTitle(sel) : "未配对");
        vehicleRow.valueBadge.setBackground(theme.roundedBg(host,
            sel != null ? theme.successBg : theme.warnBg, Color.TRANSPARENT, 0, 99));
        vehicleRow.valueBadge.setTextColor(sel != null ? theme.success : theme.warn);

        List<String> wl = CarDisplayController.loadInstalledWhitelistPackages(host);
        appsSummaryRow.valueBadge.setText(wl.size() + " 个应用");

        // Dynamic onboarding tip (compact 1-line summary on screen, full guide on tap)
        String tip;
        String shortSummary;
        if (!vdEnabled) {
            tip = "当前处于「整机镜像」模式；如需车机与手机互不干扰，可在「设置」开启独立虚拟屏。";
            shortSummary = "当前为整机镜像模式，可在设置切换独立虚拟屏";
        } else if (checklist.nextStepNumber > 0) {
            tip = "推荐按首页 1→6 顺序完成首次准备：\n"
                + "1. 状态栏通知  2. 后台防杀（不受限制）\n"
                + "3. 无障碍服务（开后再配对虚拟屏可自动读 6 位码）\n"
                + "4. 媒体通知读取  5. 虚拟屏引擎（无线配对）\n"
                + "6. 蓝牙车机（重连/新车机点「CarPlay 广播配对」）\n\n"
                + "当前建议：" + checklist.nextStepHint;
            shortSummary = checklist.nextStepHint;
        } else {
            tip = "1. 上车用法：点【一键连接 CarPlay】，在宝马屏幕选移动设备【Apple CarPlay】即可；投屏后可按电源键或点【仅熄灭手机屏】省电防烧屏。\n\n"
                + "2. 重连或换新宝马无 CarPlay 模式：点【6. 蓝牙车机 → 配对新/重连宝马 (CarPlay广播)】，再从宝马中控搜索配对。\n\n"
                + "3. 边投屏边联网：请在系统 WLAN 设置「忘记」DIRECT-BMW 热点，保留手机 5G/4G 上网。";
            shortSummary = "6 项配置已就绪 · 点击查看上车连接与边连边上网指南";
        }
        currentTipText = tip;
        guideSubLabel.setText(shortSummary);
    }

    private void styleHealthTile(
            HealthTile tile, CarBridgeIcons.Kind iconKind, String subtitle, boolean ok, View.OnClickListener onClick) {
        int accent = ok ? theme.success : theme.warn;
        int stroke = ok ? theme.border : (theme.dark ? 0x66FF9F0A : 0x66D97706);
        tile.root.setBackground(theme.rippleBg(host, theme.card, stroke, 1, 18));
        tile.iconView.setImageDrawable(CarBridgeIcons.create(host, iconKind, 18, ok ? theme.primary : theme.warn));
        tile.statusDot.setBackground(theme.roundedBg(host, accent, Color.TRANSPARENT, 0, 99));
        tile.subView.setText(subtitle);
        tile.subView.setTextColor(ok ? theme.textSecondary : theme.warn);
        tile.root.setOnClickListener(onClick);
    }

    private void onPrimaryActionClick() {
        if (engine.isSessionActive()) {
            engine.cancel("USER_STOP");
            return;
        }
        if (!engine.isLoopbackDebugConfigured()) {
            if (!engine.hasBluetoothPermissions()) {
                if (hostActions != null) hostActions.onRequestBluetoothPermission();
                return;
            }
            if (!engine.isBluetoothEnabled()) {
                Toast.makeText(host, "请先打开手机蓝牙", Toast.LENGTH_SHORT).show();
                host.startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
                return;
            }
        }
        if (hostActions != null) {
            hostActions.onRequestConnectWithCapture(() -> engine.startPrimaryConnect(host));
        } else {
            engine.startPrimaryConnect(host);
        }
    }

    private void fixBluetooth(boolean btPerm, boolean btOn) {
        if (!btPerm) {
            if (hostActions != null) hostActions.onRequestBluetoothPermission();
        } else if (!btOn) {
            host.startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
        } else {
            showVehiclePickerDialog();
        }
    }

    private void fixDisplayEngine(boolean vdEnabled, boolean daemonOn, boolean shzRunning, boolean shzPerm) {
        if (!vdEnabled) {
            Toast.makeText(host, "已选用整机镜像模式；可在「设置」切换独立虚拟屏", Toast.LENGTH_SHORT).show();
            return;
        }
        boolean needUpgrade = daemonOn && CarDisplayController.isDaemonProtocolOutdated();
        if (needUpgrade && CarDisplayController.supportsDaemonSelfUpgrade()) {
            Toast.makeText(host, "正在静默升级虚拟屏引擎至新版...", Toast.LENGTH_SHORT).show();
            CarDisplayController.selfUpgradeDaemonAsync(host, true, ok -> {
                if (!host.isFinishing() && !host.isDestroyed()) {
                    if (ok) {
                        Toast.makeText(host, "虚拟屏引擎已升级至新版", Toast.LENGTH_SHORT).show();
                    } else {
                        ShizukuWizardDialog.show(host, theme);
                    }
                }
            });
            return;
        }
        if ((!daemonOn || needUpgrade) && BuiltinAdbEngine.isPaired(host) && WifiEndpointManager.inspectWifi(host).isConnected) {
            Toast.makeText(host, needUpgrade ? "正在热升级虚拟屏引擎至新版..." : "正在免 Shizuku 自动唤醒虚拟屏引擎...", Toast.LENGTH_SHORT).show();
            BuiltinAdbEngine.autoActivateDaemonAsync(host, true, res -> {
                if (!host.isFinishing() && !host.isDestroyed()) {
                    Toast.makeText(host, res.message, Toast.LENGTH_LONG).show();
                    if (!res.daemonConnected || CarDisplayController.isDaemonProtocolOutdated()) {
                        ShizukuWizardDialog.show(host, theme);
                    }
                }
            });
            return;
        }
        if ((!daemonOn || needUpgrade) && shzRunning && shzPerm) {
            engine.ensureShizukuOrSpawn(host);
            return;
        }
        ShizukuWizardDialog.show(host, theme);
    }

    private void fixNotifications() {
        if (Build.VERSION.SDK_INT >= 33
                && host.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            if (hostActions != null) hostActions.onRequestNotificationPermission();
            return;
        }
        try {
            Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            i.putExtra(Settings.EXTRA_APP_PACKAGE, host.getPackageName());
            host.startActivity(i);
        } catch (Throwable t) {
            openAppDetailsSettings();
        }
    }

    private void openAccessibilitySettings() {
        try {
            host.startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            Toast.makeText(host,
                "请开启【CarBridge 触控服务】（若开关灰色，先到系统应用详情右上角点「允许受限设置」）",
                Toast.LENGTH_LONG).show();
        } catch (Throwable t) {
            openAppDetailsSettings();
        }
    }

    private void openMediaAccessSettings() {
        try {
            host.startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
            Toast.makeText(host,
                "请开启【CarBridge 媒体卡片服务】（若开关灰色，先到系统应用详情右上角点「允许受限设置」）",
                Toast.LENGTH_LONG).show();
        } catch (Throwable t) {
            openAppDetailsSettings();
        }
    }

    private void openBatteryOptimizationSettings() {
        try {
            Intent i = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
            host.startActivity(i);
            Toast.makeText(host, "建议将 CarBridge 电池用量设为「不受限制」", Toast.LENGTH_LONG).show();
        } catch (Throwable t) {
            openAppDetailsSettings();
        }
    }

    private void openAppDetailsSettings() {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", host.getPackageName(), null));
            host.startActivity(i);
        } catch (Throwable ignored) {}
    }

    private void showVehiclePickerDialog() {
        if (!engine.hasBluetoothPermissions()) {
            if (hostActions != null) hostActions.onRequestBluetoothPermission();
            return;
        }
        engine.refreshDevices();
        List<BluetoothDevice> list = engine.getDevices();
        if (list.isEmpty()) {
            new AlertDialog.Builder(host)
                .setTitle("未发现已配对车机")
                .setMessage("为让宝马识别到 Apple CarPlay 模式，建议先点下方「开启 CarPlay 广播配对新车机」，再在宝马中控「移动设备 → 连接新设备」搜索本手机配对。")
                .setPositiveButton("开启 CarPlay 广播配对新车机", (d, w) -> engine.startPairNewVehicleBroadcast(host))
                .setNeutralButton("打开系统蓝牙", (d, w) -> host.startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)))
                .setNegativeButton("取消", null)
                .show();
            return;
        }
        String[] titles = new String[list.size()];
        BluetoothDevice cur = engine.getSelectedDevice();
        int checked = 0;
        for (int i = 0; i < list.size(); i++) {
            BluetoothDevice d = list.get(i);
            titles[i] = engine.formatDeviceTitle(d);
            if (cur != null && cur.getAddress().equalsIgnoreCase(d.getAddress())) checked = i;
        }
        new AlertDialog.Builder(host)
            .setTitle("选择或重连宝马车机")
            .setSingleChoiceItems(titles, checked, (dialog, which) -> {
                engine.selectDevice(list.get(which));
                dialog.dismiss();
                refresh();
            })
            .setPositiveButton("配对新/重连宝马 (CarPlay广播)", (d, w) -> engine.startPairNewVehicleBroadcast(host))
            .setNeutralButton("打开蓝牙设置", (d, w) -> host.startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)))
            .setNegativeButton("关闭", null)
            .show();
    }

    private boolean isNotificationsEnabled() {
        try {
            if (Build.VERSION.SDK_INT >= 33
                    && host.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                return false;
            }
            NotificationManager nm = (NotificationManager) host.getSystemService(Context.NOTIFICATION_SERVICE);
            return nm == null || nm.areNotificationsEnabled();
        } catch (Throwable ignored) {
            return true;
        }
    }

    private boolean isBatteryOptimizationIgnored() {
        try {
            PowerManager pm = (PowerManager) host.getSystemService(Context.POWER_SERVICE);
            return pm == null || pm.isIgnoringBatteryOptimizations(host.getPackageName());
        } catch (Throwable ignored) {
            return true;
        }
    }
}
