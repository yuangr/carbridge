// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.os.Parcelable;
import android.os.PersistableBundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import dev.carbridge.probe.domain.AssistedBootstrap;
import dev.carbridge.probe.domain.ConnectionError;
import dev.carbridge.probe.domain.DaemonRecoveryPolicy;
import dev.carbridge.probe.domain.HeadunitProfileRegistry;
import dev.carbridge.probe.domain.Iap2Inspector;
import dev.carbridge.probe.domain.IdentityProbe;
import dev.carbridge.probe.domain.LinkProbeSession;
import dev.carbridge.probe.domain.OnboardingEvaluator;
import dev.carbridge.probe.domain.ProbeMode;
import dev.carbridge.probe.domain.ProbeSession;
import dev.carbridge.probe.domain.RtspRunState;
import dev.carbridge.probe.domain.SessionSelection;
import dev.carbridge.probe.domain.TargetHostSelector;
import dev.carbridge.probe.domain.VerifiedChannel;

/**
 * Application-scoped session engine orchestrating CarPlay Bluetooth iAP2 discovery/handoff,
 * Wi-Fi RTSP setup, and independent VirtualDisplay keepalive independently of Activity lifecycles.
 */
public final class CarBridgeEngine {

    public interface StateListener {
        void onEngineStateChanged();
    }

    public enum StatusTone {
        INFO,
        OK,
        WARN,
        ERROR
    }

    private static volatile CarBridgeEngine instance;

    private final Context appContext;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ExecutorService teardownExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "CarBridge-Teardown");
        t.setDaemon(true);
        return t;
    });
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private final CopyOnWriteArrayList<StateListener> listeners = new CopyOnWriteArrayList<>();
    private final List<BluetoothDevice> devices = new ArrayList<>();
    private final AtomicReference<BluetoothDevice> activeBootstrapPeer = new AtomicReference<>();
    private final Object btStateLock = new Object();

    private final BluetoothAdapter adapter;
    private final ReportStore reports;

    private volatile boolean busy;
    private volatile boolean newVehiclePairingMode;
    private volatile boolean rtspProbeRunning;
    private volatile boolean rtspBtPreflightFallback;
    private volatile int generation;
    private volatile ProbeMode currentMode;
    private volatile BluetoothTransport transport;
    private volatile BluetoothTransport heldTransport;
    private volatile BluetoothTransport activeAssistTransport;
    private volatile AssistedBootstrap bootstrap;
    private volatile AssistedBootstrap heldBootstrap;
    private volatile CountDownLatch activeInboundDone;
    private volatile CountDownLatch activeAssistDone;
    private volatile AtomicBoolean heldBtStandbyStop;
    private volatile AtomicBoolean canceled;
    private volatile ScheduledFuture<?> deadline;
    private volatile ScheduledFuture<?> ticker;
    private volatile ScheduledFuture<?> phase1HandoffWatcher;
    private volatile Runnable sdpTimeout;
    private volatile BluetoothDevice sdpDevice;
    private volatile String selectedDeviceAddress;
    private volatile long lastManualDisconnectElapsedMs = 0L;
    private volatile long lastAutoConnectTriggerElapsedMs = 0L;
    private volatile boolean autoResumeDispatchedForSession = false;
    private volatile long streamingStartedElapsedMs = 0L;

    private volatile OnboardingEvaluator.ConnectionPhase phase = OnboardingEvaluator.ConnectionPhase.IDLE;
    private volatile String statusText = "准备就绪，请点击上方按钮开始连接宝马 CarPlay";
    private volatile StatusTone statusTone = StatusTone.INFO;
    private volatile String toastHint;
    private volatile boolean notifyScheduled;

    private final Runnable deferredNotify = () -> {
        notifyScheduled = false;
        dispatchListeners();
    };

    private final BroadcastReceiver btReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String action = intent.getAction();
            if (BluetoothDevice.ACTION_UUID.equals(action)) {
                BluetoothDevice source = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (source == null || !source.equals(sdpDevice)) return;
                Parcelable[] uuids = intent.getParcelableArrayExtra(BluetoothDevice.EXTRA_UUID);
                if (sdpTimeout != null) main.removeCallbacks(sdpTimeout);
                sdpDevice = null;
                boolean hasAccessory = false;
                if (uuids == null || uuids.length == 0) {
                    event("SDP_EMPTY", "未返回服务列表；不能据此认定车机不支持");
                } else {
                    for (Parcelable item : uuids) {
                        if (item instanceof ParcelUuid) {
                            UUID uuid = ((ParcelUuid) item).getUuid();
                            event("SDP_UUID", uuid.toString());
                            if (uuid.equals(BluetoothTransport.ACCESSORY_UUID)) hasAccessory = true;
                        }
                    }
                }
                event("SDP_SOURCE_LIMIT", "安卓在查询失败或配对期间可能返回缓存；本工具不能据该回调确认结果为实时查询");
                finish(hasAccessory ? "ACCESSORY_UUID_FOUND" : "SDP_RETURNED",
                    "服务列表已返回（可能含缓存）；可继续测试连接",
                    hasAccessory ? StatusTone.OK : StatusTone.INFO);
            } else if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action)) {
                BluetoothDevice source = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                int bondState = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1);
                int prevBondState = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, -1);
                if (source == null) return;
                String sourceAddr = source.getAddress();
                if (VerifiedChannel.matches(sourceAddr)) {
                    AppPreferences.saveLastVerifiedPeer(appContext, sourceAddr);
                }
                BluetoothDevice current = getSelectedDevice();
                boolean matchesCurrent = newVehiclePairingMode
                    || (current != null && (current.getAddress().equalsIgnoreCase(sourceAddr)
                        || (BluetoothTransport.UNBONDED_PLACEHOLDER_ADDRESS.equalsIgnoreCase(current.getAddress())
                            && VerifiedChannel.matches(sourceAddr))));
                if (matchesCurrent) {
                    event("BOND_STATE_CHANGED", "state=" + bondState + " prev=" + prevBondState);
                    if (bondState == BluetoothDevice.BOND_BONDED) {
                        if (newVehiclePairingMode) {
                            selectedDeviceAddress = sourceAddr;
                            AppPreferences.saveLastSelectedPeer(appContext, sourceAddr);
                            refreshDevices();
                        }
                        activeBootstrapPeer.set(source);
                        HeadunitProfileRegistry.HeadunitProfile boundProfile = getEffectiveHeadunitProfile();
                        boolean useCh4 = VerifiedChannel.matches(sourceAddr) && boundProfile.usesBmwVerifiedChannel4;
                        setStatus("配对成功！正在唤醒" + boundProfile.brandName + "车机 CarPlay...", StatusTone.OK);
                        event("BOND_SUCCESS", "收到配对完成广播(BOND_BONDED)；立即启动"
                            + (useCh4 ? "通道4" : "标准 iAP2 SDP") + "出站握手唤醒车机 CarPlay");
                        if (busy && bootstrap != null && boundProfile.allowOutboundIap2) {
                            bootstrap.start();
                        }
                    }
                }
            } else if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)
                    || BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action)) {
                BluetoothDevice source = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (source == null) return;
                int transport = intent.getIntExtra("android.bluetooth.device.extra.TRANSPORT",
                    DaemonRecoveryPolicy.BT_TRANSPORT_AUTO);
                int deviceType = DaemonRecoveryPolicy.BT_DEVICE_TYPE_CLASSIC;
                try {
                    if (hasBluetoothPermissions()) {
                        deviceType = source.getType();
                    }
                } catch (SecurityException ignored) {}
                boolean classicAllowed = DaemonRecoveryPolicy.isClassicBluetoothAcl(transport, deviceType);
                BluetoothDevice selected = getSelectedDevice();
                boolean matchedSelected = selected != null
                    && selected.getAddress() != null
                    && selected.getAddress().equalsIgnoreCase(source.getAddress());
                String aclKind = BluetoothDevice.ACTION_ACL_CONNECTED.equals(action) ? "CONNECTED" : "DISCONNECTED";
                event("BT_ACL_EVENT",
                    "acl=" + aclKind
                        + " peer=" + formatDeviceSuffix(source)
                        + " transport=" + transport
                        + " deviceType=" + deviceType
                        + " classicAllowed=" + classicAllowed
                        + " matchedSelected=" + matchedSelected);
                // Digital-key / BLE-only ACL events must never trigger wake/connect side effects.
                if (!classicAllowed) {
                    return;
                }
                if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)) {
                    onClassicBluetoothAclConnected(source, transport, deviceType);
                }
            }
        }
    };

    private CarBridgeEngine(Context ctx) {
        this.appContext = ctx.getApplicationContext();
        CarDisplayController.init(this.appContext);
        AppPreferences.syncRuntimeOptions(this.appContext);
        CarPlayAccessibilityService.tryEnsureEnabledViaSecureSettings(this.appContext);
        this.reports = new ReportStore(this.appContext);
        BluetoothManager mgr = this.appContext.getSystemService(BluetoothManager.class);
        this.adapter = mgr == null ? null : mgr.getAdapter();

        CarDisplayController.addListener(this::scheduleNotify);
        CarDisplayController.setStopSessionCallback(() -> cancel("USER_STOP_FROM_CAR"));
        ShizukuClient.addListener(this::onShizukuUpdated);
        BuiltinAdbEngine.addListener(msg -> scheduleNotify());
        registerWifiAutoActivationCallback();
        BuiltinAdbEngine.maybeAutoActivateInBackground(this.appContext, false);

        IdentityProbe.wifiListener = (ssid, pass, sec, chan) -> main.post(() -> {
            BluetoothDevice activePeer = activeBootstrapPeer.get();
            if (activePeer == null) activePeer = getSelectedDevice();
            String activePeerAddr = activePeer != null ? activePeer.getAddress() : null;
            AppPreferences.saveVehicleWifiCredentials(appContext, activePeerAddr, ssid, pass);
            if (rtspProbeRunning) {
                if (busy) {
                    event("AUTO_BT_PREFLIGHT_WIFI_CONFIG_NOTED",
                        "Phase 2 前置蓝牙握手期间收到车载 Wi-Fi 凭证 (ssid="
                        + (ssid != null ? ssid : "unknown") + ")，跳过 Phase 1 弹窗并继续 RTSP 流程");
                }
                return;
            }
            try {
                ClipboardManager cb = (ClipboardManager) appContext.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cb != null) {
                    ClipData clip = ClipData.newPlainText("CarPlay WiFi Password", pass);
                    if (Build.VERSION.SDK_INT >= 33 && clip.getDescription() != null) {
                        PersistableBundle extras = new PersistableBundle();
                        extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
                        clip.getDescription().setExtras(extras);
                    }
                    cb.setPrimaryClip(clip);
                    showToast("车机 Wi-Fi 密码已复制到剪贴板");
                }
            } catch (Throwable ignored) {}

            WifiEndpointManager.WifiState ws = WifiEndpointManager.inspectWifi(appContext);
            if (ws.isConnected && TargetHostSelector.isLikelyCarHotspot(ws.ssid, ws.localIp, ws.gatewayIp, ssid)) {
                event("PHASE1_AUTO_HANDOFF_PHASE2",
                    "收到 0x5703 时手机已连接车载热点 (ip=" + ws.localIp + ")，自动保持蓝牙在线并切入 Phase 2 RTSP");
                setStatus("已获取车机热点凭证且 Wi-Fi (" + ws.localIp + ") 已在线，正在自动切入 Phase 2 RTSP...", StatusTone.OK);
                finishPhase1Early(null, true, true);
                return;
            }
            if (ssid != null && !ssid.trim().isEmpty()) {
                event("PHASE1_AUTO_HANDOFF_LOCAL_WIFI",
                    "已保存车载热点凭证 (ssid=" + ssid.trim() + ")；自动切入 Phase 2 调起无互联网专用 Wi-Fi 通道，保留手机 5G/4G 网络");
                setStatus("已获取车机热点凭证；正在调起无互联网专用 Wi-Fi 通道切入 Phase 2...", StatusTone.OK);
                finishPhase1Early(null, true, true);
                return;
            }
            setStatus("已获取车机 Wi-Fi 凭证 (SSID: " + ssid + ")；请在 ~24 秒窗口内连入热点", StatusTone.INFO);
            startPhase1WifiWatcher();
        });

        IntentFilter filter = new IntentFilter();
        filter.addAction(BluetoothDevice.ACTION_UUID);
        filter.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        filter.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
        filter.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
        if (Build.VERSION.SDK_INT >= 33) {
            this.appContext.registerReceiver(btReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            this.appContext.registerReceiver(btReceiver, filter);
        }

        if (hasBluetoothPermissions()) {
            refreshDevices();
        }
    }

    public static CarBridgeEngine getInstance(Context ctx) {
        CarBridgeEngine cur = instance;
        if (cur == null) {
            synchronized (CarBridgeEngine.class) {
                cur = instance;
                if (cur == null) {
                    cur = new CarBridgeEngine(ctx);
                    instance = cur;
                }
            }
        }
        return cur;
    }

    public void addListener(StateListener l) {
        if (l != null) listeners.addIfAbsent(l);
    }

    public void removeListener(StateListener l) {
        if (l != null) listeners.remove(l);
    }

    private void onShizukuUpdated() {
        boolean needUpgrade = CarDisplayController.isDaemonProtocolOutdated()
            && !CarDisplayController.isVirtualDisplaySessionMounted();
        if (ShizukuClient.isBinderAlive() && ShizukuClient.isPermissionGranted()
                && (!CarDisplayController.isDaemonConnected() || needUpgrade)) {
            ShizukuClient.spawnCarDisplayDaemon(appContext);
        }
        scheduleNotify();
    }

    private void registerWifiAutoActivationCallback() {
        try {
            ConnectivityManager cm = (ConnectivityManager) appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            NetworkRequest req = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build();
            cm.registerNetworkCallback(req, new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    if (isAutoConnectCoolingDown()) return;
                    boolean force = CarDisplayController.isDaemonProtocolOutdated();
                    BuiltinAdbEngine.maybeAutoActivateInBackground(appContext, force);
                }
            });
        } catch (Throwable ignored) {}
    }

    public Context getAppContext() {
        return appContext;
    }

    public boolean hasBluetoothPermissions() {
        return appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
            && appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
            && appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED;
    }

    public boolean isBluetoothEnabled() {
        return adapter != null && adapter.isEnabled();
    }

    public boolean hasBluetoothAdapter() {
        return adapter != null;
    }

    public boolean hasPairedRealCar() {
        if (!hasBluetoothPermissions() || adapter == null || !adapter.isEnabled()) return false;
        try {
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded != null) {
                for (BluetoothDevice d : bonded) {
                    if (d != null && d.getBondState() == BluetoothDevice.BOND_BONDED) {
                        return true;
                    }
                }
            }
        } catch (SecurityException | IllegalStateException ignored) {}
        return false;
    }

    public synchronized void refreshDevices() {
        devices.clear();
        if (adapter == null || !hasBluetoothPermissions()) {
            selectedDeviceAddress = null;
            scheduleNotify();
            return;
        }
        boolean hasKnownBmw = false;
        try {
            for (BluetoothDevice device : adapter.getBondedDevices()) {
                devices.add(device);
                if (VerifiedChannel.matches(device.getAddress())) {
                    hasKnownBmw = true;
                    AppPreferences.saveLastVerifiedPeer(appContext, device.getAddress());
                }
            }
        } catch (SecurityException ignored) {}
        if (!hasKnownBmw) {
            try {
                String savedPeer = AppPreferences.loadLastVerifiedPeer(appContext);
                if (devices.isEmpty() || !BluetoothTransport.UNBONDED_PLACEHOLDER_ADDRESS.equalsIgnoreCase(savedPeer)) {
                    devices.add(adapter.getRemoteDevice(savedPeer));
                }
            } catch (Exception ignored) {}
        }
        devices.sort((a, b) -> {
            boolean va = VerifiedChannel.matches(a.getAddress());
            boolean vb = VerifiedChannel.matches(b.getAddress());
            if (va != vb) return va ? -1 : 1;
            String sa = a.getName() == null ? "" : a.getName();
            String sb = b.getName() == null ? "" : b.getName();
            int nameCmp = sa.compareToIgnoreCase(sb);
            return nameCmp != 0 ? nameCmp : a.getAddress().compareToIgnoreCase(b.getAddress());
        });

        if (selectedDeviceAddress == null) {
            String remembered = AppPreferences.loadLastSelectedPeer(appContext);
            if (remembered != null) {
                for (BluetoothDevice d : devices) {
                    if (remembered.equalsIgnoreCase(d.getAddress())) {
                        selectedDeviceAddress = d.getAddress();
                        break;
                    }
                }
            }
        }
        BluetoothDevice current = getSelectedDeviceLocked();
        if (current == null && !devices.isEmpty()) {
            selectedDeviceAddress = devices.get(0).getAddress();
        }
        scheduleNotify();
    }

    public synchronized List<BluetoothDevice> getDevices() {
        return new ArrayList<>(devices);
    }

    public synchronized BluetoothDevice getSelectedDevice() {
        return getSelectedDeviceLocked();
    }

    private BluetoothDevice getSelectedDeviceLocked() {
        if (devices.isEmpty()) return null;
        if (selectedDeviceAddress != null) {
            for (BluetoothDevice d : devices) {
                if (selectedDeviceAddress.equalsIgnoreCase(d.getAddress())) return d;
            }
        }
        return devices.get(0);
    }

    public synchronized void selectDevice(BluetoothDevice device) {
        if (device != null) {
            selectedDeviceAddress = device.getAddress();
            AppPreferences.saveLastSelectedPeer(appContext, selectedDeviceAddress);
            if (VerifiedChannel.matches(selectedDeviceAddress)) {
                AppPreferences.saveLastVerifiedPeer(appContext, selectedDeviceAddress);
            }
            scheduleNotify();
        }
    }

    public String getSelectedHeadunitProfileId() {
        return AppPreferences.loadHeadunitProfileId(appContext);
    }

    public void setSelectedHeadunitProfileId(String profileId) {
        AppPreferences.saveHeadunitProfileId(appContext, profileId);
        scheduleNotify();
    }

    public HeadunitProfileRegistry.HeadunitProfile getEffectiveHeadunitProfile() {
        String prefId = AppPreferences.loadHeadunitProfileId(appContext);
        BluetoothDevice sel = getSelectedDevice();
        String btName = null;
        String btAddr = null;
        if (sel != null) {
            btAddr = sel.getAddress();
            try {
                if (hasBluetoothPermissions()) {
                    btName = sel.getName();
                }
            } catch (SecurityException ignored) {}
        }
        return HeadunitProfileRegistry.resolveForSelection(prefId, btName, btAddr);
    }

    public String formatDeviceTitle(BluetoothDevice device) {
        if (device == null) return "未选择车机";
        String name = null;
        try {
            name = hasBluetoothPermissions() ? device.getName() : null;
        } catch (SecurityException ignored) {}
        return (name == null || name.isEmpty() ? "车载设备" : name) + " · " + formatDeviceSuffix(device);
    }

    public static String formatDeviceSuffix(BluetoothDevice device) {
        if (device == null) return "--";
        String address = device.getAddress();
        return "**:**:**:**:" + address.substring(Math.max(0, address.length() - 5));
    }

    public boolean isBusy() { return busy; }
    public boolean isRtspProbeRunning() { return rtspProbeRunning; }
    public boolean isSessionActive() {
        return busy || rtspProbeRunning || heldTransport != null || CarDisplayController.isVirtualDisplayActive();
    }
    public boolean isWaitingInbound() {
        ProbeMode m = currentMode;
        return busy && m != null && (m.assisted() || m.incoming);
    }
    public boolean canManualAssist() { return busy && bootstrap != null; }
    public ProbeMode getCurrentMode() { return currentMode; }
    public OnboardingEvaluator.ConnectionPhase getPhase() { return phase; }
    public long getStreamingElapsedSec() {
        long start = streamingStartedElapsedMs;
        return (phase == OnboardingEvaluator.ConnectionPhase.STREAMING && start > 0L)
            ? Math.max(0L, (SystemClock.elapsedRealtime() - start) / 1000L)
            : -1L;
    }
    public String getStatusText() { return statusText; }
    public StatusTone getStatusTone() { return statusTone; }
    public String getVisibleLog() { return reports.visible(); }
    public boolean hasReport() { return reports.exists(); }
    public String getReportJson() { return reports.json(); }
    public String getReportFileName() { return reports.fileName(); }
    public String consumeToastHint() {
        String msg = toastHint;
        toastHint = null;
        return msg;
    }

    public boolean isLoopbackDebugConfigured() {
        return AppPreferences.isDeveloperModeEnabled(appContext)
            && WifiEndpointManager.isLoopbackHost(AppPreferences.loadDebugRtspHost(appContext));
    }

    public boolean isAutoConnectCoolingDown() {
        return DaemonRecoveryPolicy.isAutoConnectCoolingDown(
            lastManualDisconnectElapsedMs, SystemClock.elapsedRealtime());
    }

    public long getAutoConnectCooldownRemainingSec() {
        return DaemonRecoveryPolicy.remainingAutoConnectCooldownSec(
            lastManualDisconnectElapsedMs, SystemClock.elapsedRealtime());
    }

    /** Primary 1-tap connect entrypoint for the consumer Dashboard and quick button. */
    public void startPrimaryConnect(Activity host) {
        if (busy) return;
        lastManualDisconnectElapsedMs = 0L;
        autoResumeDispatchedForSession = false;
        AppPreferences.syncRuntimeOptions(appContext);
        if (AppPreferences.isDeveloperModeEnabled(appContext)
                && !AppPreferences.loadDebugRtspHost(appContext).isEmpty()) {
            probeWifiRtsp(host);
            return;
        }
        if (!bluetoothReady()) return;
        BluetoothDevice sel = getSelectedDevice();
        if (sel != null) {
            startProbe(host, ProbeMode.IAP2_ASSISTED_INCOMING_IDENTITY, false);
        } else {
            probeWifiRtsp(host);
        }
    }

    /** Starts a primary CarPlay connection without an Activity (Bluetooth ACL or Tasker intent). */
    public void startPrimaryConnectHeadless(String triggerSource) {
        Runnable launch = () -> {
            if (busy) return;
            event("AUTO_CONNECT_HEADLESS_START", "source=" + (triggerSource != null ? triggerSource : "unknown"));
            boolean vdEnabled = CarDisplayController.isVirtualDisplayModeEnabled();
            boolean daemonOn = CarDisplayController.isDaemonConnected();
            boolean daemonOutdated = CarDisplayController.isDaemonProtocolOutdated();
            if (vdEnabled && (!daemonOn || daemonOutdated) && BuiltinAdbEngine.isPaired(appContext)) {
                BuiltinAdbEngine.maybeAutoActivateInBackground(appContext, daemonOutdated);
            }
            startPrimaryConnect(null);
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            launch.run();
        } else {
            main.post(launch);
        }
    }

    /** Evaluates whether an incoming Classic Bluetooth ACL_CONNECTED event should trigger auto-connect. */
    public void onClassicBluetoothAclConnected(BluetoothDevice source, int transport, int deviceType) {
        if (source == null) return;
        boolean classicAllowed = DaemonRecoveryPolicy.isClassicBluetoothAcl(transport, deviceType);
        BluetoothDevice selected = getSelectedDevice();
        boolean matchedSelected = selected != null
            && selected.getAddress() != null
            && selected.getAddress().equalsIgnoreCase(source.getAddress());
        long nowMs = SystemClock.elapsedRealtime();
        if (!DaemonRecoveryPolicy.shouldTriggerAutoConnectOnAcl(
                AppPreferences.loadAutoConnectOnBt(appContext),
                classicAllowed,
                matchedSelected,
                busy,
                lastManualDisconnectElapsedMs,
                lastAutoConnectTriggerElapsedMs,
                nowMs)) {
            android.util.Log.i("CarBridgeAuto",
                "ACL skipped: enabled=" + AppPreferences.loadAutoConnectOnBt(appContext)
                    + " classic=" + classicAllowed
                    + " matched=" + matchedSelected
                    + " busy=" + busy
                    + " cooldown=" + isAutoConnectCoolingDown()
                    + " transport=" + transport
                    + " deviceType=" + deviceType);
            return;
        }
        lastAutoConnectTriggerElapsedMs = nowMs;
        event("AUTO_CONNECT_BT_TRIGGERED", "peer=" + formatDeviceSuffix(source));
        startPrimaryConnectHeadless("BT_ACL");
    }

    public boolean ensureShizukuOrSpawn(Activity host) {
        boolean needUpgrade = CarDisplayController.isDaemonProtocolOutdated()
            && !CarDisplayController.isVirtualDisplaySessionMounted();
        if (CarDisplayController.isDaemonConnected() && !needUpgrade) {
            showToast("独立车机虚拟屏引擎已就绪 (UID " + CarDisplayController.pingDaemonUid() + ")");
            scheduleNotify();
            return true;
        }
        if (ShizukuClient.isBinderAlive()) {
            if (ShizukuClient.isPermissionGranted() || ShizukuClient.checkSelfPermission()) {
                if (needUpgrade) {
                    CarDisplayController.shutdownDaemon();
                    try { Thread.sleep(150L); } catch (InterruptedException ignored) {}
                }
                boolean spawned = ShizukuClient.spawnCarDisplayDaemon(appContext);
                showToast(spawned
                    ? "正在通过 Shizuku 启动独立车机虚拟屏引擎..."
                    : "Shizuku 启动进程失败，请确认 Shizuku 运行中");
                main.postDelayed(this::scheduleNotify, 600L);
                return spawned;
            }
            ShizukuClient.requestPermission(1001);
            showToast("请在 Shizuku 弹窗中点击【始终允许】");
            return false;
        }
        return false;
    }

    private boolean bluetoothReady() {
        if (!hasBluetoothPermissions()) {
            setStatus("请先允许附近设备（蓝牙）权限", StatusTone.WARN);
            return false;
        }
        if (adapter == null) {
            setStatus("手机没有可用的蓝牙适配器", StatusTone.ERROR);
            return false;
        }
        if (!adapter.isEnabled()) {
            setStatus("请在系统设置中打开蓝牙", StatusTone.WARN);
            return false;
        }
        return true;
    }

    private void clearPhase1Watcher() {
        ScheduledFuture<?> w = phase1HandoffWatcher;
        if (w != null) {
            w.cancel(false);
            phase1HandoffWatcher = null;
        }
    }

    private void startPhase1WifiWatcher() {
        clearPhase1Watcher();
        final long wifiConfigAtMs = SystemClock.elapsedRealtime();
        phase1HandoffWatcher = timer.scheduleAtFixedRate(() -> {
            if (rtspProbeRunning || (SystemClock.elapsedRealtime() - wifiConfigAtMs > 22_000L)) {
                clearPhase1Watcher();
                return;
            }
            if (!busy && (heldTransport == null || !heldTransport.isConnected())) {
                clearPhase1Watcher();
                return;
            }
            if (isAutoConnectCoolingDown()) {
                clearPhase1Watcher();
                return;
            }
            try {
                WifiEndpointManager.WifiState pollWs = WifiEndpointManager.inspectWifi(appContext);
                BluetoothDevice curPeer = getSelectedDevice();
                String savedSsid = AppPreferences.loadVehicleWifiSsid(
                    appContext, curPeer != null ? curPeer.getAddress() : null);
                if (pollWs.isConnected && TargetHostSelector.isLikelyCarHotspot(
                        pollWs.ssid, pollWs.localIp, pollWs.gatewayIp, savedSsid)) {
                    clearPhase1Watcher();
                    final long elapsedMs = SystemClock.elapsedRealtime() - wifiConfigAtMs;
                    main.post(() -> {
                        if (rtspProbeRunning) return;
                        if (!busy && (heldTransport == null || !heldTransport.isConnected())) return;
                        event("PHASE1_WIFI_AUTO_PROMOTE_PHASE2",
                            "elapsed_since_5703_ms=" + elapsedMs + " ip=" + pollWs.localIp);
                        finishPhase1Early(null, true, true);
                    });
                }
            } catch (Throwable ignored) {}
        }, 500L, 500L, TimeUnit.MILLISECONDS);
    }

    private void begin(String mode, BluetoothDevice device, boolean active, int timeoutSeconds) {
        generation++;
        busy = true;
        reports.start(mode, device == null ? "" : formatDeviceSuffix(device), active);
        statusTone = StatusTone.INFO;
        event("START", "mode=" + mode + " timeout_seconds=" + timeoutSeconds);
        scheduleNotify();
    }

    private void event(String stage, String detail) {
        reports.event(stage, detail);
        scheduleNotify();
    }

    private void setStatus(String text, StatusTone tone) {
        statusText = text;
        statusTone = tone;
        scheduleNotify();
    }

    private void showToast(String msg) {
        toastHint = msg;
        main.post(() -> Toast.makeText(appContext, msg, Toast.LENGTH_SHORT).show());
    }

    private void scheduleNotify() {
        if (notifyScheduled) return;
        notifyScheduled = true;
        main.postDelayed(deferredNotify, 80L);
    }

    private void dispatchListeners() {
        main.removeCallbacks(deferredNotify);
        notifyScheduled = false;
        for (StateListener l : listeners) {
            try {
                l.onEngineStateChanged();
            } catch (Throwable ignored) {}
        }
    }

    public void triggerManualAssist() {
        if (!busy || bootstrap == null) {
            showToast("当前未在进行双向连接");
            return;
        }
        event("MANUAL_ASSIST_REQUESTED", "用户手动点击唤醒车机通道4");
        setStatus("正在手动唤醒车机通道4...", StatusTone.INFO);
        bootstrap.start();
    }

    private BluetoothDevice findBondedTargetDevice() {
        if (!hasBluetoothPermissions() || adapter == null || !adapter.isEnabled()) return null;
        try {
            BluetoothDevice sel = getSelectedDevice();
            if (sel != null && sel.getBondState() == BluetoothDevice.BOND_BONDED
                    && !BluetoothTransport.UNBONDED_PLACEHOLDER_ADDRESS.equalsIgnoreCase(sel.getAddress())) {
                return sel;
            }
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded != null) {
                for (BluetoothDevice d : bonded) {
                    if (d != null && VerifiedChannel.matches(d.getAddress())
                            && d.getBondState() == BluetoothDevice.BOND_BONDED) {
                        return d;
                    }
                }
            }
        } catch (SecurityException | IllegalStateException ignored) {}
        return null;
    }

    public void localCheck() {
        if (busy) return;
        begin("LOCAL_CHECK", null, false, 20);
        setStatus("正在检查本机组件及编码器...", StatusTone.INFO);
        final int ticket = generation;
        worker.execute(() -> {
            List<String[]> info = new ArrayList<>();
            try {
                final int[] parsed = {0};
                Iap2Inspector inspector = new Iap2Inspector();
                inspector.feed(Iap2Inspector.DETECTION, 6, new Iap2Inspector.Sink() {
                    public void marker() { parsed[0]++; }
                    public void frame(Iap2Inspector.Frame f) {}
                });
                info.add(new String[]{"PARSER_SELF_CHECK", parsed[0] == 1 ? "PASS: 探测序列解析" : "FAIL"});
                info.add(new String[]{"ERROR_CODE_SELF_CHECK", BluetoothErrors.selfCheck()});
                for (String pkg : new String[]{"com.oplus.ocar", "com.baidu.carlife.oppo"}) {
                    try {
                        android.content.pm.PackageInfo pi = appContext.getPackageManager().getPackageInfo(pkg, 0);
                        info.add(new String[]{"COMPONENT", pkg + " version=" + pi.versionName});
                    } catch (PackageManager.NameNotFoundException e) {
                        info.add(new String[]{"COMPONENT", pkg + " 对当前应用不可见"});
                    }
                }
                int count = 0;
                for (MediaCodecInfo codec : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                    if (!codec.isEncoder()) continue;
                    for (String type : codec.getSupportedTypes()) {
                        if (type.equalsIgnoreCase("video/avc")) {
                            count++;
                            info.add(new String[]{"H264_ENCODER", codec.getName() + " hardware=" + codec.isHardwareAccelerated()});
                        }
                    }
                }
                info.add(new String[]{"ENCODER_SUMMARY", "H264 encoders=" + count + "；枚举结果不是编码或投屏验收"});
                WifiEndpointManager.WifiState ws = WifiEndpointManager.inspectWifi(appContext);
                info.add(new String[]{"WIFI_STATE", "connected=" + ws.isConnected + " ssid=" + ws.ssid + " local_ip=" + ws.localIp + " gateway=" + ws.gatewayIp});
                main.post(() -> {
                    if (ticket != generation) return;
                    for (String[] entry : info) event(entry[0], entry[1]);
                    finish("LOCAL_CHECK_COMPLETE", "本机检查完成；到车旁后点击连接", StatusTone.OK);
                });
            } catch (Exception e) {
                postFailure(ticket, e);
            }
        });
    }

    public void fetchServices() {
        if (busy || !bluetoothReady()) return;
        BluetoothDevice device = getSelectedDevice();
        if (device == null) return;
        begin("SDP_QUERY", device, false, 20);
        setStatus("正在查询所选车机蓝牙服务...", StatusTone.INFO);
        sdpDevice = device;
        final int ticket = generation;
        sdpTimeout = () -> {
            if (ticket != generation || sdpDevice == null) return;
            sdpDevice = null;
            event("SDP_TIMEOUT", "20 秒内未收到结果；车机可能不在范围内或正在配对");
            finish("SDP_TIMEOUT", "服务查询超时，日志已保存", StatusTone.WARN);
        };
        main.postDelayed(sdpTimeout, 20_000L);
        try {
            if (!device.fetchUuidsWithSdp()) {
                main.removeCallbacks(sdpTimeout);
                sdpDevice = null;
                event("SDP_QUERY_FAILED", "系统未发起服务列表查询；请检查蓝牙是否连接或设备状态");
                finish("SDP_QUERY_FAILED", "未能查询服务列表", StatusTone.WARN);
            }
        } catch (SecurityException e) {
            main.removeCallbacks(sdpTimeout);
            sdpDevice = null;
            event("PERMISSION_DENIED", "缺少蓝牙查询权限");
            finish("PERMISSION_DENIED", "请允许附近设备权限", StatusTone.WARN);
        }
    }

    /**
     * Broadcasts CarPlay {@code PHONE_UUID} and 120s Bluetooth discoverability BEFORE the user pairs
     * from the BMW head unit, so newly paired or re-paired vehicles detect Apple CarPlay capability.
     */
    public void startPairNewVehicleBroadcast(Activity host) {
        if (busy || !bluetoothReady()) return;
        lastManualDisconnectElapsedMs = 0L;
        runBluetoothSession(host, null, ProbeMode.IAP2_ASSISTED_INCOMING_IDENTITY, false, true);
    }

    public void startProbe(Activity host, ProbeMode mode, boolean proactiveChecked) {
        if (busy || !bluetoothReady()) return;
        lastManualDisconnectElapsedMs = 0L;
        BluetoothDevice device = getSelectedDevice();
        if (device == null) {
            setStatus("请先配对并选择一辆无线 CarPlay 车机", StatusTone.WARN);
            return;
        }
        runBluetoothSession(host, device, mode, proactiveChecked, false);
    }

    private void runBluetoothSession(
            Activity host,
            BluetoothDevice device,
            ProbeMode mode,
            boolean proactiveChecked,
            boolean newVehicleBroadcast) {
        final HeadunitProfileRegistry.HeadunitProfile activeProfile = getEffectiveHeadunitProfile();
        final String brandLabel = activeProfile.brandName;
        final boolean enableOutboundAssist = mode.assisted() && activeProfile.allowOutboundIap2;
        final boolean registerMarkerUuid = activeProfile.registerCarPlayMarkerUuid
            || (newVehicleBroadcast && !activeProfile.isBmwFamily());
        boolean inbound = mode.incoming;
        boolean controlOnly = mode.controlOnly;
        boolean active = !controlOnly && !mode.assisted() && proactiveChecked;
        newVehiclePairingMode = newVehicleBroadcast;
        currentMode = mode;
        phase = newVehicleBroadcast
            ? OnboardingEvaluator.ConnectionPhase.WAITING_CAR_CONFIRM
            : OnboardingEvaluator.ConnectionPhase.CONNECTING_BT;
        begin(newVehicleBroadcast ? "CARPLAY_NEW_VEHICLE_PAIRING" : mode.reportName,
            device, enableOutboundAssist || active, mode.timeoutSeconds());
        event("HEADUNIT_PROFILE_ACTIVE", activeProfile.strategySummary()
            + " pref=" + AppPreferences.loadHeadunitProfileId(appContext)
            + " marker_sdp=" + registerMarkerUuid);
        CarPlaySessionService.start(appContext,
            newVehicleBroadcast
                ? ("CarPlay 蓝牙广播中，请在" + brandLabel + "车机搜索配对")
                : ("正在连接" + brandLabel + " CarPlay（息屏保持）"));

        if (inbound && (device == null || device.getBondState() != BluetoothDevice.BOND_BONDED) && host != null) {
            try {
                Intent discoverable = new Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE);
                discoverable.putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 120);
                host.startActivity(discoverable);
            } catch (Exception e) {
                event("DISCOVERABLE_REQUEST_FAILED", "exception=" + e.getClass().getSimpleName());
            }
        }

        if (newVehicleBroadcast) {
            setStatus("已开启 CarPlay 广播 (120秒)！" + activeProfile.pairingHint, StatusTone.INFO);
        } else {
            setStatus((enableOutboundAssist
                ? "正在自动探测并等待" + brandLabel + "车机接入"
                : inbound ? "等待所选" + brandLabel + "车机主动连接" : "正在连接所选" + brandLabel + "车机")
                + "，本次总限时 " + mode.timeoutSeconds() + " 秒", StatusTone.INFO);
        }

        final int ticket = generation;
        activeBootstrapPeer.set(device);
        final BluetoothTransport owned = new BluetoothTransport((stage, detail) -> postEvent(ticket, stage, detail));
        transport = owned;
        final AtomicBoolean token = new AtomicBoolean(false);
        canceled = token;
        final AtomicBoolean expired = new AtomicBoolean(false);
        final SessionSelection selection = new SessionSelection();
        final long endsAt = SystemClock.elapsedRealtime() + mode.timeoutSeconds() * 1000L;
        final AtomicLong btWifiRequestedAtMs = new AtomicLong(0L);
        final CountDownLatch inboundReaderDone = new CountDownLatch(1);
        final CountDownLatch assistReaderDone = new CountDownLatch(1);
        activeInboundDone = inboundReaderDone;
        activeAssistDone = assistReaderDone;

        final BluetoothTransport assistTransport = enableOutboundAssist
            ? new BluetoothTransport((stage, detail) -> postEvent(ticket, "ASSIST_" + stage, detail))
            : null;
        activeAssistTransport = assistTransport;
        final AtomicReference<ScheduledFuture<?>> assistScheduleRef = new AtomicReference<>();

        final AssistedBootstrap assist = enableOutboundAssist ? new AssistedBootstrap(new AssistedBootstrap.Work() {
            public String run(java.util.function.BooleanSupplier stopped, ProbeSession.Log log) throws Exception {
                try {
                    if (token.get() || stopped.getAsBoolean() || owned.isConnected()) return "CANCELED";
                    int maxAttempts = 3;
                    int attempts = 0;
                    while (!stopped.getAsBoolean() && !token.get() && !owned.isConnected()) {
                        attempts++;
                        long attemptStartMs = SystemClock.elapsedRealtime();
                        try {
                            if (owned.isConnected()) {
                                assistTransport.close();
                                return "INBOUND_ALREADY_CONNECTED";
                            }
                            BluetoothDevice targetPeer = activeBootstrapPeer.get();
                            BluetoothDevice effPeer = targetPeer != null ? targetPeer : device;
                            boolean isBmwCh4 = effPeer != null
                                && VerifiedChannel.matches(effPeer.getAddress())
                                && activeProfile.usesBmwVerifiedChannel4;
                            boolean useSdpFallback = !isBmwCh4 || (attempts == 2);
                            log.event("CONNECT_ATTEMPT", useSdpFallback
                                ? "正在向" + brandLabel + " iAP2 SDP 服务发送出站唤醒 (第 " + attempts + " 次)..."
                                : "正在向宝马通道4发送出站唤醒 (第 " + attempts + " 次)...");
                            BluetoothSocket socket = assistTransport.connectBootstrap(
                                adapter, effPeer, useSdpFallback);
                            log.event("RFCOMM_CONNECTED", "direction=outgoing；"
                                + (useSdpFallback ? "iAP2 SDP 通道" : "通道4") + "已连接，发起iAP2握手触发车机CarPlay");
                            String btSlot = HeadunitProfileRegistry.resolveHapPairingSlot(false, effPeer != null ? effPeer.getAddress() : null, activeProfile.id);
                            dev.carbridge.probe.domain.IdentityProbe.activeSessionDeviceUuid =
                                dev.carbridge.probe.domain.DeviceUuidSession.resolveForSlot(btSlot, null);
                            return LinkProbeSession.run(socket.getInputStream(), socket.getOutputStream(),
                                true, false, false, true,
                                () -> token.get() || stopped.getAsBoolean(),
                                (stage, detail) -> {
                                    if ("WIFI_REQUEST_SENT".equals(stage)) btWifiRequestedAtMs.set(SystemClock.elapsedRealtime());
                                    else if ("AUTH_SUCCEEDED_SENT".equals(stage)) btWifiRequestedAtMs.compareAndSet(0L, SystemClock.elapsedRealtime() + 1500L);
                                    log.event(stage, detail);
                                }, () -> {
                                    if (token.get() || stopped.getAsBoolean()) return false;
                                    postEvent(ticket, "ASSIST_TRIGGER_CONFIRMED", "direction=outgoing；出站 iAP2 握手成功，车机已激活；保持入站监听守候CarPlay连入");
                                    return true;
                                });
                        } catch (Exception e) {
                            long attemptElapsedMs = Math.max(0L, SystemClock.elapsedRealtime() - attemptStartMs);
                            if (owned.isConnected() || attempts >= maxAttempts || stopped.getAsBoolean() || token.get()) {
                                assistTransport.close();
                                log.event("ASSIST_KNOCK_IDLE", "出站唤醒已发送 " + attempts + " 次（车机冷启动中，由车机就绪后主动呼叫手机）；继续全力保持入站守候");
                                return "AWAITING_CAR_INBOUND";
                            }
                            assistTransport.resetSocket();
                            log.event("RETRY_WAIT", "exception=" + e.getClass().getSimpleName()
                                + " origin=" + ConnectionError.origin(e)
                                + " elapsed_ms=" + attemptElapsedMs
                                + "；出站唤醒未响应，2.5秒后重试第 " + (attempts + 1) + " 次唤醒车机");
                            try {
                                Thread.sleep(2500L);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                return "CANCELED";
                            }
                        }
                    }
                    return "CANCELED";
                } finally {
                    assistReaderDone.countDown();
                }
            }
            public void close() {
                ScheduledFuture<?> sf = assistScheduleRef.getAndSet(null);
                if (sf != null) sf.cancel(false);
                assistTransport.close();
            }
        }, (stage, detail) -> postEvent(ticket, stage, detail)) : null;

        bootstrap = assist;
        if (assist != null) {
            event("ASSIST_SCOPE", "入站CarPlay监听与" + brandLabel + "出站 iAP2 辅助触发并行；主动握手唤醒车机，入站监听守候车机接入CarPlay");
        } else if (mode.assisted()) {
            event("ASSIST_SCOPE", "当前车型 (" + activeProfile.displayName + ") 策略为纯被动入站守候（不主动发起出站 iAP2 抢占）");
        }
        deadline = timer.schedule(() -> {
            expired.set(true);
            token.set(true);
            owned.close();
            if (assist != null) assist.close();
        }, mode.timeoutSeconds(), TimeUnit.SECONDS);

        final String peerMacForWifi = device != null ? device.getAddress() : null;
        final String savedCarWifiSsid = AppPreferences.loadVehicleWifiSsid(appContext, peerMacForWifi);
        WifiEndpointManager.WifiState initWs = WifiEndpointManager.inspectWifi(appContext);
        final boolean wifiInitiallyConnected = initWs.isConnected
            && TargetHostSelector.isLikelyCarHotspot(initWs.ssid, initWs.localIp, initWs.gatewayIp, savedCarWifiSsid);
        event("PHASE1_WIFI_INITIAL_STATE",
            "connected=" + initWs.isConnected + " car_hotspot=" + wifiInitiallyConnected + " local_ip=" + initWs.localIp);

        if (mode.assisted() || inbound) {
            ticker = timer.scheduleAtFixedRate(() -> {
                if (!busy || ticket != generation) return;
                long elapsedSec = (SystemClock.elapsedRealtime() - (endsAt - mode.timeoutSeconds() * 1000L)) / 1000L;
                try {
                    WifiEndpointManager.WifiState ws = WifiEndpointManager.inspectWifi(appContext);
                    String latestSavedSsid = AppPreferences.loadVehicleWifiSsid(appContext, peerMacForWifi);
                    if (ws.isConnected && TargetHostSelector.isLikelyCarHotspot(
                            ws.ssid, ws.localIp, ws.gatewayIp, latestSavedSsid)) {
                        boolean btActive = owned.isConnected() || (assistTransport != null && assistTransport.isConnected());
                        long reqAt = btWifiRequestedAtMs.get();
                        long nowMs = SystemClock.elapsedRealtime();
                        if (!wifiInitiallyConnected) {
                            boolean authOrGrace = (!btActive && elapsedSec >= 12L)
                                || (btActive && ((reqAt > 0L && nowMs >= reqAt + 1500L) || elapsedSec >= 20L));
                            if (authOrGrace) {
                                main.post(() -> {
                                    if (!busy || ticket != generation) return;
                                    event("WIFI_DYNAMICALLY_DETECTED",
                                        "已动态检测到车载 Wi-Fi (SSID: " + ws.ssid + ", IP: " + ws.localIp + ")，自动结束 Phase 1 倒计时！");
                                    finishPhase1Early(null, false, true);
                                    setStatus("已自动检测到" + brandLabel + "车载 Wi-Fi (" + ws.ssid + ")！可立即进入 RTSP 投屏", StatusTone.OK);
                                });
                                return;
                            }
                        } else if (reqAt > 0L && nowMs >= reqAt + 3200L) {
                            main.post(() -> {
                                if (!busy || ticket != generation) return;
                                event("WIFI_WARM_HANDOFF_READY",
                                    "车载 Wi-Fi (" + ws.localIp + ") 已在线且蓝牙 iAP2 认证及无线交接请求已完成，保持蓝牙链路转入就绪态");
                                finishPhase1Early(null, false, true);
                                setStatus("蓝牙 iAP2 已激活且车载 Wi-Fi (" + ws.localIp + ") 已就绪", StatusTone.OK);
                            });
                            return;
                        }
                    }
                } catch (Throwable ignored) {}
                main.post(() -> {
                    if (!busy || ticket != generation) return;
                    if (newVehicleBroadcast) {
                        setStatus("CarPlay 蓝牙广播中，请在" + brandLabel + "中控搜索并配对本手机 (" + elapsedSec + "s / " + mode.timeoutSeconds() + "s)…", StatusTone.INFO);
                    } else if (phase == OnboardingEvaluator.ConnectionPhase.CONNECTING_BT) {
                        if (elapsedSec >= 12L) {
                            setStatus("正在唤醒并守候" + brandLabel + "连入 CarPlay (" + elapsedSec + "s / " + mode.timeoutSeconds() + "s) — 如未自动连入，可在车机轻点 CarPlay", StatusTone.INFO);
                        } else {
                            setStatus("正在守候" + brandLabel + "主动连入 CarPlay (" + elapsedSec + "s / " + mode.timeoutSeconds() + "s)…", StatusTone.INFO);
                        }
                    }
                });
            }, 1, 1, TimeUnit.SECONDS);
        }

        worker.execute(() -> {
            String result = "FAILED";
            String errPhase = inbound ? "ACCEPT" : "CONNECT";
            try {
                BluetoothSocket socket = inbound ? owned.listen(adapter, device, mode.acceptTimeoutMs(), mode.requestsIdentity(), registerMarkerUuid, () -> {
                    if (assist == null) return;
                    if (device != null && device.getBondState() == BluetoothDevice.BOND_BONDED) {
                        postEvent(ticket, "ASSIST_SCHEDULED", "设备已处于配对状态，3.5秒内优先等待车机主动连入，超时后启动出站 iAP2 辅助唤醒...");
                        ScheduledFuture<?> sf = timer.schedule(() -> {
                            if (!token.get() && !owned.isConnected()) assist.start();
                        }, 3500L, TimeUnit.MILLISECONDS);
                        assistScheduleRef.set(sf);
                    } else {
                        postEvent(ticket, "WAIT_PAIRING_BROADCAST", "已注册 CarPlay 广播与蓝牙可见性，等待" + brandLabel + "车机搜索配对");
                        main.post(() -> {
                            if (ticket == generation && busy) {
                                phase = OnboardingEvaluator.ConnectionPhase.WAITING_CAR_CONFIRM;
                                setStatus("请在" + brandLabel + "车机搜索本手机并确认 Apple CarPlay 配对", StatusTone.INFO);
                            }
                        });
                    }
                }) : owned.connect(adapter, device, mode);

                if (inbound && socket != null) {
                    ScheduledFuture<?> sf = assistScheduleRef.getAndSet(null);
                    if (sf != null) sf.cancel(false);
                    if (assist != null) assist.close();
                }

                if (inbound && newVehicleBroadcast && socket != null && socket.getRemoteDevice() != null) {
                    BluetoothDevice remote = socket.getRemoteDevice();
                    String rAddr = remote.getAddress();
                    if (rAddr != null && !rAddr.isEmpty()) {
                        selectedDeviceAddress = rAddr;
                        AppPreferences.saveLastSelectedPeer(appContext, rAddr);
                        AppPreferences.saveLastVerifiedPeer(appContext, rAddr);
                        main.post(this::refreshDevices);
                    }
                }

                if (controlOnly) {
                    postEvent(ticket, "CONTROL_CHANNEL_CONNECTED", "通用串口通道可连接；未读取或发送协议数据，不代表 CarPlay 可用");
                    result = "CONTROL_CHANNEL_CONNECTED";
                } else {
                    errPhase = "READ_IAP2";
                    postEvent(ticket, "RFCOMM_CONNECTED", "字节通道已建立 direction=" + (inbound ? "incoming" : "outgoing") + "；车机已接入CarPlay通道");
                    if (mode.negotiatesLink()) {
                        errPhase = "LINK_NEGOTIATION";
                        String btSlot = HeadunitProfileRegistry.resolveHapPairingSlot(false, peerMacForWifi, activeProfile.id);
                        dev.carbridge.probe.domain.IdentityProbe.activeSessionDeviceUuid =
                            dev.carbridge.probe.domain.DeviceUuidSession.resolveForSlot(btSlot, null);
                        result = LinkProbeSession.run(socket.getInputStream(), socket.getOutputStream(),
                            active, mode.observesAfterSync(), mode.requestsCertificate(), mode.requestsIdentity(),
                            mode.autoAccept(), Math.max(10_000L, endsAt - SystemClock.elapsedRealtime()), token::get,
                            (stage, detail) -> {
                                if ("WIFI_REQUEST_SENT".equals(stage)) btWifiRequestedAtMs.set(SystemClock.elapsedRealtime());
                                else if ("AUTH_SUCCEEDED_SENT".equals(stage)) btWifiRequestedAtMs.compareAndSet(0L, SystemClock.elapsedRealtime() + 1500L);
                                postEvent(ticket, stage, detail);
                                if ("WIFI_REQUEST_NO_RESPONSE".equals(stage) && !rtspProbeRunning
                                        && AppPreferences.hasSavedVehicleWifiCredentials(appContext, peerMacForWifi)) {
                                    main.post(() -> {
                                        if (!busy || ticket != generation || rtspProbeRunning) return;
                                        event("PHASE1_CACHED_WIFI_FALLBACK",
                                            "0x5702 重传后仍未收到 0x5703；检测到本地已缓存车载热点凭证，保持蓝牙在线切入 Phase 2 专用 Wi-Fi 通道");
                                        setStatus("车机未返回 0x5703，正在使用已保存车载热点凭证切入 Phase 2...", StatusTone.INFO);
                                        finishPhase1Early(null, true, true);
                                    });
                                }
                            }, () -> {
                                if (assist != null) assist.close();
                                if (token.get() || !selection.claim(SessionSelection.Direction.INCOMING)) return false;
                                postEvent(ticket, "SESSION_SELECTED", "direction=incoming；车机已接入CarPlay通道，锁定入站会话");
                                return true;
                            });
                    } else {
                        result = ProbeSession.run(socket.getInputStream(), socket.getOutputStream(), active, token::get,
                            (stage, detail) -> postEvent(ticket, stage, detail));
                    }
                }
                if (assist != null && !selection.incoming()) {
                    errPhase = "SELECTED_OUTGOING";
                    result = assist.awaitResult(endsAt - SystemClock.elapsedRealtime());
                    if (!selection.outgoing() || "AWAITING_CAR_INBOUND".equals(result)) {
                        result = "NO_SYNCHRONIZED_SESSION";
                    }
                }
            } catch (Exception e) {
                if (assist != null && !selection.incoming()) {
                    if (!token.get()) postEvent(ticket, "INBOUND_WAIT_TIMEOUT", BluetoothErrors.describe(errPhase, e));
                    try {
                        String assistResult = assist.awaitResult(Math.min(5000L, Math.max(1L, endsAt - SystemClock.elapsedRealtime())));
                        if (assistResult != null && !assistResult.isEmpty() && !"TIMEOUT".equals(assistResult)
                                && !"AWAITING_CAR_INBOUND".equals(assistResult)) {
                            selection.claim(SessionSelection.Direction.OUTGOING);
                            result = assistResult;
                            postEvent(ticket, "SESSION_FALLBACK_OUTGOING", "入站等待结束，记录通道4辅助结果: " + result);
                        } else {
                            result = "NO_SYNCHRONIZED_SESSION";
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        result = "CANCELED";
                    }
                } else if (!token.get()) {
                    postEvent(ticket, "CONNECTION_ERROR", BluetoothErrors.describe(errPhase, e));
                    postEvent(ticket, "ERROR_ORIGIN", ConnectionError.origin(e));
                }
            } finally {
                inboundReaderDone.countDown();
                if ("CARPLAY_WIFI_CONFIG_RECEIVED".equals(result) && !expired.get() && !token.get()) {
                    BluetoothTransport activeBt = null;
                    CountDownLatch doneLatch = inboundReaderDone;
                    if (owned.isConnected()) {
                        owned.closeServer();
                        activeBt = owned;
                    } else if (assistTransport != null && assistTransport.isConnected()) {
                        activeBt = assistTransport;
                        doneLatch = assistReaderDone;
                        if (assist != null) {
                            heldBootstrap = assist;
                            if (bootstrap == assist) bootstrap = null;
                        }
                    }
                    if (activeBt != null) {
                        if (heldTransport != null && heldTransport != activeBt) {
                            releaseHeldBluetooth();
                        }
                        heldTransport = activeBt;
                        if (transport == activeBt) transport = null;
                        attachStandbyAckIfConnected(activeBt, doneLatch);
                        postEvent(ticket, "BT_IAP2_HELD_ALIVE", "收到 0x5703 后保持蓝牙 RFCOMM 物理链路与后台 ACK 守候，供 Phase 2 协同握手");
                    }
                }
                if (assist != null && assist != heldBootstrap) assist.close();
                if (owned != heldTransport) owned.close();
                if (activeAssistTransport == assistTransport && assistTransport != heldTransport) activeAssistTransport = null;
                final String completed = expired.get() ? "TIMEOUT" : token.get() ? "CANCELED" : result;
                main.post(() -> {
                    if (ticket != generation) return;
                    event("ATTEMPT_END", completed);
                    finish(completed, summarizePhase1Outcome(completed),
                        "CARPLAY_WIFI_CONFIG_RECEIVED".equals(completed) ? StatusTone.OK
                            : ("CANCELED".equals(completed) ? StatusTone.INFO : StatusTone.WARN));
                });
            }
        });
    }

    private static String summarizePhase1Outcome(String completed) {
        if ("CARPLAY_WIFI_CONFIG_RECEIVED".equals(completed)) {
            return "收到车机 Wi-Fi 配置，正在接入 RTSP 投屏";
        }
        if ("CARPLAY_PROMPT_PENDING_OR_ACCEPTED".equals(completed)) {
            return "CarPlay 身份已接受，等待车机确认；日志已保存";
        }
        if (completed.startsWith("LINK_CONFIRMED_")) {
            return "同步已确认，后续观察结束：" + completed;
        }
        if ("LINK_ACK_RECEIVED".equals(completed)) {
            return "车机已确认 SYN，尚未完成认证或投屏";
        }
        if ("FIRST_FRAME".equals(completed)) {
            return "收到有效 iAP2 帧，尚未完成 CarPlay 握手";
        }
        return "测试结束：" + completed + "；日志已保存";
    }

    public void probeWifiRtsp(Activity host) {
        if (busy) return;
        lastManualDisconnectElapsedMs = 0L;
        clearPhase1Watcher();
        AppPreferences.syncRuntimeOptions(appContext);

        boolean devMode = AppPreferences.isDeveloperModeEnabled(appContext);
        String rawHost = devMode ? AppPreferences.loadDebugRtspHost(appContext).trim() : "";
        String rawMac = AppPreferences.loadControllerBtMac(appContext).trim();
        String normalizedMac = RtspRunState.normalizeControllerDeviceId(rawMac);
        final String controllerMac = (!rawMac.isEmpty() && normalizedMac != null) ? normalizedMac : null;
        if (!rawMac.isEmpty() && normalizedMac == null) {
            showToast("本机蓝牙 MAC 格式无效，本次改用默认标识");
        }

        final boolean btAlreadyHeld = heldTransport != null && heldTransport.isConnected();
        final boolean btIgnoredLoopback = btAlreadyHeld && WifiEndpointManager.isLoopbackHost(rawHost);
        final String hostOverride = (rawHost.isEmpty() || btIgnoredLoopback) ? null : rawHost;
        final boolean loopbackOverride = WifiEndpointManager.isLoopbackHost(hostOverride);

        final HeadunitProfileRegistry.HeadunitProfile activeProfile = getEffectiveHeadunitProfile();
        final BluetoothDevice selectedPeer = getSelectedDevice();
        final String peerMac = selectedPeer != null ? selectedPeer.getAddress() : null;
        final String savedCarWifiSsid = AppPreferences.loadVehicleWifiSsid(appContext, peerMac);
        final String savedCarWifiPass = AppPreferences.loadVehicleWifiPass(appContext, peerMac);

        WifiEndpointManager.WifiState state = WifiEndpointManager.inspectWifi(appContext);
        if (!loopbackOverride && !state.isConnected && savedCarWifiSsid.isEmpty()) {
            setStatus("请先连接车载 Wi-Fi 或先完成一次【一键连接 CarPlay】蓝牙唤醒", StatusTone.WARN);
            if (host != null && !host.isFinishing() && !host.isDestroyed()) {
                new AlertDialog.Builder(host)
                    .setTitle("未连接车载 Wi-Fi")
                    .setMessage("当前手机未连入车载热点。\n\n请先点击【一键连接 CarPlay】自动完成蓝牙握手并保存热点凭证；或前往系统【WLAN 设置】连接" + activeProfile.brandName + "车载热点。")
                    .setPositiveButton("打开 WLAN 设置", (d, w) -> host.startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS)))
                    .setNegativeButton("知道了", null)
                    .show();
            }
            return;
        }

        final BluetoothDevice autoBtPeer = (hostOverride != null || btAlreadyHeld) ? null : findBondedTargetDevice();
        rtspBtPreflightFallback = (hostOverride == null && !btAlreadyHeld && autoBtPeer == null);
        rtspProbeRunning = true;
        phase = autoBtPeer != null && !btAlreadyHeld
            ? OnboardingEvaluator.ConnectionPhase.CONNECTING_BT
            : OnboardingEvaluator.ConnectionPhase.CONNECTING_WIFI;

        boolean mirrorActive = ScreenCaptureService.hasActiveProjection();
        boolean vDisplayReady = CarDisplayController.shouldUseVirtualDisplay();
        int rtspTimeoutSeconds = (mirrorActive || vDisplayReady) ? 1800 : 300;
        begin("WIFI_RTSP_PROBE", autoBtPeer, autoBtPeer != null, rtspTimeoutSeconds);
        event("HEADUNIT_PROFILE_ACTIVE", activeProfile.strategySummary()
            + " pref=" + AppPreferences.loadHeadunitProfileId(appContext));
        CarPlaySessionService.start(appContext, loopbackOverride ? "正在连接本地测试台" : (activeProfile.brandName + " Wi-Fi CarPlay 连接中（息屏保持）"));

        if (btIgnoredLoopback) {
            event("RTSP_LOOPBACK_IGNORED_FOR_CAR_BT", "已连车机蓝牙并收到车机Wi-Fi交接，本次自动忽略遗留的调试地址 127.0.0.1");
        }
        event("SCREEN_MIRROR_PREF", "enabled=" + AppPreferences.loadMirrorPhoneScreen(appContext)
            + " active=" + mirrorActive + " vdisplay_ready=" + vDisplayReady
            + " force_landscape=" + ScreenCaptureService.isForceLandscapeEnabled()
            + " scale_mode=" + ScreenCaptureService.getRequestedScaleMode() + " timeout_s=" + rtspTimeoutSeconds);
        event("DIAG_ENV_PREFLIGHT",
            "btPerm=" + hasBluetoothPermissions()
                + " notifListener=" + CarMediaSessionTracker.isNotificationAccessEnabled(appContext)
                + " displayScaleMode=" + AppPreferences.loadDisplayScaleMode(appContext)
                + " gnssInject=" + AppPreferences.loadVehicleGnssInjection(appContext)
                + " audioMode=" + AppPreferences.playbackMode(appContext)
                + " nav101=" + AppPreferences.loadIndependentNavAudio(appContext)
                + " amapLink=(" + AmapLinkNavTracker.getDiagnosticSummary() + ")");

        final int ticket = generation;
        final AtomicBoolean token = new AtomicBoolean(false);
        canceled = token;

        if (hostOverride != null) {
            setStatus("正在连接调试测试台 RTSP (" + hostOverride + ":7000)...", StatusTone.INFO);
            event("RTSP_DEBUG_HOST_OVERRIDE", "target_host=" + hostOverride + " loopback=" + loopbackOverride + "；跳过自动蓝牙唤醒直接连接测试目标");
        } else if (btAlreadyHeld) {
            setStatus("正在连接" + activeProfile.brandName + " Wi-Fi RTSP...", StatusTone.INFO);
            event("BT_SESSION_HELD_DURING_RTSP", "蓝牙 iAP2 物理链路处于在线保持状态；车机处于受信任的 CarPlay 会话中");
        } else if (autoBtPeer != null) {
            setStatus("正在自动执行" + activeProfile.brandName + "前置蓝牙 CarPlay 唤醒握手 (1/2)...", StatusTone.INFO);
        } else {
            setStatus("正在连接车机 Wi-Fi RTSP...", StatusTone.INFO);
            event("BT_SESSION_STATE", "蓝牙链路未处于连接态且未找到已配对车机蓝牙设备 (纯 Wi-Fi RTSP 模式)");
        }

        Thread rtspThread = new Thread(() -> {
            String result = "FAILED";
            try {
                if (!btAlreadyHeld && autoBtPeer != null && !token.get()) {
                    runAutoBluetoothPreflight(ticket, autoBtPeer, activeProfile, token);
                }
                if (!token.get()) {
                    main.post(() -> {
                        if (ticket == generation && busy
                                && phase != OnboardingEvaluator.ConnectionPhase.STREAMING) {
                            phase = OnboardingEvaluator.ConnectionPhase.CONNECTING_WIFI;
                            scheduleNotify();
                        }
                    });
                    String effPeerMac = autoBtPeer != null ? autoBtPeer.getAddress() : peerMac;
                    String effSsid = AppPreferences.loadVehicleWifiSsid(appContext, effPeerMac);
                    String effPass = AppPreferences.loadVehicleWifiPass(appContext, effPeerMac);
                    if (effSsid.isEmpty()) {
                        effSsid = savedCarWifiSsid;
                        effPass = savedCarWifiPass;
                    }
                    result = WifiEndpointManager.probeRtsp(
                        appContext, hostOverride, 7000, controllerMac,
                        effSsid, effPass, effPeerMac, activeProfile,
                        token::get, (stage, detail) -> postEvent(ticket, stage, detail));
                } else {
                    result = "CANCELED";
                }
            } catch (Exception e) {
                postEvent(ticket, "WIFI_RTSP_EXCEPTION", "exception=" + e.getClass().getSimpleName());
            } finally {
                final String completed = token.get() ? "CANCELED" : result;
                main.post(() -> {
                    if (ticket != generation) return;
                    event("ATTEMPT_END", completed);
                    finish(completed,
                        "RTSP_HANDSHAKE_COMPLETE".equals(completed)
                            ? "车机 RTSP 控制面就绪"
                            : "连接已结束：" + completed,
                        "RTSP_HANDSHAKE_COMPLETE".equals(completed) ? StatusTone.OK : StatusTone.INFO);
                });
            }
        }, "CarBridge-Rtsp-Probe");
        rtspThread.setDaemon(true);
        rtspThread.start();
    }

    private void runAutoBluetoothPreflight(
            int ticket,
            BluetoothDevice carDevice,
            HeadunitProfileRegistry.HeadunitProfile activeProfile,
            AtomicBoolean token) {
        final HeadunitProfileRegistry.HeadunitProfile effProfile = activeProfile != null
            ? activeProfile : HeadunitProfileRegistry.bmwBaselineProfile();
        final boolean isBmwCh4 = carDevice != null
            && VerifiedChannel.matches(carDevice.getAddress())
            && effProfile.usesBmwVerifiedChannel4;
        postEvent(ticket, "AUTO_BT_PREFLIGHT_BEGIN", "peer=" + formatDeviceSuffix(carDevice)
            + " profile=" + effProfile.id + " outbound=" + effProfile.allowOutboundIap2
            + " accept_timeout_ms=20000；检测到蓝牙 iAP2 未激活，自动前置执行无线 CarPlay 唤醒与认证交接");
        final BluetoothTransport preInbound = new BluetoothTransport((s, d) -> postEvent(ticket, s, d));
        final BluetoothTransport preAssistBt = new BluetoothTransport((s, d) -> postEvent(ticket, "ASSIST_" + s, d));
        final AtomicBoolean assistRetained = new AtomicBoolean(false);
        final AtomicReference<ScheduledFuture<?>> preAssistScheduleRef = new AtomicReference<>();
        final SessionSelection preSelection = new SessionSelection();
        final AtomicBoolean preStop = new AtomicBoolean(false);
        final AtomicBoolean warmReady = new AtomicBoolean(false);
        final AtomicLong wifiReqAt = new AtomicLong(0L);
        final CountDownLatch inDone = new CountDownLatch(1);
        final CountDownLatch outDone = new CountDownLatch(1);
        final long startMs = SystemClock.elapsedRealtime();

        final AssistedBootstrap preAssist = new AssistedBootstrap(new AssistedBootstrap.Work() {
            public String run(java.util.function.BooleanSupplier stopped, ProbeSession.Log log) throws Exception {
                try {
                    if (token.get() || preStop.get() || stopped.getAsBoolean() || preInbound.isConnected()) return "CANCELED";
                    int maxAttempts = 2;
                    int attempts = 0;
                    while (!stopped.getAsBoolean() && !token.get() && !preStop.get() && !preInbound.isConnected()) {
                        attempts++;
                        long attemptStartMs = SystemClock.elapsedRealtime();
                        try {
                            if (preInbound.isConnected()) {
                                preAssistBt.close();
                                return "INBOUND_ALREADY_CONNECTED";
                            }
                            boolean useSdp = !isBmwCh4 || (attempts == 2);
                            log.event("CONNECT_ATTEMPT", "前置蓝牙唤醒"
                                + (useSdp ? (effProfile.brandName + " iAP2 SDP") : "宝马通道4")
                                + " (第 " + attempts + "/" + maxAttempts + " 次)...");
                            BluetoothSocket socket = preAssistBt.connectBootstrap(adapter, carDevice, useSdp);
                            log.event("RFCOMM_CONNECTED", "direction=outgoing；前置" + (useSdp ? "SDP通道" : "通道4") + "已连接，发起 iAP2 握手");
                            String btSlot = HeadunitProfileRegistry.resolveHapPairingSlot(false, carDevice != null ? carDevice.getAddress() : null, effProfile.id);
                            dev.carbridge.probe.domain.IdentityProbe.activeSessionDeviceUuid =
                                dev.carbridge.probe.domain.DeviceUuidSession.resolveForSlot(btSlot, null);
                            return LinkProbeSession.run(socket.getInputStream(), socket.getOutputStream(),
                                true, false, false, true, true, 18_000L,
                                () -> token.get() || preStop.get() || stopped.getAsBoolean(),
                                (stage, detail) -> {
                                    if ("WIFI_REQUEST_SENT".equals(stage)) wifiReqAt.compareAndSet(0L, SystemClock.elapsedRealtime());
                                    else if ("AUTH_SUCCEEDED_SENT".equals(stage)) wifiReqAt.compareAndSet(0L, SystemClock.elapsedRealtime() + 1500L);
                                    log.event(stage, detail);
                                }, () -> {
                                    if (token.get() || preStop.get() || stopped.getAsBoolean()) return false;
                                    if (!preSelection.claim(SessionSelection.Direction.OUTGOING)) return false;
                                    assistRetained.set(true);
                                    preInbound.closeServer();
                                    postEvent(ticket, "SESSION_SELECTED", "direction=outgoing；前置通道4已激活 CarPlay 并锁定会话");
                                    return true;
                                });
                        } catch (Exception e) {
                            long attemptElapsedMs = Math.max(0L, SystemClock.elapsedRealtime() - attemptStartMs);
                            if (preInbound.isConnected() || attempts >= maxAttempts || stopped.getAsBoolean() || token.get() || preStop.get()) {
                                preAssistBt.close();
                                log.event("ASSIST_KNOCK_IDLE", "前置出站唤醒结束 (" + attempts + " 次)，保持入站监听等待车机");
                                return "AWAITING_CAR_INBOUND";
                            }
                            preAssistBt.resetSocket();
                            log.event("RETRY_WAIT", "exception=" + e.getClass().getSimpleName()
                                + " origin=" + ConnectionError.origin(e)
                                + " elapsed_ms=" + attemptElapsedMs
                                + "；前置通道4未响应，3秒后重试第 " + (attempts + 1) + " 次");
                            try {
                                Thread.sleep(3000L);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                return "CANCELED";
                            }
                        }
                    }
                    return "CANCELED";
                } finally {
                    outDone.countDown();
                }
            }
            public void close() {
                ScheduledFuture<?> sf = preAssistScheduleRef.getAndSet(null);
                if (sf != null) sf.cancel(false);
                if (!assistRetained.get() || token.get()) preAssistBt.close();
            }
        }, (s, d) -> postEvent(ticket, s, d));

        synchronized (btStateLock) {
            if (token.get() || ticket != generation) {
                preAssist.close();
                preInbound.close();
                return;
            }
            transport = preInbound;
            bootstrap = preAssist;
            activeAssistTransport = preAssistBt;
        }

        final ScheduledFuture<?> watchdog = timer.scheduleAtFixedRate(() -> {
            if (token.get()) {
                preStop.set(true);
                preInbound.closeServer();
                assistRetained.set(false);
                preAssist.close();
                return;
            }
            long nowMs = SystemClock.elapsedRealtime();
            long reqAt = wifiReqAt.get();
            if (reqAt > 0L && nowMs - reqAt >= 2500L) {
                warmReady.set(true);
                preStop.set(true);
                preInbound.closeServer();
                return;
            }
            if (nowMs - startMs >= 22_000L) {
                preStop.set(true);
                preInbound.closeServer();
                if (reqAt > 0L) {
                    warmReady.set(true);
                } else {
                    preInbound.close();
                    assistRetained.set(false);
                    preAssist.close();
                }
            }
        }, 250, 250, TimeUnit.MILLISECONDS);

        String btRes = "FAILED";
        try {
            BluetoothSocket inSock = preInbound.listen(adapter, carDevice, 20_000, true, effProfile.registerCarPlayMarkerUuid, () -> {
                if (effProfile.allowOutboundIap2) {
                    postEvent(ticket, "AUTO_BT_PREFLIGHT_LISTENING", "已注册 PHONE_UUID 入站监听，800ms 后启动出站唤醒...");
                    ScheduledFuture<?> sf = timer.schedule(() -> {
                        if (!token.get() && !preStop.get() && !preInbound.isConnected()) preAssist.start();
                    }, 800L, TimeUnit.MILLISECONDS);
                    preAssistScheduleRef.set(sf);
                } else {
                    postEvent(ticket, "AUTO_BT_PREFLIGHT_LISTENING", "已注册 PHONE_UUID 入站监听，被动等待" + effProfile.brandName + "车机连入...");
                }
            });
            ScheduledFuture<?> sf = preAssistScheduleRef.getAndSet(null);
            if (sf != null) sf.cancel(false);
            preAssist.close();
            postEvent(ticket, "RFCOMM_CONNECTED", "direction=incoming；前置蓝牙 CarPlay 通道已连入");
            String btSlot = HeadunitProfileRegistry.resolveHapPairingSlot(false, carDevice != null ? carDevice.getAddress() : null, effProfile.id);
            dev.carbridge.probe.domain.IdentityProbe.activeSessionDeviceUuid =
                dev.carbridge.probe.domain.DeviceUuidSession.resolveForSlot(btSlot, null);
            btRes = LinkProbeSession.run(inSock.getInputStream(), inSock.getOutputStream(),
                false, false, false, true, true, 18_000L,
                () -> token.get() || preStop.get(),
                (stage, detail) -> {
                    if ("WIFI_REQUEST_SENT".equals(stage)) wifiReqAt.compareAndSet(0L, SystemClock.elapsedRealtime());
                    else if ("AUTH_SUCCEEDED_SENT".equals(stage)) wifiReqAt.compareAndSet(0L, SystemClock.elapsedRealtime() + 1500L);
                    postEvent(ticket, stage, detail);
                }, () -> {
                    if (token.get() || preStop.get()) return false;
                    if (!preSelection.claim(SessionSelection.Direction.INCOMING)) return false;
                    assistRetained.set(false);
                    preAssist.close();
                    postEvent(ticket, "SESSION_SELECTED", "direction=incoming；前置蓝牙锁定入站 CarPlay 会话");
                    return true;
                });
        } catch (Exception e) {
            if (!token.get() && !preSelection.incoming()) {
                if (!preSelection.outgoing()) {
                    postEvent(ticket, "AUTO_BT_INBOUND_END", BluetoothErrors.describe("PREFLIGHT_ACCEPT", e));
                }
                long rem = Math.max(1L, 22_000L - (SystemClock.elapsedRealtime() - startMs));
                if (preSelection.outgoing() || rem > 100L) {
                    try {
                        String assistRes = preAssist.awaitResult(Math.min(rem, 18_000L));
                        if (assistRes != null && !assistRes.isEmpty() && !"TIMEOUT".equals(assistRes)
                                && !"CANCELED".equals(assistRes) && !"AWAITING_CAR_INBOUND".equals(assistRes)) {
                            btRes = assistRes;
                        } else if (warmReady.get()) {
                            btRes = "WARM_HANDOFF_0x5702";
                        }
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        btRes = "CANCELED";
                    }
                }
            } else if (!token.get()) {
                postEvent(ticket, "AUTO_BT_PREFLIGHT_WARN", BluetoothErrors.describe("PREFLIGHT_IAP2", e));
            }
        } finally {
            watchdog.cancel(false);
            inDone.countDown();
            if (!preSelection.outgoing() || !preAssistBt.isConnected() || token.get()) {
                assistRetained.set(false);
                preAssist.close();
            }
        }

        if (preStop.get() && warmReady.get() && ("CANCELED".equals(btRes) || "FAILED".equals(btRes))) {
            btRes = "WARM_HANDOFF_0x5702";
        }

        BluetoothTransport activeBt = null;
        CountDownLatch winnerDone = inDone;
        if (preInbound.isConnected()) {
            preInbound.closeServer();
            activeBt = preInbound;
            winnerDone = inDone;
        } else if (preAssistBt.isConnected() && assistRetained.get()) {
            activeBt = preAssistBt;
            winnerDone = outDone;
        }

        boolean handoffOk = !token.get() && activeBt != null && activeBt.isConnected()
            && ("CARPLAY_WIFI_CONFIG_RECEIVED".equals(btRes) || warmReady.get() || wifiReqAt.get() > 0L);
        boolean promoted = false;
        synchronized (btStateLock) {
            if (transport == preInbound) transport = null;
            if (bootstrap == preAssist) bootstrap = null;
            if (activeAssistTransport == preAssistBt) activeAssistTransport = null;
            if (handoffOk && !token.get() && ticket == generation) {
                releaseHeldBluetooth();
                heldTransport = activeBt;
                if (activeBt == preAssistBt) heldBootstrap = preAssist;
                attachStandbyAckIfConnected(activeBt, winnerDone);
                promoted = true;
            }
        }

        if (promoted) {
            if (activeBt != preInbound) preInbound.close();
            if (activeBt != preAssistBt) {
                assistRetained.set(false);
                preAssist.close();
            }
            rtspBtPreflightFallback = false;
            postEvent(ticket, "BT_SESSION_HELD_DURING_RTSP",
                "Phase 2 自动前置蓝牙 iAP2 握手完成 (result="
                + (warmReady.get() ? "WARM_HANDOFF_0x5702" : btRes)
                + ")，保持蓝牙物理链路与后台 ACK 在线进入 Wi-Fi RTSP");
            main.post(() -> {
                if (ticket == generation && busy) {
                    phase = OnboardingEvaluator.ConnectionPhase.CONNECTING_WIFI;
                    setStatus("蓝牙 CarPlay 唤醒已完成 (2/2)！正在连接车机 Wi-Fi RTSP (7000)...", StatusTone.INFO);
                }
            });
            try {
                Thread.sleep(350L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        } else {
            assistRetained.set(false);
            preAssist.close();
            preInbound.close();
            rtspBtPreflightFallback = true;
            if (!token.get()) {
                postEvent(ticket, "AUTO_BT_PREFLIGHT_FALLBACK",
                    "result=" + btRes + "；前置蓝牙唤醒未在时限内完成，继续执行 Wi-Fi RTSP 探测");
                main.post(() -> {
                    if (ticket == generation && busy) {
                        phase = OnboardingEvaluator.ConnectionPhase.CONNECTING_WIFI;
                        setStatus("⚠ 前置蓝牙未响应（纯 Wi-Fi 回退）；若车机未切屏请停止后重按一键连接", StatusTone.WARN);
                    }
                });
            }
        }
    }

    private void postEvent(int ticket, String stage, String detail) {
        main.post(() -> {
            if (ticket != generation || !busy) return;
            event(stage, detail);
            if ("CARPLAY_MODE_HINT".equals(stage)) {
                phase = OnboardingEvaluator.ConnectionPhase.WAITING_CAR_CONFIRM;
                setStatus("⚠ 请在车机【移动设备】将该手机切换为 Apple CarPlay（当前仍在原生车机模式）", StatusTone.WARN);
                showToast("请在车机移动设备中切换为 Apple CarPlay");
            } else if ("WIFI_LOCAL_ONLY_REQUESTED".equals(stage)) {
                phase = OnboardingEvaluator.ConnectionPhase.CONNECTING_WIFI;
                setStatus("请在系统弹窗点击【连接】，建立无互联网专用通道（保持 5G/4G 上网）", StatusTone.INFO);
            } else if ("WIFI_LOCAL_ONLY_AVAILABLE".equals(stage)) {
                phase = OnboardingEvaluator.ConnectionPhase.CONNECTING_WIFI;
                setStatus("已连入专用车载 Wi-Fi（5G/4G 上网保留），正在建立 AirPlay 画面通道...", StatusTone.OK);
            } else if ("RTSP_CONNECTED".equals(stage)) {
                phase = OnboardingEvaluator.ConnectionPhase.CONNECTING_WIFI;
                setStatus("RTSP 已连接，正在协商高清车机屏幕参数与加密密钥...", StatusTone.INFO);
            } else if ("PAIR_VERIFY_OK".equals(stage) || "RTSP_PAIR_VERIFY_OK".equals(stage)) {
                setStatus("CarPlay 加密会话密钥验证通过！正在完成投屏通道准备...", StatusTone.OK);
            } else if ("RTSP_M1_SETUP_OK".equals(stage)) {
                if (rtspBtPreflightFallback) {
                    setStatus("⚠ 纯 Wi-Fi 回退就绪，建议停止后重按【一键连接 CarPlay】以自动唤醒车机", StatusTone.WARN);
                } else {
                    setStatus("✅ 蓝牙 + 无线通道就绪！请在车机点击【Apple CarPlay】图标", StatusTone.OK);
                }
            } else if ("RTSP_REQUEST_UI_RECEIVED".equals(stage)) {
                phase = OnboardingEvaluator.ConnectionPhase.STREAMING;
                if (streamingStartedElapsedMs == 0L) {
                    streamingStartedElapsedMs = SystemClock.elapsedRealtime();
                }
                setStatus("🎬 已收到车机 CarPlay 请求，正在启动独立虚拟屏推流...", StatusTone.INFO);
            } else if ("VIDEO_ENCRYPTED_FRAME_SENT".equals(stage)) {
                phase = OnboardingEvaluator.ConnectionPhase.STREAMING;
                if (streamingStartedElapsedMs == 0L) {
                    streamingStartedElapsedMs = SystemClock.elapsedRealtime();
                }
                setStatus("📺 正在向车机推送 CarPlay 加密视频与音频流", StatusTone.OK);
                CarPlaySessionService.updateStatus(
                    appContext, "车机独立虚拟屏推流中 · 支持熄屏保持",
                    CarDisplayController.isVirtualDisplayActive());
                if (!autoResumeDispatchedForSession && AppPreferences.loadAutoResumeMusic(appContext)) {
                    autoResumeDispatchedForSession = true;
                    final int resumeTicket = ticket;
                    main.postDelayed(() -> {
                        if (resumeTicket != generation || !busy
                                || phase != OnboardingEvaluator.ConnectionPhase.STREAMING) {
                            return;
                        }
                        new Thread(() -> {
                            String route = CarMediaSessionTracker.autoResumePlayback(appContext);
                            event("AUTO_RESUME_MUSIC_DISPATCHED", "route=" + route);
                        }, "CarBridge-AutoResumeMusic").start();
                    }, DaemonRecoveryPolicy.AUTO_RESUME_MUSIC_DELAY_MS);
                }
            }
        });
    }

    private void postFailure(int ticket, Exception e) {
        String kind = e.getClass().getSimpleName();
        main.post(() -> {
            if (ticket != generation) return;
            event("ERROR", "exception=" + kind);
            finish("FAILED", "连接未完成（" + kind + "），诊断日志已保存", StatusTone.ERROR);
        });
    }

    public void finishPhase1Early(Activity host, boolean launchRtsp, boolean keepBluetooth) {
        clearPhase1Watcher();
        if (!busy) {
            if (!keepBluetooth) releaseHeldBluetooth();
            if (launchRtsp) probeWifiRtsp(host);
            return;
        }
        generation++;
        currentMode = null;
        if (!keepBluetooth) {
            if (canceled != null) canceled.set(true);
            if (transport != null) { transport.close(); transport = null; }
            if (bootstrap != null) { bootstrap.close(); bootstrap = null; }
            activeAssistTransport = null;
            releaseHeldBluetooth();
            event("EARLY_FINISH", "已确认车机连接或车载 Wi-Fi 就绪，已释放 Phase 1 蓝牙连接");
        } else {
            BluetoothTransport candidateBt = null;
            CountDownLatch readerLatch = activeInboundDone;
            if (transport != null && transport.isConnected()) {
                transport.closeServer();
                candidateBt = transport;
                transport = null;
                readerLatch = activeInboundDone;
            }
            if (candidateBt == null && activeAssistTransport != null && activeAssistTransport.isConnected()) {
                candidateBt = activeAssistTransport;
                readerLatch = activeAssistDone;
            }
            boolean startStandby = false;
            if (candidateBt != null) {
                if (heldTransport != null && heldTransport != candidateBt) {
                    releaseHeldBluetooth();
                }
                heldTransport = candidateBt;
                if (candidateBt == activeAssistTransport && bootstrap != null) {
                    heldBootstrap = bootstrap;
                } else if (bootstrap != null) {
                    bootstrap.close();
                }
                startStandby = true;
            } else if (bootstrap != null) {
                bootstrap.close();
            }
            bootstrap = null;
            activeAssistTransport = null;
            if (canceled != null) canceled.set(true);
            if (startStandby) {
                attachStandbyAckIfConnected(candidateBt, readerLatch);
            }
            event("EARLY_FINISH_HOLD_BT", heldTransport != null && heldTransport.isConnected()
                ? "保持已连通蓝牙 iAP2 物理链路及后台 ACK 在线，释放监听套接字并进入 Phase 2"
                : "车载 Wi-Fi 已就绪（蓝牙尚未建立活动连接），已释放入站监听与唤醒线程");
        }
        finish("CARPLAY_WIFI_CONFIG_RECEIVED",
            keepBluetooth ? "蓝牙已就绪；正在切入车机 Wi-Fi RTSP..." : "已提前结束蓝牙等待；正在切入 RTSP...",
            StatusTone.OK);
        if (launchRtsp) {
            main.postDelayed(() -> probeWifiRtsp(host), 150L);
        }
    }

    public void cancel(String reason) {
        clearPhase1Watcher();
        boolean wasBusy = busy;
        boolean wasConnectedOrStreaming = phase == OnboardingEvaluator.ConnectionPhase.STREAMING
            || streamingStartedElapsedMs > 0L
            || heldTransport != null
            || rtspProbeRunning
            || CarDisplayController.isVirtualDisplayActive();
        if (!wasBusy && heldTransport == null && heldBootstrap == null
                && !CarDisplayController.isVirtualDisplayActive()) {
            return;
        }
        final BluetoothTransport oldTransport;
        final AssistedBootstrap oldBootstrap;
        final BluetoothTransport oldHeldTransport;
        final AssistedBootstrap oldHeldBootstrap;
        final AtomicBoolean oldHeldStop;
        synchronized (btStateLock) {
            generation++;
            autoResumeDispatchedForSession = false;
            newVehiclePairingMode = false;
            currentMode = null;
            if (canceled != null) canceled.set(true);
            oldTransport = transport; transport = null;
            oldBootstrap = bootstrap; bootstrap = null;
            activeAssistTransport = null;
            oldHeldStop = heldBtStandbyStop; heldBtStandbyStop = null;
            if (oldHeldStop != null) oldHeldStop.set(true);
            oldHeldBootstrap = heldBootstrap; heldBootstrap = null;
            oldHeldTransport = heldTransport; heldTransport = null;
        }
        if (sdpTimeout != null) main.removeCallbacks(sdpTimeout);
        sdpDevice = null;
        if (DaemonRecoveryPolicy.shouldSetManualDisconnectCooldown(reason, wasConnectedOrStreaming)) {
            lastManualDisconnectElapsedMs = SystemClock.elapsedRealtime();
            if (wasBusy) {
                event("MANUAL_DISCONNECT_COOLDOWN_SET",
                    "cooldownSec=" + (DaemonRecoveryPolicy.MANUAL_DISCONNECT_COOLDOWN_MS / 1000L));
            }
        } else if (DaemonRecoveryPolicy.isManualDisconnectReason(reason) && wasBusy) {
            event("MANUAL_DISCONNECT_COOLDOWN_SKIPPED", "reason=phase1_not_connected");
        }
        if (wasBusy) {
            event("CANCELED", reason);
            finish(reason, "投屏已停止", StatusTone.INFO, oldTransport, oldBootstrap, oldHeldTransport, oldHeldBootstrap);
        } else {
            final int teardownGen = generation;
            streamingStartedElapsedMs = 0L;
            phase = OnboardingEvaluator.ConnectionPhase.IDLE;
            setStatus("已停止投屏并释放蓝牙链路", StatusTone.INFO);
            teardownExec.execute(() -> {
                closeQuietly(oldTransport, oldBootstrap, oldHeldTransport, oldHeldBootstrap);
                if (teardownGen != generation) return;
                CarDisplayController.detachAndRelease(null);
                if (teardownGen != generation) return;
                CarPlayAccessibilityService.setForceLandscape(false, null);
                ScreenCaptureService.stopCapture(appContext);
                CarPlaySessionService.stop(appContext);
            });
        }
    }

    private static void closeQuietly(
            BluetoothTransport t1,
            AssistedBootstrap b1,
            BluetoothTransport t2,
            AssistedBootstrap b2) {
        if (b1 != null) { try { b1.close(); } catch (Throwable ignored) {} }
        if (t1 != null) { try { t1.close(); } catch (Throwable ignored) {} }
        if (b2 != null && b2 != b1) { try { b2.close(); } catch (Throwable ignored) {} }
        if (t2 != null && t2 != t1) { try { t2.close(); } catch (Throwable ignored) {} }
    }

    private void finish(String result, String message, StatusTone tone) {
        finish(result, message, tone, null, null, null, null);
    }

    private void finish(
            String result,
            String message,
            StatusTone tone,
            BluetoothTransport preDetachedTransport,
            AssistedBootstrap preDetachedBootstrap,
            BluetoothTransport preDetachedHeldTransport,
            AssistedBootstrap preDetachedHeldBootstrap) {
        if (ticker != null) { ticker.cancel(false); ticker = null; }
        if (deadline != null) { deadline.cancel(false); deadline = null; }
        boolean isWifiHandoff = "CARPLAY_WIFI_CONFIG_RECEIVED".equals(result);
        final BluetoothTransport oldTransport;
        final AssistedBootstrap oldBootstrap;
        final BluetoothTransport oldHeldTransport;
        final AssistedBootstrap oldHeldBootstrap;
        if (!isWifiHandoff) {
            synchronized (btStateLock) {
                oldTransport = transport != null ? transport : preDetachedTransport;
                transport = null;
                oldBootstrap = bootstrap != null ? bootstrap : preDetachedBootstrap;
                bootstrap = null;
                activeAssistTransport = null;
                AtomicBoolean stopFlag = heldBtStandbyStop;
                heldBtStandbyStop = null;
                if (stopFlag != null) stopFlag.set(true);
                oldHeldBootstrap = heldBootstrap != null ? heldBootstrap : preDetachedHeldBootstrap;
                heldBootstrap = null;
                oldHeldTransport = heldTransport != null ? heldTransport : preDetachedHeldTransport;
                heldTransport = null;
            }
            streamingStartedElapsedMs = 0L;
            phase = OnboardingEvaluator.ConnectionPhase.IDLE;
        } else {
            oldTransport = (transport != null && transport != heldTransport) ? transport : null;
            transport = null;
            oldBootstrap = (bootstrap != null && bootstrap != heldBootstrap) ? bootstrap : null;
            bootstrap = null;
            if (activeAssistTransport != null && activeAssistTransport != heldTransport) activeAssistTransport = null;
            oldHeldTransport = null;
            oldHeldBootstrap = null;
            phase = OnboardingEvaluator.ConnectionPhase.CONNECTING_WIFI;
        }
        activeInboundDone = null;
        activeAssistDone = null;
        newVehiclePairingMode = false;
        currentMode = null;
        final int teardownGen = generation;
        rtspProbeRunning = false;
        rtspBtPreflightFallback = false;
        busy = false;
        setStatus(message, tone);
        if (!isWifiHandoff) {
            teardownExec.execute(() -> {
                closeQuietly(oldTransport, oldBootstrap, oldHeldTransport, oldHeldBootstrap);
                if (teardownGen != generation) return;
                ProbeSession.Log asyncDisconnectLog = (stage, detail) -> {
                    if (teardownGen == generation) {
                        reports.event(stage, detail);
                    }
                };
                CarDisplayController.detachAndRelease(asyncDisconnectLog);
                if (teardownGen != generation) return;
                CarPlayAccessibilityService.setForceLandscape(false, null);
                ScreenCaptureService.stopCapture(appContext);
                CarPlaySessionService.stop(appContext);
                if (teardownGen == generation) {
                    reports.finish(result);
                }
            });
        } else {
            closeQuietly(oldTransport, oldBootstrap, null, null);
            if (teardownGen == generation) {
                reports.finish(result);
            }
        }
    }

    private void releaseHeldBluetooth() {
        AtomicBoolean stopFlag = heldBtStandbyStop;
        heldBtStandbyStop = null;
        if (stopFlag != null) stopFlag.set(true);
        if (heldBootstrap != null) { heldBootstrap.close(); heldBootstrap = null; }
        if (heldTransport != null) { heldTransport.close(); heldTransport = null; }
    }

    private void attachStandbyAckIfConnected(BluetoothTransport bt, CountDownLatch priorReaderDone) {
        if (bt == null || !bt.isConnected()) return;
        BluetoothSocket sock = bt.currentSocket();
        if (sock == null) return;
        AtomicBoolean prevStop = heldBtStandbyStop;
        if (prevStop != null) prevStop.set(true);
        AtomicBoolean stopFlag = new AtomicBoolean(false);
        heldBtStandbyStop = stopFlag;
        try {
            IdentityProbe.startStandbyAckLoop(
                sock.getInputStream(), sock.getOutputStream(), priorReaderDone,
                stopFlag::get,
                (st, dt) -> main.post(() -> {
                    reports.event(st, dt);
                    if (rtspProbeRunning && busy
                            && "BT_STANDBY_FRAME_ACKED".equals(st)
                            && dt != null && dt.contains("0xAE02")) {
                        setStatus("⏱ 车机已下发 0xAE02（约 24.6s 窗口已到）；若屏幕未切换，请停止后重测", StatusTone.WARN);
                    } else {
                        scheduleNotify();
                    }
                }));
        } catch (Exception ignored) {
            stopFlag.set(true);
        }
    }
}
