// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.ui;

import android.app.Activity;
import android.app.Dialog;
import android.app.NotificationManager;
import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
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
import dev.carbridge.probe.data.CarDisplayProtocol;
import dev.carbridge.probe.data.CarMediaSessionTracker;
import dev.carbridge.probe.data.CarPlayAccessibilityService;
import dev.carbridge.probe.data.CarPlaySessionService;
import dev.carbridge.probe.data.ShizukuClient;
import dev.carbridge.probe.data.WifiEndpointManager;
import dev.carbridge.probe.domain.HeadunitProfileRegistry;
import dev.carbridge.probe.domain.OnboardingEvaluator;
import dev.carbridge.probe.domain.SelfCheckDiagnostics;

/**
 * Tab 1 (主页): Simplified Material 3 tonal home screen with progressive-disclosure setup card,
 * focused connection Hero card, 2-column quick tiles, and plain-language 2nd-level Mode &amp;
 * Preparation subpages.
 */
public final class DashboardTabView extends ScrollView {

    public static final int PAGE_MAIN = 0;
    public static final int PAGE_MODE = 1;
    public static final int PAGE_ENV = 2;

    public interface HostActions {
        void onRequestConnectWithCapture(Runnable connectAction);
        void onRequestBluetoothPermission();
        void onRequestNotificationPermission();
        void onNavigateToAppsTab();
        void onOpenDeveloperLab();
        void onExportDiagnosticLog();
        void onOpenAudioSettings();
        void onSubPageStateChanged();
    }

    private final Activity host;
    private final CarBridgeEngine engine;
    private final UiTheme theme;
    private final HostActions hostActions;

    private int currentPage = PAGE_MAIN;

    private final LinearLayout mainPage;
    private final LinearLayout modePage;
    private final LinearLayout envPage;

    // Hero card views
    private final LinearLayout heroCard;
    private final View heroStatusDot;
    private final TextView heroStatusText;
    private final TextView heroTimerBadge;
    private final TextView heroCarChip;
    private final TextView heroTitle;
    private final TextView heroDetail;
    private final Button primaryBtn;
    private final Button finishEarlyBtn;
    private final Button screenOffBtn;
    private final LinearLayout phoneRemoteRow;
    private final TextView clusterModeBtn;

    // Progressive-disclosure readiness area
    private final LinearLayout setupPendingCard;
    private final TextView setupProgressBadge;
    private final View setupProgressFill;
    private final TextView setupNextTitle;
    private final TextView setupNextSub;
    private final LinearLayout setupReadyStrip;
    private final TextView setupReadyText;

    // Bottom 2-column M3 quick tiles
    private final UiTheme.QuickTile vehicleTile;
    private final UiTheme.QuickTile modeTile;

    // Collapsible last-session driving health card
    private final LinearLayout lastHealthCard;
    private final View lastHealthDot;
    private final TextView lastHealthHeadline;
    private final TextView lastHealthChevron;
    private final LinearLayout lastHealthBody;
    private final TextView lastHealthMainPill;
    private final TextView lastHealthClusterPill;
    private final TextView lastHealthSmoothPill;
    private final TextView lastHealthPlainSummary;
    private final TextView lastHealthDetail;
    private boolean lastHealthExpanded = false;

    // Subpages
    private final LinearLayout modePageBody;
    private final TextView envPageModeChip;
    private final LinearLayout envPageBody;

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
                heroTimerBadge.setText("· " + formatDurationMmSs(sec));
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

        FrameLayout stack = new FrameLayout(host);
        int pad = UiTheme.dp(host, 16);

        // ==================== PAGE 0: MAIN HOME ====================
        mainPage = new LinearLayout(host);
        mainPage.setOrientation(LinearLayout.VERTICAL);
        mainPage.setPadding(pad, UiTheme.dp(host, 14), pad, UiTheme.dp(host, 24));

        // 1. Clean Top Header (CarBridge + single 使用指南 tonal pill)
        LinearLayout topBar = new LinearLayout(host);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(UiTheme.dp(host, 2), 0, UiTheme.dp(host, 2), UiTheme.dp(host, 16));

        topBar.addView(theme.label(host, "CarBridge", 24, theme.textPrimary, 700),
            new LinearLayout.LayoutParams(0, -2, 1f));

        LinearLayout guidePill = new LinearLayout(host);
        guidePill.setOrientation(LinearLayout.HORIZONTAL);
        guidePill.setGravity(Gravity.CENTER_VERTICAL);
        guidePill.setBackground(theme.rippleBg(
            host, theme.secondaryContainer, Color.TRANSPARENT, 0, 99));
        guidePill.setPadding(UiTheme.dp(host, 14), UiTheme.dp(host, 8), UiTheme.dp(host, 14), UiTheme.dp(host, 8));
        ImageView guideIcon = new ImageView(host);
        guideIcon.setImageDrawable(CarBridgeIcons.create(
            host, CarBridgeIcons.Kind.BOOK, 15, theme.onSecondaryContainer));
        LinearLayout.LayoutParams giLp = new LinearLayout.LayoutParams(UiTheme.dp(host, 15), UiTheme.dp(host, 15));
        giLp.rightMargin = UiTheme.dp(host, 6);
        guidePill.addView(guideIcon, giLp);
        guidePill.addView(theme.label(host, "使用指南", 13, theme.onSecondaryContainer, 600));
        guidePill.setOnClickListener(v -> openVisualGuide(0));
        topBar.addView(guidePill);
        mainPage.addView(topBar);

        // 2. Focused Material 3 Hero Card (borderless tonal surface)
        heroCard = new LinearLayout(host);
        heroCard.setOrientation(LinearLayout.VERTICAL);
        heroCard.setBackground(theme.roundedBg(host, theme.heroBg, Color.TRANSPARENT, 0, 24));
        int hp = UiTheme.dp(host, 20);
        heroCard.setPadding(hp, hp, hp, hp);

        LinearLayout heroTopRow = new LinearLayout(host);
        heroTopRow.setOrientation(LinearLayout.HORIZONTAL);
        heroTopRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout statusPill = new LinearLayout(host);
        statusPill.setOrientation(LinearLayout.HORIZONTAL);
        statusPill.setGravity(Gravity.CENTER_VERTICAL);
        statusPill.setBackground(theme.roundedBg(host, theme.card, Color.TRANSPARENT, 0, 99));
        statusPill.setPadding(UiTheme.dp(host, 10), UiTheme.dp(host, 5), UiTheme.dp(host, 12), UiTheme.dp(host, 5));

        heroStatusDot = new View(host);
        heroStatusDot.setBackground(theme.roundedBg(host, theme.primary, Color.TRANSPARENT, 0, 99));
        LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(UiTheme.dp(host, 7), UiTheme.dp(host, 7));
        dLp.rightMargin = UiTheme.dp(host, 6);
        statusPill.addView(heroStatusDot, dLp);

        heroStatusText = theme.label(host, "待连接", 12, theme.textPrimary, 600);
        statusPill.addView(heroStatusText);

        heroTimerBadge = theme.label(host, "", 12, theme.success, 700);
        UiTheme.applyTabularNums(heroTimerBadge);
        heroTimerBadge.setPadding(UiTheme.dp(host, 4), 0, 0, 0);
        heroTimerBadge.setVisibility(View.GONE);
        statusPill.addView(heroTimerBadge);
        heroTopRow.addView(statusPill);

        heroTopRow.addView(new View(host), new LinearLayout.LayoutParams(0, 1, 1f));

        heroCarChip = theme.label(host, "选择车机 ›", 12, theme.onPrimaryContainer, 600);
        heroCarChip.setSingleLine(true);
        heroCarChip.setEllipsize(TextUtils.TruncateAt.END);
        heroCarChip.setBackground(theme.rippleBg(host, Color.TRANSPARENT, Color.TRANSPARENT, 0, 99));
        heroCarChip.setPadding(UiTheme.dp(host, 8), UiTheme.dp(host, 4), UiTheme.dp(host, 4), UiTheme.dp(host, 4));
        heroCarChip.setOnClickListener(v -> openMyVehicleSheet());
        heroTopRow.addView(heroCarChip);
        heroCard.addView(heroTopRow);

        heroTitle = theme.label(host, "准备就绪，上车即连", 23, theme.onHero, 700);
        heroTitle.setPadding(0, UiTheme.dp(host, 16), 0, UiTheme.dp(host, 6));
        heroCard.addView(heroTitle);

        heroDetail = theme.label(host, "上车启动后点击下方按钮，手机将自动连接车机屏幕。", 13, theme.textSecondary, 400);
        heroDetail.setLineSpacing(UiTheme.dp(host, 3), 1f);
        heroDetail.setPadding(0, 0, 0, UiTheme.dp(host, 18));
        heroCard.addView(heroDetail);

        primaryBtn = theme.primaryButton(host, "开始连接车机");
        primaryBtn.setCompoundDrawablePadding(UiTheme.dp(host, 8));
        primaryBtn.setOnClickListener(v -> onPrimaryActionClick());
        heroCard.addView(primaryBtn, new LinearLayout.LayoutParams(-1, UiTheme.dp(host, 52)));

        finishEarlyBtn = theme.tonalButton(host, "提前结束等待");
        finishEarlyBtn.setVisibility(View.GONE);
        finishEarlyBtn.setOnClickListener(v -> engine.finishPhase1Early(host, true, true));
        LinearLayout.LayoutParams feLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(host, 46));
        feLp.topMargin = UiTheme.dp(host, 10);
        heroCard.addView(finishEarlyBtn, feLp);

        screenOffBtn = theme.capsuleButton(
            host, "仅熄灭手机屏（车机保持常亮）", theme.card, Color.TRANSPARENT, theme.primary, 46);
        screenOffBtn.setCompoundDrawablePadding(UiTheme.dp(host, 8));
        screenOffBtn.setVisibility(View.GONE);
        screenOffBtn.setOnClickListener(v -> {
            CarPlaySessionService.togglePhoneScreenOff(host);
            refresh();
        });
        LinearLayout.LayoutParams soLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(host, 46));
        soLp.topMargin = UiTheme.dp(host, 10);
        heroCard.addView(screenOffBtn, soLp);

        phoneRemoteRow = new LinearLayout(host);
        phoneRemoteRow.setOrientation(LinearLayout.HORIZONTAL);
        phoneRemoteRow.setVisibility(View.GONE);
        addRemoteQuickBtn(phoneRemoteRow, "桌面", false, () -> CarDisplayController.toggleHomeOverlay(null));
        addRemoteQuickBtn(phoneRemoteRow, "返回", false, CarDisplayController::dispatchVirtualBackKey);
        addRemoteQuickBtn(phoneRemoteRow, "高德", false, () -> {
            CarDisplayController.setHomeOverlayVisible(false);
            boolean ok = CarDisplayController.launchPackageOnDisplay(dev.carbridge.probe.domain.AppCatalog.PKG_AMAP_PHONE, null)
                || CarDisplayController.launchPackageOnDisplay(dev.carbridge.probe.domain.AppCatalog.PKG_AMAP_AUTO, null);
            host.runOnUiThread(() -> Toast.makeText(
                host, ok ? "已切到高德地图" : "未检测到高德地图", Toast.LENGTH_SHORT).show());
        });
        addRemoteQuickBtn(phoneRemoteRow, "播/停", true, () -> CarMediaSessionTracker.playPause(host));
        LinearLayout.LayoutParams prLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(host, 40));
        prLp.topMargin = UiTheme.dp(host, 8);
        heroCard.addView(phoneRemoteRow, prLp);

        clusterModeBtn = theme.label(host, "仪表盘：实时地图 · 点此切精简卡片", 13, theme.onSecondaryContainer, 600);
        clusterModeBtn.setGravity(Gravity.CENTER);
        clusterModeBtn.setSingleLine(true);
        clusterModeBtn.setBackground(theme.rippleBg(host, theme.card, Color.TRANSPARENT, 0, 12));
        clusterModeBtn.setVisibility(View.GONE);
        clusterModeBtn.setOnClickListener(v -> {
            boolean nextCardOnly = !AppPreferences.loadClusterNavCardOnly(host);
            AppPreferences.saveClusterNavCardOnly(host, nextCardOnly);
            refresh();
            Toast.makeText(host,
                nextCardOnly ? "仪表盘已切为精简导航卡片" : "仪表盘已切为实时地图镜像",
                Toast.LENGTH_SHORT).show();
        });
        LinearLayout.LayoutParams cmLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(host, 38));
        cmLp.topMargin = UiTheme.dp(host, 8);
        heroCard.addView(clusterModeBtn, cmLp);

        LinearLayout.LayoutParams hcLp = new LinearLayout.LayoutParams(-1, -2);
        hcLp.bottomMargin = UiTheme.dp(host, 14);
        mainPage.addView(heroCard, hcLp);

        // 3a. Progressive-Disclosure Setup Pending Card (shown only when steps remain)
        setupPendingCard = new LinearLayout(host);
        setupPendingCard.setOrientation(LinearLayout.VERTICAL);
        setupPendingCard.setBackground(theme.rippleBg(host, theme.warnBg, Color.TRANSPARENT, 0, 20));
        int spPad = UiTheme.dp(host, 16);
        setupPendingCard.setPadding(spPad, spPad, spPad, spPad);
        setupPendingCard.setOnClickListener(v -> openSubPage(PAGE_ENV));

        LinearLayout spHead = new LinearLayout(host);
        spHead.setOrientation(LinearLayout.HORIZONTAL);
        spHead.setGravity(Gravity.CENTER_VERTICAL);
        spHead.addView(theme.label(host, "首次使用准备", 15, theme.textPrimary, 700),
            new LinearLayout.LayoutParams(0, -2, 1f));
        setupProgressBadge = theme.label(host, "去完成 ›", 12, theme.warn, 700);
        spHead.addView(setupProgressBadge);
        setupPendingCard.addView(spHead);

        FrameLayout track = new FrameLayout(host);
        track.setBackground(theme.roundedBg(host, theme.card, Color.TRANSPARENT, 0, 99));
        setupProgressFill = new View(host);
        setupProgressFill.setBackground(theme.roundedBg(host, theme.warn, Color.TRANSPARENT, 0, 99));
        track.addView(setupProgressFill, new FrameLayout.LayoutParams(UiTheme.dp(host, 12), -1));
        LinearLayout.LayoutParams trLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(host, 5));
        trLp.topMargin = UiTheme.dp(host, 10);
        trLp.bottomMargin = UiTheme.dp(host, 10);
        setupPendingCard.addView(track, trLp);

        setupNextTitle = theme.label(host, "点击完成基础权限设置", 14, theme.textPrimary, 600);
        setupPendingCard.addView(setupNextTitle);
        setupNextSub = theme.label(host, "只需设置一次，以后上车自动连接", 12, theme.textSecondary, 400);
        setupNextSub.setPadding(0, UiTheme.dp(host, 3), 0, 0);
        setupPendingCard.addView(setupNextSub);

        LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(-1, -2);
        spLp.bottomMargin = UiTheme.dp(host, 14);
        mainPage.addView(setupPendingCard, spLp);

        // 3b. Collapsed 1-Line Readiness Strip (shown when all ready)
        setupReadyStrip = new LinearLayout(host);
        setupReadyStrip.setOrientation(LinearLayout.HORIZONTAL);
        setupReadyStrip.setGravity(Gravity.CENTER_VERTICAL);
        setupReadyStrip.setBackground(theme.rippleBg(host, theme.successBg, Color.TRANSPARENT, 0, 16));
        setupReadyStrip.setPadding(UiTheme.dp(host, 14), UiTheme.dp(host, 12), UiTheme.dp(host, 14), UiTheme.dp(host, 12));
        setupReadyStrip.setOnClickListener(v -> openSubPage(PAGE_ENV));

        ImageView okIcon = new ImageView(host);
        okIcon.setImageDrawable(CarBridgeIcons.create(host, CarBridgeIcons.Kind.CHECK_CIRCLE, 18, theme.success));
        LinearLayout.LayoutParams okLp = new LinearLayout.LayoutParams(UiTheme.dp(host, 18), UiTheme.dp(host, 18));
        okLp.rightMargin = UiTheme.dp(host, 8);
        setupReadyStrip.addView(okIcon, okLp);

        setupReadyText = theme.label(host, "独立车机屏与所需权限已全部就绪", 13, theme.success, 600);
        setupReadyStrip.addView(setupReadyText, new LinearLayout.LayoutParams(0, -2, 1f));
        setupReadyStrip.addView(theme.label(host, "查看 ›", 12, theme.success, 600));
        setupReadyStrip.setVisibility(View.GONE);

        LinearLayout.LayoutParams srLp = new LinearLayout.LayoutParams(-1, -2);
        srLp.bottomMargin = UiTheme.dp(host, 14);
        mainPage.addView(setupReadyStrip, srLp);

        // 4. Bottom 2-Column Material 3 Quick Tiles (我的车机 + 投屏方式)
        LinearLayout tilesRow = new LinearLayout(host);
        tilesRow.setOrientation(LinearLayout.HORIZONTAL);

        vehicleTile = theme.createQuickTile(
            host,
            CarBridgeIcons.Kind.CAR,
            theme.primaryContainer,
            theme.onPrimaryContainer,
            "我的车机",
            "点击选择或配对",
            this::openMyVehicleSheet);
        LinearLayout.LayoutParams vtLp = new LinearLayout.LayoutParams(0, -2, 1f);
        vtLp.rightMargin = UiTheme.dp(host, 12);
        tilesRow.addView(vehicleTile.root, vtLp);

        modeTile = theme.createQuickTile(
            host,
            CarBridgeIcons.Kind.DISPLAY,
            theme.secondaryContainer,
            theme.onSecondaryContainer,
            "投屏方式",
            "独立车机屏",
            () -> openSubPage(PAGE_MODE));
        tilesRow.addView(modeTile.root, new LinearLayout.LayoutParams(0, -2, 1f));

        mainPage.addView(tilesRow);

        // 5. Collapsible Last-Session Health Summary Card (hidden when no session recorded yet)
        lastHealthCard = new LinearLayout(host);
        lastHealthCard.setOrientation(LinearLayout.VERTICAL);
        lastHealthCard.setBackground(theme.roundedBg(host, theme.card, Color.TRANSPARENT, 0, 18));
        int lhPad = UiTheme.dp(host, 14);
        lastHealthCard.setPadding(lhPad, lhPad, lhPad, lhPad);
        lastHealthCard.setVisibility(View.GONE);

        LinearLayout lhHead = new LinearLayout(host);
        lhHead.setOrientation(LinearLayout.HORIZONTAL);
        lhHead.setGravity(Gravity.CENTER_VERTICAL);
        lastHealthDot = new View(host);
        lastHealthDot.setBackground(theme.roundedBg(host, theme.success, Color.TRANSPARENT, 0, 99));
        LinearLayout.LayoutParams lhdLp = new LinearLayout.LayoutParams(UiTheme.dp(host, 8), UiTheme.dp(host, 8));
        lhdLp.rightMargin = UiTheme.dp(host, 8);
        lhHead.addView(lastHealthDot, lhdLp);
        lastHealthHeadline = theme.label(host, "最近驾驶 · 稳定", 13, theme.textPrimary, 600);
        lhHead.addView(lastHealthHeadline, new LinearLayout.LayoutParams(0, -2, 1f));
        lastHealthChevron = theme.label(host, "详情 ▾", 12, theme.textSecondary, 600);
        lhHead.addView(lastHealthChevron);
        lastHealthCard.addView(lhHead);

        lastHealthBody = new LinearLayout(host);
        lastHealthBody.setOrientation(LinearLayout.VERTICAL);
        lastHealthBody.setPadding(0, UiTheme.dp(host, 10), 0, 0);
        lastHealthBody.setVisibility(View.GONE);

        LinearLayout lhPillsRow = new LinearLayout(host);
        lhPillsRow.setOrientation(LinearLayout.HORIZONTAL);
        lastHealthMainPill = createHealthStatusPill("主屏 · 平稳");
        lastHealthClusterPill = createHealthStatusPill("仪表盘 · 正常");
        lastHealthSmoothPill = createHealthStatusPill("画面 · 0 丢帧");
        LinearLayout.LayoutParams hp1 = new LinearLayout.LayoutParams(0, UiTheme.dp(host, 28), 1f);
        hp1.rightMargin = UiTheme.dp(host, 6);
        LinearLayout.LayoutParams hp2 = new LinearLayout.LayoutParams(0, UiTheme.dp(host, 28), 1f);
        hp2.rightMargin = UiTheme.dp(host, 6);
        LinearLayout.LayoutParams hp3 = new LinearLayout.LayoutParams(0, UiTheme.dp(host, 28), 1f);
        lhPillsRow.addView(lastHealthMainPill, hp1);
        lhPillsRow.addView(lastHealthClusterPill, hp2);
        lhPillsRow.addView(lastHealthSmoothPill, hp3);
        LinearLayout.LayoutParams prRowLp = new LinearLayout.LayoutParams(-1, -2);
        prRowLp.bottomMargin = UiTheme.dp(host, 8);
        lastHealthBody.addView(lhPillsRow, prRowLp);

        lastHealthPlainSummary = theme.label(host, "", 13, theme.textPrimary, 500);
        lastHealthPlainSummary.setLineSpacing(UiTheme.dp(host, 2), 1f);
        lastHealthBody.addView(lastHealthPlainSummary);

        lastHealthDetail = theme.label(host, "", 11, theme.textSecondary, 400);
        lastHealthDetail.setLineSpacing(UiTheme.dp(host, 2), 1f);
        lastHealthDetail.setPadding(0, UiTheme.dp(host, 6), 0, 0);
        lastHealthBody.addView(lastHealthDetail);

        LinearLayout lhActionsRow = new LinearLayout(host);
        lhActionsRow.setOrientation(LinearLayout.HORIZONTAL);
        Button selfCheckBtn = theme.tonalButton(host, "连接体检");
        selfCheckBtn.setTextSize(12);
        selfCheckBtn.setOnClickListener(v -> openSelfCheckSheet());
        LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(0, UiTheme.dp(host, 36), 1f);
        scLp.rightMargin = UiTheme.dp(host, 8);
        lhActionsRow.addView(selfCheckBtn, scLp);

        Button exportHealthBtn = theme.tonalButton(host, "导出日志");
        exportHealthBtn.setTextSize(12);
        exportHealthBtn.setOnClickListener(v -> {
            if (hostActions != null) hostActions.onExportDiagnosticLog();
        });
        lhActionsRow.addView(exportHealthBtn, new LinearLayout.LayoutParams(0, UiTheme.dp(host, 36), 1f));
        LinearLayout.LayoutParams ehLp = new LinearLayout.LayoutParams(-1, -2);
        ehLp.topMargin = UiTheme.dp(host, 10);
        lastHealthBody.addView(lhActionsRow, ehLp);
        lastHealthCard.addView(lastHealthBody);

        lastHealthCard.setOnClickListener(v -> {
            lastHealthExpanded = !lastHealthExpanded;
            lastHealthBody.setVisibility(lastHealthExpanded ? View.VISIBLE : View.GONE);
            lastHealthChevron.setText(lastHealthExpanded ? "收起 ▴" : "详情 ▾");
        });

        LinearLayout.LayoutParams lhCardLp = new LinearLayout.LayoutParams(-1, -2);
        lhCardLp.topMargin = UiTheme.dp(host, 12);
        mainPage.addView(lastHealthCard, lhCardLp);

        // ==================== PAGE 1: PROJECTION MODE SUBPAGE ====================
        modePage = new LinearLayout(host);
        modePage.setOrientation(LinearLayout.VERTICAL);
        modePage.setPadding(pad, UiTheme.dp(host, 12), pad, UiTheme.dp(host, 24));
        modePage.setVisibility(View.GONE);
        modePage.addView(buildSubPageHeader("投屏方式", null));
        modePageBody = new LinearLayout(host);
        modePageBody.setOrientation(LinearLayout.VERTICAL);
        modePage.addView(modePageBody);

        // ==================== PAGE 2: PREPARATION SUBPAGE ====================
        envPage = new LinearLayout(host);
        envPage.setOrientation(LinearLayout.VERTICAL);
        envPage.setPadding(pad, UiTheme.dp(host, 12), pad, UiTheme.dp(host, 24));
        envPage.setVisibility(View.GONE);
        envPageModeChip = theme.badge(host, "独立车机屏", theme.primaryContainer, theme.onPrimaryContainer);
        envPage.addView(buildSubPageHeader("使用准备", envPageModeChip));
        envPageBody = new LinearLayout(host);
        envPageBody.setOrientation(LinearLayout.VERTICAL);
        envPage.addView(envPageBody);

        stack.addView(mainPage, new FrameLayout.LayoutParams(-1, -2));
        stack.addView(modePage, new FrameLayout.LayoutParams(-1, -2));
        stack.addView(envPage, new FrameLayout.LayoutParams(-1, -2));
        addView(stack);
        refresh();
    }

    private LinearLayout buildSubPageHeader(String title, View trailingView) {
        LinearLayout bar = new LinearLayout(host);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(0, 0, 0, UiTheme.dp(host, 14));

        TextView backBtn = theme.label(host, "‹ 返回", 14, theme.onSecondaryContainer, 600);
        backBtn.setBackground(theme.rippleBg(host, theme.secondaryContainer, Color.TRANSPARENT, 0, 99));
        backBtn.setPadding(UiTheme.dp(host, 14), UiTheme.dp(host, 7), UiTheme.dp(host, 16), UiTheme.dp(host, 7));
        backBtn.setOnClickListener(v -> openSubPage(PAGE_MAIN));
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(-2, -2);
        bLp.rightMargin = UiTheme.dp(host, 12);
        bar.addView(backBtn, bLp);

        bar.addView(theme.label(host, title, 20, theme.textPrimary, 700),
            new LinearLayout.LayoutParams(0, -2, 1f));
        if (trailingView != null) {
            bar.addView(trailingView);
        }
        return bar;
    }

    public void openSubPage(int page) {
        currentPage = page;
        mainPage.setVisibility(page == PAGE_MAIN ? View.VISIBLE : View.GONE);
        modePage.setVisibility(page == PAGE_MODE ? View.VISIBLE : View.GONE);
        envPage.setVisibility(page == PAGE_ENV ? View.VISIBLE : View.GONE);
        scrollTo(0, 0);
        refresh();
        if (hostActions != null) {
            hostActions.onSubPageStateChanged();
        }
    }

    public boolean isInSubPage() {
        return currentPage != PAGE_MAIN;
    }

    public boolean handleBackPressed() {
        if (currentPage != PAGE_MAIN) {
            openSubPage(PAGE_MAIN);
            return true;
        }
        return false;
    }

    /** Public entry so Settings "我的车机" opens the exact same unified vehicle &amp; brand sheet. */
    public void openMyVehicleSheet() {
        showVehiclePickerSheet();
    }

    private void openVisualGuide(int initialPage) {
        VisualGuideSheet.show(host, theme, initialPage, new VisualGuideSheet.Actions() {
            @Override
            public void onOpenModePage() {
                openSubPage(PAGE_MODE);
            }

            @Override
            public void onOpenWirelessDebugWizard() {
                ShizukuWizardDialog.show(host, theme);
            }

            @Override
            public void onOpenEnvironmentPage() {
                openSubPage(PAGE_ENV);
            }

            @Override
            public void onOpenVehiclePairing() {
                showVehiclePickerSheet();
            }
        });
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
            heroTimerBadge.setText("· " + formatDurationMmSs(sec));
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

    public void refresh() {
        boolean btPerm = engine.hasBluetoothPermissions();
        boolean btOn = engine.isBluetoothEnabled();
        BluetoothDevice sel = engine.getSelectedDevice();
        boolean hasCar = btPerm && btOn && sel != null;
        boolean vdEnabled = CarDisplayController.isVirtualDisplayModeEnabled();
        boolean daemonOn = CarDisplayController.isDaemonConnected();
        boolean daemonOutdated = daemonOn && CarDisplayController.isDaemonProtocolOutdated();
        boolean daemonReady = daemonOn && !daemonOutdated;
        boolean notifOn = isNotificationsEnabled();
        boolean basePermReady = btPerm && notifOn;
        boolean batteryFree = isBatteryOptimizationIgnored();
        boolean accOn = CarPlayAccessibilityService.isServiceEnabled();
        boolean mediaOn = CarMediaSessionTracker.isNotificationAccessEnabled(host);
        boolean hasSecure = BuiltinAdbEngine.hasWriteSecureSettings(host);
        String savedBtMac = AppPreferences.loadControllerBtMac(host).trim();
        boolean btMacAuto = AppPreferences.isControllerBtMacAutoDetected(host);
        boolean btMacReady = !savedBtMac.isEmpty();

        OnboardingEvaluator.ModeEnvReport envReport = OnboardingEvaluator.evaluateModeEnvironment(
            vdEnabled, daemonReady, btMacReady, basePermReady, batteryFree, mediaOn, accOn, hasCar);
        boolean allRemainingReady = hasSecure && btMacReady && batteryFree && mediaOn && accOn;
        OnboardingEvaluator.LinearSetupStep linearStep = OnboardingEvaluator.evaluateLinearSetupStep(
            vdEnabled, basePermReady, accOn, daemonReady, daemonOutdated, allRemainingReady, hasCar);
        boolean allEnvReady = vdEnabled
            ? (linearStep.stepNumber == 0)
            : (envReport.readyCount == envReport.totalCount);

        boolean active = engine.isSessionActive();
        boolean vdActive = CarDisplayController.isVirtualDisplayActive();
        boolean phoneOff = CarPlaySessionService.isPhysicalScreenOff();
        OnboardingEvaluator.ConnectionPhase phase = engine.getPhase();

        HeadunitProfileRegistry.HeadunitProfile effProfile = engine.getEffectiveHeadunitProfile();
        String carName = sel != null ? engine.formatDeviceTitle(sel) : effProfile.brandName;
        heroCarChip.setText((sel != null ? carName : "选择我的车机") + " ›");

        // --- Update Material 3 Hero Card ---
        if (phase == OnboardingEvaluator.ConnectionPhase.STREAMING) {
            heroCard.setBackground(theme.roundedBg(host, theme.heroStreamingBg, Color.TRANSPARENT, 0, 24));
            heroStatusDot.setBackground(theme.roundedBg(host, theme.success, Color.TRANSPARENT, 0, 99));
            heroStatusText.setText("已连接");
            heroStatusText.setTextColor(theme.success);
            heroTitle.setText(phoneOff ? "车机运行中 · 手机已息屏" : "已连接车机");
            heroDetail.setText(vdActive
                ? "车机正在独立显示导航与音乐，手机可放心锁屏或自由使用。"
                : "正在将手机画面实时同步到车机屏幕，请保持手机亮屏。");
        } else {
            heroCard.setBackground(theme.roundedBg(host, theme.heroBg, Color.TRANSPARENT, 0, 24));
            if (active) {
                heroStatusDot.setBackground(theme.roundedBg(host, theme.warn, Color.TRANSPARENT, 0, 99));
                heroStatusText.setText("连接中");
                heroStatusText.setTextColor(theme.warn);
                heroTitle.setText("正在连接车机...");
                heroDetail.setText(engine.getStatusText());
            } else if (allEnvReady) {
                heroStatusDot.setBackground(theme.roundedBg(host, theme.success, Color.TRANSPARENT, 0, 99));
                heroStatusText.setText("已就绪");
                heroStatusText.setTextColor(theme.success);
                heroTitle.setText("准备就绪，上车即连");
                heroDetail.setText(vdEnabled
                    ? "点下方按钮即可连接车机；连上后可锁屏省电，车机画面不受影响。"
                    : "当前为直接投屏模式，点下方按钮即可将手机画面投到车机屏幕。");
            } else {
                heroStatusDot.setBackground(theme.roundedBg(host, theme.warn, Color.TRANSPARENT, 0, 99));
                heroStatusText.setText("待准备");
                heroStatusText.setTextColor(theme.warn);
                heroTitle.setText("还差几步就能上车使用");
                heroDetail.setText(vdEnabled
                    ? linearStep.subtitle
                    : plainNextStepHint(vdEnabled, daemonReady, hasCar, basePermReady, envReport));
            }
        }

        if (active) {
            primaryBtn.setText("断开连接");
            primaryBtn.setTextColor(Color.WHITE);
            primaryBtn.setBackground(theme.rippleBg(host, theme.danger, Color.TRANSPARENT, 0, 99));
            primaryBtn.setCompoundDrawablesWithIntrinsicBounds(
                CarBridgeIcons.create(host, CarBridgeIcons.Kind.STOP, 18, Color.WHITE), null, null, null);
        } else if (engine.isLoopbackDebugConfigured()) {
            primaryBtn.setText("连接本地测试端");
            primaryBtn.setTextColor(theme.onPrimary);
            primaryBtn.setBackground(theme.rippleBg(host, theme.primary, Color.TRANSPARENT, 0, 99));
            primaryBtn.setCompoundDrawablesWithIntrinsicBounds(
                CarBridgeIcons.create(host, CarBridgeIcons.Kind.WRENCH, 18, theme.onPrimary), null, null, null);
        } else {
            primaryBtn.setText("开始连接车机");
            primaryBtn.setTextColor(theme.onPrimary);
            primaryBtn.setBackground(theme.rippleBg(host, theme.primary, Color.TRANSPARENT, 0, 99));
            primaryBtn.setCompoundDrawablesWithIntrinsicBounds(
                CarBridgeIcons.create(host, CarBridgeIcons.Kind.CAR, 20, theme.onPrimary), null, null, null);
        }
        refreshStreamingTimer();

        finishEarlyBtn.setVisibility(engine.isWaitingInbound() ? View.VISIBLE : View.GONE);

        boolean canTogglePhoneScreen = engine.isBusy() && vdActive;
        screenOffBtn.setVisibility(canTogglePhoneScreen ? View.VISIBLE : View.GONE);
        screenOffBtn.setText(phoneOff ? "点亮手机屏幕" : "仅熄灭手机屏（车机保持常亮）");
        screenOffBtn.setCompoundDrawablesWithIntrinsicBounds(
            CarBridgeIcons.create(host, phoneOff ? CarBridgeIcons.Kind.SUN : CarBridgeIcons.Kind.MOON,
                18, theme.primary), null, null, null);
        phoneRemoteRow.setVisibility(canTogglePhoneScreen && !phoneOff ? View.VISIBLE : View.GONE);
        boolean showClusterQuickToggle = canTogglePhoneScreen && !phoneOff
            && AppPreferences.loadClusterMapAltScreen(host);
        clusterModeBtn.setVisibility(showClusterQuickToggle ? View.VISIBLE : View.GONE);
        if (showClusterQuickToggle) {
            boolean cardOnly = AppPreferences.loadClusterNavCardOnly(host);
            clusterModeBtn.setText(cardOnly
                ? "仪表盘：精简导航卡片 · 点此切实时地图"
                : "仪表盘：实时地图镜像 · 点此切精简卡片");
        }

        // --- Progressive-Disclosure Readiness Area ---
        if (allEnvReady) {
            setupPendingCard.setVisibility(View.GONE);
            setupReadyStrip.setVisibility(View.VISIBLE);
            setupReadyText.setText(vdEnabled
                ? "独立车机屏与所需权限已全部就绪"
                : "直接投屏所需的基础权限已就绪");
        } else {
            setupPendingCard.setVisibility(View.VISIBLE);
            setupReadyStrip.setVisibility(View.GONE);
            int dispReady = vdEnabled ? (envReport.readyCount + (hasSecure ? 1 : 0)) : envReport.readyCount;
            int dispTotal = vdEnabled ? (envReport.totalCount + 1) : envReport.totalCount;
            int remain = Math.max(1, dispTotal - dispReady);
            setupProgressBadge.setText("还差 " + remain + " 项 · 去完成 ›");
            final float ratio = dispTotal > 0 ? ((float) dispReady / dispTotal) : 0f;
            setupProgressFill.post(() -> {
                View parent = (View) setupProgressFill.getParent();
                if (parent != null && parent.getWidth() > 0) {
                    FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) setupProgressFill.getLayoutParams();
                    lp.width = Math.max(UiTheme.dp(host, ratio > 0f ? 10 : 0),
                        Math.round(parent.getWidth() * ratio));
                    setupProgressFill.setLayoutParams(lp);
                }
            });
            setupNextTitle.setText(vdEnabled
                ? linearStep.title
                : plainNextStepTitle(vdEnabled, daemonReady, daemonOutdated, hasCar, basePermReady));
            setupNextSub.setText(vdEnabled
                ? linearStep.subtitle
                : plainNextStepHint(vdEnabled, daemonReady, hasCar, basePermReady, envReport));
        }

        // --- Update 2-Column Quick Tiles ---
        vehicleTile.subtitleView.setText(sel != null
            ? engine.formatDeviceTitle(sel)
            : (effProfile.brandName + " · 未配对"));
        modeTile.subtitleView.setText(vdEnabled ? "独立车机屏（推荐）" : "直接投屏（免配对）");

        String healthRaw = AppPreferences.loadLastSessionHealthSummary(host);
        dev.carbridge.probe.domain.SessionHealthSummary.CardDisplay healthCard =
            dev.carbridge.probe.domain.SessionHealthSummary.parseForHomeCard(healthRaw);
        if (healthCard == null) {
            lastHealthCard.setVisibility(View.GONE);
        } else {
            lastHealthCard.setVisibility(View.VISIBLE);
            int dotColor = healthCard.degraded
                ? theme.danger
                : (healthCard.healthy ? theme.success : theme.warn);
            lastHealthDot.setBackground(theme.roundedBg(host, dotColor, Color.TRANSPARENT, 0, 99));
            lastHealthHeadline.setText(healthCard.headline);
            styleHealthStatusPill(lastHealthMainPill, healthCard.mainScreenBadge, healthCard.mainScreenOk);
            styleHealthStatusPill(lastHealthClusterPill, healthCard.clusterBadge, healthCard.clusterOk);
            styleHealthStatusPill(lastHealthSmoothPill, healthCard.smoothnessBadge, healthCard.smoothnessOk);
            lastHealthPlainSummary.setText(healthCard.plainSummary);
            long healthTs = AppPreferences.loadLastSessionHealthTimeMs(host);
            String timeSuffix = "";
            if (healthTs > 0L) {
                java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault());
                timeSuffix = "\n记录时间：" + sdf.format(new java.util.Date(healthTs));
            }
            lastHealthDetail.setText(healthCard.detailLine + timeSuffix);
            lastHealthBody.setVisibility(lastHealthExpanded ? View.VISIBLE : View.GONE);
            lastHealthChevron.setText(lastHealthExpanded ? "收起 ▴" : "详情 ▾");
        }

        // Render active 2nd-level subpages on demand
        if (currentPage == PAGE_MODE) {
            rebuildModeSubPage(vdEnabled, daemonReady, daemonOutdated);
        } else if (currentPage == PAGE_ENV) {
            rebuildEnvSubPage(vdEnabled, daemonOn, daemonReady, daemonOutdated,
                btMacReady, btMacAuto, savedBtMac, basePermReady, btPerm, notifOn,
                batteryFree, mediaOn, accOn, hasSecure);
        }
    }

    private String plainNextStepTitle(
            boolean vdEnabled, boolean daemonReady, boolean daemonOutdated,
            boolean hasCar, boolean basePermReady) {
        if (vdEnabled && !daemonReady) {
            return daemonOutdated ? "点击一键升级独立车机屏" : "下一步：连一次 Wi-Fi 开启独立车机屏";
        }
        if (!basePermReady) {
            return "下一步：允许蓝牙与通知权限";
        }
        if (!hasCar) {
            return "下一步：配对或选择你的车机";
        }
        return "下一步：一键开启剩余权限";
    }

    private String plainNextStepHint(
            boolean vdEnabled, boolean daemonReady, boolean hasCar,
            boolean basePermReady, OnboardingEvaluator.ModeEnvReport envReport) {
        if (vdEnabled && !daemonReady) {
            return "连任意 Wi-Fi 配对一次即可，之后上车不用再设，手机还能锁屏省电。";
        }
        if (!basePermReady) {
            return "开启后手机才能连接车机，并在状态栏保持稳定运行。";
        }
        if (!hasCar) {
            return "在「我的车机」里选好常用车辆，以后上车一点就通。";
        }
        return "点这里可一键补齐后台保活、音乐封面同步与旋钮操作权限。";
    }

    private void rebuildModeSubPage(boolean vdEnabled, boolean daemonReady, boolean daemonOutdated) {
        modePageBody.removeAllViews();

        TextView intro = theme.label(host,
            "根据平时用车习惯选择即可，随时都能切换。",
            13, theme.textSecondary, 400);
        intro.setPadding(UiTheme.dp(host, 4), 0, UiTheme.dp(host, 4), UiTheme.dp(host, 14));
        modePageBody.addView(intro);

        LinearLayout vdCard = buildModeChoiceCard(
            "独立车机屏",
            "推荐",
            theme.primaryContainer,
            theme.onPrimaryContainer,
            vdEnabled,
            new String[] {
                "• 车机独立显示导航与音乐，手机可以锁屏省电或正常回消息。",
                "• 首次连一次 Wi-Fi 完成开启后，剩余权限都能一键自动搞定。",
                daemonReady
                    ? "• 当前状态：已开启并就绪，随时可上车连接。"
                    : (daemonOutdated
                        ? "• 当前状态：检测到新版，点击即可自动升级。"
                        : "• 开启前准备：需先连任意 Wi-Fi 完成一次 6 位码配对。")
            },
            () -> {
                if (vdEnabled && daemonReady) return;
                ProjectionModeHelper.requestSwitchToVirtualMode(
                    host, theme, this::refresh, () -> openVisualGuide(1));
            });
        LinearLayout.LayoutParams c1Lp = new LinearLayout.LayoutParams(-1, -2);
        c1Lp.bottomMargin = UiTheme.dp(host, 12);
        modePageBody.addView(vdCard, c1Lp);

        LinearLayout mirrorCard = buildModeChoiceCard(
            "直接投屏",
            "免配对",
            theme.secondaryContainer,
            theme.onSecondaryContainer,
            !vdEnabled,
            new String[] {
                "• 不用开开发者选项，也不用无线配对，打开蓝牙权限就能直接用。",
                "• 适合临时借车或快速体验；投屏期间需要保持手机亮屏。"
            },
            () -> {
                if (!vdEnabled) return;
                CarDisplayController.setVirtualDisplayModeEnabled(false);
                Toast.makeText(host, "已切换为「直接投屏」", Toast.LENGTH_SHORT).show();
                refresh();
            });
        LinearLayout.LayoutParams c2Lp = new LinearLayout.LayoutParams(-1, -2);
        c2Lp.bottomMargin = UiTheme.dp(host, 14);
        modePageBody.addView(mirrorCard, c2Lp);

        LinearLayout tipCard = theme.card(host, 16);
        tipCard.addView(theme.label(host, "不知道怎么选？", 14, theme.textPrimary, 700));
        TextView tipBody = theme.label(host,
            "每天开车导航听歌，优先选「独立车机屏」（更省电、手机不发烫、车机像原厂一样好用）；如果现在就在车上没连 Wi-Fi，先选「直接投屏」马上就能用，回家连上 Wi-Fi 再切回来。",
            13, theme.textSecondary, 400);
        tipBody.setLineSpacing(UiTheme.dp(host, 4), 1f);
        tipBody.setPadding(0, UiTheme.dp(host, 6), 0, 0);
        tipCard.addView(tipBody);
        modePageBody.addView(tipCard);
    }

    private LinearLayout buildModeChoiceCard(
            String title, String tag, int tagBg, int tagFg,
            boolean selected, String[] bullets, Runnable onClick) {
        LinearLayout card = new LinearLayout(host);
        card.setOrientation(LinearLayout.VERTICAL);
        int fill = selected ? theme.heroBg : theme.card;
        card.setBackground(theme.rippleBg(host, fill, Color.TRANSPARENT, 0, 20));
        if (!theme.dark && !selected) {
            card.setElevation(UiTheme.dp(host, 1));
        }
        int p = UiTheme.dp(host, 18);
        card.setPadding(p, p, p, p);

        LinearLayout top = new LinearLayout(host);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(theme.label(host, title, 17, theme.textPrimary, 700));
        TextView tagView = theme.badge(host, tag, tagBg, tagFg);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(-2, -2);
        tLp.leftMargin = UiTheme.dp(host, 8);
        top.addView(tagView, tLp);
        top.addView(new View(host), new LinearLayout.LayoutParams(0, 1, 1f));
        top.addView(theme.label(host,
            selected ? "● 使用中" : "选择",
            12, selected ? theme.primary : theme.textSecondary, 700));
        card.addView(top);

        for (String line : bullets) {
            TextView tv = theme.label(host, line, 13, theme.textSecondary, 400);
            tv.setLineSpacing(UiTheme.dp(host, 3), 1f);
            tv.setPadding(0, UiTheme.dp(host, 8), 0, 0);
            card.addView(tv);
        }

        card.setOnClickListener(v -> {
            if (onClick != null) onClick.run();
        });
        return card;
    }

    private void rebuildEnvSubPage(
            boolean vdEnabled, boolean daemonOn, boolean daemonReady, boolean daemonOutdated,
            boolean btMacReady, boolean btMacAuto, String savedBtMac,
            boolean basePermReady, boolean btPerm, boolean notifOn,
            boolean batteryFree, boolean mediaOn, boolean accOn, boolean hasSecure) {
        envPageBody.removeAllViews();
        envPageModeChip.setText(vdEnabled ? "独立车机屏" : "直接投屏");

        // Top quick switcher row so Settings -> "投屏方式与准备" reaches both cleanly
        LinearLayout modeJumpCard = theme.m3ListCard(host);
        modeJumpCard.addView(theme.createM3ListRow(
            host,
            CarBridgeIcons.Kind.DISPLAY,
            theme.primaryContainer,
            theme.onPrimaryContainer,
            "当前投屏方式",
            vdEnabled ? "独立车机屏（支持手机息屏与分屏）" : "直接投屏（免配对，手机画面同步）",
            "切换",
            true,
            () -> openSubPage(PAGE_MODE)).root);
        LinearLayout.LayoutParams mjLp = new LinearLayout.LayoutParams(-1, -2);
        mjLp.bottomMargin = UiTheme.dp(host, 8);
        envPageBody.addView(modeJumpCard, mjLp);

        if (vdEnabled) {
            // Step 1: Bluetooth & Notifications (low-friction in-app dialogs, needed for pairing notification)
            envPageBody.addView(theme.sectionTitle(host, "第 1 步 · 基础权限（蓝牙与通知，5 秒）"));
            LinearLayout baseCard = theme.m3ListCard(host);
            baseCard.addView(buildPrepRow(
                CarBridgeIcons.Kind.BELL, "蓝牙与通知权限",
                "用来弹出无线配对通知、发现车机并在状态栏保持连接",
                basePermReady, "已开启", "去开启",
                () -> requestBasePermissions(btPerm, notifOn)));
            if (!basePermReady) {
                Button baseStepBtn = theme.primaryButton(host, "允许蓝牙与通知权限");
                baseStepBtn.setOnClickListener(v -> requestBasePermissions(btPerm, notifOn));
                LinearLayout.LayoutParams bsLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(host, 46));
                int sp1 = UiTheme.dp(host, 12);
                bsLp.setMargins(sp1, UiTheme.dp(host, 4), sp1, sp1);
                baseCard.addView(baseStepBtn, bsLp);
            }
            envPageBody.addView(baseCard);

            // Step 2: Accessibility (recommended BEFORE wireless debugging so 6-digit code auto-reads)
            envPageBody.addView(theme.sectionTitle(host, "第 2 步 · 无障碍服务（推荐，自动读配对码）"));
            LinearLayout accCard = theme.card(host, 14);
            accCard.addView(buildPrepRow(
                CarBridgeIcons.Kind.BOLT, "CarBridge 触控与自动读码服务",
                accOn
                    ? "已开启：无线调试时自动识别配对码，并支持车机旋钮与触控"
                    : "推荐先开启：下一步配对可自动读 6 位码（也可跳过，激活后自动补开）",
                accOn, "已开启", "去开启",
                this::openAccessibilitySettings));
            if (!accOn) {
                Button accBtn = daemonReady
                    ? theme.tonalButton(host, "前往开启无障碍（CarBridge 触控服务）")
                    : theme.primaryButton(host, "前往开启无障碍（CarBridge 触控服务）");
                accBtn.setOnClickListener(v -> openAccessibilitySettings());
                LinearLayout.LayoutParams abLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(host, 46));
                abLp.topMargin = UiTheme.dp(host, 8);
                accCard.addView(accBtn, abLp);

                Button restrictedBtn = theme.tonalButton(host, "开关是灰色的？去应用详情允许受限设置");
                restrictedBtn.setOnClickListener(v -> {
                    Toast.makeText(host,
                        "请点右上角 ⋮ →「允许受限设置」，验证后返回即可开启无障碍",
                        Toast.LENGTH_LONG).show();
                    openAppDetailsSettings();
                });
                LinearLayout.LayoutParams rbLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(host, 42));
                rbLp.topMargin = UiTheme.dp(host, 8);
                accCard.addView(restrictedBtn, rbLp);
            }
            envPageBody.addView(accCard);

            // Step 3: Wireless Debugging pairing (only once)
            envPageBody.addView(theme.sectionTitle(host, "第 3 步 · 开启独立车机屏（连一次 Wi-Fi 配对）"));
            LinearLayout step1Card = theme.card(host, 14);

            String engineSub;
            if (daemonReady) {
                engineSub = "已成功开启，连接车机时可独立显示并允许手机锁屏";
            } else if (daemonOutdated) {
                engineSub = "检测到后台服务有新版（v" + CarDisplayProtocol.PROTOCOL_VERSION + "），点下方按钮升级以修复授权问题";
            } else {
                boolean wifiOn = WifiEndpointManager.inspectWifi(host).isConnected;
                engineSub = wifiOn
                    ? "已连上 Wi-Fi，按向导完成一次 6 位码配对即可开启"
                    : "请先连上任意 Wi-Fi（家里或热点都可以），再开始开启";
            }
            step1Card.addView(theme.createM3ListRow(
                host,
                CarBridgeIcons.Kind.WIFI,
                daemonReady ? theme.successBg : theme.warnBg,
                daemonReady ? theme.success : theme.warn,
                "独立车机屏服务",
                engineSub,
                daemonReady ? "已就绪" : (daemonOutdated ? "待升级" : "未开启"),
                true,
                () -> fixDisplayEngine(true, daemonOn)).root);

            if (!daemonReady) {
                TextView usbTip = theme.label(host,
                    "推荐设置：开启无线调试前，先在「开发者选项 → 默认 USB 配置」设为「仅充电」（如有「仅调试」也可），可避免切换 Wi-Fi 或连接电脑后需要重新授权。",
                    12, theme.textSecondary, 400);
                usbTip.setBackground(theme.roundedBg(host, theme.surfaceLow, Color.TRANSPARENT, 0, 12));
                usbTip.setLineSpacing(UiTheme.dp(host, 3), 1f);
                usbTip.setPadding(UiTheme.dp(host, 12), UiTheme.dp(host, 9), UiTheme.dp(host, 12), UiTheme.dp(host, 9));
                LinearLayout.LayoutParams utLp = new LinearLayout.LayoutParams(-1, -2);
                utLp.topMargin = UiTheme.dp(host, 8);
                step1Card.addView(usbTip, utLp);

                Button step1Btn = theme.primaryButton(host,
                    daemonOutdated ? "一键升级独立车机屏服务" : "开始配对开启（约 20 秒）");
                step1Btn.setOnClickListener(v -> fixDisplayEngine(true, daemonOn));
                LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(host, 48));
                bLp.topMargin = UiTheme.dp(host, 10);
                step1Card.addView(step1Btn, bLp);

                Button fallbackMirror = theme.capsuleButton(
                    host, "现在没连 Wi-Fi？先改用直接投屏",
                    Color.TRANSPARENT, Color.TRANSPARENT, theme.textSecondary, 38);
                fallbackMirror.setTextSize(13);
                fallbackMirror.setOnClickListener(v -> {
                    CarDisplayController.setVirtualDisplayModeEnabled(false);
                    Toast.makeText(host, "已切换为「直接投屏」", Toast.LENGTH_SHORT).show();
                    refresh();
                });
                LinearLayout.LayoutParams fLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(host, 38));
                fLp.topMargin = UiTheme.dp(host, 4);
                step1Card.addView(fallbackMirror, fLp);
            }
            envPageBody.addView(step1Card);

            // Step 4: Auto-granted remaining permissions (auto-runs on pairing/activation)
            envPageBody.addView(theme.sectionTitle(host, "第 4 步 · 其余权限自动补齐（激活后自动完成）"));
            boolean allItemsOk = hasSecure && btMacReady && basePermReady && batteryFree && mediaOn && accOn;
            Button oneClickBtn = theme.primaryButton(host,
                allItemsOk ? "✓ 全部权限已就绪（点此复查）" : "一键自动开启/补全全部权限");
            oneClickBtn.setAlpha(daemonReady ? 1f : 0.55f);
            oneClickBtn.setOnClickListener(v ->
                ProjectionModeHelper.runOneClickSilentGrant(host, theme, this::refresh));
            LinearLayout.LayoutParams ocLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(host, 50));
            ocLp.bottomMargin = UiTheme.dp(host, 12);
            envPageBody.addView(oneClickBtn, ocLp);

            LinearLayout listCard = theme.m3ListCard(host);
            listCard.addView(buildPrepRow(
                CarBridgeIcons.Kind.WRENCH, "开机自动恢复服务 (WRITE_SECURE)",
                "授权后重启手机可自动恢复无线调试与虚拟屏服务",
                hasSecure, "已持有", daemonReady ? "点上方一键开启" : "激活后自动授予",
                () -> {
                    if (daemonReady) {
                        ProjectionModeHelper.runOneClickSilentGrant(host, theme, this::refresh);
                    } else {
                        fixDisplayEngine(true, daemonOn);
                    }
                }));
            listCard.addView(theme.divider(host));
            listCard.addView(buildPrepRow(
                CarBridgeIcons.Kind.SHIELD, "允许后台运行",
                "锁屏后不断连，防止系统自动关闭 CarBridge",
                batteryFree, "已开启", daemonReady ? "去开启" : "待第3步",
                this::openBatteryOptimizationSettings));
            listCard.addView(theme.divider(host));
            listCard.addView(buildPrepRow(
                CarBridgeIcons.Kind.MUSIC_NOTE, "同步音乐封面与切歌",
                "在车机右侧卡片显示正在播放的歌曲、歌词和控制按钮",
                mediaOn, "已开启", daemonReady ? "去开启" : "待第3步",
                this::openMediaAccessSettings));
            listCard.addView(theme.divider(host));
            String macSub = btMacReady
                ? ((btMacAuto ? "已自动识别：" : "已填写：") + savedBtMac)
                : "开启独立车机屏后会自动识别，帮助车机认出同一部手机";
            listCard.addView(buildPrepRow(
                CarBridgeIcons.Kind.BLUETOOTH, "手机蓝牙识别码",
                macSub,
                btMacReady, "已就绪", daemonReady ? "去读取" : "待第3步",
                this::showBtMacSheet));
            envPageBody.addView(listCard);
        } else {
            envPageBody.addView(theme.sectionTitle(host, "直接投屏所需权限（免无线配对）"));
            Button baseBtn = theme.primaryButton(host,
                basePermReady ? "✓ 蓝牙与通知权限已就绪" : "一键允许蓝牙与通知权限");
            baseBtn.setOnClickListener(v -> requestBasePermissions(btPerm, notifOn));
            LinearLayout.LayoutParams bbLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(host, 50));
            bbLp.bottomMargin = UiTheme.dp(host, 12);
            envPageBody.addView(baseBtn, bbLp);

            LinearLayout listCard = theme.m3ListCard(host);
            listCard.addView(buildPrepRow(
                CarBridgeIcons.Kind.BELL, "蓝牙与通知权限（必选）",
                "连接车机并在状态栏保持前台运行",
                basePermReady, "已开启", "去开启",
                () -> requestBasePermissions(btPerm, notifOn)));
            listCard.addView(theme.divider(host));
            listCard.addView(buildPrepRow(
                CarBridgeIcons.Kind.SHIELD, "允许后台运行（建议）",
                "避免系统省电策略中断车机连接",
                batteryFree, "已开启", "去开启",
                this::openBatteryOptimizationSettings));
            listCard.addView(theme.divider(host));
            listCard.addView(buildPrepRow(
                CarBridgeIcons.Kind.BOLT, "车机触摸反控（建议）",
                "在车机屏幕上直接点击操作手机画面",
                accOn, "已开启", "去开启",
                this::openAccessibilitySettings));
            listCard.addView(theme.divider(host));
            listCard.addView(buildPrepRow(
                CarBridgeIcons.Kind.BLUETOOTH, "手机蓝牙识别码（可选）",
                btMacReady ? ("已填写：" + savedBtMac) : "如车机反复提示重新连接，可点此补充",
                btMacReady, "已配置", "可选",
                this::showBtMacSheet));
            LinearLayout.LayoutParams lcLp = new LinearLayout.LayoutParams(-1, -2);
            lcLp.bottomMargin = UiTheme.dp(host, 14);
            envPageBody.addView(listCard, lcLp);

            LinearLayout upCard = new LinearLayout(host);
            upCard.setOrientation(LinearLayout.VERTICAL);
            upCard.setBackground(theme.rippleBg(host, theme.heroBg, Color.TRANSPARENT, 0, 20));
            int upPad = UiTheme.dp(host, 16);
            upCard.setPadding(upPad, upPad, upPad, upPad);
            upCard.addView(theme.label(host, "想要锁屏省电 + 车机独立分屏？ ›", 15, theme.primary, 700));
            TextView upSub = theme.label(host,
                "点这里升级为「独立车机屏」，连一次 Wi-Fi 就能长期自动使用。",
                12, theme.textSecondary, 400);
            upSub.setPadding(0, UiTheme.dp(host, 4), 0, 0);
            upCard.addView(upSub);
            upCard.setOnClickListener(v -> ProjectionModeHelper.requestSwitchToVirtualMode(
                host, theme, this::refresh, () -> openVisualGuide(1)));
            envPageBody.addView(upCard);
        }
    }

    private LinearLayout buildPrepRow(
            CarBridgeIcons.Kind iconKind,
            String title,
            String subtitle,
            boolean ok,
            String okLabel,
            String todoLabel,
            Runnable onClick) {
        UiTheme.M3ListRow row = theme.createM3ListRow(
            host,
            iconKind,
            ok ? theme.successBg : theme.surfaceLow,
            ok ? theme.success : theme.textSecondary,
            title,
            subtitle,
            ok ? okLabel : todoLabel,
            true,
            onClick);
        row.trailingText.setTextColor(ok ? theme.success : theme.warn);
        return row.root;
    }

    private void requestBasePermissions(boolean btPerm, boolean notifOn) {
        if (!btPerm) {
            if (hostActions != null) hostActions.onRequestBluetoothPermission();
        } else if (!notifOn) {
            fixNotifications();
        } else {
            Toast.makeText(host, "蓝牙与通知权限均已开启", Toast.LENGTH_SHORT).show();
        }
    }

    private void showBtMacSheet() {
        String current = AppPreferences.loadControllerBtMac(host);
        boolean canAuto = CarDisplayController.supportsOneClickGrant();
        BottomSheetDialogHelper.showInput(
            host,
            theme,
            "手机蓝牙识别码（MAC）",
            "部分宝马车机会核对手机的蓝牙识别码，以确认蓝牙和 Wi-Fi 来自同一部手机。开启独立车机屏后一般会自动识别，也可以手动填写。",
            current,
            "例如 7C:2E:BD:12:34:56",
            "保存",
            text -> {
                AppPreferences.saveControllerBtMac(host, text);
                Toast.makeText(host, text.isEmpty() ? "已清空手动蓝牙识别码" : "已保存蓝牙识别码", Toast.LENGTH_SHORT).show();
                refresh();
            },
            canAuto ? "重新自动识别" : "去系统「关于手机」查看",
            () -> {
                if (canAuto) {
                    CarDisplayController.grantAllAppPermissionsAndDetectMacAsync(host, res -> {
                        if (host.isFinishing() || host.isDestroyed()) return;
                        if (!res.detectedBtMac.isEmpty()) {
                            AppPreferences.saveAutoDetectedControllerBtMac(host, res.detectedBtMac);
                            Toast.makeText(host, "已自动识别：" + res.detectedBtMac, Toast.LENGTH_LONG).show();
                        } else {
                            Toast.makeText(host, "系统未公开蓝牙识别码，可到「关于手机」查看后手动填入", Toast.LENGTH_LONG).show();
                        }
                        refresh();
                    });
                } else {
                    try {
                        host.startActivity(new Intent(Settings.ACTION_DEVICE_INFO_SETTINGS));
                    } catch (Throwable ignored) {}
                }
            });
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

    private void fixDisplayEngine(boolean vdEnabled, boolean daemonOn) {
        if (!vdEnabled) {
            openSubPage(PAGE_MODE);
            return;
        }
        boolean needUpgrade = daemonOn && CarDisplayController.isDaemonProtocolOutdated();
        if (needUpgrade && CarDisplayController.supportsDaemonSelfUpgrade()) {
            Toast.makeText(host, "正在自动更新独立车机屏服务...", Toast.LENGTH_SHORT).show();
            CarDisplayController.selfUpgradeDaemonAsync(host, true, ok -> {
                if (!host.isFinishing() && !host.isDestroyed()) {
                    if (ok) {
                        Toast.makeText(host, "独立车机屏服务已更新完成", Toast.LENGTH_SHORT).show();
                        refresh();
                    } else {
                        ShizukuWizardDialog.show(host, theme);
                    }
                }
            });
            return;
        }
        if ((!daemonOn || needUpgrade) && BuiltinAdbEngine.isPaired(host)
                && WifiEndpointManager.inspectWifi(host).isConnected) {
            Toast.makeText(host,
                needUpgrade ? "正在自动更新独立车机屏服务..." : "正在自动启动独立车机屏服务...",
                Toast.LENGTH_SHORT).show();
            BuiltinAdbEngine.autoActivateDaemonAsync(host, true, res -> {
                if (!host.isFinishing() && !host.isDestroyed()) {
                    Toast.makeText(host, res.message, Toast.LENGTH_LONG).show();
                    if (!res.daemonConnected || CarDisplayController.isDaemonProtocolOutdated()) {
                        ShizukuWizardDialog.show(host, theme);
                    } else {
                        refresh();
                    }
                }
            });
            return;
        }
        boolean shzRunning = ShizukuClient.isBinderAlive();
        boolean shzPerm = shzRunning && (ShizukuClient.isPermissionGranted() || ShizukuClient.checkSelfPermission());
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
                "请开启【CarBridge 触控服务】（若开关无法点击，回到「使用准备」点一键自动开启）",
                Toast.LENGTH_LONG).show();
        } catch (Throwable t) {
            openAppDetailsSettings();
        }
    }

    private void openMediaAccessSettings() {
        try {
            host.startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
            Toast.makeText(host,
                "请开启【CarBridge 媒体卡片服务】（若开关无法点击，回到「使用准备」点一键自动开启）",
                Toast.LENGTH_LONG).show();
        } catch (Throwable t) {
            openAppDetailsSettings();
        }
    }

    private void openBatteryOptimizationSettings() {
        try {
            Intent i = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
            host.startActivity(i);
            Toast.makeText(host, "请将 CarBridge 设为「不受限制」以防锁屏断连", Toast.LENGTH_LONG).show();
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

    private void showVehiclePickerSheet() {
        if (!engine.hasBluetoothPermissions()) {
            if (hostActions != null) hostActions.onRequestBluetoothPermission();
            return;
        }
        engine.refreshDevices();
        HeadunitProfileRegistry.HeadunitProfile activeProfile = engine.getEffectiveHeadunitProfile();
        List<BluetoothDevice> list = engine.getDevices();

        LinearLayout body = new LinearLayout(host);
        body.setOrientation(LinearLayout.VERTICAL);
        body.addView(theme.label(host, "我的车机", 18, theme.textPrimary, 700));

        TextView intro = theme.label(host,
            "选好常用车辆后，以后上车只需在主页点「开始连接车机」即可。",
            12, theme.textSecondary, 400);
        intro.setPadding(0, UiTheme.dp(host, 4), 0, UiTheme.dp(host, 12));
        body.addView(intro);

        final Dialog[] holder = new Dialog[1];

        // Unified Brand/Model row inside "我的车机"
        LinearLayout brandCard = new LinearLayout(host);
        brandCard.setOrientation(LinearLayout.VERTICAL);
        brandCard.setBackground(theme.roundedBg(host, theme.surfaceLow, Color.TRANSPARENT, 0, 16));
        int bp = UiTheme.dp(host, 4);
        brandCard.setPadding(bp, bp, bp, bp);
        brandCard.addView(theme.createM3ListRow(
            host,
            CarBridgeIcons.Kind.CAR,
            theme.primaryContainer,
            theme.onPrimaryContainer,
            "车型适配方案",
            HeadunitProfileRegistry.displayLabelForPreference(
                engine.getSelectedHeadunitProfileId(), activeProfile),
            "更改",
            true,
            () -> {
                if (holder[0] != null) holder[0].dismiss();
                HeadunitProfilePickerSheet.show(host, theme, engine, this::refresh);
            }).root);
        LinearLayout.LayoutParams bcLp = new LinearLayout.LayoutParams(-1, -2);
        bcLp.bottomMargin = UiTheme.dp(host, 12);
        body.addView(brandCard, bcLp);

        if (!list.isEmpty()) {
            LinearLayout listCard = new LinearLayout(host);
            listCard.setOrientation(LinearLayout.VERTICAL);
            listCard.setBackground(theme.roundedBg(host, theme.surfaceLow, Color.TRANSPARENT, 0, 16));
            int cp = UiTheme.dp(host, 6);
            listCard.setPadding(cp, cp, cp, cp);

            BluetoothDevice cur = engine.getSelectedDevice();
            for (int i = 0; i < list.size(); i++) {
                final BluetoothDevice d = list.get(i);
                boolean selected = cur != null && cur.getAddress().equalsIgnoreCase(d.getAddress());
                if (i > 0) listCard.addView(theme.divider(host));
                LinearLayout row = new LinearLayout(host);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setMinimumHeight(UiTheme.dp(host, 48));
                row.setPadding(UiTheme.dp(host, 12), UiTheme.dp(host, 10), UiTheme.dp(host, 12), UiTheme.dp(host, 10));
                row.setBackground(theme.rippleBg(
                    host, selected ? theme.navActivePill : Color.TRANSPARENT, Color.TRANSPARENT, 0, 12));
                row.addView(theme.label(host, engine.formatDeviceTitle(d), 14,
                    selected ? theme.primary : theme.textPrimary, selected ? 700 : 500),
                    new LinearLayout.LayoutParams(0, -2, 1f));
                row.addView(theme.label(host, selected ? "●" : "", 14, theme.primary, 700));
                row.setOnClickListener(v -> {
                    engine.selectDevice(d);
                    if (holder[0] != null) holder[0].dismiss();
                    refresh();
                });
                listCard.addView(row);
            }
            LinearLayout.LayoutParams lcLp = new LinearLayout.LayoutParams(-1, -2);
            lcLp.bottomMargin = UiTheme.dp(host, 12);
            body.addView(listCard, lcLp);
        } else {
            TextView emptyHint = theme.label(host,
                "还没有已配对的车辆蓝牙。点下方按钮开启配对，再到车机屏幕添加新手机即可。\n" + activeProfile.pairingHint,
                12, theme.textSecondary, 400);
            emptyHint.setLineSpacing(UiTheme.dp(host, 3), 1f);
            emptyHint.setPadding(UiTheme.dp(host, 4), 0, UiTheme.dp(host, 4), UiTheme.dp(host, 12));
            body.addView(emptyHint);
        }

        Button pairBtn = theme.primaryButton(host, "配对新车机（在车机添加手机）");
        pairBtn.setOnClickListener(v -> {
            if (holder[0] != null) holder[0].dismiss();
            engine.startPairNewVehicleBroadcast(host);
        });
        body.addView(pairBtn, new LinearLayout.LayoutParams(-1, UiTheme.dp(host, 48)));

        Button btBtn = theme.tonalButton(host, "打开手机蓝牙设置");
        btBtn.setOnClickListener(v -> {
            if (holder[0] != null) holder[0].dismiss();
            try {
                host.startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
            } catch (Throwable ignored) {}
        });
        LinearLayout.LayoutParams btLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(host, 44));
        btLp.topMargin = UiTheme.dp(host, 8);
        body.addView(btBtn, btLp);

        holder[0] = BottomSheetDialogHelper.showCustom(host, theme, body);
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

    private void addRemoteQuickBtn(LinearLayout row, String label, boolean isLast, Runnable action) {
        TextView btn = theme.label(host, label, 13, theme.onSecondaryContainer, 600);
        btn.setGravity(Gravity.CENTER);
        btn.setSingleLine(true);
        btn.setBackground(theme.rippleBg(host, theme.card, Color.TRANSPARENT, 0, 12));
        btn.setOnClickListener(v -> {
            if (action == null) return;
            Thread t = new Thread(() -> {
                try {
                    action.run();
                } catch (Throwable ignored) {}
            }, "CarBridge-RemoteQuick");
            t.setDaemon(true);
            t.start();
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -1, 1f);
        if (!isLast) {
            lp.rightMargin = UiTheme.dp(host, 8);
        }
        row.addView(btn, lp);
    }

    private TextView createHealthStatusPill(String initialText) {
        TextView tv = theme.label(host, initialText, 11, theme.success, 600);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(UiTheme.dp(host, 6), 0, UiTheme.dp(host, 6), 0);
        tv.setBackground(theme.roundedBg(host, theme.successBg, Color.TRANSPARENT, 0, 99));
        return tv;
    }

    private void styleHealthStatusPill(TextView tv, String text, boolean ok) {
        tv.setText(text);
        tv.setTextColor(ok ? theme.success : theme.warn);
        tv.setBackground(theme.roundedBg(host, ok ? theme.successBg : theme.warnBg, Color.TRANSPARENT, 0, 99));
    }

    public void openSelfCheckSheet() {
        boolean btPerm = engine.hasBluetoothPermissions();
        BluetoothDevice sel = engine.getSelectedDevice();
        boolean hasCar = btPerm && engine.isBluetoothEnabled() && sel != null;
        boolean vdEnabled = CarDisplayController.isVirtualDisplayModeEnabled();
        boolean daemonOn = CarDisplayController.isDaemonConnected();
        boolean daemonOutdated = daemonOn && CarDisplayController.isDaemonProtocolOutdated();
        HeadunitProfileRegistry.HeadunitProfile effProfile = engine.getEffectiveHeadunitProfile();
        String profileLabel = HeadunitProfileRegistry.displayLabelForPreference(
            engine.getSelectedHeadunitProfileId(), effProfile);
        SelfCheckDiagnostics.Snapshot snap = new SelfCheckDiagnostics.Snapshot(
            Version.NAME,
            Build.VERSION.SDK_INT,
            profileLabel,
            vdEnabled,
            btPerm,
            hasCar,
            sel != null ? engine.formatDeviceTitle(sel) : "",
            daemonOn,
            daemonOutdated,
            isNotificationsEnabled(),
            isBatteryOptimizationIgnored(),
            CarPlayAccessibilityService.isServiceEnabled(),
            CarMediaSessionTracker.isNotificationAccessEnabled(host),
            AppPreferences.loadClusterMapAltScreen(host),
            AppPreferences.loadIndependentNavAudio(host),
            AppPreferences.loadLastSessionHealthSummary(host));
        SelfCheckDiagnostics.Report report = SelfCheckDiagnostics.evaluate(snap);
        SelfCheckSheet.show(host, theme, report, new SelfCheckSheet.ActionCallbacks() {
            @Override
            public void onAction(SelfCheckDiagnostics.ActionKind kind) {
                switch (kind) {
                    case OPEN_VEHICLES:
                        openMyVehicleSheet();
                        break;
                    case OPEN_ENV_PREP:
                        openSubPage(PAGE_ENV);
                        break;
                    case OPEN_BATTERY:
                        openBatteryOptimizationSettings();
                        break;
                    case OPEN_NOTIFICATIONS:
                        fixNotifications();
                        break;
                    case OPEN_MEDIA_LISTENER:
                        openMediaAccessSettings();
                        break;
                    case OPEN_ACCESSIBILITY:
                        openAccessibilitySettings();
                        break;
                    case OPEN_AUDIO_SETTINGS:
                        if (hostActions != null) hostActions.onOpenAudioSettings();
                        break;
                    case EXPORT_LOG:
                        if (hostActions != null) hostActions.onExportDiagnosticLog();
                        break;
                    case NONE:
                    default:
                        break;
                }
            }

            @Override
            public void onExportLog() {
                if (hostActions != null) hostActions.onExportDiagnosticLog();
            }
        });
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
