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
import dev.carbridge.probe.domain.VideoSyncDelayBuffer;
import dev.carbridge.probe.domain.HeadunitProfileRegistry;
import dev.carbridge.probe.domain.HeadlessScreenState;
import dev.carbridge.probe.domain.RtspRunState;
import dev.carbridge.probe.domain.UpdateCheckerPolicy;
import dev.carbridge.probe.domain.VoipCallAudioPolicy;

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
        void onOpenSelfCheck();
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
    private static final int[] AV_SYNC_MODE_VALUES = new int[]{
        VideoSyncDelayBuffer.MODE_VIDEO_APPS_AUTO,
        VideoSyncDelayBuffer.MODE_OFF,
        VideoSyncDelayBuffer.MODE_ALWAYS
    };
    private static final String[] AV_SYNC_MODE_LABELS = new String[]{
        "仅视频 App 自动对齐（推荐，导航零延迟）",
        "关闭（画面零延迟直出）",
        "始终开启（所有 App 均对齐）"
    };
    private static final int[] AV_SYNC_DELAY_VALUES = {0, 100, 150, 180, 200, 250, 300, 350, 400, 450, 500};
    private static final String[] AV_SYNC_DELAY_LABELS = {
        "0 ms", "100 ms", "150 ms", "180 ms（推荐）", "200 ms", "250 ms", "300 ms",
        "350 ms（立体声视频推荐）", "400 ms", "450 ms", "500 ms"
    };
    private static final String[] AUDIO_MODES = {"高音质立体声", "视频低延迟", "全程低延迟"};
    private static final String[] AUDIO_MODE_PICKER_LABELS = {
        "高音质立体声（仅听歌/导航推荐；看视频约有 200~350ms 音画延迟风险，需配合画面补偿）",
        "视频低延迟（推荐：听歌导航立体声，看视频自动切低延迟防音画不同步）",
        "全程低延迟（始终单声道低延迟，会降低音乐音质，仅排查卡顿时用）"
    };
    private static final String[] VOICE_ENGINES = {"系统语音助手", "高德地图语音"};
    private static final String[] VOIP_APP_LABELS = {"微信", "企业微信", "QQ", "飞书"};
    private static final String[] LANDSCAPE_MODES = {"智能横屏", "保留进度", "优先横屏"};
    private static final String[] MAP_DISPLAY_SCALES = {"大字（经典）", "适中（推荐）", "紧凑（宽视野）"};
    private static final String[] MAP_DISPLAY_SCALE_PICKER_LABELS = {
        "大字（经典：分屏 2560px，字号最大最省电）",
        "适中（推荐：分屏 3200px，字号与地图视野均衡）",
        "紧凑（宽视野：分屏 3600px，字号更精致、视野最广）"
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
    private final UiTheme.SwitchRow externalAutomationRow;
    private final UiTheme.SwitchRow autoResumeMusicRow;
    private final UiTheme.SwitchRow autoJumpCarPlayRow;
    private final UiTheme.SwitchRow fakeScreenOffModeRow;
    private final UiTheme.SwitchRow preferHevcRow;
    private final UiTheme.SwitchRow preserveHostDensityRow;
    private final UiTheme.NavRow mapDisplayScaleRow;
    private final UiTheme.SwitchRow amapUcarModeRow;
    private final UiTheme.NavRow landscapeRow;
    private final UiTheme.SwitchRow clusterMapAltScreenRow;
    private final View clusterNavCardOnlyDivider;
    private final UiTheme.SwitchRow clusterNavCardOnlyRow;
    private final View clusterCropOffsetDivider;
    private final UiTheme.NavRow clusterCropOffsetRow;
    private final View clusterZoomTierDivider;
    private final UiTheme.NavRow clusterZoomTierRow;
    private static final String[] CLUSTER_ZOOM_TIER_LABELS = new String[] {
        "广角紧凑（推荐 · 视野更远）",
        "标准（与中控 1:1）",
        "近景放大（细节更近）"
    };
    private static final String[] CLUSTER_ZOOM_TIER_BADGES = new String[] {
        "广角紧凑", "标准", "近景放大"
    };
    private static final int[] CLUSTER_CROP_OFFSET_STEPS = new int[] { -12, -8, -4, 0, 4, 8, 12 };
    private static final String[] CLUSTER_CROP_OFFSET_LABELS = new String[] {
        "向左 -6%", "向左 -4%", "向左 -2%", "居中默认（0%）", "向右 +2%", "向右 +4%", "向右 +6%"
    };
    private final UiTheme.SwitchRow vehicleGnssInjectRow;

    private boolean displayAdvancedExpanded;
    private final ImageView displayAdvancedChevron;
    private final LinearLayout displayAdvancedBody;

    private final View mirrorSectionTitle;
    private final LinearLayout mirrorCard;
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
    private final UiTheme.NavRow voiceAssistEngineRow;
    private final UiTheme.SwitchRow videoKnobControlRow;
    private final UiTheme.SwitchRow telephonyCallBridgeRow;
    private final UiTheme.SwitchRow voipCallBridgeRow;
    private final View voipAppsDivider;
    private final UiTheme.NavRow voipAppsRow;
    private final UiTheme.SwitchRow btHfpRow;
    private final UiTheme.NavRow playbackRow;
    private final View avSyncModeDivider;
    private final UiTheme.NavRow avSyncModeRow;
    private final View avSyncDelayDivider;
    private final UiTheme.NavRow avSyncDelayRow;
    private boolean audioAdvancedExpanded;
    private final TextView audioAdvSub;
    private final ImageView audioAdvancedChevron;
    private final LinearLayout audioAdvancedBody;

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
        pageDisplayView.addView(theme.sectionTitle(host, "画面与布局"));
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
            "默认左侧导航、右侧音乐卡片。宽屏打开音乐或视频后，点侧栏「分屏」可与地图同屏。视频仅限驻车使用。",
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
        pageDisplayView.addView(dispCard);

        pageDisplayView.addView(theme.sectionTitle(host, "自动连接、仪表盘与定位"));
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

        externalAutomationRow = theme.createSwitchRow(
            host,
            "允许外部自动化广播（Tasker）",
            "默认关闭；开启后允许本机自动化工具发送 ACTION_CONNECT / ACTION_DISCONNECT 控制连接",
            AppPreferences.loadExternalAutomationEnabled(host));
        externalAutomationRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.saveExternalAutomationEnabled(host, checked));

        autoResumeMusicRow = theme.createSwitchRow(
            host,
            "联机自动续播音乐",
            "车机视频画面建立约 1.5 秒后自动下发播放键续播音乐",
            AppPreferences.loadAutoResumeMusic(host));
        autoResumeMusicRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.saveAutoResumeMusic(host, checked));

        autoJumpCarPlayRow = theme.createSwitchRow(
            host,
            "连上后自动跳转 CarPlay（实验）",
            "默认关闭：开启后连接成功自动发送主屏接管指令（不触发宝马弹回）；部分车机需手动点 CarPlay 图标时可尝试开启",
            AppPreferences.loadAutoJumpToCarPlay(host));
        autoJumpCarPlayRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.saveAutoJumpToCarPlay(host, checked));

        fakeScreenOffModeRow = theme.createSwitchRow(
            host,
            "纯黑 OLED 假息屏模式（防闪屏与变暗）",
            "部分机型始终使用支持双击恢复的黑屏模式（需启用无障碍）。其他手机可开启此项，用黑屏遮罩替代硬件熄屏。",
            AppPreferences.loadFakeScreenOffMode(host));
        fakeScreenOffModeRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.saveFakeScreenOffMode(host, checked));
        if (HeadlessScreenState.requiresTouchBlanking(Build.MANUFACTURER)) {
            fakeScreenOffModeRow.toggle.setChecked(true);
            fakeScreenOffModeRow.toggle.setEnabled(false);
            fakeScreenOffModeRow.subtitleView.setText("本机已自动使用黑屏遮罩，双击手机屏幕恢复（需启用无障碍）");
        }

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
            "默认开启：保持与手机同 DPI，手机高德开导航切车机或断连不断导航；如需调小高德字体，请在下方「地图视野与字号」选择适中或紧凑",
            AppPreferences.loadPreserveHostDensity(host));
        preserveHostDensityRow.toggle.setOnCheckedChangeListener((b, checked) -> {
            AppPreferences.savePreserveHostDensity(host, checked);
            refresh();
        });

        mapDisplayScaleRow = theme.createNavRow(
            host,
            "地图视野与字号",
            "在保持不断导航的前提下，调整主屏高德/百度地图的字体大小与视野范围",
            MAP_DISPLAY_SCALES[AppPreferences.loadMapDisplayScale(host)],
            theme.primaryContainer,
            theme.onPrimaryContainer,
            () -> BottomSheetDialogHelper.showSingleChoice(
                host, theme, "地图视野与字号",
                "仅在开启「原生 DPI 防断导航」时生效，重连后应用",
                MAP_DISPLAY_SCALE_PICKER_LABELS,
                AppPreferences.loadMapDisplayScale(host),
                which -> {
                    AppPreferences.saveMapDisplayScale(host, which);
                    refresh();
                }));

        amapUcarModeRow = theme.createSwitchRow(
            host,
            "高德车联独立界面（Ucar 模式）",
            "默认关闭：开启后车机运行高德独立车联横屏（1:1 低发热），手机打开高德互不干扰，但手机路线不会自动同步到车机",
            AppPreferences.loadAmapUcarMode(host));
        amapUcarModeRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.saveAmapUcarMode(host, checked));

        landscapeRow = theme.createNavRow(host, "B 站横屏策略",
            "智能模式在手机竖屏详情页迁移时可能重启应用，播放进度可能丢失",
            LANDSCAPE_MODES[AppPreferences.landscapeMode(host)], theme.primaryContainer, theme.onPrimaryContainer,
            () -> BottomSheetDialogHelper.showSingleChoice(host, theme, "B 站横屏策略",
                "优先横屏可能重新启动手机上的播放页", LANDSCAPE_MODES, AppPreferences.landscapeMode(host),
                which -> {
                    AppPreferences.saveLandscapeMode(host, which);
                    refresh();
                }));

        clusterMapAltScreenRow = theme.createSwitchRow(
            host,
            "同步地图到汽车仪表盘",
            "主屏导航时同步路线到宝马仪表盘，默认关闭保稳定",
            AppPreferences.loadClusterMapAltScreen(host),
            true);
        clusterMapAltScreenRow.toggle.setOnCheckedChangeListener((b, checked) -> {
            AppPreferences.saveClusterMapAltScreen(host, checked);
            refresh();
        });

        clusterNavCardOnlyDivider = theme.divider(host);
        clusterNavCardOnlyRow = theme.createSwitchRow(
            host,
            "仪表盘使用精简导航卡片（省电）",
            "开启后始终显示转向/车道/红绿灯卡片；关闭后高德时显示实时地图、切应用时自动切卡片",
            AppPreferences.loadClusterNavCardOnly(host),
            true);
        clusterNavCardOnlyRow.toggle.setOnCheckedChangeListener((b, checked) -> {
            AppPreferences.saveClusterNavCardOnly(host, checked);
            refresh();
        });

        clusterCropOffsetDivider = theme.divider(host);
        clusterCropOffsetRow = theme.createNavRow(
            host,
            "仪表盘车标水平微调",
            "实车车标偏左或偏右时可实时微调（默认居中 0%）",
            formatClusterCropOffsetBadge(AppPreferences.loadClusterCropOffsetSteps(host)),
            theme.primaryContainer,
            theme.onPrimaryContainer,
            () -> BottomSheetDialogHelper.showSingleChoice(
                host, theme, "仪表盘车标水平微调",
                "向右偏移可将车标往右拉，向左偏移可将车标往左拉（0.5% 步进）",
                CLUSTER_CROP_OFFSET_LABELS,
                findClusterCropOffsetIndex(AppPreferences.loadClusterCropOffsetSteps(host)),
                which -> {
                    AppPreferences.saveClusterCropOffsetSteps(host, CLUSTER_CROP_OFFSET_STEPS[which]);
                    refresh();
                }));

        clusterZoomTierDivider = theme.divider(host);
        clusterZoomTierRow = theme.createNavRow(
            host,
            "仪表盘地图视野",
            "控制仪表盘地图缩放比例，连接期间可实时切换（默认广角紧凑）",
            CLUSTER_ZOOM_TIER_BADGES[AppPreferences.loadClusterZoomTier(host)],
            theme.primaryContainer,
            theme.onPrimaryContainer,
            () -> BottomSheetDialogHelper.showSingleChoice(
                host, theme, "仪表盘地图视野",
                "广角紧凑视野最远、车标最小；标准与中控 1:1 一致；近景放大车标更大且仍保持比例稳定",
                CLUSTER_ZOOM_TIER_LABELS,
                AppPreferences.loadClusterZoomTier(host),
                which -> {
                    AppPreferences.saveClusterZoomTier(host, which);
                    refresh();
                }));

        vehicleGnssInjectRow = theme.createSwitchRow(
            host,
            "借助原车定位（隧道更准）",
            "进隧道或地库时借助车辆信号防偏移，断开后自动恢复手机定位",
            AppPreferences.loadVehicleGnssInjection(host),
            true);
        vehicleGnssInjectRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.saveVehicleGnssInjection(host, checked));

        perfCard.addView(autoConnectBtRow.root);
        perfCard.addView(theme.divider(host));
        perfCard.addView(autoResumeMusicRow.root);
        perfCard.addView(theme.divider(host));
        perfCard.addView(autoJumpCarPlayRow.root);
        perfCard.addView(theme.divider(host));
        perfCard.addView(clusterMapAltScreenRow.root);
        perfCard.addView(clusterNavCardOnlyDivider);
        perfCard.addView(clusterNavCardOnlyRow.root);
        perfCard.addView(clusterCropOffsetDivider);
        perfCard.addView(clusterCropOffsetRow.root);
        perfCard.addView(clusterZoomTierDivider);
        perfCard.addView(clusterZoomTierRow.root);
        perfCard.addView(theme.divider(host));
        perfCard.addView(vehicleGnssInjectRow.root);
        pageDisplayView.addView(perfCard);

        pageDisplayView.addView(theme.sectionTitle(host, "高级选项"));
        LinearLayout displayAdvancedCard = theme.m3ListCard(host);
        LinearLayout displayAdvHeader = new LinearLayout(host);
        displayAdvHeader.setOrientation(LinearLayout.HORIZONTAL);
        displayAdvHeader.setGravity(Gravity.CENTER_VERTICAL);
        displayAdvHeader.setMinimumHeight(UiTheme.dp(host, 50));
        displayAdvHeader.setPadding(UiTheme.dp(host, 8), UiTheme.dp(host, 8), UiTheme.dp(host, 8), UiTheme.dp(host, 8));
        displayAdvHeader.setBackground(theme.rippleBg(host, Color.TRANSPARENT, Color.TRANSPARENT, 0, 14));

        LinearLayout daTexts = new LinearLayout(host);
        daTexts.setOrientation(LinearLayout.VERTICAL);
        daTexts.addView(theme.label(host, "高级显示选项", 15, theme.textPrimary, 600));
        TextView daSub = theme.label(host, "画面缩放、高帧率、编解码与特殊兼容（一般保持默认即可）", 12, theme.textSecondary, 400);
        daSub.setPadding(0, UiTheme.dp(host, 2), 0, 0);
        daTexts.addView(daSub);
        displayAdvHeader.addView(daTexts, new LinearLayout.LayoutParams(0, -2, 1f));

        displayAdvancedChevron = new ImageView(host);
        displayAdvancedChevron.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        displayAdvHeader.addView(displayAdvancedChevron, new LinearLayout.LayoutParams(
            UiTheme.dp(host, 20), UiTheme.dp(host, 20)));
        displayAdvHeader.setOnClickListener(v -> {
            displayAdvancedExpanded = !displayAdvancedExpanded;
            updateAdvancedVisibility();
        });
        displayAdvancedCard.addView(displayAdvHeader);

        displayAdvancedBody = new LinearLayout(host);
        displayAdvancedBody.setOrientation(LinearLayout.VERTICAL);
        displayAdvancedBody.addView(theme.divider(host));
        displayAdvancedBody.addView(primaryZoomRow.root);
        displayAdvancedBody.addView(theme.divider(host));
        displayAdvancedBody.addView(highFpsRow.root);
        displayAdvancedBody.addView(theme.divider(host));
        displayAdvancedBody.addView(adaptiveFpsRow.root);
        displayAdvancedBody.addView(theme.divider(host));
        displayAdvancedBody.addView(preferHevcRow.root);
        displayAdvancedBody.addView(theme.divider(host));
        displayAdvancedBody.addView(preserveHostDensityRow.root);
        displayAdvancedBody.addView(theme.divider(host));
        displayAdvancedBody.addView(mapDisplayScaleRow.root);
        displayAdvancedBody.addView(theme.divider(host));
        displayAdvancedBody.addView(amapUcarModeRow.root);
        displayAdvancedBody.addView(theme.divider(host));
        displayAdvancedBody.addView(landscapeRow.root);
        displayAdvancedBody.addView(theme.divider(host));
        displayAdvancedBody.addView(fakeScreenOffModeRow.root);
        displayAdvancedBody.addView(theme.divider(host));
        displayAdvancedBody.addView(externalAutomationRow.root);
        displayAdvancedCard.addView(displayAdvancedBody);
        pageDisplayView.addView(displayAdvancedCard);

        mirrorSectionTitle = theme.sectionTitle(host, "直接投屏兼容设置");
        pageDisplayView.addView(mirrorSectionTitle);
        mirrorCard = theme.m3ListCard(host);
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

        voiceAssistEngineRow = theme.createNavRow(
            host,
            "方向盘语音键唤醒目标",
            "选择按方向盘语音键时唤醒系统语音助手还是直唤高德地图语音（未安装高德时自动回退系统助手）",
            VOICE_ENGINES[AppPreferences.loadVoiceAssistEngine(host)],
            theme.primaryContainer,
            theme.onPrimaryContainer,
            () -> BottomSheetDialogHelper.showSingleChoice(
                host,
                theme,
                "方向盘语音键唤醒目标",
                "选择按方向盘语音键后的默认响应应用",
                VOICE_ENGINES,
                AppPreferences.loadVoiceAssistEngine(host),
                which -> {
                    AppPreferences.saveVoiceAssistEngine(host, which);
                    refresh();
                }));

        videoKnobControlRow = theme.createSwitchRow(
            host,
            "视频播放旋钮快进/暂停",
            "看 B 站等视频播放时，旋钮旋转快进/快退 15 秒、短按播放/暂停；未播放时保持正常滚动",
            AppPreferences.loadVideoKnobControl(host));
        videoKnobControlRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.saveVideoKnobControl(host, checked));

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
            boolean voipOsSupported = VoipCallAudioPolicy.supportsVoipDuplexRedirect(Build.VERSION.SDK_INT);
            voipCallBridgeRow = theme.createSwitchRow(
                host,
                "车机音响接听微信语音",
                voipOsSupported
                    ? "Android 17+ 微信语音通话自动双向走车机扬声器与车顶麦"
                    : "需 Android 17 及以上生效；当前系统微信通话时已自动停用混音防回声（优先走原车蓝牙免提或手机本机）",
                voipOsSupported && AppPreferences.loadVoipCallBridge(host),
                true);
            voipCallBridgeRow.toggle.setOnCheckedChangeListener((b, checked) -> {
                if (!VoipCallAudioPolicy.supportsVoipDuplexRedirect(Build.VERSION.SDK_INT)) {
                    return;
                }
                AppPreferences.saveVoipCallBridge(host, checked);
                dev.carbridge.probe.data.CarPlayTelephonyBridge.refreshVoipConfig(host);
                refresh();
            });
            if (!voipOsSupported) {
                voipCallBridgeRow.toggle.setEnabled(false);
            }
            voipAppsDivider = theme.divider(host);
            voipAppsRow = theme.createNavRow(
                host,
                "支持车机通话的语音应用",
                "可按需勾选需要双向走车机扬声器与车顶麦的 VoIP 应用",
                formatVoipAppsBadge(AppPreferences.loadEnabledVoipPackages(host)),
                theme.primaryContainer,
                theme.onPrimaryContainer,
                this::showVoipAppsPicker);
        } else {
            voipCallBridgeRow = null;
            voipAppsDivider = null;
            voipAppsRow = null;
        }

        btHfpRow = theme.createSwitchRow(
            host,
            "保留原车蓝牙免提电话",
            "普通手机来电依然走原车自带的蓝牙电话通道",
            AppPreferences.loadPreserveBtAudio(host));
        btHfpRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.savePreserveBtAudio(host, checked));

        playbackRow = theme.createNavRow(host, "音频播放模式",
            "听歌/导航用高音质立体声，看视频自动切低延迟防音画不同步",
            AUDIO_MODES[AppPreferences.playbackMode(host)], theme.primaryContainer, theme.onPrimaryContainer,
            () -> BottomSheetDialogHelper.showSingleChoice(host, theme, "音频播放模式",
                "高音质立体声看视频易出现约 200~350ms 音画不同步，需配合下方画面补偿；仅听歌/导航可选高音质立体声，常看视频推荐视频低延迟",
                AUDIO_MODE_PICKER_LABELS, AppPreferences.playbackMode(host), which -> {
                    AppPreferences.savePlaybackMode(host, which);
                    refresh();
                }));

        audioCard.addView(wifiAudioRow.root);
        audioCard.addView(theme.divider(host));
        audioCard.addView(playbackRow.root);
        audioCard.addView(theme.divider(host));
        audioCard.addView(independentNavAudioRow.root);
        audioCard.addView(theme.divider(host));
        audioCard.addView(voiceAssistEngineRow.root);
        audioCard.addView(theme.divider(host));
        audioCard.addView(telephonyCallBridgeRow.root);
        if (voipCallBridgeRow != null) {
            audioCard.addView(theme.divider(host));
            audioCard.addView(voipCallBridgeRow.root);
            if (voipAppsRow != null && voipAppsDivider != null) {
                audioCard.addView(voipAppsDivider);
                audioCard.addView(voipAppsRow.root);
            }
        }
        pageAudioView.addView(audioCard);

        pageAudioView.addView(theme.sectionTitle(host, "高级选项"));
        LinearLayout audioAdvancedCard = theme.m3ListCard(host);
        LinearLayout audioAdvHeader = new LinearLayout(host);
        audioAdvHeader.setOrientation(LinearLayout.HORIZONTAL);
        audioAdvHeader.setGravity(Gravity.CENTER_VERTICAL);
        audioAdvHeader.setMinimumHeight(UiTheme.dp(host, 50));
        audioAdvHeader.setPadding(UiTheme.dp(host, 8), UiTheme.dp(host, 8), UiTheme.dp(host, 8), UiTheme.dp(host, 8));
        audioAdvHeader.setBackground(theme.rippleBg(host, Color.TRANSPARENT, Color.TRANSPARENT, 0, 14));

        LinearLayout aaTexts = new LinearLayout(host);
        aaTexts.setOrientation(LinearLayout.VERTICAL);
        aaTexts.addView(theme.label(host, "高级音频与音画同步", 15, theme.textPrimary, 600));
        audioAdvSub = theme.label(host, "音画补偿、旋钮快进、方向盘麦与蓝牙免提（一般保持默认）", 12, theme.textSecondary, 400);
        audioAdvSub.setPadding(0, UiTheme.dp(host, 2), 0, 0);
        aaTexts.addView(audioAdvSub);
        audioAdvHeader.addView(aaTexts, new LinearLayout.LayoutParams(0, -2, 1f));

        audioAdvancedChevron = new ImageView(host);
        audioAdvancedChevron.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        audioAdvHeader.addView(audioAdvancedChevron, new LinearLayout.LayoutParams(
            UiTheme.dp(host, 20), UiTheme.dp(host, 20)));
        audioAdvHeader.setOnClickListener(v -> {
            audioAdvancedExpanded = !audioAdvancedExpanded;
            updateAdvancedVisibility();
        });
        audioAdvancedCard.addView(audioAdvHeader);

        audioAdvancedBody = new LinearLayout(host);
        audioAdvancedBody.setOrientation(LinearLayout.VERTICAL);
        avSyncModeDivider = theme.divider(host);
        avSyncModeRow = theme.createNavRow(
            host,
            "视频音画同步模式（兜底补偿）",
            "仅在车机不支持低延迟热切换或关闭自动切换时启用固定画面延迟，避免视频变速与丢帧",
            formatAvSyncModeBadge(AppPreferences.loadAvSyncMode(host)),
            theme.primaryContainer, theme.onPrimaryContainer,
            this::showAvSyncModePicker);
        avSyncDelayDivider = theme.divider(host);
        avSyncDelayRow = theme.createNavRow(
            host,
            "音画同步补偿（毫秒）",
            "声音比画面慢时调大，声音比画面快时调小（播放视频时可实时调节，无需重连）",
            AppPreferences.loadAvSyncVideoDelayMs(host) + " ms",
            theme.primaryContainer, theme.onPrimaryContainer,
            this::showAvSyncDelayPicker);
        audioAdvancedBody.addView(avSyncModeDivider);
        audioAdvancedBody.addView(avSyncModeRow.root);
        audioAdvancedBody.addView(avSyncDelayDivider);
        audioAdvancedBody.addView(avSyncDelayRow.root);
        audioAdvancedBody.addView(theme.divider(host));
        audioAdvancedBody.addView(videoKnobControlRow.root);
        audioAdvancedBody.addView(theme.divider(host));
        audioAdvancedBody.addView(carMicUplinkRow.root);
        audioAdvancedBody.addView(theme.divider(host));
        audioAdvancedBody.addView(btHfpRow.root);
        audioAdvancedCard.addView(audioAdvancedBody);
        pageAudioView.addView(audioAdvancedCard);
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

        UiTheme.M3ListRow selfCheckRow = theme.createM3ListRow(
            host,
            CarBridgeIcons.Kind.CHECK_CIRCLE,
            theme.primaryContainer,
            theme.onPrimaryContainer,
            "连接体检与自助排障",
            "一键检测权限、服务与最近驾驶异常",
            "体检",
            true,
            () -> { if (hostActions != null) hostActions.onOpenSelfCheck(); });

        helpCard.addView(selfCheckRow.root);
        helpCard.addView(theme.divider(host));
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

    public void openAudioSubPage() {
        openPage(PAGE_AUDIO);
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

    private void updateAdvancedVisibility() {
        displayAdvancedBody.setVisibility(displayAdvancedExpanded ? VISIBLE : GONE);
        displayAdvancedChevron.setImageDrawable(CarBridgeIcons.create(
            host,
            displayAdvancedExpanded ? CarBridgeIcons.Kind.CHEVRON_UP : CarBridgeIcons.Kind.CHEVRON_DOWN,
            18, theme.textSecondary));
        audioAdvancedBody.setVisibility(audioAdvancedExpanded ? VISIBLE : GONE);
        audioAdvancedChevron.setImageDrawable(CarBridgeIcons.create(
            host,
            audioAdvancedExpanded ? CarBridgeIcons.Kind.CHEVRON_UP : CarBridgeIcons.Kind.CHEVRON_DOWN,
            18, theme.textSecondary));
    }

    private void updateMirrorCompatVisibility() {
        boolean vdOn = CarDisplayController.isVirtualDisplayModeEnabled();
        boolean devUnlocked = AppPreferences.isDeveloperModeEnabled(host);
        boolean showMirrorSection = !vdOn || devUnlocked;
        mirrorSectionTitle.setVisibility(showMirrorSection ? VISIBLE : GONE);
        mirrorCard.setVisibility(showMirrorSection ? VISIBLE : GONE);
        if (!showMirrorSection) {
            return;
        }
        mirrorCompatBody.setVisibility(mirrorCompatExpanded ? VISIBLE : GONE);
        mirrorCompatChevron.setImageDrawable(CarBridgeIcons.create(
            host,
            mirrorCompatExpanded ? CarBridgeIcons.Kind.CHEVRON_UP : CarBridgeIcons.Kind.CHEVRON_DOWN,
            18, theme.textSecondary));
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
        externalAutomationRow.toggle.setEnabled(true);
        autoResumeMusicRow.toggle.setEnabled(true);
        autoJumpCarPlayRow.toggle.setEnabled(true);
        fakeScreenOffModeRow.toggle.setEnabled(!HeadlessScreenState.requiresTouchBlanking(Build.MANUFACTURER));
        preferHevcRow.toggle.setEnabled(idle);
        preserveHostDensityRow.toggle.setEnabled(idle);
        boolean hostDpiOn = AppPreferences.loadPreserveHostDensity(host);
        mapDisplayScaleRow.valueBadge.setText(MAP_DISPLAY_SCALES[AppPreferences.loadMapDisplayScale(host)]);
        mapDisplayScaleRow.root.setEnabled(idle && hostDpiOn);
        mapDisplayScaleRow.root.setAlpha(hostDpiOn ? 1.0f : 0.45f);
        amapUcarModeRow.toggle.setEnabled(idle);
        landscapeRow.valueBadge.setText(LANDSCAPE_MODES[AppPreferences.landscapeMode(host)]);
        clusterMapAltScreenRow.toggle.setEnabled(idle);
        clusterNavCardOnlyRow.toggle.setEnabled(idle);
        vehicleGnssInjectRow.toggle.setEnabled(idle);
        forceLandscapeRow.toggle.setEnabled(idle);
        mirrorPhoneRow.toggle.setEnabled(idle);
        wifiAudioRow.toggle.setEnabled(idle);
        independentNavAudioRow.toggle.setEnabled(idle);
        carMicUplinkRow.toggle.setEnabled(idle);
        voiceAssistEngineRow.valueBadge.setText(VOICE_ENGINES[AppPreferences.loadVoiceAssistEngine(host)]);
        videoKnobControlRow.toggle.setEnabled(true);
        telephonyCallBridgeRow.toggle.setEnabled(idle);
        boolean voipOsSupported = VoipCallAudioPolicy.supportsVoipDuplexRedirect(Build.VERSION.SDK_INT);
        if (voipCallBridgeRow != null) {
            voipCallBridgeRow.toggle.setEnabled(idle && voipOsSupported);
        }
        if (voipAppsRow != null) {
            voipAppsRow.root.setEnabled(idle && voipOsSupported);
            voipAppsRow.valueBadge.setText(formatVoipAppsBadge(AppPreferences.loadEnabledVoipPackages(host)));
        }
        btHfpRow.toggle.setEnabled(idle);
        int pbMode = AppPreferences.playbackMode(host);
        int syncMode = AppPreferences.loadAvSyncMode(host);
        int syncMs = AppPreferences.loadAvSyncVideoDelayMs(host);
        playbackRow.root.setEnabled(idle);
        playbackRow.valueBadge.setText(AUDIO_MODES[pbMode]);
        if (pbMode == 2) {
            playbackRow.subtitleView.setText("全程单声道低延迟（会降低音乐音质）；画面零延迟直出，下方音画同步补偿已自动停用");
            avSyncModeDivider.setVisibility(View.GONE);
            avSyncModeRow.root.setVisibility(View.GONE);
            avSyncDelayDivider.setVisibility(View.GONE);
            avSyncDelayRow.root.setVisibility(View.GONE);
            audioAdvSub.setText("全程低延迟无需音画补偿；内含旋钮快进、方向盘麦与蓝牙免提");
        } else if (pbMode == 0) {
            playbackRow.subtitleView.setText(syncMode == VideoSyncDelayBuffer.MODE_OFF || syncMs <= 0
                ? "全程立体声，看视频存在约 200~350ms 音画延迟风险（当前未开启下方画面补偿）"
                : ("全程立体声；看视频有约 200~350ms 音频缓冲，已联动下方画面补偿（"
                    + formatAvSyncModeBadge(syncMode) + " · " + syncMs + " ms）"));
            avSyncModeDivider.setVisibility(View.VISIBLE);
            avSyncModeRow.root.setVisibility(View.VISIBLE);
            avSyncModeRow.subtitleView.setText("已联动高音质立体声：看视频时通过延迟画面对齐声音（导航保持零延迟）");
            boolean showDelay = syncMode != VideoSyncDelayBuffer.MODE_OFF;
            avSyncDelayDivider.setVisibility(showDelay ? View.VISIBLE : View.GONE);
            avSyncDelayRow.root.setVisibility(showDelay ? View.VISIBLE : View.GONE);
            audioAdvSub.setText("已联动立体声音画补偿（"
                + (showDelay ? (syncMs + " ms") : "未开启") + "），及旋钮快进、方向盘麦与蓝牙免提");
        } else {
            playbackRow.subtitleView.setText("听歌/导航用高音质立体声，看视频自动切低延迟防音画不同步（车机不支持低延迟时才启用下方兜底补偿）");
            avSyncModeDivider.setVisibility(View.VISIBLE);
            avSyncModeRow.root.setVisibility(View.VISIBLE);
            avSyncModeRow.subtitleView.setText("当前已选视频低延迟：仅车机不支持低延迟通道时才自动启用此兜底画面补偿");
            boolean showDelay = syncMode != VideoSyncDelayBuffer.MODE_OFF;
            avSyncDelayDivider.setVisibility(showDelay ? View.VISIBLE : View.GONE);
            avSyncDelayRow.root.setVisibility(showDelay ? View.VISIBLE : View.GONE);
            audioAdvSub.setText("视频低延迟兜底补偿、旋钮快进、方向盘麦与蓝牙免提（一般保持默认）");
        }

        updateAdvancedVisibility();
        updateMirrorCompatVisibility();

        boolean devUnlocked = AppPreferences.isDeveloperModeEnabled(host);
        boolean clusterMapOn = AppPreferences.loadClusterMapAltScreen(host);
        boolean clusterCardOnly = AppPreferences.loadClusterNavCardOnly(host);
        clusterNavCardOnlyDivider.setVisibility(clusterMapOn ? View.VISIBLE : View.GONE);
        clusterNavCardOnlyRow.root.setVisibility(clusterMapOn ? View.VISIBLE : View.GONE);
        boolean showCropOffset = clusterMapOn && !clusterCardOnly;
        clusterCropOffsetDivider.setVisibility(showCropOffset ? View.VISIBLE : View.GONE);
        clusterCropOffsetRow.root.setVisibility(showCropOffset ? View.VISIBLE : View.GONE);
        clusterCropOffsetRow.root.setEnabled(idle);
        clusterCropOffsetRow.valueBadge.setText(
            formatClusterCropOffsetBadge(AppPreferences.loadClusterCropOffsetSteps(host)));
        clusterZoomTierDivider.setVisibility(showCropOffset ? View.VISIBLE : View.GONE);
        clusterZoomTierRow.root.setVisibility(showCropOffset ? View.VISIBLE : View.GONE);
        clusterZoomTierRow.root.setEnabled(true);
        clusterZoomTierRow.valueBadge.setText(
            CLUSTER_ZOOM_TIER_BADGES[AppPreferences.loadClusterZoomTier(host)]);
        if (voipAppsRow != null && voipAppsDivider != null) {
            boolean showVoipApps = voipOsSupported && AppPreferences.loadVoipCallBridge(host);
            voipAppsDivider.setVisibility(showVoipApps ? View.VISIBLE : View.GONE);
            voipAppsRow.root.setVisibility(showVoipApps ? View.VISIBLE : View.GONE);
        }

        displayScaleRow.valueBadge.setText(formatDisplayScaleBadge(AppPreferences.loadDisplayScaleMode(host)));
        primaryZoomRow.valueBadge.setText(formatPrimaryZoomBadge(AppPreferences.loadPrimaryCardZoom(host)));
        scaleModeRow.valueBadge.setText(SCALE_LABELS[AppPreferences.loadMirrorScaleIndex(host)]);
        avSyncModeRow.valueBadge.setText(formatAvSyncModeBadge(AppPreferences.loadAvSyncMode(host)));
        avSyncDelayRow.valueBadge.setText(AppPreferences.loadAvSyncVideoDelayMs(host) + " ms");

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

    private static String formatAvSyncModeBadge(int mode) {
        if (mode == VideoSyncDelayBuffer.MODE_OFF) return "已关闭";
        if (mode == VideoSyncDelayBuffer.MODE_ALWAYS) return "始终开启";
        return "视频自动";
    }

    private static String formatVoipAppsBadge(java.util.Set<String> pkgs) {
        if (pkgs == null || pkgs.isEmpty()) return "仅微信";
        String[] known = dev.carbridge.probe.domain.AppCatalog.KNOWN_VOIP_PACKAGES;
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (int i = 0; i < known.length && i < VOIP_APP_LABELS.length; i++) {
            if (pkgs.contains(known[i])) {
                if (count > 0) sb.append('、');
                sb.append(VOIP_APP_LABELS[i]);
                count++;
            }
        }
        return count == 0 ? "仅微信" : (count <= 2 ? sb.toString() : (count + " 款应用"));
    }

    private void showVoipAppsPicker() {
        String[] known = dev.carbridge.probe.domain.AppCatalog.KNOWN_VOIP_PACKAGES;
        java.util.Set<String> current = AppPreferences.loadEnabledVoipPackages(host);
        boolean[] checked = new boolean[known.length];
        for (int i = 0; i < known.length; i++) {
            checked[i] = current.contains(known[i]);
        }
        BottomSheetDialogHelper.showMultiChoice(
            host, theme,
            "支持车机通话的语音应用",
            "开启后，这些应用的语音来电可走车机扬声器与麦克风",
            VOIP_APP_LABELS, checked, "保存", nextChecked -> {
                java.util.LinkedHashSet<String> next = new java.util.LinkedHashSet<>();
                for (int i = 0; i < known.length; i++) {
                    if (nextChecked[i]) next.add(known[i]);
                }
                if (next.isEmpty()) {
                    next.add(dev.carbridge.probe.domain.AppCatalog.PKG_WECHAT);
                }
                AppPreferences.saveEnabledVoipPackages(host, next);
                dev.carbridge.probe.data.CarPlayTelephonyBridge.refreshVoipConfig(host);
                refresh();
            });
    }

    private void showAvSyncModePicker() {
        int cur = AppPreferences.loadAvSyncMode(host);
        int selected = 0;
        for (int i = 0; i < AV_SYNC_MODE_VALUES.length; i++) {
            if (AV_SYNC_MODE_VALUES[i] == cur) {
                selected = i;
                break;
            }
        }
        BottomSheetDialogHelper.showSingleChoice(
            host, theme, "视频音画同步模式",
            "观看 B 站/抖音等视频时延时画面以对齐车机音响，导航与桌面保持零延迟",
            AV_SYNC_MODE_LABELS, selected, which -> {
                AppPreferences.saveAvSyncMode(host, AV_SYNC_MODE_VALUES[which]);
                refresh();
            });
    }

    private void showAvSyncDelayPicker() {
        int cur = AppPreferences.loadAvSyncVideoDelayMs(host);
        int selected = 3;
        int bestDiff = Integer.MAX_VALUE;
        for (int i = 0; i < AV_SYNC_DELAY_VALUES.length; i++) {
            int diff = Math.abs(AV_SYNC_DELAY_VALUES[i] - cur);
            if (diff < bestDiff) {
                bestDiff = diff;
                selected = i;
            }
        }
        BottomSheetDialogHelper.showSingleChoice(
            host, theme, "音画同步补偿（毫秒）",
            "声音比画面慢时调大，声音比画面快时调小（支持播放时实时调节）",
            AV_SYNC_DELAY_LABELS, selected, which -> {
                AppPreferences.saveAvSyncVideoDelayMs(host, AV_SYNC_DELAY_VALUES[which]);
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

    private static String formatClusterCropOffsetBadge(int steps) {
        if (steps == 0) return "0%";
        float pct = steps * 0.5f;
        return (pct > 0f ? "+" : "") + (pct == Math.rint(pct) ? String.valueOf((int) pct) : String.valueOf(pct)) + "%";
    }

    private static int findClusterCropOffsetIndex(int steps) {
        int bestIdx = 3;
        int bestDist = Integer.MAX_VALUE;
        for (int i = 0; i < CLUSTER_CROP_OFFSET_STEPS.length; i++) {
            int d = Math.abs(CLUSTER_CROP_OFFSET_STEPS[i] - steps);
            if (d < bestDist) {
                bestDist = d;
                bestIdx = i;
            }
        }
        return bestIdx;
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
