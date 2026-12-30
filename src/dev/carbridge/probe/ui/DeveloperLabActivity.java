// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.ui;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothDevice;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import dev.carbridge.probe.Version;
import dev.carbridge.probe.data.AppPreferences;
import dev.carbridge.probe.data.CarBridgeEngine;
import dev.carbridge.probe.data.CarDisplayController;
import dev.carbridge.probe.data.CarPlaySessionService;
import dev.carbridge.probe.data.ScreenCaptureService;
import dev.carbridge.probe.data.ShizukuClient;
import dev.carbridge.probe.data.WirelessAdbProbe;
import dev.carbridge.probe.domain.ProbeMode;
import dev.carbridge.probe.domain.VerifiedChannel;

/**
 * Hidden Developer & Diagnostics Lab retaining every legacy Phase 1/2 probe button,
 * 127.0.0.1 console host override, MAC spoofing, protocol experiments, and JSON log export.
 */
public final class DeveloperLabActivity extends Activity implements CarBridgeEngine.StateListener {

    private static final int REQUEST_BT_PERMS = 10;
    private static final int REQUEST_RECORD_AUDIO = 11;
    private static final int REQUEST_EXPORT_JSON = 20;
    private static final int REQUEST_MEDIA_PROJECTION = 21;

    private UiTheme theme;
    private CarBridgeEngine engine;

    private TextView statusView;
    private TextView logView;
    private Button quickStopBtn;
    private Button quickScreenOffBtn;
    private Button quickFinishBtn;
    private Button manualAssistBtn;
    private Button wifiProbeBtn;
    private Button assistedBtn;
    private Button checkBtn;
    private Button refreshBtn;
    private Button exportBtn;
    private Button stopBtn;
    private Button servicesBtn;
    private Button connectBtn;
    private Button compatBtn;
    private Button verifiedBtn;
    private Button linkBtn;
    private Button observeBtn;
    private Button certBtn;
    private Button idBtn;
    private Button incomingIdBtn;
    private Button listenBtn;
    private Button controlBtn;
    private Spinner devicePicker;
    private CheckBox proactiveBox;
    private EditText debugHostInput;
    private Button debugFillBtn;
    private Button debugClearBtn;
    private EditText macInput;
    private Button macClearBtn;
    private UiTheme.SwitchRow strictAudioIsolationRow;
    private UiTheme.SwitchRow compactAppRow;
    private UiTheme.SwitchRow altScreenStripSpsPpsRow;

    private final List<BluetoothDevice> pickerDevices = new ArrayList<>();
    private boolean updatingPicker = false;
    private Runnable pendingAfterRecordAudio;
    private Runnable pendingAfterScreenConsent;
    private boolean recordAudioPrompted = false;
    private String pendingExport;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        theme = UiTheme.resolve(this);
        theme.applySystemBars(this);
        engine = CarBridgeEngine.getInstance(this);
        buildUi();
        engine.addListener(this);
        onEngineStateChanged();
    }

    @Override
    protected void onResume() {
        super.onResume();
        onEngineStateChanged();
    }

    @Override
    protected void onDestroy() {
        if (engine != null) engine.removeListener(this);
        pendingAfterRecordAudio = null;
        pendingAfterScreenConsent = null;
        super.onDestroy();
    }

    @Override
    public void onEngineStateChanged() {
        if (isFinishing() || isDestroyed()) return;
        render();
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(theme.bg);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(theme.bg);
        int hPad = UiTheme.dp(this, 16);
        root.setPadding(hPad, UiTheme.dp(this, 12), hPad, UiTheme.dp(this, 24));
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets bars = insets.getInsets(
                WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            root.setPadding(hPad + bars.left, UiTheme.dp(this, 12) + bars.top,
                hPad + bars.right, UiTheme.dp(this, 24) + bars.bottom);
            return insets;
        });

        // Header
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        Button backBtn = theme.tonalButton(this, "← 返回");
        backBtn.setOnClickListener(v -> finish());
        topBar.addView(backBtn, new LinearLayout.LayoutParams(-2, UiTheme.dp(this, 40)));

        LinearLayout titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        titleBox.setPadding(UiTheme.dp(this, 12), 0, 0, 0);
        titleBox.addView(theme.label(this, "开发者与诊断实验室", 19, theme.textPrimary, true));
        titleBox.addView(theme.label(this, "v" + Version.NAME + " · 底层协议探针与测试台联调", 12, theme.textSecondary, false));
        topBar.addView(titleBox, new LinearLayout.LayoutParams(0, -2, 1f));
        root.addView(topBar);

        statusView = theme.label(this, "", 14, theme.primary, true);
        statusView.setPadding(0, UiTheme.dp(this, 12), 0, UiTheme.dp(this, 8));
        root.addView(statusView);

        quickStopBtn = theme.dangerButton(this, "⏹ 结束投屏 / 停止测试");
        quickStopBtn.setOnClickListener(v -> engine.cancel("USER_STOP"));
        root.addView(quickStopBtn, lpMarginBottom(8));

        quickScreenOffBtn = theme.tonalButton(this, "🌙 仅熄灭手机屏（车机保持常亮）");
        quickScreenOffBtn.setOnClickListener(v -> CarPlaySessionService.togglePhoneScreenOff(this));
        root.addView(quickScreenOffBtn, lpMarginBottom(8));

        quickFinishBtn = theme.tonalButton(this, "⚡ 【保持蓝牙并立即测 RTSP】(推荐)");
        quickFinishBtn.setOnClickListener(v -> engine.finishPhase1Early(this, true, true));
        root.addView(quickFinishBtn, lpMarginBottom(8));

        Button wirelessAdbProbeBtn = theme.tonalButton(this, "🔬 检测：免 Shizuku 自动激活可行性");
        wirelessAdbProbeBtn.setOnClickListener(v -> {
            wirelessAdbProbeBtn.setEnabled(false);
            wirelessAdbProbeBtn.setText("⏳ 正在检测无线调试自启能力（约 5 秒）...");
            WirelessAdbProbe.runAsync(this, res -> {
                if (isFinishing() || isDestroyed()) return;
                wirelessAdbProbeBtn.setEnabled(true);
                wirelessAdbProbeBtn.setText("🔬 检测：免 Shizuku 自动激活可行性");
                new AlertDialog.Builder(this)
                    .setTitle("免 Shizuku 自动激活可行性检测")
                    .setMessage(res.reportText)
                    .setPositiveButton("复制结果", (d, w) -> {
                        try {
                            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                            if (cm != null) {
                                cm.setPrimaryClip(ClipData.newPlainText("CarBridge Wireless ADB Probe", res.reportText));
                                Toast.makeText(this, "已复制检测报告到剪贴板", Toast.LENGTH_SHORT).show();
                            }
                        } catch (Throwable ignored) {}
                    })
                    .setNegativeButton("关闭", null)
                    .show();
            });
        });
        root.addView(wirelessAdbProbeBtn, lpMarginBottom(10));

        // Target Override Card
        root.addView(theme.sectionTitle(this, "调试测试台与蓝牙标识覆写"));
        LinearLayout cfgCard = theme.card(this, 14);
        cfgCard.addView(theme.label(this, "调试目标 IP（留空=自动探测车机；USB 控制台填 127.0.0.1）", 12, theme.textSecondary, false));
        debugHostInput = new EditText(this);
        debugHostInput.setSingleLine(true);
        debugHostInput.setHint("留空自动探测车机 | USB联调填 127.0.0.1");
        debugHostInput.setText(AppPreferences.loadDebugRtspHost(this));
        debugHostInput.setTextColor(theme.textPrimary);
        debugHostInput.setHintTextColor(theme.textSecondary);
        cfgCard.addView(debugHostInput);

        LinearLayout hostRow = new LinearLayout(this);
        hostRow.setOrientation(LinearLayout.HORIZONTAL);
        debugFillBtn = theme.tonalButton(this, "填入 127.0.0.1");
        debugFillBtn.setOnClickListener(v -> {
            debugHostInput.setText("127.0.0.1");
            AppPreferences.saveDebugRtspHost(this, "127.0.0.1");
        });
        debugClearBtn = theme.tonalButton(this, "清空 (宝马实车)");
        debugClearBtn.setOnClickListener(v -> {
            debugHostInput.setText("");
            AppPreferences.saveDebugRtspHost(this, "");
        });
        hostRow.addView(debugFillBtn, halfLp(true));
        hostRow.addView(debugClearBtn, halfLp(false));
        cfgCard.addView(hostRow, lpMarginBottom(10));

        cfgCard.addView(theme.label(this, "本机蓝牙 MAC（可选，用于对齐 _carplay-ctrl._tcp）", 12, theme.textSecondary, false));
        macInput = new EditText(this);
        macInput.setSingleLine(true);
        macInput.setHint("AA:BB:CC:DD:EE:FF（留空使用默认）");
        macInput.setText(AppPreferences.loadControllerBtMac(this));
        macInput.setTextColor(theme.textPrimary);
        macInput.setHintTextColor(theme.textSecondary);
        cfgCard.addView(macInput);
        macClearBtn = theme.tonalButton(this, "清空 MAC 覆写");
        macClearBtn.setOnClickListener(v -> {
            macInput.setText("");
            AppPreferences.saveControllerBtMac(this, "");
        });
        cfgCard.addView(macClearBtn);
        root.addView(cfgCard, lpMarginBottom(12));

        // Diagnostic Experiment Switches Card (moved from SettingsTabView)
        root.addView(theme.sectionTitle(this, "底层诊断与实验开关"));
        LinearLayout diagCard = theme.m3ListCard(this);
        compactAppRow = theme.createSwitchRow(this, "宽屏应用低分辨率对照",
            "下次连接使用 1600×900 应用屏，地图和仪表设置不变。默认关闭。",
            AppPreferences.compactAppDisplay(this), true);
        compactAppRow.toggle.setOnCheckedChangeListener((button, checked) ->
            AppPreferences.saveCompactAppDisplay(this, checked));
        diagCard.addView(compactAppRow.root);
        diagCard.addView(theme.divider(this));
        strictAudioIsolationRow = theme.createSwitchRow(
            this,
            "严格音频隔离（开发排查）",
            "默认关闭：仅排查独立导航音量串音时开启，一般保持默认即可",
            AppPreferences.loadStrictAudioIsolation(this),
            true);
        strictAudioIsolationRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.saveStrictAudioIsolation(this, checked));
        altScreenStripSpsPpsRow = theme.createSwitchRow(
            this,
            "仪表盘副屏过滤内联 SPS/PPS（开发排查）",
            "默认关闭：仅排查非宝马车机副屏黑屏时对照使用，宝马车机请保持关闭",
            AppPreferences.loadAltScreenStripSpsPps(this),
            true);
        altScreenStripSpsPpsRow.toggle.setOnCheckedChangeListener((b, checked) ->
            AppPreferences.saveAltScreenStripSpsPps(this, checked));
        diagCard.addView(strictAudioIsolationRow.root);
        diagCard.addView(theme.divider(this));
        diagCard.addView(altScreenStripSpsPpsRow.root);
        root.addView(diagCard, lpMarginBottom(12));

        // Device & Core Probes Card
        root.addView(theme.sectionTitle(this, "目标设备与核心探测"));
        LinearLayout coreCard = theme.card(this, 14);
        devicePicker = new Spinner(this);
        devicePicker.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (updatingPicker) return;
                if (pos >= 0 && pos < pickerDevices.size()) {
                    engine.selectDevice(pickerDevices.get(pos));
                }
            }
            public void onNothingSelected(AdapterView<?> p) {}
        });
        coreCard.addView(devicePicker, lpMarginBottom(8));

        LinearLayout topTools = new LinearLayout(this);
        topTools.setOrientation(LinearLayout.HORIZONTAL);
        checkBtn = theme.tonalButton(this, "本机检查");
        checkBtn.setOnClickListener(v -> engine.localCheck());
        refreshBtn = theme.tonalButton(this, "刷新设备");
        refreshBtn.setOnClickListener(v -> {
            if (!engine.hasBluetoothPermissions()) {
                requestPermissions(new String[]{
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_ADVERTISE
                }, REQUEST_BT_PERMS);
            } else {
                engine.refreshDevices();
            }
        });
        topTools.addView(checkBtn, halfLp(true));
        topTools.addView(refreshBtn, halfLp(false));
        coreCard.addView(topTools, lpMarginBottom(8));

        assistedBtn = theme.primaryButton(this, "【一键连接 CarPlay】智能双向触发");
        assistedBtn.setOnClickListener(v -> {
            saveInputs();
            ensureScreenCaptureThen(() -> engine.startProbe(this, ProbeMode.IAP2_ASSISTED_INCOMING_IDENTITY, false));
        });
        coreCard.addView(assistedBtn, lpMarginBottom(8));

        wifiProbeBtn = theme.primaryButton(this, "【Phase 2 · 探测车机 Wi-Fi RTSP (7000)】");
        wifiProbeBtn.setOnClickListener(v -> {
            saveInputs();
            ensureScreenCaptureThen(() -> engine.probeWifiRtsp(this));
        });
        coreCard.addView(wifiProbeBtn, lpMarginBottom(8));

        manualAssistBtn = theme.tonalButton(this, "【手动唤醒车机通道 4】");
        manualAssistBtn.setOnClickListener(v -> engine.triggerManualAssist());
        coreCard.addView(manualAssistBtn, lpMarginBottom(8));

        LinearLayout bottomTools = new LinearLayout(this);
        bottomTools.setOrientation(LinearLayout.HORIZONTAL);
        stopBtn = theme.tonalButton(this, "停止测试");
        stopBtn.setOnClickListener(v -> engine.cancel("USER_STOP"));
        exportBtn = theme.primaryButton(this, "导出诊断日志");
        exportBtn.setOnClickListener(v -> exportReport());
        bottomTools.addView(stopBtn, halfLp(true));
        bottomTools.addView(exportBtn, halfLp(false));
        coreCard.addView(bottomTools);
        root.addView(coreCard, lpMarginBottom(12));

        // Legacy Experiment Modes Card (hidden in v0.4.25; code retained for rollback)
        TextView legacyExpTitle = theme.sectionTitle(this, "协议对照与单步实验模式");
        legacyExpTitle.setVisibility(View.GONE);
        root.addView(legacyExpTitle);
        LinearLayout expCard = theme.card(this, 14);
        incomingIdBtn = addLabBtn(expCard, "对照 · 纯入站守候 120秒 (不唤醒通道4)",
            () -> engine.startProbe(this, ProbeMode.IAP2_INCOMING_IDENTITY, false));
        servicesBtn = addLabBtn(expCard, "1 · 查询车机蓝牙服务 (SDP)", engine::fetchServices);
        proactiveBox = new CheckBox(this);
        proactiveBox.setText("主动发送一次 iAP2 探测（默认等待车机）");
        proactiveBox.setTextColor(theme.textPrimary);
        expCard.addView(proactiveBox);
        connectBtn = addLabBtn(expCard, "2 · 连接车机并探测",
            () -> engine.startProbe(this, ProbeMode.IAP2_OUTGOING, proactiveBox.isChecked()));
        compatBtn = addLabBtn(expCard, "兼容 · iAP2 连接测试",
            () -> engine.startProbe(this, ProbeMode.IAP2_COMPATIBILITY, proactiveBox.isChecked()));
        verifiedBtn = addLabBtn(expCard, "实验 · 通道 4 连接", () -> confirmVerified(ProbeMode.IAP2_VERIFIED_CHANNEL));
        linkBtn = addLabBtn(expCard, "实验 · 链接协商（通道 4）", () -> confirmVerified(ProbeMode.IAP2_LINK_NEGOTIATION));
        observeBtn = addLabBtn(expCard, "实验 · 同步后观察（通道 4）", () -> confirmVerified(ProbeMode.IAP2_POST_SYNC_OBSERVE));
        certBtn = addLabBtn(expCard, "实验 · 证书请求（通道 4）", () -> confirmVerified(ProbeMode.IAP2_CERTIFICATE_PROBE));
        idBtn = addLabBtn(expCard, "实验 · 身份请求（通道 4）", () -> confirmVerified(ProbeMode.IAP2_IDENTITY_PROBE));
        listenBtn = addLabBtn(expCard, "备用 · 等待所选车机连接",
            () -> engine.startProbe(this, ProbeMode.IAP2_INCOMING, false));
        controlBtn = addLabBtn(expCard, "对照 · 通用蓝牙通道（不发协议数据）",
            () -> engine.startProbe(this, ProbeMode.SERIAL_CONTROL, false));
        expCard.setVisibility(View.GONE);
        root.addView(expCard, lpMarginBottom(12));

        root.addView(theme.sectionTitle(this, "实时诊断日志"));
        logView = theme.label(this, "", 12, theme.textPrimary, false);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setPadding(UiTheme.dp(this, 12), UiTheme.dp(this, 12), UiTheme.dp(this, 12), UiTheme.dp(this, 12));
        logView.setBackground(theme.roundedBg(this, theme.card, theme.border, 1, 14));
        root.addView(logView);

        scroll.addView(root);
        setContentView(scroll);
    }

    private Button addLabBtn(LinearLayout parent, String label, Runnable action) {
        Button b = theme.tonalButton(this, label);
        b.setOnClickListener(v -> {
            saveInputs();
            action.run();
        });
        parent.addView(b, lpMarginBottom(8));
        return b;
    }

    private LinearLayout.LayoutParams lpMarginBottom(int dpVal) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = UiTheme.dp(this, dpVal);
        return lp;
    }

    private LinearLayout.LayoutParams halfLp(boolean rightGap) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, UiTheme.dp(this, 44), 1f);
        if (rightGap) lp.rightMargin = UiTheme.dp(this, 8);
        return lp;
    }

    private void saveInputs() {
        if (debugHostInput != null) {
            AppPreferences.saveDebugRtspHost(this, debugHostInput.getText().toString());
        }
        if (macInput != null) {
            AppPreferences.saveControllerBtMac(this, macInput.getText().toString());
        }
    }

    private void render() {
        boolean busy = engine.isBusy();
        boolean sessionActive = engine.isSessionActive();
        statusView.setText(engine.getStatusText());
        logView.setText(engine.getVisibleLog());

        quickStopBtn.setVisibility(sessionActive ? View.VISIBLE : View.GONE);
        quickScreenOffBtn.setVisibility((busy && CarDisplayController.isVirtualDisplayActive()) ? View.VISIBLE : View.GONE);
        quickScreenOffBtn.setText(CarPlaySessionService.isPhysicalScreenOff()
            ? "☀ 点亮手机屏（车机常亮）" : "🌙 仅熄灭手机屏（车机保持常亮）");
        quickFinishBtn.setVisibility(engine.isWaitingInbound() ? View.VISIBLE : View.GONE);
        manualAssistBtn.setEnabled(engine.canManualAssist());

        debugHostInput.setEnabled(!busy);
        debugFillBtn.setEnabled(!busy);
        debugClearBtn.setEnabled(!busy);
        if (compactAppRow != null) compactAppRow.toggle.setEnabled(!busy);
        macInput.setEnabled(!busy);
        macClearBtn.setEnabled(!busy);
        if (strictAudioIsolationRow != null) strictAudioIsolationRow.toggle.setEnabled(!busy);
        if (altScreenStripSpsPpsRow != null) altScreenStripSpsPpsRow.toggle.setEnabled(!busy);
        checkBtn.setEnabled(!busy);
        refreshBtn.setEnabled(!busy);
        wifiProbeBtn.setEnabled(!busy);
        stopBtn.setEnabled(sessionActive);
        exportBtn.setEnabled(!busy && engine.hasReport());

        syncPicker();
        BluetoothDevice sel = engine.getSelectedDevice();
        boolean hasSel = sel != null && engine.hasBluetoothPermissions();

        servicesBtn.setEnabled(!busy && hasSel);
        connectBtn.setEnabled(!busy && hasSel);
        compatBtn.setEnabled(!busy && hasSel);
        listenBtn.setEnabled(!busy && hasSel);
        controlBtn.setEnabled(!busy && hasSel);
        assistedBtn.setEnabled(!busy && hasSel);
        verifiedBtn.setEnabled(!busy && hasSel);
        linkBtn.setEnabled(!busy && hasSel);
        observeBtn.setEnabled(!busy && hasSel);
        certBtn.setEnabled(!busy && hasSel);
        idBtn.setEnabled(!busy && hasSel);
        incomingIdBtn.setEnabled(!busy && hasSel);
        proactiveBox.setEnabled(!busy);
        devicePicker.setEnabled(!busy);
    }

    private void syncPicker() {
        List<BluetoothDevice> current = engine.getDevices();
        pickerDevices.clear();
        pickerDevices.addAll(current);
        List<String> titles = new ArrayList<>();
        int selIdx = 0;
        BluetoothDevice sel = engine.getSelectedDevice();
        if (current.isEmpty()) {
            titles.add("未找到已配对车机（请先允许权限或系统蓝牙配对）");
        } else {
            for (int i = 0; i < current.size(); i++) {
                BluetoothDevice d = current.get(i);
                titles.add(engine.formatDeviceTitle(d));
                if (sel != null && sel.getAddress().equalsIgnoreCase(d.getAddress())) selIdx = i;
            }
        }
        updatingPicker = true;
        try {
            ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, titles);
            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            devicePicker.setAdapter(adapter);
            if (!current.isEmpty()) devicePicker.setSelection(selIdx);
        } finally {
            updatingPicker = false;
        }
    }

    private void confirmVerified(ProbeMode mode) {
        if (engine.isBusy()) return;
        BluetoothDevice peer = engine.getSelectedDevice();
        if (peer == null) return;
        boolean isBmw = VerifiedChannel.matches(peer.getAddress());
        new AlertDialog.Builder(this)
            .setTitle(isBmw ? "实验性通道 4 测试" : "标准 iAP2 SDP 单步测试")
            .setMessage(isBmw
                ? "使用已知宝马地址建立通道 4 连接，仅在测试单步行为时使用。"
                : "对所选车机通过标准 iAP2 SDP 通道执行单步协议测试。")
            .setPositiveButton("继续", (d, w) -> {
                if (!engine.isBusy()) engine.startProbe(this, mode, proactiveBox.isChecked());
            })
            .setNegativeButton("取消", null)
            .show();
    }

    private void exportReport() {
        if (engine.isBusy() || !engine.hasReport()) return;
        pendingExport = engine.getReportJson();
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/json");
        intent.putExtra(Intent.EXTRA_TITLE, "carbridge-" + engine.getReportFileName());
        startActivityForResult(intent, REQUEST_EXPORT_JSON);
    }

    private void ensureScreenCaptureThen(Runnable nextAction) {
        if (engine.isBusy()) return;
        AppPreferences.syncRuntimeOptions(this);
        boolean useVirtualDisplay = CarDisplayController.shouldUseVirtualDisplay();
        boolean wantMirror = AppPreferences.loadMirrorPhoneScreen(this);
        boolean wantWifiAudio = AppPreferences.loadCarPlayWifiAudio(this);
        if (!useVirtualDisplay && wantMirror && wantWifiAudio
                && !ScreenCaptureService.hasActiveProjection()
                && !recordAudioPrompted
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            recordAudioPrompted = true;
            pendingAfterRecordAudio = () -> continueScreenCaptureThen(nextAction);
            try {
                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQUEST_RECORD_AUDIO);
                return;
            } catch (Exception e) {
                pendingAfterRecordAudio = null;
            }
        }
        continueScreenCaptureThen(nextAction);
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
            nextAction.run();
            return;
        }
        pendingAfterScreenConsent = nextAction;
        try {
            startActivityForResult(mgr.createScreenCaptureIntent(), REQUEST_MEDIA_PROJECTION);
        } catch (Exception e) {
            pendingAfterScreenConsent = null;
            nextAction.run();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_BT_PERMS) {
            engine.refreshDevices();
            render();
        } else if (requestCode == REQUEST_RECORD_AUDIO) {
            Runnable next = pendingAfterRecordAudio;
            pendingAfterRecordAudio = null;
            if (next != null && !isDestroyed()) next.run();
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
                    if (!isDestroyed()) next.run();
                });
            } else {
                next.run();
            }
            return;
        }
        if (requestCode == REQUEST_EXPORT_JSON && resultCode == RESULT_OK
                && data != null && data.getData() != null && pendingExport != null) {
            try (OutputStream stream = getContentResolver().openOutputStream(data.getData(), "wt")) {
                if (stream == null) throw new IOException("no output");
                stream.write(pendingExport.getBytes(StandardCharsets.UTF_8));
                Toast.makeText(this, "诊断日志已导出", Toast.LENGTH_SHORT).show();
            } catch (Exception e) {
                Toast.makeText(this, "导出未完成：" + e.getClass().getSimpleName(), Toast.LENGTH_SHORT).show();
            }
            pendingExport = null;
        }
    }
}
