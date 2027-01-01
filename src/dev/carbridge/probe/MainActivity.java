// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

import dev.carbridge.probe.data.AppPreferences;
import dev.carbridge.probe.data.BuiltinAdbEngine;
import dev.carbridge.probe.data.CarBridgeEngine;
import dev.carbridge.probe.data.CarDisplayController;
import dev.carbridge.probe.data.CarPlayAccessibilityService;
import dev.carbridge.probe.data.GitHubReleaseUpdater;
import dev.carbridge.probe.data.ScreenCaptureService;
import dev.carbridge.probe.data.WifiEndpointManager;
import dev.carbridge.probe.ui.AppsTabView;
import dev.carbridge.probe.ui.BottomSheetDialogHelper;
import dev.carbridge.probe.ui.CarBridgeIcons;
import dev.carbridge.probe.ui.DashboardTabView;
import dev.carbridge.probe.ui.DeveloperLabActivity;
import dev.carbridge.probe.ui.SettingsTabView;
import dev.carbridge.probe.ui.UiTheme;
import dev.carbridge.probe.ui.UpdateDialogHelper;

/**
 * Consumer Material 3 3-tab host Activity (车联 / 应用 / 设置).
 * Delegates all session lifecycle & protocol work to the application-scoped {@link CarBridgeEngine}
 * so active CarPlay sessions survive Activity transitions, backgrounding, or theme switches.
 */
public final class MainActivity extends Activity
        implements CarBridgeEngine.StateListener,
                   DashboardTabView.HostActions,
                   SettingsTabView.HostActions {

    private static final String STATE_TAB = "active_tab_index";
    private static final int TAB_DASHBOARD = 0;
    private static final int TAB_APPS = 1;
    private static final int TAB_SETTINGS = 2;

    private static final int REQUEST_BT_PERMS = 10;
    private static final int REQUEST_RECORD_AUDIO = 11;
    private static final int REQUEST_POST_NOTIFICATIONS = 12;
    private static final int REQUEST_MEDIA_PROJECTION = 21;
    private static final int REQUEST_EXPORT_JSON = 22;
    private static final long DISPLAY_ENGINE_UPDATE_GRACE_MS = 12_000L;

    private UiTheme theme;
    private CarBridgeEngine engine;

    private DashboardTabView dashboardTab;
    private AppsTabView appsTab;
    private SettingsTabView settingsTab;

    private LinearLayout liveBanner;
    private TextView liveBannerText;
    private LinearLayout[] navItems;
    private FrameLayout[] navPills;
    private ImageView[] navIconViews;
    private TextView[] navLabels;
    private static final CarBridgeIcons.Kind[] NAV_ICON_KINDS = new CarBridgeIcons.Kind[]{
        CarBridgeIcons.Kind.CAR,
        CarBridgeIcons.Kind.APPS_GRID,
        CarBridgeIcons.Kind.SETTINGS
    };

    private int activeTab = TAB_DASHBOARD;
    private int returnTabAfterDashboardSubpage = -1;
    private Object backInvokedBridge;
    private boolean backCallbackRegistered = false;
    private boolean destroyed = false;
    private boolean resumed = false;
    private boolean recordAudioPrompted = false;
    private Runnable pendingAfterRecordAudio;
    private Runnable pendingAfterScreenConsent;
    private String pendingExportJson;
    private long pendingDisplayEngineCheckInstall = 0L;
    private final Handler displayEngineCheckHandler = new Handler(Looper.getMainLooper());
    private final Runnable displayEngineCheck = this::finishDisplayEngineUpdateCheck;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) {
            activeTab = savedInstanceState.getInt(STATE_TAB, TAB_DASHBOARD);
        }
        theme = UiTheme.resolve(this);
        theme.applySystemBars(this);
        engine = CarBridgeEngine.getInstance(this);
        AppPreferences.syncRuntimeOptions(this);
        pendingDisplayEngineCheckInstall = findPendingDisplayEngineCheckInstall();

        buildUi();
        engine.addListener(this);
        if (engine.hasBluetoothPermissions()) {
            engine.refreshDevices();
        }
        selectTab(activeTab);
        refreshAllTabs();
        checkForUpdatesOnLaunch();
    }

    private void checkForUpdatesOnLaunch() {
        GitHubReleaseUpdater.checkAsync(this, false, result -> {
            if (destroyed || isFinishing() || isDestroyed() || result == null) return;
            if (result.status == GitHubReleaseUpdater.Status.UPDATE_AVAILABLE && result.release != null) {
                UpdateDialogHelper.show(this, theme, result.release);
            }
        });
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putInt(STATE_TAB, activeTab);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        CarPlayAccessibilityService.tryEnsureEnabledViaSecureSettings(this);
        if (engine != null) {
            if (engine.hasBluetoothPermissions()) {
                engine.refreshDevices();
            }
            if (CarDisplayController.isVirtualDisplayModeEnabled()) {
                if (CarDisplayController.isDaemonProtocolOutdated()
                        && CarDisplayController.supportsDaemonSelfUpgrade()) {
                    CarDisplayController.selfUpgradeDaemonAsync(this, false, null);
                } else {
                    BuiltinAdbEngine.maybeAutoActivateInBackground(
                        this, CarDisplayController.isDaemonProtocolOutdated());
                }
            }
            refreshAllTabs();
            scheduleDisplayEngineUpdateCheck();
        }
    }

    @Override
    protected void onPause() {
        resumed = false;
        displayEngineCheckHandler.removeCallbacks(displayEngineCheck);
        super.onPause();
    }

    private long findPendingDisplayEngineCheckInstall() {
        try {
            PackageInfo installed = getPackageManager().getPackageInfo(getPackageName(), 0);
            long updatedAtMs = installed.lastUpdateTime;
            if (updatedAtMs > installed.firstInstallTime
                    && updatedAtMs > AppPreferences.loadDisplayEngineCheckedInstall(this)) {
                return updatedAtMs;
            }
        } catch (PackageManager.NameNotFoundException ignored) {
        }
        return 0L;
    }

    private void scheduleDisplayEngineUpdateCheck() {
        if (resumed && pendingDisplayEngineCheckInstall > 0L && !engine.isBusy()
                && !CarDisplayController.isVirtualDisplaySessionMounted()
                && CarDisplayController.isVirtualDisplayModeEnabled()
                && !displayEngineCheckHandler.hasCallbacks(displayEngineCheck)) {
            displayEngineCheckHandler.postDelayed(displayEngineCheck, DISPLAY_ENGINE_UPDATE_GRACE_MS);
        }
    }

    private void finishDisplayEngineUpdateCheck() {
        if (!resumed || destroyed || isFinishing() || pendingDisplayEngineCheckInstall <= 0L
                || engine.isBusy() || CarDisplayController.isVirtualDisplaySessionMounted()
                || !CarDisplayController.isVirtualDisplayModeEnabled()) {
            return;
        }

        boolean ready = CarDisplayController.isDaemonConnected() && !CarDisplayController.isDaemonProtocolOutdated();
        if (!ready && (BuiltinAdbEngine.isActivating() || !hasWindowFocus())) {
            displayEngineCheckHandler.postDelayed(displayEngineCheck, 2_000L);
            return;
        }

        if (!ready) {
            BottomSheetDialogHelper.showMessage(
                this, theme,
                "检查独立车机屏服务",
                "App 已更新，独立车机屏服务尚未就绪。请在「使用准备」中更新或启动服务，完成后再连接车机。",
                "去检查", this::onOpenEnvironmentPage,
                "稍后", null);
        }
        AppPreferences.saveDisplayEngineCheckedInstall(this, pendingDisplayEngineCheckInstall);
        pendingDisplayEngineCheckInstall = 0L;
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (AppPreferences.loadThemeMode(this) == AppPreferences.THEME_SYSTEM) {
            UiTheme next = UiTheme.resolve(this);
            if (next.dark != theme.dark) {
                recreate();
                return;
            }
        }
        refreshAllTabs();
        syncBackInterception();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        unregisterBackCallbackIfNeeded();
        pendingAfterRecordAudio = null;
        pendingAfterScreenConsent = null;
        if (engine != null) {
            engine.removeListener(this);
        }
        super.onDestroy();
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(theme.bg);

        LinearLayout mainArea = new LinearLayout(this);
        mainArea.setOrientation(LinearLayout.VERTICAL);

        // Live active-session banner shown on Apps / Settings tabs so user can jump back anytime
        liveBanner = new LinearLayout(this);
        liveBanner.setOrientation(LinearLayout.HORIZONTAL);
        liveBanner.setGravity(Gravity.CENTER_VERTICAL);
        liveBanner.setBackground(theme.rippleBg(this, theme.successBg, Color.TRANSPARENT, 0, 14));
        liveBanner.setPadding(UiTheme.dp(this, 14), UiTheme.dp(this, 10), UiTheme.dp(this, 14), UiTheme.dp(this, 10));
        liveBanner.setVisibility(View.GONE);
        liveBanner.setOnClickListener(v -> selectTab(TAB_DASHBOARD));

        View dot = new View(this);
        dot.setBackground(theme.roundedBg(this, theme.success, Color.TRANSPARENT, 0, 99));
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(UiTheme.dp(this, 8), UiTheme.dp(this, 8));
        dotLp.rightMargin = UiTheme.dp(this, 8);
        liveBanner.addView(dot, dotLp);

        liveBannerText = theme.label(this, "正在投屏中 · 点击返回车联控制", 13, theme.success, true);
        liveBanner.addView(liveBannerText, new LinearLayout.LayoutParams(0, -2, 1f));
        liveBanner.addView(theme.label(this, "返回 ›", 13, theme.success, true));

        LinearLayout.LayoutParams bannerLp = new LinearLayout.LayoutParams(-1, -2);
        bannerLp.setMargins(UiTheme.dp(this, 16), UiTheme.dp(this, 8), UiTheme.dp(this, 16), UiTheme.dp(this, 2));
        mainArea.addView(liveBanner, bannerLp);

        FrameLayout content = new FrameLayout(this);
        dashboardTab = new DashboardTabView(this, engine, theme, this);
        appsTab = new AppsTabView(this, engine, theme);
        settingsTab = new SettingsTabView(this, engine, theme, this);

        content.addView(dashboardTab, new FrameLayout.LayoutParams(-1, -1));
        content.addView(appsTab, new FrameLayout.LayoutParams(-1, -1));
        content.addView(settingsTab, new FrameLayout.LayoutParams(-1, -1));
        mainArea.addView(content, new LinearLayout.LayoutParams(-1, 0, 1f));
        root.addView(mainArea, new LinearLayout.LayoutParams(-1, 0, 1f));

        LinearLayout navWrap = new LinearLayout(this);
        navWrap.setOrientation(LinearLayout.VERTICAL);
        navWrap.setBackgroundColor(theme.navBg);

        View navDivider = new View(this);
        navDivider.setBackgroundColor(theme.divider);
        navWrap.addView(navDivider, new LinearLayout.LayoutParams(-1, Math.max(1, UiTheme.dp(this, 1))));

        LinearLayout navBar = new LinearLayout(this);
        navBar.setOrientation(LinearLayout.HORIZONTAL);
        navBar.setPadding(UiTheme.dp(this, 8), UiTheme.dp(this, 8), UiTheme.dp(this, 8), UiTheme.dp(this, 8));

        String[] titles = new String[]{"主页", "应用", "设置"};
        navItems = new LinearLayout[3];
        navPills = new FrameLayout[3];
        navIconViews = new ImageView[3];
        navLabels = new TextView[3];

        for (int i = 0; i < 3; i++) {
            final int idx = i;
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setGravity(Gravity.CENTER);
            item.setPadding(0, UiTheme.dp(this, 2), 0, UiTheme.dp(this, 2));

            FrameLayout pill = new FrameLayout(this);
            pill.setPadding(UiTheme.dp(this, 20), UiTheme.dp(this, 5), UiTheme.dp(this, 20), UiTheme.dp(this, 5));
            ImageView iconView = new ImageView(this);
            iconView.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            FrameLayout.LayoutParams ivLp = new FrameLayout.LayoutParams(
                UiTheme.dp(this, 22), UiTheme.dp(this, 22), Gravity.CENTER);
            pill.addView(iconView, ivLp);
            item.addView(pill, new LinearLayout.LayoutParams(-2, -2));

            TextView label = theme.label(this, titles[i], 12, theme.textSecondary, 600);
            label.setGravity(Gravity.CENTER);
            label.setPadding(0, UiTheme.dp(this, 4), 0, 0);
            item.addView(label);

            item.setOnClickListener(v -> {
                returnTabAfterDashboardSubpage = -1;
                if (activeTab == idx) {
                    if (idx == TAB_DASHBOARD && dashboardTab != null && dashboardTab.isInSubPage()) {
                        dashboardTab.handleBackPressed();
                    } else if (idx == TAB_SETTINGS && settingsTab != null && settingsTab.isInSubPage()) {
                        settingsTab.handleBackPressed();
                    }
                    return;
                }
                selectTab(idx);
            });
            navItems[i] = item;
            navPills[i] = pill;
            navIconViews[i] = iconView;
            navLabels[i] = label;
            navBar.addView(item, new LinearLayout.LayoutParams(0, -2, 1f));
        }

        navWrap.addView(navBar, new LinearLayout.LayoutParams(-1, -2));
        root.addView(navWrap, new LinearLayout.LayoutParams(-1, -2));

        root.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets bars = insets.getInsets(
                WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            mainArea.setPadding(bars.left, bars.top, bars.right, 0);
            navWrap.setPadding(bars.left, 0, bars.right, bars.bottom);
            return insets;
        });

        setContentView(root);
    }

    private boolean handleSubPageBack() {
        if (activeTab == TAB_DASHBOARD && dashboardTab != null && dashboardTab.handleBackPressed()) {
            return true;
        }
        if (activeTab == TAB_SETTINGS && settingsTab != null && settingsTab.handleBackPressed()) {
            return true;
        }
        return false;
    }

    private void syncBackInterception() {
        if (destroyed || Build.VERSION.SDK_INT < 33) return;
        boolean shouldIntercept =
            (activeTab == TAB_DASHBOARD && dashboardTab != null && dashboardTab.isInSubPage())
            || (activeTab == TAB_SETTINGS && settingsTab != null && settingsTab.isInSubPage());
        if (shouldIntercept && !backCallbackRegistered) {
            if (backInvokedBridge == null) {
                backInvokedBridge = new Api33BackBridge(this::handleSubPageBack);
            }
            ((Api33BackBridge) backInvokedBridge).register(this);
            backCallbackRegistered = true;
        } else if (!shouldIntercept && backCallbackRegistered) {
            unregisterBackCallbackIfNeeded();
        }
    }

    private void unregisterBackCallbackIfNeeded() {
        if (backCallbackRegistered && backInvokedBridge != null && Build.VERSION.SDK_INT >= 33) {
            ((Api33BackBridge) backInvokedBridge).unregister(this);
        }
        backCallbackRegistered = false;
    }

    private static final class Api33BackBridge {
        private final OnBackInvokedCallback callback;

        Api33BackBridge(Runnable onBack) {
            this.callback = onBack::run;
        }

        void register(Activity activity) {
            try {
                activity.getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback);
            } catch (Throwable ignored) {}
        }

        void unregister(Activity activity) {
            try {
                activity.getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(callback);
            } catch (Throwable ignored) {}
        }
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        if (handleSubPageBack()) {
            return;
        }
        super.onBackPressed();
    }

    private void selectTab(int idx) {
        if (idx < 0 || idx > 2) idx = TAB_DASHBOARD;
        activeTab = idx;
        dashboardTab.setVisibility(idx == TAB_DASHBOARD ? View.VISIBLE : View.GONE);
        appsTab.setVisibility(idx == TAB_APPS ? View.VISIBLE : View.GONE);
        settingsTab.setVisibility(idx == TAB_SETTINGS ? View.VISIBLE : View.GONE);

        for (int i = 0; i < 3; i++) {
            boolean selected = (i == idx);
            navPills[i].setBackground(theme.roundedBg(
                this,
                selected ? theme.navActivePill : Color.TRANSPARENT,
                Color.TRANSPARENT, 0, 99));
            int iconTint = selected ? theme.onPrimaryContainer : theme.textSecondary;
            int labelTint = selected ? theme.textPrimary : theme.textSecondary;
            navIconViews[i].setImageDrawable(CarBridgeIcons.create(this, NAV_ICON_KINDS[i], 22, iconTint));
            navLabels[i].setTextColor(labelTint);
            navLabels[i].setTypeface(selected ? theme.typefaceBold : theme.typefaceMedium);
            navPills[i].animate().scaleX(selected ? 1.04f : 1.0f).scaleY(selected ? 1.04f : 1.0f)
                .setDuration(140L).start();
        }
        refreshAllTabs();
        syncBackInterception();
    }

    private void refreshAllTabs() {
        if (destroyed) return;
        if (liveBanner != null && engine != null) {
            boolean showLive = engine.isSessionActive() && activeTab != TAB_DASHBOARD;
            liveBanner.setVisibility(showLive ? View.VISIBLE : View.GONE);
        }
        if (dashboardTab != null) dashboardTab.refresh();
        if (appsTab != null && activeTab == TAB_APPS) appsTab.refresh();
        if (settingsTab != null && activeTab == TAB_SETTINGS) settingsTab.refresh();
    }

    @Override
    public void onEngineStateChanged() {
        if (!destroyed) {
            refreshAllTabs();
            scheduleDisplayEngineUpdateCheck();
        }
    }

    @Override
    public void onRequestConnectWithCapture(Runnable connectAction) {
        if (engine.isBusy()) return;
        AppPreferences.syncRuntimeOptions(this);
        boolean vdEnabled = CarDisplayController.isVirtualDisplayModeEnabled();
        boolean daemonOn = CarDisplayController.isDaemonConnected();
        boolean daemonOutdated = CarDisplayController.isDaemonProtocolOutdated();
        if (vdEnabled && daemonOutdated && CarDisplayController.supportsDaemonSelfUpgrade()) {
            Toast.makeText(this, "正在静默升级虚拟屏引擎至新版...", Toast.LENGTH_SHORT).show();
            CarDisplayController.selfUpgradeDaemonAsync(this, true, ok -> {
                if (destroyed || engine.isBusy()) return;
                proceedConnectAfterDaemonCheck(connectAction);
            });
            return;
        }
        if (vdEnabled
                && (!daemonOn || daemonOutdated)
                && BuiltinAdbEngine.isPaired(this)
                && WifiEndpointManager.inspectWifi(this).isConnected) {
            Toast.makeText(this,
                daemonOutdated ? "正在自动升级虚拟屏引擎至新版..." : "正在自动恢复免 Shizuku 独立虚拟屏引擎...",
                Toast.LENGTH_SHORT).show();
            BuiltinAdbEngine.autoActivateDaemonAsync(this, true, res -> {
                if (destroyed || engine.isBusy()) return;
                proceedConnectAfterDaemonCheck(connectAction);
            });
            return;
        }
        proceedConnectAfterDaemonCheck(connectAction);
    }

    private void proceedConnectAfterDaemonCheck(Runnable connectAction) {
        boolean useVirtualDisplay = CarDisplayController.shouldUseVirtualDisplay();
        boolean wantMirror = AppPreferences.loadMirrorPhoneScreen(this);
        boolean wantWifiAudio = AppPreferences.loadCarPlayWifiAudio(this);

        if (!useVirtualDisplay && wantMirror && wantWifiAudio
                && !ScreenCaptureService.hasActiveProjection()
                && !recordAudioPrompted
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            recordAudioPrompted = true;
            pendingAfterRecordAudio = () -> continueScreenCaptureThen(connectAction);
            try {
                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQUEST_RECORD_AUDIO);
                return;
            } catch (Exception e) {
                pendingAfterRecordAudio = null;
            }
        }
        continueScreenCaptureThen(connectAction);
    }

    private void continueScreenCaptureThen(Runnable nextAction) {
        if (engine.isBusy()) return;
        boolean useVirtualDisplay = CarDisplayController.shouldUseVirtualDisplay();
        boolean wantMirror = AppPreferences.loadMirrorPhoneScreen(this);
        if (useVirtualDisplay || !wantMirror || ScreenCaptureService.hasActiveProjection()) {
            nextAction.run();
            return;
        }
        MediaProjectionManager mgr = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (mgr == null) {
            Toast.makeText(this, "当前设备不支持录屏投射，回退测试彩屏", Toast.LENGTH_SHORT).show();
            nextAction.run();
            return;
        }
        pendingAfterScreenConsent = nextAction;
        try {
            startActivityForResult(mgr.createScreenCaptureIntent(), REQUEST_MEDIA_PROJECTION);
        } catch (Exception e) {
            pendingAfterScreenConsent = null;
            Toast.makeText(this, "未能拉起屏幕共享权限，回退测试彩屏", Toast.LENGTH_SHORT).show();
            nextAction.run();
        }
    }

    @Override
    public void onRequestBluetoothPermission() {
        if (engine.hasBluetoothPermissions()) {
            engine.refreshDevices();
            return;
        }
        requestPermissions(new String[]{
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_ADVERTISE
        }, REQUEST_BT_PERMS);
    }

    @Override
    public void onRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQUEST_POST_NOTIFICATIONS);
        }
    }

    @Override
    public void onNavigateToAppsTab() {
        selectTab(TAB_APPS);
    }

    @Override
    public void onOpenDeveloperLab() {
        startActivity(new Intent(this, DeveloperLabActivity.class));
    }

    @Override
    public void onOpenAudioSettings() {
        selectTab(TAB_SETTINGS);
        if (settingsTab != null) {
            settingsTab.openAudioSubPage();
        }
    }

    @Override
    public void onOpenSelfCheck() {
        selectTab(TAB_DASHBOARD);
        if (dashboardTab != null) {
            dashboardTab.openSelfCheckSheet();
        }
    }

    @Override
    public void onExportDiagnosticLog() {
        if (engine.isBusy()) {
            Toast.makeText(this, "请先停止当前会话后再导出日志", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!engine.hasReport()) {
            Toast.makeText(this, "暂无可导出的诊断日志（自动保存目录：Download/carbridge）", Toast.LENGTH_SHORT).show();
            return;
        }
        pendingExportJson = engine.getReportJson();
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/json");
        intent.putExtra(Intent.EXTRA_TITLE, "carbridge-" + engine.getReportFileName());
        try {
            startActivityForResult(intent, REQUEST_EXPORT_JSON);
        } catch (Exception e) {
            pendingExportJson = null;
            Toast.makeText(this, "无法打开文档选择器：" + e.getClass().getSimpleName(), Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    public void onThemeChanged() {
        recreate();
    }

    @Override
    public void onOpenProjectionModePage() {
        int prevTab = activeTab;
        if (prevTab == TAB_SETTINGS) {
            returnTabAfterDashboardSubpage = TAB_SETTINGS;
        }
        selectTab(TAB_DASHBOARD);
        if (dashboardTab != null) {
            dashboardTab.openSubPage(DashboardTabView.PAGE_MODE);
        }
    }

    @Override
    public void onOpenEnvironmentPage() {
        int prevTab = activeTab;
        if (prevTab == TAB_SETTINGS) {
            returnTabAfterDashboardSubpage = TAB_SETTINGS;
        }
        selectTab(TAB_DASHBOARD);
        if (dashboardTab != null) {
            dashboardTab.openSubPage(DashboardTabView.PAGE_ENV);
        }
    }

    @Override
    public void onSubPageStateChanged() {
        if (activeTab == TAB_DASHBOARD
                && dashboardTab != null
                && !dashboardTab.isInSubPage()
                && returnTabAfterDashboardSubpage >= 0) {
            int backTab = returnTabAfterDashboardSubpage;
            returnTabAfterDashboardSubpage = -1;
            selectTab(backTab);
            return;
        }
        syncBackInterception();
    }

    @Override
    public void onOpenVehiclePicker() {
        if (dashboardTab != null) {
            dashboardTab.openMyVehicleSheet();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_BT_PERMS) {
            if (engine.hasBluetoothPermissions()) {
                engine.refreshDevices();
            } else {
                Toast.makeText(this, "请在应用设置中允许“附近设备”权限", Toast.LENGTH_SHORT).show();
            }
            refreshAllTabs();
        } else if (requestCode == REQUEST_POST_NOTIFICATIONS) {
            refreshAllTabs();
        } else if (requestCode == REQUEST_RECORD_AUDIO) {
            Runnable next = pendingAfterRecordAudio;
            pendingAfterRecordAudio = null;
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(this, "未授权内部音频捕获，仅开启 CarPlay 画面投屏", Toast.LENGTH_SHORT).show();
            }
            if (next != null && !destroyed) {
                next.run();
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_MEDIA_PROJECTION) {
            Runnable next = pendingAfterScreenConsent;
            pendingAfterScreenConsent = null;
            if (next == null) return;
            if (resultCode == RESULT_OK && data != null) {
                ScreenCaptureService.startWithConsent(this, resultCode, data, ok -> {
                    if (destroyed) return;
                    if (!ok) {
                        Toast.makeText(this, "录屏前台服务启动失败，回退测试彩屏", Toast.LENGTH_SHORT).show();
                    }
                    next.run();
                });
            } else {
                Toast.makeText(this, "未授予屏幕共享权限，回退测试彩屏", Toast.LENGTH_SHORT).show();
                next.run();
            }
            return;
        }
        if (requestCode == REQUEST_EXPORT_JSON && resultCode == RESULT_OK
                && data != null && data.getData() != null && pendingExportJson != null) {
            try (OutputStream stream = getContentResolver().openOutputStream(data.getData(), "wt")) {
                if (stream == null) throw new IOException("no output");
                stream.write(pendingExportJson.getBytes(StandardCharsets.UTF_8));
                Toast.makeText(this, "诊断日志已导出", Toast.LENGTH_SHORT).show();
            } catch (Exception e) {
                Toast.makeText(this, "导出未完成：" + e.getClass().getSimpleName(), Toast.LENGTH_SHORT).show();
            }
            pendingExportJson = null;
        }
    }
}
