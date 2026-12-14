// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import dev.carbridge.probe.Version;
import dev.carbridge.probe.data.AppPreferences;
import dev.carbridge.probe.data.BuiltinAdbEngine;
import dev.carbridge.probe.data.CarBridgeEngine;
import dev.carbridge.probe.data.CarDisplayController;
import dev.carbridge.probe.data.CarMediaSessionTracker;
import dev.carbridge.probe.data.CarPlayAccessibilityService;
import dev.carbridge.probe.data.ShizukuClient;
import dev.carbridge.probe.domain.CarDisplayLayout;
import dev.carbridge.probe.domain.RtspRunState;

/**
 * Tab 3 (设置): hypercar-inspired 2-level grouped settings preserving every display, audio/mic,
 * permission, theme, and developer/diagnostics control.
 */
public final class SettingsTabView extends ScrollView {

    public interface HostActions {
        void onThemeChanged();
        void onRequestNotificationPermission();
        void onOpenDeveloperLab();
        void onExportDiagnosticLog();
    }

    private static final int PAGE_MAIN = 0;
    private static final int PAGE_DISPLAY = 1;
    private static final int PAGE_AUDIO = 2;
    private static final int PAGE_PERMISSIONS = 3;
    private static final int PAGE_APPEARANCE = 4;

    private static final String[] SCALE_LABELS = new String[]{
        "CarPlay 侧栏智能适配（推荐）",
        "等比居中无侧栏",
        "全屏居中裁剪",
        "全屏强制拉满"
    };

    private static final float[] PRIMARY_ZOOM_VALUES = new float[]{ 1.00f, 1.12f, 1.20f };
    private static final String[] PRIMARY_ZOOM_LABELS = new String[]{
        "原画无裁切 1.0×（推荐，完全显示）",
        "轻度放大 1.12×（文字更清晰，微裁边缘）",
        "明显放大 1.20×（适合视距较远）"
    };
    private static final String[] DISPLAY_SCALE_MODE_LABELS = new String[]{
        "车载大字（推荐，1:1 原生像素+大图标字体）",
        "平板宽视野（legacy sw608dp）"
    };

    private final Activity host;
    private final CarBridgeEngine engine;
    private final UiTheme theme;
    private final HostActions hostActions;

    private int currentPage = PAGE_MAIN;

    private final LinearLayout mainMenuView;
    private final LinearLayout subpageHeader;
    private final TextView subpageTitle;
    private final LinearLayout pageDisplayView;
    private final LinearLayout pageAudioView;
    private final LinearLayout pagePermissionsView;
    private final LinearLayout pageAppearanceView;

    private final UiTheme.NavRow menuDisplayRow;
    private final UiTheme.NavRow menuAudioRow;
    private final UiTheme.NavRow menuPermRow;
    private final UiTheme.NavRow menuThemeRow;
    private final UiTheme.NavRow menuExportLogRow;
    private final UiTheme.NavRow menuDevLabRow;

    private final UiTheme.SwitchRow vdModeRow;
    private final UiTheme.SwitchRow splitModeRow;
    private final UiTheme.SwitchRow autoSplitLaunchRow;
    private final UiTheme.NavRow displayScaleRow;
    private final UiTheme.NavRow primaryZoomRow;
    private final UiTheme.NavRow mediaAccessRow;
    private final UiTheme.SwitchRow highFpsRow;
    private final UiTheme.SwitchRow adaptiveFpsRow;
    private final UiTheme.SwitchRow preferHevcRow;
    private final UiTheme.SwitchRow clusterMapAltScreenRow;
    private final UiTheme.SwitchRow vehicleGnssInjectRow;
    private final UiTheme.NavRow shizukuRow;

    private boolean mirrorCompatExpanded;
    private final TextView mirrorCompatSubtitle;
    private final ImageView mirrorCompatChevron;
    private final LinearLayout mirrorCompatBody;
    private final UiTheme.NavRow scaleModeRow;
    private final UiTheme.SwitchRow forceLandscapeRow;
    private final UiTheme.SwitchRow mirrorPhoneRow;

    private final UiTheme.SwitchRow wifiAudioRow;
    private final UiTheme.SwitchRow independentNavAudioRow;
    private final UiTheme.SwitchRow carMicUplinkRow;
    private final UiTheme.SwitchRow btHfpRow;

    private final UiTheme.NavRow notifRow;
    private final UiTheme.NavRow batteryRow;
    private final UiTheme.NavRow accessRow;
    private final UiTheme.NavRow wlanRow;
    private final UiTheme.NavRow btMacRow;

    private final Button themeDarkBtn;
    private final Button themeSystemBtn;
    private final Button themeLightBtn;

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
        root.setPadding(pad, UiTheme.dp(host, 12), pad, UiTheme.dp(host, 28));

        // Main menu view (2-level root)
        mainMenuView = new LinearLayout(host);
        mainMenuView.setOrientation(LinearLayout.VERTICAL);
        mainMenuView.addView(theme.label(host, "设置", 24, theme.textPrimary, true));
        TextView pageSub = theme.label(host, "按分类快速管理显示、音频语音、权限引擎与高级诊断", 12, theme.textSecondary, false);
        pageSub.setPadding(0, UiTheme.dp(host, 2), 0, UiTheme.dp(host, 14));
        mainMenuView.addView(pageSub);

        LinearLayout menuCard = theme.card(host, 10);
        menuDisplayRow = theme.createNavRow(
            host, "显示与车机桌面", "虚拟屏分栏、帧率、HEVC 与副屏仪表盘",
            "检查中", theme.elevated, theme.primary, () -> openPage(PAGE_DISPLAY));
        menuAudioRow = theme.createNavRow(
            host, "音频与语音交互", "Wi-Fi 音轨、方向盘语音键上行与蓝牙电话",
            "检查中", theme.elevated, theme.primary, () -> openPage(PAGE_AUDIO));
        menuPermRow = theme.createNavRow(
            host, "权限与后台引擎", "虚拟屏引擎配对、通知/电池/无障碍及宝马 MAC",
            "检查中", theme.elevated, theme.textPrimary, () -> openPage(PAGE_PERMISSIONS));
        menuThemeRow = theme.createNavRow(
            host, "外观与主题", "白天 / 车机深色 / 跟随系统",
            "车机深色", theme.elevated, theme.textPrimary, () -> openPage(PAGE_APPEARANCE));
        menuExportLogRow = theme.createNavRow(
            host, "导出诊断日志", "保存最近会话 JSON（自动镜像目录：Download/carbridge）",
            "导出", theme.heroBg, theme.primary,
            () -> { if (hostActions != null) hostActions.onExportDiagnosticLog(); });
        menuDevLabRow = theme.createNavRow(
            host, "开发者实验室", "调试主机覆写、一键/Phase 2 探测与实时日志",
            "进入", theme.elevated, theme.textPrimary,
            () -> { if (hostActions != null) hostActions.onOpenDeveloperLab(); });

        menuCard.addView(menuDisplayRow.root);
        menuCard.addView(theme.divider(host));
        menuCard.addView(menuAudioRow.root);
        menuCard.addView(theme.divider(host));
        menuCard.addView(menuPermRow.root);
        menuCard.addView(theme.divider(host));
        menuCard.addView(menuThemeRow.root);
        menuCard.addView(theme.divider(host));
        menuCard.addView(menuExportLogRow.root);
        menuCard.addView(theme.divider(host));
        menuCard.addView(menuDevLabRow.root);
        mainMenuView.addView(menuCard);

        LinearLayout footer = new LinearLayout(host);
        footer.setPadding(UiTheme.dp(host, 6), UiTheme.dp(host, 14), 0, 0);
        footer.addView(theme.label(host, "CarBridge v" + Version.NAME + " · 保留既有一切调试能力与配对凭据",
            11, theme.textSecondary, false));
        mainMenuView.addView(footer);
        root.addView(mainMenuView);

        // Subpage Top Back Bar
        subpageHeader = new LinearLayout(host);
        subpageHeader.setOrientation(LinearLayout.HORIZONTAL);
        subpageHeader.setGravity(Gravity.CENTER_VERTICAL);
        subpageHeader.setPadding(0, 0, 0, UiTheme.dp(host, 12));
        TextView backBtn = theme.badge(host, "‹ 返回设置", theme.elevated, theme.primary);
        backBtn.setPadding(UiTheme.dp(host, 12), UiTheme.dp(host, 6), UiTheme.dp(host, 12), UiTheme.dp(host, 6));
        backBtn.setOnClickListener(v -> openPage(PAGE_MAIN));
        LinearLayout.LayoutParams bkLp = new LinearLayout.LayoutParams(-2, -2);
        bkLp.rightMargin = UiTheme.dp(host, 10);
        subpageHeader.addView(backBtn, bkLp);
        subpageTitle = theme.label(host, "", 20, theme.textPrimary, true);
        subpageHeader.addView(subpageTitle, new LinearLayout.LayoutParams(0, -2, 1f));
        root.addView(subpageHeader);

        // Page 1: Display & Performance
        pageDisplayView = new LinearLayout(host);
        pageDisplayView.setOrientation(LinearLayout.VERTICAL);
        pageDisplayView.addView(theme.sectionTitle(host, "虚拟屏与车机桌面"));
        LinearLayout dispCard = theme.card(host, 14);
        vdModeRow = theme.createSwitchRow(
            host,
            "独立车机虚拟屏模式",
            "内置引擎独立渲染白名单应用，手机可自由使用或息屏",
            CarDisplayController.isVirtualDisplayModeEnabled());
        vdModeRow.toggle.setOnCheckedChangeListener((b, checked) -> {
            CarDisplayController.setVirtualDisplayModeEnabled(checked);
            mirrorCompatExpanded = !checked;
            refresh();
        });

        splitModeRow = theme.createSwitchRow(
            host,
            "CarPlay 双区布局（左导航 + 右媒体卡）",
            "左屏主区约 70%（大字模式）+ 右侧媒体卡约 30%，侧栏可一键切全屏",
            AppPreferences.loadSplitScreenEnabled(host));
        splitModeRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.saveSplitScreenEnabled(host, checked));

        autoSplitLaunchRow = theme.createSwitchRow(
            host,
            "连接后自动打开导航与媒体卡",
            "投屏建立时自动启动槽位 1 导航并激活右侧媒体卡片",
            AppPreferences.loadAutoLaunchSplitApps(host));
        autoSplitLaunchRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.saveAutoLaunchSplitApps(host, checked));

        displayScaleRow = theme.createNavRow(
            host,
            "车机显示比例与大字模式",
            "车载大字关闭 4K 超采样并放大字体触控区，平板模式保留窄栏高密度",
            formatDisplayScaleBadge(AppPreferences.loadDisplayScaleMode(host)),
            theme.heroBg, theme.primary,
            this::showDisplayScalePicker);

        primaryZoomRow = theme.createNavRow(
            host,
            "左屏导航画面放大",
            "不改手机字体，适度放大车机左屏让路名更清晰",
            formatPrimaryZoomBadge(AppPreferences.loadPrimaryCardZoom(host)),
            theme.heroBg, theme.primary,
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

        pageDisplayView.addView(theme.sectionTitle(host, "流畅度与仪表盘副屏"));
        LinearLayout perfCard = theme.card(host, 14);
        highFpsRow = theme.createSwitchRow(
            host,
            "60fps 按需丝滑模式",
            "操作 60fps 丝滑同步，画面静止自动降至 0.5fps 省电",
            AppPreferences.loadHighFpsMode(host));
        highFpsRow.toggle.setOnCheckedChangeListener((b, checked) -> {
            AppPreferences.saveHighFpsMode(host, checked);
            refresh();
        });

        adaptiveFpsRow = theme.createSwitchRow(
            host,
            "智能巡航降频 (60↔30fps)",
            "触控/旋钮 60fps 跟手，无操作 6 秒后平滑降为 30fps 控温",
            AppPreferences.loadAdaptiveCruiseFps(host));
        adaptiveFpsRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.saveAdaptiveCruiseFps(host, checked));

        preferHevcRow = theme.createSwitchRow(
            host,
            "HEVC (H.265) 优先编码",
            "车机支持时自动启用 H.265 降码率防卡顿，不支持自动回退 H.264",
            AppPreferences.loadPreferHevc(host));
        preferHevcRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.savePreferHevc(host, checked));

        clusterMapAltScreenRow = theme.createSwitchRow(
            host,
            "实验性仪表盘地图投屏 (altScreen)",
            "开启后仅主屏运行地图时协商宝马仪表盘 (type=111) 实时地图流；默认关闭保基线稳定",
            AppPreferences.loadClusterMapAltScreen(host));
        clusterMapAltScreenRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.saveClusterMapAltScreen(host, checked));

        vehicleGnssInjectRow = theme.createSwitchRow(
            host,
            "融合车机 GNSS 与轮速到导航（实验）",
            "开启后通过守护进程授权将宝马 GNSS/轮速注入系统定位；断连自动恢复手机原定位",
            AppPreferences.loadVehicleGnssInjection(host));
        vehicleGnssInjectRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.saveVehicleGnssInjection(host, checked));

        perfCard.addView(highFpsRow.root);
        perfCard.addView(theme.divider(host));
        perfCard.addView(adaptiveFpsRow.root);
        perfCard.addView(theme.divider(host));
        perfCard.addView(preferHevcRow.root);
        perfCard.addView(theme.divider(host));
        perfCard.addView(clusterMapAltScreenRow.root);
        perfCard.addView(theme.divider(host));
        perfCard.addView(vehicleGnssInjectRow.root);
        pageDisplayView.addView(perfCard);

        pageDisplayView.addView(theme.sectionTitle(host, "整机镜像兼容选项"));
        LinearLayout mirrorCard = theme.card(host, 14);
        LinearLayout mirrorHeader = new LinearLayout(host);
        mirrorHeader.setOrientation(LinearLayout.HORIZONTAL);
        mirrorHeader.setGravity(Gravity.CENTER_VERTICAL);
        mirrorHeader.setMinimumHeight(UiTheme.dp(host, 48));
        mirrorHeader.setPadding(UiTheme.dp(host, 4), UiTheme.dp(host, 6), UiTheme.dp(host, 4), UiTheme.dp(host, 6));
        mirrorHeader.setBackground(theme.rippleBg(host, Color.TRANSPARENT, Color.TRANSPARENT, 0, 12));

        LinearLayout mhTexts = new LinearLayout(host);
        mhTexts.setOrientation(LinearLayout.VERTICAL);
        mhTexts.addView(theme.label(host, "整机镜像回退参数", 15, theme.textPrimary, true));
        mirrorCompatSubtitle = theme.label(host, "独立虚拟屏已开启，通常无需调整", 12, theme.textSecondary, false);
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
            "整机镜像画面比例",
            "未启用独立虚拟屏时的缩放与侧栏策略",
            SCALE_LABELS[AppPreferences.loadMirrorScaleIndex(host)],
            theme.elevated, theme.textPrimary,
            this::showScaleModePicker);

        forceLandscapeRow = theme.createSwitchRow(
            host,
            "整机镜像时自动强制横屏",
            "需已开启无障碍服务",
            AppPreferences.loadForceLandscape(host));
        forceLandscapeRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.saveForceLandscape(host, checked));

        mirrorPhoneRow = theme.createSwitchRow(
            host,
            "启用实时画面采集",
            "整机镜像模式下采集屏幕，关闭则发静态测试画面",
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

        // Page 2: Audio & Voice
        pageAudioView = new LinearLayout(host);
        pageAudioView.setOrientation(LinearLayout.VERTICAL);
        pageAudioView.addView(theme.sectionTitle(host, "音频与语音交互"));
        LinearLayout audioCard = theme.card(host, 14);
        wifiAudioRow = theme.createSwitchRow(
            host,
            "CarPlay Wi-Fi 媒体音频",
            "独立虚拟屏下手机静音并锁定满幅数字输出，音量统一由车机旋钮控制",
            AppPreferences.loadCarPlayWifiAudio(host));
        wifiAudioRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.saveCarPlayWifiAudio(host, checked));

        independentNavAudioRow = theme.createSwitchRow(
            host,
            "独立导航播报通道 (type=101 实验性)",
            "高德导航语音经独立通道播报并在静音 2 秒后自动释放压低效果",
            AppPreferences.loadIndependentNavAudio(host));
        independentNavAudioRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.saveIndependentNavAudio(host, checked));

        carMicUplinkRow = theme.createSwitchRow(
            host,
            "车机麦克风上行收音 (语音键)",
            "方向盘语音键优先接入车机麦克风并语音控制高德导航/切歌，不支持时自动回退手机语音",
            AppPreferences.loadCarMicUplink(host));
        carMicUplinkRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.saveCarMicUplink(host, checked));

        btHfpRow = theme.createSwitchRow(
            host,
            "保留车机蓝牙电话 (HFP)",
            "不禁用蓝牙音频，普通运营商来电仍走宝马免提",
            AppPreferences.loadPreserveBtAudio(host));
        btHfpRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.savePreserveBtAudio(host, checked));

        audioCard.addView(wifiAudioRow.root);
        audioCard.addView(theme.divider(host));
        audioCard.addView(independentNavAudioRow.root);
        audioCard.addView(theme.divider(host));
        audioCard.addView(carMicUplinkRow.root);
        audioCard.addView(theme.divider(host));
        audioCard.addView(btHfpRow.root);
        pageAudioView.addView(audioCard);
        root.addView(pageAudioView);

        // Page 3: Permissions & Engine
        pagePermissionsView = new LinearLayout(host);
        pagePermissionsView.setOrientation(LinearLayout.VERTICAL);
        pagePermissionsView.addView(theme.sectionTitle(host, "虚拟屏引擎与媒体卡片"));
        LinearLayout engCard = theme.card(host, 14);
        shizukuRow = theme.createNavRow(
            host,
            "独立虚拟屏引擎（免 Shizuku 自启）",
            "一次无线调试配对后重启/杀后台自动恢复",
            "检查中", theme.elevated, theme.textPrimary,
            () -> ShizukuWizardDialog.show(host, theme));
        mediaAccessRow = theme.createNavRow(
            host,
            "媒体卡片通知使用权",
            "授权后右屏实时同步 QQ 音乐/网易云封面、歌名与进度",
            "检查中",
            theme.elevated, theme.textPrimary,
            this::openNotificationListenerSettings);
        engCard.addView(shizukuRow.root);
        engCard.addView(theme.divider(host));
        engCard.addView(mediaAccessRow.root);
        pagePermissionsView.addView(engCard);

        pagePermissionsView.addView(theme.sectionTitle(host, "系统权限与网络保活"));
        LinearLayout sysCard = theme.card(host, 14);
        notifRow = theme.createNavRow(
            host,
            "通知栏常驻服务",
            "稳定保活并显示快捷停止/息屏控制条",
            "检查中", theme.elevated, theme.textPrimary, this::openNotificationSettings);
        batteryRow = theme.createNavRow(
            host,
            "电池优化（不受限制）",
            "防止系统在息屏后休眠 CarBridge 与虚拟屏引擎",
            "检查中", theme.elevated, theme.textPrimary,
            () -> {
                try {
                    host.startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                } catch (Throwable t) {
                    openAppDetails();
                }
            });
        accessRow = theme.createNavRow(
            host,
            "车机触控反控（无障碍）",
            "启用【CarBridge 触控服务】支持整机镜像反控与横屏",
            "检查中", theme.elevated, theme.textPrimary,
            () -> host.startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        wlanRow = theme.createNavRow(
            host,
            "WLAN 热点设置（保持 5G/4G）",
            "若已保存 DIRECT-BMW，请点此「忘记」以走专用通道",
            "打开", theme.elevated, theme.textPrimary,
            () -> host.startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS)));
        btMacRow = theme.createNavRow(
            host,
            "本机蓝牙 MAC 地址",
            "帮助宝马将蓝牙与 Wi-Fi CarPlay 识别为同一部手机",
            "检查中", theme.elevated, theme.textPrimary,
            this::showBtMacDialog);

        sysCard.addView(notifRow.root);
        sysCard.addView(theme.divider(host));
        sysCard.addView(batteryRow.root);
        sysCard.addView(theme.divider(host));
        sysCard.addView(accessRow.root);
        sysCard.addView(theme.divider(host));
        sysCard.addView(wlanRow.root);
        sysCard.addView(theme.divider(host));
        sysCard.addView(btMacRow.root);
        pagePermissionsView.addView(sysCard);
        root.addView(pagePermissionsView);

        // Page 4: Appearance
        pageAppearanceView = new LinearLayout(host);
        pageAppearanceView.setOrientation(LinearLayout.VERTICAL);
        pageAppearanceView.addView(theme.sectionTitle(host, "外观主题（白天 / 黑夜）"));
        LinearLayout themeCard = theme.card(host, 10);
        LinearLayout segTrack = new LinearLayout(host);
        segTrack.setOrientation(LinearLayout.HORIZONTAL);
        segTrack.setBackground(theme.roundedBg(
            host, theme.dark ? theme.bg : theme.elevated, theme.border, 1, 16));
        int sp = UiTheme.dp(host, 4);
        segTrack.setPadding(sp, sp, sp, sp);

        themeDarkBtn = theme.tonalButton(host, "车机深色");
        themeSystemBtn = theme.tonalButton(host, "跟随系统");
        themeLightBtn = theme.tonalButton(host, "浅色白天");
        segTrack.addView(themeDarkBtn, segLp(host, true));
        segTrack.addView(themeSystemBtn, segLp(host, true));
        segTrack.addView(themeLightBtn, segLp(host, false));
        themeDarkBtn.setOnClickListener(v -> applyThemeMode(AppPreferences.THEME_DARK));
        themeSystemBtn.setOnClickListener(v -> applyThemeMode(AppPreferences.THEME_SYSTEM));
        themeLightBtn.setOnClickListener(v -> applyThemeMode(AppPreferences.THEME_LIGHT));
        themeCard.addView(segTrack);
        TextView themeHint = theme.label(host, "车机投屏界面同步支持自动跟随车灯切换白天与黑夜视觉", 11, theme.textSecondary, false);
        themeHint.setPadding(UiTheme.dp(host, 4), UiTheme.dp(host, 8), UiTheme.dp(host, 4), UiTheme.dp(host, 2));
        themeCard.addView(themeHint);
        pageAppearanceView.addView(themeCard);
        root.addView(pageAppearanceView);

        addView(root);
        applyPageVisibility();
        refresh();
    }

    private void openPage(int page) {
        currentPage = page;
        applyPageVisibility();
        post(() -> scrollTo(0, 0));
    }

    /** Handles system Back button inside nested settings subpages. */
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
        pagePermissionsView.setVisibility(currentPage == PAGE_PERMISSIONS ? VISIBLE : GONE);
        pageAppearanceView.setVisibility(currentPage == PAGE_APPEARANCE ? VISIBLE : GONE);

        switch (currentPage) {
            case PAGE_DISPLAY:
                subpageTitle.setText("显示与车机桌面");
                break;
            case PAGE_AUDIO:
                subpageTitle.setText("音频与语音交互");
                break;
            case PAGE_PERMISSIONS:
                subpageTitle.setText("权限与后台引擎");
                break;
            case PAGE_APPEARANCE:
                subpageTitle.setText("外观与主题");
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
            ? (mirrorCompatExpanded ? "独立虚拟屏已开启，以下仅在回退整机镜像时生效" : "独立虚拟屏已开启，点此展开整机镜像选项")
            : "当前处于整机镜像模式，以下参数生效中");
    }

    private LinearLayout wrapDivider(Context ctx) {
        LinearLayout wrap = new LinearLayout(ctx);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.addView(theme.divider(ctx));
        return wrap;
    }

    private static LinearLayout.LayoutParams segLp(Context ctx, boolean gap) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, UiTheme.dp(ctx, 40), 1f);
        if (gap) lp.rightMargin = UiTheme.dp(ctx, 4);
        return lp;
    }

    public void refresh() {
        boolean idle = !engine.isBusy();
        vdModeRow.toggle.setEnabled(idle);
        splitModeRow.toggle.setEnabled(idle);
        autoSplitLaunchRow.toggle.setEnabled(idle);
        highFpsRow.toggle.setEnabled(idle);
        adaptiveFpsRow.toggle.setEnabled(idle && highFpsRow.toggle.isChecked());
        preferHevcRow.toggle.setEnabled(idle);
        clusterMapAltScreenRow.toggle.setEnabled(idle);
        vehicleGnssInjectRow.toggle.setEnabled(idle);
        forceLandscapeRow.toggle.setEnabled(idle);
        mirrorPhoneRow.toggle.setEnabled(idle);
        wifiAudioRow.toggle.setEnabled(idle);
        independentNavAudioRow.toggle.setEnabled(idle);
        carMicUplinkRow.toggle.setEnabled(idle);
        btHfpRow.toggle.setEnabled(idle);

        updateMirrorCompatVisibility();

        displayScaleRow.valueBadge.setText(formatDisplayScaleBadge(AppPreferences.loadDisplayScaleMode(host)));
        primaryZoomRow.valueBadge.setText(formatPrimaryZoomBadge(AppPreferences.loadPrimaryCardZoom(host)));
        boolean mediaAccessOk = CarMediaSessionTracker.isNotificationAccessEnabled(host);
        styleBadge(mediaAccessRow, mediaAccessOk ? "已开启" : "去开启", mediaAccessOk);

        boolean daemonOn = CarDisplayController.isDaemonConnected();
        boolean daemonOutdated = daemonOn && CarDisplayController.isDaemonProtocolOutdated();
        boolean adbPaired = BuiltinAdbEngine.isPaired(host);
        boolean shzRun = ShizukuClient.isBinderAlive();
        if (daemonOn && !daemonOutdated) {
            styleBadge(shizukuRow, "已激活", true);
        } else if (daemonOutdated) {
            styleBadge(shizukuRow, "旧版·待升级", false);
        } else if (adbPaired) {
            styleBadge(shizukuRow, "已配对·待激活", false);
        } else if (shzRun) {
            styleBadge(shizukuRow, "Shizuku 待激活", false);
        } else {
            styleBadge(shizukuRow, "去配对", false);
        }

        scaleModeRow.valueBadge.setText(SCALE_LABELS[AppPreferences.loadMirrorScaleIndex(host)]);

        boolean notifOk = isNotificationsEnabled();
        styleBadge(notifRow, notifOk ? "已开启" : "去开启", notifOk);

        boolean batOk = isBatteryIgnored();
        styleBadge(batteryRow, batOk ? "不受限制" : "建议设置", batOk);

        boolean accOk = CarPlayAccessibilityService.isServiceEnabled();
        styleBadge(accessRow, accOk ? "运行中" : "未开启", accOk);

        String savedMac = AppPreferences.loadControllerBtMac(host);
        String normMac = RtspRunState.normalizeControllerDeviceId(savedMac);
        if (normMac != null && normMac.length() >= 5) {
            styleBadge(btMacRow, "已配置 (**" + normMac.substring(normMac.length() - 6) + ")", true);
        } else {
            styleBadge(btMacRow, "建议填写", false);
        }

        int themeMode = AppPreferences.loadThemeMode(host);
        styleSegButton(themeDarkBtn, themeMode == AppPreferences.THEME_DARK);
        styleSegButton(themeSystemBtn, themeMode == AppPreferences.THEME_SYSTEM);
        styleSegButton(themeLightBtn, themeMode == AppPreferences.THEME_LIGHT);

        boolean hasLog = engine.hasReport();
        styleBadge(menuExportLogRow, !idle ? "会话中" : (hasLog ? "导出 JSON" : "暂无日志"), idle && hasLog);
        String dbgHost = AppPreferences.loadDebugRtspHost(host);
        menuDevLabRow.valueBadge.setText(dbgHost.isEmpty() ? "进入" : dbgHost);
        menuDevLabRow.valueBadge.setBackground(theme.roundedBg(host, theme.elevated, Color.TRANSPARENT, 0, 99));
        menuDevLabRow.valueBadge.setTextColor(dbgHost.isEmpty() ? theme.textPrimary : theme.primary);

        // Main menu live summary badges
        boolean vdEnabled = CarDisplayController.isVirtualDisplayModeEnabled();
        styleBadge(menuDisplayRow,
            vdEnabled ? (AppPreferences.loadHighFpsMode(host) ? "虚拟屏·60fps" : "虚拟屏·30fps") : "整机镜像",
            vdEnabled);

        boolean wifiAud = AppPreferences.loadCarPlayWifiAudio(host);
        boolean micUp = AppPreferences.loadCarMicUplink(host);
        styleBadge(menuAudioRow,
            (wifiAud ? "Wi-Fi音频" : "蓝牙") + (micUp ? "+麦" : ""),
            wifiAud);

        int permOkCount = (notifOk ? 1 : 0) + (batOk ? 1 : 0) + (accOk ? 1 : 0)
            + (mediaAccessOk ? 1 : 0) + (daemonOn ? 1 : 0);
        styleBadge(menuPermRow, permOkCount + "/5 就绪", permOkCount == 5);

        String themeLabel = themeMode == AppPreferences.THEME_DARK
            ? "车机深色"
            : (themeMode == AppPreferences.THEME_LIGHT ? "浅色白天" : "跟随系统");
        menuThemeRow.valueBadge.setText(themeLabel);
        menuThemeRow.valueBadge.setBackground(theme.roundedBg(host, theme.elevated, Color.TRANSPARENT, 0, 99));
        menuThemeRow.valueBadge.setTextColor(theme.textPrimary);
    }

    private void styleBadge(UiTheme.NavRow row, String text, boolean ok) {
        row.valueBadge.setText(text);
        row.valueBadge.setBackground(theme.roundedBg(host,
            ok ? theme.successBg : theme.warnBg, Color.TRANSPARENT, 0, 99));
        row.valueBadge.setTextColor(ok ? theme.success : theme.warn);
    }

    private void styleSegButton(Button btn, boolean active) {
        btn.setTextSize(13);
        if (active) {
            btn.setBackground(theme.rippleBg(host, theme.primary, Color.TRANSPARENT, 0, 12));
            btn.setTextColor(theme.onPrimary);
            btn.getPaint().setFakeBoldText(true);
        } else {
            btn.setBackground(theme.rippleBg(host, Color.TRANSPARENT, Color.TRANSPARENT, 0, 12));
            btn.setTextColor(theme.textSecondary);
            btn.getPaint().setFakeBoldText(false);
        }
    }

    private void applyThemeMode(int mode) {
        if (AppPreferences.loadThemeMode(host) == mode) return;
        AppPreferences.saveThemeMode(host, mode);
        if (hostActions != null) hostActions.onThemeChanged();
    }

    private void showScaleModePicker() {
        int current = AppPreferences.loadMirrorScaleIndex(host);
        new AlertDialog.Builder(host)
            .setTitle("选择整机镜像画面适配模式")
            .setSingleChoiceItems(SCALE_LABELS, current, (dialog, which) -> {
                AppPreferences.saveMirrorScaleIndex(host, which);
                dialog.dismiss();
                refresh();
            })
            .setNegativeButton("关闭", null)
            .show();
    }

    private static String formatDisplayScaleBadge(int mode) {
        return mode == CarDisplayLayout.DISPLAY_SCALE_MODE_TABLET_WIDE ? "平板宽视野" : "车载大字";
    }

    private void showDisplayScalePicker() {
        int cur = AppPreferences.loadDisplayScaleMode(host);
        int selected = (cur == CarDisplayLayout.DISPLAY_SCALE_MODE_TABLET_WIDE) ? 1 : 0;
        new AlertDialog.Builder(host)
            .setTitle("选择车机显示比例与渲染模式")
            .setSingleChoiceItems(DISPLAY_SCALE_MODE_LABELS, selected, (dialog, which) -> {
                int mode = (which == 1)
                    ? CarDisplayLayout.DISPLAY_SCALE_MODE_TABLET_WIDE
                    : CarDisplayLayout.DISPLAY_SCALE_MODE_CAR_LARGE;
                AppPreferences.saveDisplayScaleMode(host, mode);
                dialog.dismiss();
                refresh();
            })
            .setNegativeButton("取消", null)
            .show();
    }

    private static String formatPrimaryZoomBadge(float zoom) {
        if (zoom >= 1.18f) return "1.20× 放大";
        if (zoom >= 1.08f) return "1.12× 轻放大";
        return "1.0× 原画";
    }

    private void showPrimaryZoomPicker() {
        float cur = AppPreferences.loadPrimaryCardZoom(host);
        int selected = 0;
        if (cur >= 1.18f) selected = 2;
        else if (cur >= 1.08f) selected = 1;
        new AlertDialog.Builder(host)
            .setTitle("左屏导航画面放大比例")
            .setSingleChoiceItems(PRIMARY_ZOOM_LABELS, selected, (dialog, which) -> {
                AppPreferences.savePrimaryCardZoom(host, PRIMARY_ZOOM_VALUES[which]);
                dialog.dismiss();
                refresh();
            })
            .setNegativeButton("取消", null)
            .show();
    }

    private void openNotificationListenerSettings() {
        try {
            host.startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
        } catch (Throwable ignored) {
            openAppDetails();
        }
    }

    private void showBtMacDialog() {
        EditText input = new EditText(host);
        input.setSingleLine(true);
        input.setHint("例如 AA:BB:CC:DD:EE:FF（留空使用默认标识）");
        input.setText(AppPreferences.loadControllerBtMac(host));
        LinearLayout box = new LinearLayout(host);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = UiTheme.dp(host, 18);
        box.setPadding(pad, UiTheme.dp(host, 8), pad, 0);
        box.addView(input);

        new AlertDialog.Builder(host)
            .setTitle("本机蓝牙 MAC 地址")
            .setMessage("填入手机真实蓝牙 MAC，可确保宝马将蓝牙配对与 Wi-Fi CarPlay 识别为同一设备；可在系统「关于手机 → 状态信息 → 蓝牙地址」查看。")
            .setView(box)
            .setPositiveButton("保存", (d, w) -> {
                String raw = input.getText().toString().trim();
                if (raw.isEmpty()) {
                    AppPreferences.saveControllerBtMac(host, "");
                    Toast.makeText(host, "已清空本机蓝牙 MAC 覆写", Toast.LENGTH_SHORT).show();
                    refresh();
                    return;
                }
                String norm = RtspRunState.normalizeControllerDeviceId(raw);
                if (norm == null) {
                    Toast.makeText(host, "MAC 格式无效，示例 AA:BB:CC:DD:EE:FF", Toast.LENGTH_LONG).show();
                    return;
                }
                AppPreferences.saveControllerBtMac(host, norm);
                Toast.makeText(host, "已保存本机蓝牙 MAC", Toast.LENGTH_SHORT).show();
                refresh();
            })
            .setNeutralButton("去关于手机查看", (d, w) -> {
                try {
                    host.startActivity(new Intent(Settings.ACTION_DEVICE_INFO_SETTINGS));
                } catch (Throwable ignored) {}
            })
            .setNegativeButton("取消", null)
            .show();
    }

    private void openNotificationSettings() {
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
            openAppDetails();
        }
    }

    private void openAppDetails() {
        try {
            host.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", host.getPackageName(), null)));
        } catch (Throwable ignored) {}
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
