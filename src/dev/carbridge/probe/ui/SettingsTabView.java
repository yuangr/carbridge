// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.ui;

import android.app.Activity;
import android.app.NotificationManager;
import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import dev.carbridge.probe.Version;
import dev.carbridge.probe.data.AppPreferences;
import dev.carbridge.probe.data.CarBridgeEngine;
import dev.carbridge.probe.data.CarDisplayController;
import dev.carbridge.probe.data.CarMediaSessionTracker;
import dev.carbridge.probe.data.CarPlayAccessibilityService;
import dev.carbridge.probe.data.GitHubReleaseUpdater;
import dev.carbridge.probe.domain.CarBridgeEdition;
import dev.carbridge.probe.domain.CarDisplayLayout;
import dev.carbridge.probe.domain.HeadunitProfileRegistry;
import dev.carbridge.probe.domain.RtspRunState;
import dev.carbridge.probe.domain.UpdateCheckerPolicy;

/**
 * Tab 3 (设置): Clean Material 3 two-group, 6-row settings hub plus dedicated Display, Audio,
 * Appearance, and About &amp; Help subpages (with version info, author, clickable repository link,
 * live GitHub Releases update check, and 5-tap unlock for Developer Lab).
 */
public final class SettingsTabView extends ScrollView {

    public interface HostActions {
        void onThemeChanged();
        void onRequestNotificationPermission();
        void onOpenDeveloperLab();
        void onExportDiagnosticLog();
        void onOpenProjectionModePage();
        void onOpenEnvironmentPage();
        void onOpenVehiclePicker();
        void onSubPageStateChanged();
    }

    private static final int PAGE_MAIN = 0;
    private static final int PAGE_DISPLAY = 1;
    private static final int PAGE_AUDIO = 2;
    private static final int PAGE_APPEARANCE = 3;
    private static final int PAGE_ABOUT = 4;

    private static final String[] SCALE_LABELS = new String[]{
        "车机侧栏智能适配（推荐）",
        "等比居中无侧栏",
        "全屏居中裁剪",
        "全屏拉伸填满"
    };

    private static final float[] PRIMARY_ZOOM_VALUES = new float[]{ 1.00f, 1.12f, 1.20f };
    private static final String[] PRIMARY_ZOOM_LABELS = new String[]{
        "标准大小 1.0×（推荐，画面完整）",
        "稍大一点 1.12×（路名更醒目）",
        "大幅放大 1.20×（适合屏幕较远）"
    };
    private static final String[] DISPLAY_SCALE_MODE_LABELS = new String[]{
        "车载大字（推荐，按钮文字更清晰）",
        "宽视野模式（同屏显示更多内容）"
    };

    private final Activity host;
    private final CarBridgeEngine engine;
    private final UiTheme theme;
    private final HostActions hostActions;

    private int currentPage = PAGE_MAIN;
    private int versionTapCount = 0;
    private long lastVersionTapMs = 0L;
    private boolean checkingUpdate = false;

    private final LinearLayout mainMenuView;
    private final LinearLayout subpageHeader;
    private final TextView subpageTitle;
    private final LinearLayout pageDisplayView;
    private final LinearLayout pageAudioView;
    private final LinearLayout pageAppearanceView;
    private final LinearLayout pageAboutView;

    // 6 clean M3 main menu rows (2 groups)
    private final UiTheme.M3ListRow menuCarRow;
    private final UiTheme.M3ListRow menuPrepRow;
    private final UiTheme.M3ListRow menuDisplayRow;
    private final UiTheme.M3ListRow menuAudioRow;
    private final UiTheme.M3ListRow menuThemeRow;
    private final UiTheme.M3ListRow menuAboutRow;

    // Display subpage rows
    private boolean suppressVdSwitchEvent = false;
    private final UiTheme.SwitchRow vdModeRow;
    private final UiTheme.SwitchRow splitModeRow;
    private final UiTheme.SwitchRow autoSplitLaunchRow;
    private final UiTheme.NavRow displayScaleRow;
    private final UiTheme.NavRow primaryZoomRow;
    private final UiTheme.SwitchRow highFpsRow;
    private final UiTheme.SwitchRow adaptiveFpsRow;
    private final UiTheme.SwitchRow autoConnectBtRow;
    private final UiTheme.SwitchRow autoResumeMusicRow;
    private final UiTheme.SwitchRow preferHevcRow;
    private final UiTheme.SwitchRow preserveHostDensityRow;
    private final UiTheme.SwitchRow amapUcarModeRow;
    private final UiTheme.SwitchRow clusterMapAltScreenRow;
    private final UiTheme.SwitchRow clusterNavCardOnlyRow;
    private final UiTheme.SwitchRow altScreenStripSpsPpsRow;
    private final UiTheme.SwitchRow vehicleGnssInjectRow;

    private boolean mirrorCompatExpanded;
    private final TextView mirrorCompatSubtitle;
    private final ImageView mirrorCompatChevron;
    private final LinearLayout mirrorCompatBody;
    private final UiTheme.NavRow scaleModeRow;
    private final UiTheme.SwitchRow forceLandscapeRow;
    private final UiTheme.SwitchRow mirrorPhoneRow;

    // Audio subpage rows
    private final UiTheme.SwitchRow wifiAudioRow;
    private final UiTheme.SwitchRow independentNavAudioRow;
    private final UiTheme.SwitchRow carMicUplinkRow;
    private final UiTheme.SwitchRow telephonyCallBridgeRow;
    private final UiTheme.SwitchRow voipCallBridgeRow;
    private final UiTheme.SwitchRow btHfpRow;

    // Appearance subpage rows
    private final UiTheme.M3ListRow themeSystemRow;
    private final UiTheme.M3ListRow themeLightRow;
    private final UiTheme.M3ListRow themeDarkRow;

    // About & Help subpage views
    private final UiTheme.M3ListRow aboutCheckUpdateRow;
    private final UiTheme.M3ListRow aboutVersionRow;
    private final UiTheme.M3ListRow aboutExportLogRow;
    private final View aboutDevLabDivider;
    private final UiTheme.M3ListRow aboutDevLabRow;

    public SettingsTabView(Activity host, CarBridgeEngine engine, UiTheme theme, HostActions hostActions) {
        super(host);
        this.host = host;
        this.engine = engine;
        this.theme = theme;
        this.hostActions = hostActions;
        this.mirrorCompatExpanded = !CarDisplayController.isVirtualDisplayModeEnabled();
        setFillViewport(true);
        setVerticalScrollBarEnabled(false);

        LinearLayout root = new LinearLayout(host);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = UiTheme.dp(host, 16);
        root.setPadding(pad, UiTheme.dp(host, 14), pad, UiTheme.dp(host, 28));

        // ==================== PAGE 0: CLEAN 2-GROUP SETTINGS ====================
        mainMenuView = new LinearLayout(host);
        mainMenuView.setOrientation(LinearLayout.VERTICAL);
        TextView heading = theme.label(host, "设置", 24, theme.textPrimary, 700);
        heading.setPadding(UiTheme.dp(host, 4), 0, 0, UiTheme.dp(host, 6));
        mainMenuView.addView(heading);

        // Group 1: 车辆与连接
        mainMenuView.addView(theme.sectionTitle(host, "车辆与连接"));
        LinearLayout carGroup = theme.m3ListCard(host);
        menuCarRow = theme.createM3ListRow(
            host,
            CarBridgeIcons.Kind.CAR,
            theme.primaryContainer,
            theme.onPrimaryContainer,
            "我的车机",
            "管理已配对车辆与车型适配",
            "",
            true,
            () -> { if (hostActions != null) hostActions.onOpenVehiclePicker(); });
        menuPrepRow = theme.createM3ListRow(
            host,
            CarBridgeIcons.Kind.DISPLAY,
            theme.secondaryContainer,
            theme.onSecondaryContainer,
            "投屏方式与准备",
            "独立车机屏、一键开启权限与状态检查",
            "",
            true,
            () -> { if (hostActions != null) hostActions.onOpenEnvironmentPage(); });
        carGroup.addView(menuCarRow.root);
        carGroup.addView(theme.divider(host));
        carGroup.addView(menuPrepRow.root);
        mainMenuView.addView(carGroup);

        // Group 2: 体验与外观
        mainMenuView.addView(theme.sectionTitle(host, "体验与外观"));
        LinearLayout expGroup = theme.m3ListCard(host);
        menuDisplayRow = theme.createM3ListRow(
            host,
            CarBridgeIcons.Kind.EXPAND,
            theme.surfaceLow,
            theme.primary,
            "显示与画面",
            "分屏布局、文字大小、流畅度与定位",
            "",
            true,
            () -> openPage(PAGE_DISPLAY));
        menuAudioRow = theme.createM3ListRow(
            host,
            CarBridgeIcons.Kind.VOLUME,
            theme.surfaceLow,
            theme.primary,
            "声音与语音",
            "车机高音质、方向盘语音键与通话",
            "",
            true,
            () -> openPage(PAGE_AUDIO));
        menuThemeRow = theme.createM3ListRow(
            host,
            CarBridgeIcons.Kind.PALETTE,
            theme.surfaceLow,
            theme.primary,
            "外观主题",
            "跟随手机系统",
            "",
            true,
            () -> openPage(PAGE_APPEARANCE));
        menuAboutRow = theme.createM3ListRow(
            host,
            CarBridgeIcons.Kind.INFO,
            theme.surfaceLow,
            theme.primary,
            "关于与帮助",
            "版本 v" + Version.NAME + " · 检查更新、使用指南与开源地址",
            "",
            true,
            () -> openPage(PAGE_ABOUT));
        expGroup.addView(menuDisplayRow.root);
        expGroup.addView(theme.divider(host));
        expGroup.addView(menuAudioRow.root);
        expGroup.addView(theme.divider(host));
        expGroup.addView(menuThemeRow.root);
        expGroup.addView(theme.divider(host));
        expGroup.addView(menuAboutRow.root);
        mainMenuView.addView(expGroup);

        root.addView(mainMenuView);

        // ==================== SUBPAGE TOP BAR ====================
        subpageHeader = new LinearLayout(host);
        subpageHeader.setOrientation(LinearLayout.HORIZONTAL);
        subpageHeader.setGravity(Gravity.CENTER_VERTICAL);
        subpageHeader.setPadding(0, 0, 0, UiTheme.dp(host, 14));

        TextView backBtn = theme.label(host, "‹ 返回", 14, theme.onSecondaryContainer, 600);
        backBtn.setBackground(theme.rippleBg(host, theme.secondaryContainer, Color.TRANSPARENT, 0, 99));
        backBtn.setPadding(UiTheme.dp(host, 14), UiTheme.dp(host, 7), UiTheme.dp(host, 16), UiTheme.dp(host, 7));
        backBtn.setOnClickListener(v -> openPage(PAGE_MAIN));
        LinearLayout.LayoutParams bkLp = new LinearLayout.LayoutParams(-2, -2);
        bkLp.rightMargin = UiTheme.dp(host, 12);
        subpageHeader.addView(backBtn, bkLp);

        subpageTitle = theme.label(host, "", 20, theme.textPrimary, 700);
        subpageHeader.addView(subpageTitle, new LinearLayout.LayoutParams(0, -2, 1f));
        root.addView(subpageHeader);

        // ==================== PAGE 1: DISPLAY ====================
        pageDisplayView = new LinearLayout(host);
        pageDisplayView.setOrientation(LinearLayout.VERTICAL);
        pageDisplayView.addView(theme.sectionTitle(host, "车机桌面与排版"));
        LinearLayout dispCard = theme.m3ListCard(host);

        vdModeRow = theme.createSwitchRow(
            host,
            "独立车机屏模式",
            "车机独立显示车载应用，手机可锁屏省电或自由使用",
            CarDisplayController.isVirtualDisplayModeEnabled());
        vdModeRow.toggle.setOnCheckedChangeListener((b, checked) -> {
            if (suppressVdSwitchEvent) return;
            if (checked) {
                boolean daemonReady = CarDisplayController.isDaemonConnected()
                    && !CarDisplayController.isDaemonProtocolOutdated();
                if (!daemonReady) {
                    suppressVdSwitchEvent = true;
                    vdModeRow.toggle.setChecked(false);
                    suppressVdSwitchEvent = false;
                    ProjectionModeHelper.requestSwitchToVirtualMode(
                        host, theme, this::refresh,
                        () -> VisualGuideSheet.show(host, theme, 1, null));
                    return;
                }
            }
            CarDisplayController.setVirtualDisplayModeEnabled(checked);
            mirrorCompatExpanded = !checked;
            refresh();
        });

        splitModeRow = theme.createSwitchRow(
            host,
            "车机分屏显示（导航 + 音乐卡片）",
            "左边看导航、右边切歌，需要时可在车机侧栏一键全屏",
            AppPreferences.loadSplitScreenEnabled(host));
        splitModeRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.saveSplitScreenEnabled(host, checked));

        autoSplitLaunchRow = theme.createSwitchRow(
            host,
            "连上车机后自动打开导航",
            "连接成功后自动打开你设好的常用导航与音乐卡片",
            AppPreferences.loadAutoLaunchSplitApps(host));
        autoSplitLaunchRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.saveAutoLaunchSplitApps(host, checked));

        displayScaleRow = theme.createNavRow(
            host,
            "文字与图标大小",
            "默认车载大字，开车时一眼看清路名与按钮",
            formatDisplayScaleBadge(AppPreferences.loadDisplayScaleMode(host)),
            theme.primaryContainer, theme.onPrimaryContainer,
            this::showDisplayScalePicker);

        primaryZoomRow = theme.createNavRow(
            host,
            "导航画面放大比例",
            "只放大车机上的导航画面，不影响手机本身字号",
            formatPrimaryZoomBadge(AppPreferences.loadPrimaryCardZoom(host)),
            theme.primaryContainer, theme.onPrimaryContainer,
            this::showPrimaryZoomPicker);

        dispCard.addView(vdModeRow.root);
        dispCard.addView(theme.divider(host));
        dispCard.addView(splitModeRow.root);
        dispCard.addView(theme.divider(host));
        dispCard.addView(autoSplitLaunchRow.root);
        dispCard.addView(theme.divider(host));
        dispCard.addView(displayScaleRow.root);
        dispCard.addView(theme.divider(host));
        dispCard.addView(primaryZoomRow.root);
        pageDisplayView.addView(dispCard);

        pageDisplayView.addView(theme.sectionTitle(host, "流畅度、仪表盘与定位"));
        LinearLayout perfCard = theme.m3ListCard(host);
        highFpsRow = theme.createSwitchRow(
            host,
            "60fps 流畅画面",
            "滑动地图更跟手，画面静止时自动省电降帧",
            AppPreferences.loadHighFpsMode(host));
        highFpsRow.toggle.setOnCheckedChangeListener((b, checked) -> {
            AppPreferences.saveHighFpsMode(host, checked);
            refresh();
        });

        adaptiveFpsRow = theme.createSwitchRow(
            host,
            "巡航智能省电控温（VFR）",
            "不操作 6 秒降 30fps，画面静止 20 秒深度降 8fps，减少手机发热",
            AppPreferences.loadAdaptiveCruiseFps(host));
        adaptiveFpsRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.saveAdaptiveCruiseFps(host, checked));

        autoConnectBtRow = theme.createSwitchRow(
            host,
            "上车蓝牙自动连接",
            "检测到已选车机经典蓝牙上线时自动连接（手动断开后冷却 10 分钟）",
            AppPreferences.loadAutoConnectOnBt(host));
        autoConnectBtRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.saveAutoConnectOnBt(host, checked));

        autoResumeMusicRow = theme.createSwitchRow(
            host,
            "联机自动续播音乐",
            "车机视频画面建立约 1.5 秒后自动下发播放键续播音乐",
            AppPreferences.loadAutoResumeMusic(host));
        autoResumeMusicRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.saveAutoResumeMusic(host, checked));

        preferHevcRow = theme.createSwitchRow(
            host,
            "高效视频压缩（HEVC 优先）",
            "车机支持时自动启用，画面更清更不易卡顿",
            AppPreferences.loadPreferHevc(host));
        preferHevcRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.savePreferHevc(host, checked));

        preserveHostDensityRow = theme.createSwitchRow(
            host,
            "原生 DPI 防断导航（无缝切回手机）",
            "默认开启：车机虚拟屏保持与手机同 DPI，手机点开高德或断连不断导航；如需更低发热可关闭切回低温模式，或将手机系统分辨率调低一档",
            AppPreferences.loadPreserveHostDensity(host));
        preserveHostDensityRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.savePreserveHostDensity(host, checked));

        amapUcarModeRow = theme.createSwitchRow(
            host,
            "高德车联独立界面（Ucar 模式）",
            "默认关闭：开启后车机运行高德独立车联横屏（1:1 低发热），手机打开高德互不干扰，但手机路线不会自动同步到车机",
            AppPreferences.loadAmapUcarMode(host));
        amapUcarModeRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.saveAmapUcarMode(host, checked));

        clusterMapAltScreenRow = theme.createSwitchRow(
            host,
            "同步地图到汽车仪表盘",
            "主屏导航时同步路线到宝马仪表盘，默认关闭保稳定",
            AppPreferences.loadClusterMapAltScreen(host),
            true);
        clusterMapAltScreenRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.saveClusterMapAltScreen(host, checked));

        clusterNavCardOnlyRow = theme.createSwitchRow(
            host,
            "仪表盘使用精简导航卡片（省电）",
            "开启后始终显示转向/车道/红绿灯卡片；关闭后高德时显示实时地图、切应用时自动切卡片",
            AppPreferences.loadClusterNavCardOnly(host),
            true);
        clusterNavCardOnlyRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.saveClusterNavCardOnly(host, checked));

        altScreenStripSpsPpsRow = theme.createSwitchRow(
            host,
            "仪表盘副屏过滤内联 SPS/PPS",
            "副屏黑屏对照诊断开关：默认关闭（保留内联 SPS/PPS，兼容宝马仪表盘），仅排查异常车机时开启",
            AppPreferences.loadAltScreenStripSpsPps(host),
            true);
        altScreenStripSpsPpsRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.saveAltScreenStripSpsPps(host, checked));

        vehicleGnssInjectRow = theme.createSwitchRow(
            host,
            "借助原车定位（隧道更准）",
            "进隧道或地库时借助车辆信号防偏移，断开后自动恢复手机定位",
            AppPreferences.loadVehicleGnssInjection(host),
            true);
        vehicleGnssInjectRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.saveVehicleGnssInjection(host, checked));

        perfCard.addView(highFpsRow.root);
        perfCard.addView(theme.divider(host));
        perfCard.addView(adaptiveFpsRow.root);
        perfCard.addView(theme.divider(host));
        perfCard.addView(autoConnectBtRow.root);
        perfCard.addView(theme.divider(host));
        perfCard.addView(autoResumeMusicRow.root);
        perfCard.addView(theme.divider(host));
        perfCard.addView(preferHevcRow.root);
        perfCard.addView(theme.divider(host));
        perfCard.addView(preserveHostDensityRow.root);
        perfCard.addView(theme.divider(host));
        perfCard.addView(amapUcarModeRow.root);
        perfCard.addView(theme.divider(host));
        perfCard.addView(clusterMapAltScreenRow.root);
        perfCard.addView(theme.divider(host));
        perfCard.addView(clusterNavCardOnlyRow.root);
        perfCard.addView(theme.divider(host));
        perfCard.addView(altScreenStripSpsPpsRow.root);
        perfCard.addView(theme.divider(host));
        perfCard.addView(vehicleGnssInjectRow.root);
        pageDisplayView.addView(perfCard);

        pageDisplayView.addView(theme.sectionTitle(host, "直接投屏兼容设置"));
        LinearLayout mirrorCard = theme.m3ListCard(host);
        LinearLayout mirrorHeader = new LinearLayout(host);
        mirrorHeader.setOrientation(LinearLayout.HORIZONTAL);
        mirrorHeader.setGravity(Gravity.CENTER_VERTICAL);
        mirrorHeader.setMinimumHeight(UiTheme.dp(host, 50));
        mirrorHeader.setPadding(UiTheme.dp(host, 8), UiTheme.dp(host, 8), UiTheme.dp(host, 8), UiTheme.dp(host, 8));
        mirrorHeader.setBackground(theme.rippleBg(host, Color.TRANSPARENT, Color.TRANSPARENT, 0, 14));

        LinearLayout mhTexts = new LinearLayout(host);
        mhTexts.setOrientation(LinearLayout.VERTICAL);
        mhTexts.addView(theme.label(host, "直接投屏画面选项", 15, theme.textPrimary, 600));
        mirrorCompatSubtitle = theme.label(host, "当前使用独立车机屏，通常无需调整", 12, theme.textSecondary, 400);
        mirrorCompatSubtitle.setPadding(0, UiTheme.dp(host, 2), 0, 0);
        mhTexts.addView(mirrorCompatSubtitle);
        mirrorHeader.addView(mhTexts, new LinearLayout.LayoutParams(0, -2, 1f));

        mirrorCompatChevron = new ImageView(host);
        mirrorCompatChevron.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        mirrorHeader.addView(mirrorCompatChevron, new LinearLayout.LayoutParams(
            UiTheme.dp(host, 20), UiTheme.dp(host, 20)));
        mirrorHeader.setOnClickListener(v -> {
            mirrorCompatExpanded = !mirrorCompatExpanded;
            updateMirrorCompatVisibility();
        });
        mirrorCard.addView(mirrorHeader);

        mirrorCompatBody = new LinearLayout(host);
        mirrorCompatBody.setOrientation(LinearLayout.VERTICAL);
        scaleModeRow = theme.createNavRow(
            host,
            "直接投屏画面比例",
            "选择手机画面如何适应车机宽屏",
            SCALE_LABELS[AppPreferences.loadMirrorScaleIndex(host)],
            theme.surfaceLow, theme.textPrimary,
            this::showScaleModePicker);
        forceLandscapeRow = theme.createSwitchRow(
            host,
            "投屏时自动横屏",
            "需要开启车机反控辅助权限",
            AppPreferences.loadForceLandscape(host));
        forceLandscapeRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.saveForceLandscape(host, checked));
        mirrorPhoneRow = theme.createSwitchRow(
            host,
            "采集手机实时画面",
            "直接投屏时正常同步屏幕，关闭仅发送测试画面",
            AppPreferences.loadMirrorPhoneScreen(host));
        mirrorPhoneRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.saveMirrorPhoneScreen(host, checked));

        mirrorCompatBody.addView(theme.divider(host));
        mirrorCompatBody.addView(scaleModeRow.root);
        mirrorCompatBody.addView(theme.divider(host));
        mirrorCompatBody.addView(forceLandscapeRow.root);
        mirrorCompatBody.addView(theme.divider(host));
        mirrorCompatBody.addView(mirrorPhoneRow.root);
        mirrorCard.addView(mirrorCompatBody);
        pageDisplayView.addView(mirrorCard);
        root.addView(pageDisplayView);

        // ==================== PAGE 2: AUDIO & VOICE ====================
        pageAudioView = new LinearLayout(host);
        pageAudioView.setOrientation(LinearLayout.VERTICAL);
        pageAudioView.addView(theme.sectionTitle(host, "音乐、导航与通话"));
        LinearLayout audioCard = theme.m3ListCard(host);

        wifiAudioRow = theme.createSwitchRow(
            host,
            "车机高音质播放（Wi-Fi 通道）",
            "手机自动静音，所有声音清晰传到车载音响并由车机旋钮调音量",
            AppPreferences.loadCarPlayWifiAudio(host));
        wifiAudioRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.saveCarPlayWifiAudio(host, checked));

        independentNavAudioRow = theme.createSwitchRow(
            host,
            "导航语音单独调节音量",
            "关闭时音乐和导航共用车机主音量；开启后导航播报走独立音量",
            AppPreferences.loadIndependentNavAudio(host),
            true);
        independentNavAudioRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.saveIndependentNavAudio(host, checked));

        carMicUplinkRow = theme.createSwitchRow(
            host,
            "方向盘语音键使用车机麦克风",
            "默认关闭并直转手机语音助手，避免部分车机触发麦克风流后静音",
            AppPreferences.loadCarMicUplink(host));
        carMicUplinkRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.saveCarMicUplink(host, checked));

        telephonyCallBridgeRow = theme.createSwitchRow(
            host,
            "车机音响接听运营商电话（实验）",
            CarBridgeEdition.supportsVoipDuplexCallBridge()
                ? "普通电话通过车机扬声器通话；若部分机型对方无声可关闭，不影响微信语音"
                : "普通电话通过车机扬声器通话（部分机型若对方无声可关闭并改用原车蓝牙免提）",
            AppPreferences.loadTelephonyCallBridge(host),
            true);
        telephonyCallBridgeRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.saveTelephonyCallBridge(host, checked));

        if (CarBridgeEdition.supportsVoipDuplexCallBridge()) {
            voipCallBridgeRow = theme.createSwitchRow(
                host,
                "车机音响接听微信语音",
                "Android 17+ 微信语音通话自动双向走车机扬声器与车顶麦",
                AppPreferences.loadVoipCallBridge(host),
                true);
            voipCallBridgeRow.toggle.setOnCheckedChangeListener((b, checked) -> {
                AppPreferences.saveVoipCallBridge(host, checked);
                dev.carbridge.probe.data.CarPlayTelephonyBridge.refreshVoipConfig(host);
            });
        } else {
            voipCallBridgeRow = null;
        }

        btHfpRow = theme.createSwitchRow(
            host,
            "保留原车蓝牙免提电话",
            "普通手机来电依然走原车自带的蓝牙电话通道",
            AppPreferences.loadPreserveBtAudio(host));
        btHfpRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.savePreserveBtAudio(host, checked));

        audioCard.addView(wifiAudioRow.root);
        audioCard.addView(theme.divider(host));
        audioCard.addView(independentNavAudioRow.root);
        audioCard.addView(theme.divider(host));
        audioCard.addView(carMicUplinkRow.root);
        audioCard.addView(theme.divider(host));
        audioCard.addView(telephonyCallBridgeRow.root);
        audioCard.addView(theme.divider(host));
        if (voipCallBridgeRow != null) {
            audioCard.addView(voipCallBridgeRow.root);
            audioCard.addView(theme.divider(host));
        }
        audioCard.addView(btHfpRow.root);
        pageAudioView.addView(audioCard);
        root.addView(pageAudioView);

        // ==================== PAGE 3: APPEARANCE ====================
        pageAppearanceView = new LinearLayout(host);
        pageAppearanceView.setOrientation(LinearLayout.VERTICAL);
        pageAppearanceView.addView(theme.sectionTitle(host, "手机端外观主题"));
        LinearLayout themeCard = theme.m3ListCard(host);

        themeSystemRow = theme.createM3ListRow(
            host, CarBridgeIcons.Kind.PALETTE, theme.primaryContainer, theme.onPrimaryContainer,
            "跟随手机系统（推荐）", "自动与手机的日间 / 夜间模式保持一致", "", false,
            () -> applyThemeMode(AppPreferences.THEME_SYSTEM));
        themeLightRow = theme.createM3ListRow(
            host, CarBridgeIcons.Kind.SUN, theme.surfaceLow, theme.primary,
            "始终浅色", "清爽明亮的浅色外观，白天更易阅读", "", false,
            () -> applyThemeMode(AppPreferences.THEME_LIGHT));
        themeDarkRow = theme.createM3ListRow(
            host, CarBridgeIcons.Kind.MOON, theme.surfaceLow, theme.primary,
            "始终深色", "低亮度深色外观，夜间行车不刺眼", "", false,
            () -> applyThemeMode(AppPreferences.THEME_DARK));

        themeCard.addView(themeSystemRow.root);
        themeCard.addView(theme.divider(host));
        themeCard.addView(themeLightRow.root);
        themeCard.addView(theme.divider(host));
        themeCard.addView(themeDarkRow.root);
        pageAppearanceView.addView(themeCard);

        TextView themeHint = theme.label(host,
            "提示：车机上的投屏画面会自动跟随车辆大灯切换白天与夜间主题，不受手机外观限制。",
            12, theme.textSecondary, 400);
        themeHint.setLineSpacing(UiTheme.dp(host, 3), 1f);
        themeHint.setPadding(UiTheme.dp(host, 8), UiTheme.dp(host, 12), UiTheme.dp(host, 8), 0);
        pageAppearanceView.addView(themeHint);
        root.addView(pageAppearanceView);

        // ==================== PAGE 4: ABOUT & HELP ====================
        pageAboutView = new LinearLayout(host);
        pageAboutView.setOrientation(LinearLayout.VERTICAL);

        // Brand Header Card
        LinearLayout brandCard = theme.card(host, 20);
        brandCard.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout brandIcon = new LinearLayout(host);
        brandIcon.setGravity(Gravity.CENTER);
        brandIcon.setBackground(theme.roundedBg(host, theme.primaryContainer, Color.TRANSPARENT, 0, 18));
        ImageView bi = new ImageView(host);
        bi.setImageDrawable(CarBridgeIcons.create(host, CarBridgeIcons.Kind.CAR, 28, theme.onPrimaryContainer));
        brandIcon.addView(bi, new LinearLayout.LayoutParams(UiTheme.dp(host, 28), UiTheme.dp(host, 28)));
        LinearLayout.LayoutParams biLp = new LinearLayout.LayoutParams(UiTheme.dp(host, 56), UiTheme.dp(host, 56));
        biLp.bottomMargin = UiTheme.dp(host, 12);
        brandCard.addView(brandIcon, biLp);

        brandCard.addView(theme.label(host, "CarBridge", 20, theme.textPrimary, 700));
        TextView brandDesc = theme.label(host, "让安卓手机轻松连接无线 CarPlay 车机", 13, theme.textSecondary, 400);
        brandDesc.setPadding(0, UiTheme.dp(host, 4), 0, UiTheme.dp(host, 10));
        brandCard.addView(brandDesc);

        TextView brandVerChip = theme.badge(
            host, "v" + Version.NAME + " · Build " + resolveVersionCode(),
            theme.surfaceLow, theme.primary);
        brandCard.addView(brandVerChip);
        pageAboutView.addView(brandCard);

        // Group 1: 版本与开源信息
        pageAboutView.addView(theme.sectionTitle(host, "版本与项目信息"));
        LinearLayout infoCard = theme.m3ListCard(host);

        aboutCheckUpdateRow = theme.createM3ListRow(
            host,
            CarBridgeIcons.Kind.UPDATE,
            theme.primaryContainer,
            theme.onPrimaryContainer,
            "检查更新",
            "打开应用时会自动检查，也可随时手动查看新版",
            "检查",
            true,
            this::runManualUpdateCheck);

        aboutVersionRow = theme.createM3ListRow(
            host,
            CarBridgeIcons.Kind.INFO,
            theme.surfaceLow,
            theme.primary,
            "版本信息",
            "v" + Version.NAME + " (Build " + resolveVersionCode() + ")",
            "",
            false,
            this::onVersionRowTapped);

        UiTheme.M3ListRow authorRow = theme.createM3ListRow(
            host,
            CarBridgeIcons.Kind.USER,
            theme.surfaceLow,
            theme.primary,
            "作者",
            UpdateCheckerPolicy.AUTHOR_NAME,
            "",
            false,
            null);

        UiTheme.M3ListRow repoRow = theme.createM3ListRow(
            host,
            CarBridgeIcons.Kind.LINK,
            theme.surfaceLow,
            theme.primary,
            "开源仓库地址",
            UpdateCheckerPolicy.REPO_WEB_URL,
            "打开",
            true,
            () -> UpdateDialogHelper.openUrl(host, UpdateCheckerPolicy.REPO_WEB_URL));
        repoRow.subtitleView.setTextColor(theme.primary);

        infoCard.addView(aboutCheckUpdateRow.root);
        infoCard.addView(theme.divider(host));
        infoCard.addView(aboutVersionRow.root);
        infoCard.addView(theme.divider(host));
        infoCard.addView(authorRow.root);
        infoCard.addView(theme.divider(host));
        infoCard.addView(repoRow.root);
        pageAboutView.addView(infoCard);

        // Group 2: 帮助与支持
        pageAboutView.addView(theme.sectionTitle(host, "帮助与支持"));
        LinearLayout helpCard = theme.m3ListCard(host);

        UiTheme.M3ListRow guideRow = theme.createM3ListRow(
            host,
            CarBridgeIcons.Kind.BOOK,
            theme.secondaryContainer,
            theme.onSecondaryContainer,
            "新手使用指南",
            "5 步图解说明，第一次用也能快速连上车机",
            "",
            true,
            () -> VisualGuideSheet.show(host, theme, 0, new VisualGuideSheet.Actions() {
                @Override
                public void onOpenModePage() {
                    if (hostActions != null) hostActions.onOpenProjectionModePage();
                }

                @Override
                public void onOpenWirelessDebugWizard() {
                    ShizukuWizardDialog.show(host, theme);
                }

                @Override
                public void onOpenEnvironmentPage() {
                    if (hostActions != null) hostActions.onOpenEnvironmentPage();
                }

                @Override
                public void onOpenVehiclePairing() {
                    if (hostActions != null) hostActions.onOpenVehiclePicker();
                }
            }));

        aboutExportLogRow = theme.createM3ListRow(
            host,
            CarBridgeIcons.Kind.SHIELD,
            theme.surfaceLow,
            theme.textSecondary,
            "导出最近一次连接日志",
            "连接遇到异常时可导出记录用于排查",
            "",
            true,
            () -> { if (hostActions != null) hostActions.onExportDiagnosticLog(); });

        aboutDevLabDivider = theme.divider(host);
        aboutDevLabRow = theme.createM3ListRow(
            host,
            CarBridgeIcons.Kind.WRENCH,
            theme.warnBg,
            theme.warn,
            "开发者实验室",
            "调试主机、协议探测与底层实时日志",
            "进入",
            true,
            () -> { if (hostActions != null) hostActions.onOpenDeveloperLab(); });

        helpCard.addView(guideRow.root);
        helpCard.addView(theme.divider(host));
        helpCard.addView(aboutExportLogRow.root);
        helpCard.addView(aboutDevLabDivider);
        helpCard.addView(aboutDevLabRow.root);
        pageAboutView.addView(helpCard);

        root.addView(pageAboutView);

        addView(root);
        applyPageVisibility();
        refresh();
    }

    private long resolveVersionCode() {
        try {
            PackageInfo pi = host.getPackageManager().getPackageInfo(host.getPackageName(), 0);
            return pi.getLongVersionCode();
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private void onVersionRowTapped() {
        long now = System.currentTimeMillis();
        if (now - lastVersionTapMs > 1800L) {
            versionTapCount = 0;
        }
        lastVersionTapMs = now;
        versionTapCount++;

        boolean unlocked = AppPreferences.isDeveloperModeEnabled(host);
        if (versionTapCount >= 5) {
            versionTapCount = 0;
            boolean next = !unlocked;
            AppPreferences.setDeveloperModeEnabled(host, next);
            Toast.makeText(host,
                next ? "已显示「开发者实验室」入口" : "已隐藏「开发者实验室」入口",
                Toast.LENGTH_SHORT).show();
            refresh();
        } else if (versionTapCount >= 3) {
            int left = 5 - versionTapCount;
            Toast.makeText(host,
                "再点 " + left + " 次即可" + (unlocked ? "隐藏" : "显示") + "开发者实验室",
                Toast.LENGTH_SHORT).show();
        }
    }

    private void runManualUpdateCheck() {
        if (checkingUpdate) return;
        checkingUpdate = true;
        aboutCheckUpdateRow.subtitleView.setText("正在连接 GitHub 检查最新版本...");
        aboutCheckUpdateRow.trailingText.setText("检查中");
        aboutCheckUpdateRow.trailingText.setVisibility(View.VISIBLE);

        GitHubReleaseUpdater.checkAsync(host, true, result -> {
            checkingUpdate = false;
            if (host.isFinishing() || host.isDestroyed() || result == null) return;
            if (result.status == GitHubReleaseUpdater.Status.UPDATE_AVAILABLE && result.release != null) {
                aboutCheckUpdateRow.subtitleView.setText("发现新版本 v" + result.release.version + "，点击查看详情");
                aboutCheckUpdateRow.trailingText.setText("有新版");
                aboutCheckUpdateRow.trailingText.setTextColor(theme.primary);
                UpdateDialogHelper.show(host, theme, result.release);
            } else if (result.status == GitHubReleaseUpdater.Status.UP_TO_DATE) {
                aboutCheckUpdateRow.subtitleView.setText("当前已是最新版本 (v" + Version.NAME + ")");
                aboutCheckUpdateRow.trailingText.setText("最新");
                aboutCheckUpdateRow.trailingText.setTextColor(theme.success);
                Toast.makeText(host, "当前已是最新版本", Toast.LENGTH_SHORT).show();
            } else {
                aboutCheckUpdateRow.subtitleView.setText(result.message);
                aboutCheckUpdateRow.trailingText.setText("重试");
                aboutCheckUpdateRow.trailingText.setTextColor(theme.warn);
                Toast.makeText(host, result.message, Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void openPage(int page) {
        currentPage = page;
        applyPageVisibility();
        post(() -> scrollTo(0, 0));
        if (hostActions != null) {
            hostActions.onSubPageStateChanged();
        }
    }

    public boolean isInSubPage() {
        return currentPage != PAGE_MAIN;
    }

    public boolean handleBackPressed() {
        if (currentPage != PAGE_MAIN) {
            openPage(PAGE_MAIN);
            return true;
        }
        return false;
    }

    private void applyPageVisibility() {
        mainMenuView.setVisibility(currentPage == PAGE_MAIN ? VISIBLE : GONE);
        subpageHeader.setVisibility(currentPage != PAGE_MAIN ? VISIBLE : GONE);
        pageDisplayView.setVisibility(currentPage == PAGE_DISPLAY ? VISIBLE : GONE);
        pageAudioView.setVisibility(currentPage == PAGE_AUDIO ? VISIBLE : GONE);
        pageAppearanceView.setVisibility(currentPage == PAGE_APPEARANCE ? VISIBLE : GONE);
        pageAboutView.setVisibility(currentPage == PAGE_ABOUT ? VISIBLE : GONE);

        switch (currentPage) {
            case PAGE_DISPLAY:
                subpageTitle.setText("显示与画面");
                break;
            case PAGE_AUDIO:
                subpageTitle.setText("声音与语音");
                break;
            case PAGE_APPEARANCE:
                subpageTitle.setText("外观主题");
                break;
            case PAGE_ABOUT:
                subpageTitle.setText("关于与帮助");
                break;
            default:
                subpageTitle.setText("");
                break;
        }
    }

    private void updateMirrorCompatVisibility() {
        mirrorCompatBody.setVisibility(mirrorCompatExpanded ? VISIBLE : GONE);
        mirrorCompatChevron.setImageDrawable(CarBridgeIcons.create(
            host,
            mirrorCompatExpanded ? CarBridgeIcons.Kind.CHEVRON_UP : CarBridgeIcons.Kind.CHEVRON_DOWN,
            18, theme.textSecondary));
        boolean vdOn = CarDisplayController.isVirtualDisplayModeEnabled();
        mirrorCompatSubtitle.setText(vdOn
            ? (mirrorCompatExpanded ? "当前使用独立车机屏，以下仅在改用直接投屏时生效" : "当前使用独立车机屏，通常无需调整")
            : "当前处于直接投屏模式，以下选项正在生效");
    }

    public void refresh() {
        boolean idle = !engine.isBusy();
        suppressVdSwitchEvent = true;
        vdModeRow.toggle.setChecked(CarDisplayController.isVirtualDisplayModeEnabled());
        suppressVdSwitchEvent = false;
        vdModeRow.toggle.setEnabled(idle);
        splitModeRow.toggle.setEnabled(idle);
        autoSplitLaunchRow.toggle.setEnabled(idle);
        highFpsRow.toggle.setEnabled(idle);
        adaptiveFpsRow.toggle.setEnabled(idle);
        autoConnectBtRow.toggle.setEnabled(true);
        autoResumeMusicRow.toggle.setEnabled(true);
        preferHevcRow.toggle.setEnabled(idle);
        preserveHostDensityRow.toggle.setEnabled(idle);
        amapUcarModeRow.toggle.setEnabled(idle);
        clusterMapAltScreenRow.toggle.setEnabled(idle);
        clusterNavCardOnlyRow.toggle.setEnabled(idle);
        altScreenStripSpsPpsRow.toggle.setEnabled(idle);
        vehicleGnssInjectRow.toggle.setEnabled(idle);
        forceLandscapeRow.toggle.setEnabled(idle);
        mirrorPhoneRow.toggle.setEnabled(idle);
        wifiAudioRow.toggle.setEnabled(idle);
        independentNavAudioRow.toggle.setEnabled(idle);
        carMicUplinkRow.toggle.setEnabled(idle);
        telephonyCallBridgeRow.toggle.setEnabled(idle);
        if (voipCallBridgeRow != null) {
            voipCallBridgeRow.toggle.setEnabled(idle);
        }
        btHfpRow.toggle.setEnabled(idle);

        updateMirrorCompatVisibility();

        displayScaleRow.valueBadge.setText(formatDisplayScaleBadge(AppPreferences.loadDisplayScaleMode(host)));
        primaryZoomRow.valueBadge.setText(formatPrimaryZoomBadge(AppPreferences.loadPrimaryCardZoom(host)));
        scaleModeRow.valueBadge.setText(SCALE_LABELS[AppPreferences.loadMirrorScaleIndex(host)]);

        // Appearance selection checkmarks
        int themeMode = AppPreferences.loadThemeMode(host);
        updateThemeChoiceRow(themeSystemRow, themeMode == AppPreferences.THEME_SYSTEM);
        updateThemeChoiceRow(themeLightRow, themeMode == AppPreferences.THEME_LIGHT);
        updateThemeChoiceRow(themeDarkRow, themeMode == AppPreferences.THEME_DARK);

        // Main menu 6 concise plain-language subtitles
        BluetoothDevice selCar = engine.getSelectedDevice();
        HeadunitProfileRegistry.HeadunitProfile effProfile = engine.getEffectiveHeadunitProfile();
        menuCarRow.subtitleView.setText(selCar != null
            ? (effProfile.brandName + " · " + engine.formatDeviceTitle(selCar))
            : (effProfile.displayName + " · 未选择车辆"));

        boolean vdEnabled = CarDisplayController.isVirtualDisplayModeEnabled();
        boolean daemonReady = CarDisplayController.isDaemonConnected()
            && !CarDisplayController.isDaemonProtocolOutdated();
        boolean notifOk = isNotificationsEnabled();
        boolean batOk = isBatteryIgnored();
        boolean accOk = CarPlayAccessibilityService.isServiceEnabled();
        boolean mediaOk = CarMediaSessionTracker.isNotificationAccessEnabled(host);
        boolean macOk = RtspRunState.normalizeControllerDeviceId(AppPreferences.loadControllerBtMac(host)) != null;
        int readyCnt = vdEnabled
            ? ((daemonReady ? 1 : 0) + (macOk ? 1 : 0) + (notifOk ? 1 : 0) + (batOk ? 1 : 0) + (mediaOk ? 1 : 0) + (accOk ? 1 : 0))
            : ((notifOk ? 1 : 0) + (batOk ? 1 : 0) + (accOk ? 1 : 0));
        int totalCnt = vdEnabled ? 6 : 3;
        menuPrepRow.subtitleView.setText((vdEnabled ? "独立车机屏" : "直接投屏")
            + " · " + (readyCnt == totalCnt ? "已全部就绪" : ("准备进度 " + readyCnt + "/" + totalCnt)));

        menuDisplayRow.subtitleView.setText(
            (AppPreferences.loadSplitScreenEnabled(host) ? "分屏显示" : "单屏显示")
                + " · " + (AppPreferences.loadHighFpsMode(host) ? "60fps 流畅" : "30fps 省电"));

        boolean wifiAud = AppPreferences.loadCarPlayWifiAudio(host);
        boolean micUp = AppPreferences.loadCarMicUplink(host);
        menuAudioRow.subtitleView.setText(
            (wifiAud ? "车机高音质通道" : "原车蓝牙通道") + (micUp ? " · 方向盘语音" : ""));

        String themeLabel = themeMode == AppPreferences.THEME_DARK
            ? "始终深色"
            : (themeMode == AppPreferences.THEME_LIGHT ? "始终浅色" : "跟随手机系统");
        menuThemeRow.subtitleView.setText(themeLabel);

        // About & Help dynamic state
        boolean hasLog = engine.hasReport();
        aboutExportLogRow.trailingText.setText(!idle ? "连接中" : (hasLog ? "可导出" : "暂无"));
        aboutExportLogRow.trailingText.setVisibility(View.VISIBLE);
        aboutExportLogRow.trailingText.setTextColor(idle && hasLog ? theme.primary : theme.textSecondary);

        boolean devUnlocked = AppPreferences.isDeveloperModeEnabled(host);
        aboutDevLabDivider.setVisibility(devUnlocked ? View.VISIBLE : View.GONE);
        aboutDevLabRow.root.setVisibility(devUnlocked ? View.VISIBLE : View.GONE);
    }

    private void updateThemeChoiceRow(UiTheme.M3ListRow row, boolean selected) {
        row.trailingText.setText(selected ? "✓" : "");
        row.trailingText.setVisibility(selected ? View.VISIBLE : View.GONE);
        row.trailingText.setTextColor(theme.primary);
        row.trailingText.setTextSize(16);
        row.titleView.setTextColor(selected ? theme.primary : theme.textPrimary);
    }

    private void applyThemeMode(int mode) {
        if (AppPreferences.loadThemeMode(host) == mode) return;
        AppPreferences.saveThemeMode(host, mode);
        if (hostActions != null) hostActions.onThemeChanged();
    }

    private void showScaleModePicker() {
        int current = AppPreferences.loadMirrorScaleIndex(host);
        BottomSheetDialogHelper.showSingleChoice(
            host, theme, "选择直接投屏画面比例",
            "仅在直接投屏模式下生效",
            SCALE_LABELS, current, which -> {
                AppPreferences.saveMirrorScaleIndex(host, which);
                refresh();
            });
    }

    private static String formatDisplayScaleBadge(int mode) {
        return mode == CarDisplayLayout.DISPLAY_SCALE_MODE_TABLET_WIDE ? "宽视野" : "车载大字";
    }

    private void showDisplayScalePicker() {
        int cur = AppPreferences.loadDisplayScaleMode(host);
        int selected = (cur == CarDisplayLayout.DISPLAY_SCALE_MODE_TABLET_WIDE) ? 1 : 0;
        BottomSheetDialogHelper.showSingleChoice(
            host, theme, "文字与图标大小",
            "切换后将在下次连接车机时生效",
            DISPLAY_SCALE_MODE_LABELS, selected, which -> {
                int mode = (which == 1)
                    ? CarDisplayLayout.DISPLAY_SCALE_MODE_TABLET_WIDE
                    : CarDisplayLayout.DISPLAY_SCALE_MODE_CAR_LARGE;
                AppPreferences.saveDisplayScaleMode(host, mode);
                refresh();
            });
    }

    private static String formatPrimaryZoomBadge(float zoom) {
        if (zoom >= 1.18f) return "1.20× 放大";
        if (zoom >= 1.08f) return "1.12× 稍大";
        return "1.0× 标准";
    }

    private void showPrimaryZoomPicker() {
        float cur = AppPreferences.loadPrimaryCardZoom(host);
        int selected = 0;
        if (cur >= 1.18f) selected = 2;
        else if (cur >= 1.08f) selected = 1;
        BottomSheetDialogHelper.showSingleChoice(
            host, theme, "导航画面放大比例",
            "只放大车机上的导航画面，不影响手机字号",
            PRIMARY_ZOOM_LABELS, selected, which -> {
                AppPreferences.savePrimaryCardZoom(host, PRIMARY_ZOOM_VALUES[which]);
                refresh();
            });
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

    private boolean isBatteryIgnored() {
        try {
            PowerManager pm = (PowerManager) host.getSystemService(Context.POWER_SERVICE);
            return pm == null || pm.isIgnoringBatteryOptimizations(host.getPackageName());
        } catch (Throwable ignored) {
            return true;
        }
    }
}
