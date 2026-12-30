// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.hardware.display.DisplayManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Display;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import dev.carbridge.probe.MainActivity;
import dev.carbridge.probe.domain.DaemonRecoveryPolicy;
import dev.carbridge.probe.domain.HeadlessScreenState;

/**
 * Foreground keepalive service for CarPlay Bluetooth/Wi-Fi sessions and the independent
 * {@code VirtualDisplay}. Holds {@link PowerManager#PARTIAL_WAKE_LOCK} and a low-latency
 * {@link WifiManager.WifiLock} so video/audio streaming keeps running smoothly when the phone screen
 * turns off.
 */
public final class CarPlaySessionService extends Service {

    public static final String ACTION_START = "dev.carbridge.probe.SESSION_START";
    public static final String ACTION_UPDATE = "dev.carbridge.probe.SESSION_UPDATE";
    public static final String ACTION_STOP = "dev.carbridge.probe.SESSION_STOP";
    public static final String ACTION_STOP_SESSION = "dev.carbridge.probe.SESSION_STOP_FROM_NOTIF";
    public static final String ACTION_TOGGLE_PHONE_SCREEN = "dev.carbridge.probe.TOGGLE_PHONE_SCREEN";
    public static final String ACTION_REFRESH_DISPLAY = "dev.carbridge.probe.REFRESH_DISPLAY";
    public static final String EXTRA_STATUS_TEXT = "status_text";
    public static final String EXTRA_KEEP_DISPLAY_AWAKE = "keep_display_awake";

    private static final String CHANNEL_ID = "carbridge_session";
    private static final int NOTIFICATION_ID = 4202;
    private static final long LOCKSCREEN_VD_KEEPALIVE_MS = 4000L;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable lockscreenVdKeepAliveTask = new Runnable() {
        @Override
        public void run() {
            // Only pulse keepalive on an independent display group; pulsing KEYCODE_UNKNOWN on
            // shared DisplayGroup 0 wakes Display 0 and causes phone screen flashes.
            if (!sPhysicalScreenOff || !independentPowerGroupMode || !CarDisplayController.isVirtualDisplayActive()) {
                return;
            }
            CarDisplayController.injectKeepAliveKeyOnDisplay();
            mainHandler.postDelayed(this, LOCKSCREEN_VD_KEEPALIVE_MS);
        }
    };
    private final HeadlessScreenState screenState = new HeadlessScreenState();
    private static final ExecutorService SCREEN_POWER_EXEC = Executors.newSingleThreadExecutor();
    private PowerManager.WakeLock wakeLock;
    private PowerManager.WakeLock displayWakeLock;
    private WifiManager.WifiLock wifiLock;
    private volatile boolean keepDisplayAwake = false;
    private volatile String lastStatusText = "车机投屏运行中 · 支持息屏保持";
    private boolean screenOffReceiverRegistered = false;
    private DisplayManager.DisplayListener displayListener;
    private boolean displayListenerRegistered = false;
    private volatile long lastDisplayGuardMs = 0L;
    private volatile boolean independentPowerGroupMode = false;
    private static volatile boolean sPhysicalScreenOff = false;
    private static volatile CarPlaySessionService activeInstance;
    private boolean touchBlankOverlayVisible;
    private volatile long touchBlankRequest;

    static boolean usesTouchBlanking() {
        return HeadlessScreenState.requiresTouchBlanking(Build.MANUFACTURER);
    }

    static void recoverTouchBlanking() {
        CarPlaySessionService service = activeInstance;
        if (service != null) {
            service.mainHandler.post(() -> {
                if (activeInstance == service && !service.isPhoneInteractive()) {
                    service.handleSamsungNativeSleep(SystemClock.uptimeMillis());
                }
            });
        }
    }

    public static boolean isPhysicalScreenOff() {
        return sPhysicalScreenOff;
    }

    private final BroadcastReceiver screenOffReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String act = intent.getAction();
            if (Intent.ACTION_USER_PRESENT.equals(act)) {
                CarDisplayController.onUserUnlockedForFrameRecovery();
                if (usesTouchBlanking()) {
                    if (sPhysicalScreenOff) restoreSamsungScreen(false);
                } else if (screenState.isPhysicalScreenOff()) restoreFromUser();
                if (DaemonRecoveryPolicy.shouldReleaseHeadlessWakeLockOnUserPresent(screenState.isPhysicalScreenOff())) {
                    try {
                        SCREEN_POWER_EXEC.execute(() -> CarDisplayController.setHeadlessWakeLock(false));
                    } catch (Throwable ignored) {}
                }
                if (CarDisplayController.isVirtualDisplaySessionMounted()
                        && !CarDisplayController.isVirtualDisplayActive()) {
                    CarDisplayController.triggerRecoveryIfNeeded();
                } else if (!CarDisplayController.isDaemonConnected()
                        && BuiltinAdbEngine.isPaired(context)) {
                    BuiltinAdbEngine.maybeAutoActivateInBackground(context, false);
                }
                if (CarDisplayController.isVirtualDisplaySessionMounted()
                        && AppPreferences.loadAutoResumeMusic(context)
                        && CarMediaSessionTracker.consumePendingUnlockAutoResume()) {
                    final Context appCtx = context.getApplicationContext();
                    new Thread(() -> {
                        String route = CarMediaSessionTracker.autoResumePlayback(appCtx);
                        CarDisplayController.logSessionEvent("AUTO_RESUME_MUSIC_ON_UNLOCK", "route=" + route);
                    }, "CarBridge-UnlockAutoResume").start();
                }
                return;
            }
            if (Intent.ACTION_SCREEN_ON.equals(act)) {
                CarDisplayController.onUserUnlockedForFrameRecovery();
                if (usesTouchBlanking()) {
                    if (!touchBlankOverlayVisible && sPhysicalScreenOff) restoreSamsungScreen(false);
                    return;
                }
                if (independentPowerGroupMode) {
                    independentPowerGroupMode = false;
                    sPhysicalScreenOff = false;
                    screenState.onNativePhysicalScreenWake(SystemClock.elapsedRealtime());
                    syncDisplayWakeLock();
                    CarDisplayController.notifyExternalStateChanged();
                    try {
                        SCREEN_POWER_EXEC.execute(() -> {
                            CarDisplayController.setHeadlessWakeLock(false);
                            CarDisplayController.logSessionEvent("HEADLESS_SCREEN_ACTION",
                                "action=NATIVE_WAKE_ON mode=independent_group");
                        });
                    } catch (Throwable ignored) {}
                    refreshNotificationOnMain("车机独立虚拟屏推流中 · 支持熄屏保持");
                    return;
                }
                if (screenState.isPhysicalScreenOff() && SystemClock.elapsedRealtime() - lastBlankStarted > 1500L) {
                    restoreFromUser();
                }
                return;
            }
            if (!Intent.ACTION_SCREEN_OFF.equals(act)) return;
            CarDisplayController.onScreenLockedForFrameRecovery();
            if (usesTouchBlanking()) {
                handleSamsungNativeSleep(SystemClock.uptimeMillis());
                return;
            }
            if (CarDisplayController.isVirtualDisplaySessionMounted()
                    && !CarDisplayController.isVirtualDisplayActive()) {
                CarDisplayController.triggerRecoveryIfNeeded();
                return;
            }
            final long eventNowMs = SystemClock.elapsedRealtime();
            final long eventUptimeMs = SystemClock.uptimeMillis();
            try {
                SCREEN_POWER_EXEC.execute(() -> {
                    boolean vdActive = CarDisplayController.isVirtualDisplayActive();
                    int sleepReason = CarDisplayController.getLastSleepReason(eventUptimeMs);
                    HeadlessScreenState.Action action = screenState.onSystemScreenOff(
                        vdActive, eventNowMs, sleepReason);
                    if (action == HeadlessScreenState.Action.NONE) return;
                    executeHeadlessAction(action, false, sleepReason);
                });
            } catch (Throwable ignored) {}
        }
    };

    public static boolean start(Context ctx, String statusText) {
        if (ctx == null) return false;
        try {
            Intent intent = new Intent(ctx, CarPlaySessionService.class);
            intent.setAction(ACTION_START);
            if (statusText != null && !statusText.isEmpty()) {
                intent.putExtra(EXTRA_STATUS_TEXT, statusText);
            }
            ctx.startForegroundService(intent);
            return true;
        } catch (Throwable t) {
            android.util.Log.e("CarBridgeAuto",
                "startForegroundService failed: " + t.getClass().getSimpleName());
            return false;
        }
    }

    public static void updateStatus(Context ctx, String statusText) {
        if (ctx == null) return;
        try {
            Intent intent = new Intent(ctx, CarPlaySessionService.class);
            intent.setAction(ACTION_UPDATE);
            if (statusText != null && !statusText.isEmpty()) {
                intent.putExtra(EXTRA_STATUS_TEXT, statusText);
            }
            ctx.startService(intent);
        } catch (Throwable ignored) {}
    }

    public static void updateStatus(Context ctx, String statusText, boolean keepDisplayAwake) {
        if (ctx == null) return;
        try {
            Intent intent = new Intent(ctx, CarPlaySessionService.class);
            intent.setAction(ACTION_UPDATE);
            intent.putExtra(EXTRA_KEEP_DISPLAY_AWAKE, keepDisplayAwake);
            if (statusText != null && !statusText.isEmpty()) {
                intent.putExtra(EXTRA_STATUS_TEXT, statusText);
            }
            ctx.startService(intent);
        } catch (Throwable ignored) {}
    }

    public static void togglePhoneScreenOff(Context ctx) {
        CarPlaySessionService svc = activeInstance;
        if (svc != null) {
            svc.mainHandler.post(svc::handleManualToggleOnMain);
            return;
        }
        if (ctx == null) return;
        try {
            Intent intent = new Intent(ctx, CarPlaySessionService.class);
            intent.setAction(ACTION_TOGGLE_PHONE_SCREEN);
            ctx.startService(intent);
        } catch (Throwable ignored) {}
    }

    public static void stop(Context ctx) {
        if (ctx == null) return;
        try {
            Intent intent = new Intent(ctx, CarPlaySessionService.class);
            intent.setAction(ACTION_STOP);
            ctx.stopService(intent);
        } catch (Throwable ignored) {}
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_START;
        if (ACTION_STOP.equals(action)) {
            if (activeInstance == this) activeInstance = null;
            restoreScreenIfNeededAndUnregister();
            releaseLocks();
            stopForegroundSafely();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_STOP_SESSION.equals(action)) {
            if (activeInstance == this) activeInstance = null;
            restoreScreenIfNeededAndUnregister();
            CarDisplayController.requestStopSession();
            releaseLocks();
            stopForegroundSafely();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_TOGGLE_PHONE_SCREEN.equals(action)) {
            handleManualToggleOnMain();
            return START_NOT_STICKY;
        }
        if (ACTION_REFRESH_DISPLAY.equals(action)) {
            CarDisplayController.requestVideoSyncFrame("notif_refresh");
            dev.carbridge.probe.domain.StreamSetupProbe.requestDisplayAndClusterRefresh("notif_refresh");
            AmapLinkNavTracker.onAmapAppLaunched(getApplicationContext());
            CarDisplayController.logSessionEvent("NOTIF_DISPLAY_REFRESH", "triggered=true");
            return START_NOT_STICKY;
        }

        activeInstance = this;
        registerScreenOffReceiverIfNeeded();
        AmapAutoNavTracker.register(getApplicationContext());
        AmapLinkNavTracker.register(getApplicationContext());
        registerDisplayGuardIfNeeded();
        if (ACTION_START.equals(action)) {
            keepDisplayAwake = intent != null && intent.getBooleanExtra(EXTRA_KEEP_DISPLAY_AWAKE, false);
        } else if (intent != null && intent.hasExtra(EXTRA_KEEP_DISPLAY_AWAKE)) {
            keepDisplayAwake = intent.getBooleanExtra(EXTRA_KEEP_DISPLAY_AWAKE, false);
        }

        String statusText = intent != null ? intent.getStringExtra(EXTRA_STATUS_TEXT) : null;
        if (statusText == null || statusText.trim().isEmpty()) {
            statusText = "车机投屏运行中 · 支持息屏保持";
        }
        lastStatusText = statusText;
        Notification notification = buildNotification(statusText);
        try {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } catch (Throwable t) {
            try {
                startForeground(NOTIFICATION_ID, notification);
            } catch (Throwable ignored) {}
        }
        acquireLocks();
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        mainHandler.removeCallbacks(lockscreenVdKeepAliveTask);
        if (activeInstance == this) activeInstance = null;
        restoreScreenIfNeededAndUnregister();
        releaseLocks();
        stopForegroundSafely();
        super.onDestroy();
    }

    public static void notifyFakeScreenOffDismissed() {
        CarPlaySessionService svc = activeInstance;
        if (svc != null) {
            svc.mainHandler.post(() -> {
                sPhysicalScreenOff = false;
                svc.syncDisplayWakeLock();
                CarDisplayController.notifyExternalStateChanged();
                svc.refreshNotificationOnMain("车机独立虚拟屏推流中 · 支持熄屏保持");
            });
        } else {
            sPhysicalScreenOff = false;
        }
    }

    private volatile long lastBlankStarted;

    /** Dismisses OLED touch-blank / fake-screen-off overlay and wakes the phone for incoming calls. */
    public static void wakeScreenForIncomingCall(String reason) {
        final CarPlaySessionService svc = activeInstance;
        if (svc == null) return;
        svc.mainHandler.post(() -> {
            if (activeInstance != svc) return;
            boolean needWake = svc.touchBlankOverlayVisible
                || sPhysicalScreenOff
                || CarDisplayController.isPhysicalScreenOff()
                || !svc.isPhoneInteractive();
            if (!needWake) return;
            if (svc.usesTouchBlanking()) {
                svc.restoreSamsungScreen(true);
            } else if (dev.carbridge.probe.ui.FakeScreenOffActivity.isRunning()) {
                dev.carbridge.probe.ui.FakeScreenOffActivity.dismissIfRunning();
                sPhysicalScreenOff = false;
                svc.syncDisplayWakeLock();
                CarDisplayController.notifyExternalStateChanged();
                if (!svc.isPhoneInteractive()) {
                    CarDisplayController.wakeUpDevice();
                }
            } else {
                svc.restoreFromUser();
            }
            CarDisplayController.logSessionEvent("HEADLESS_SCREEN_ACTION",
                "action=INCOMING_CALL_WAKE reason=" + (reason != null ? reason : "unknown"));
        });
    }

    private boolean isPhoneInteractive() {
        PowerManager manager = getSystemService(PowerManager.class);
        return manager != null && manager.isInteractive();
    }

    private void handleSamsungNativeSleep(long eventUptimeMs) {
        if (activeInstance != this || !CarDisplayController.isVirtualDisplaySessionMounted()) return;
        final long request = ++touchBlankRequest;
        final boolean overlayWasVisible = touchBlankOverlayVisible;
        sPhysicalScreenOff = true;
        syncDisplayWakeLock();
        CarDisplayController.notifyExternalStateChanged();
        SCREEN_POWER_EXEC.execute(() -> {
            int reason = overlayWasVisible ? HeadlessScreenState.SLEEP_REASON_POWER_BUTTON
                : CarDisplayController.getLastSleepReason(eventUptimeMs);
            int mode = overlayWasVisible ? CarDisplayProtocol.WAKE_MODE_SHARED_TOUCH_REQUIRED
                : CarDisplayController.wakeUpVirtualDisplay();
            mainHandler.post(() -> {
                if (activeInstance != this || touchBlankRequest != request || !sPhysicalScreenOff) return;
                if (overlayWasVisible) {
                    restoreSamsungScreen(true);
                } else if (mode == CarDisplayProtocol.WAKE_MODE_INDEPENDENT_GROUP) {
                    CarDisplayController.logSessionEvent("HEADLESS_SCREEN_ACTION", "action=NATIVE_SLEEP mode=independent_group");
                    refreshNotificationOnMain("手机系统息屏 · 车机独立屏保持运行");
                } else {
                    showSamsungTouchBlank(true, "shared_group_wake");
                }
            });
        });
    }

    private void showSamsungTouchBlank(boolean wakeSharedGroup, String reason) {
        final long request = ++touchBlankRequest;
        touchBlankOverlayVisible = CarPlayAccessibilityService.showTouchBlankOverlay(
            () -> restoreSamsungScreen(false), reason);
        sPhysicalScreenOff = touchBlankOverlayVisible || wakeSharedGroup;
        syncDisplayWakeLock();
        CarDisplayController.notifyExternalStateChanged();
        if (!touchBlankOverlayVisible) {
            CarDisplayController.logSessionEvent("HEADLESS_SCREEN_ACTION", "action=TOUCH_BLANK_UNAVAILABLE");
            refreshNotificationOnMain(wakeSharedGroup
                ? "手机系统息屏 · 启用 CarBridge 无障碍以保持投屏"
                : "未能熄屏 · 请启用 CarBridge 无障碍后重试");
            return;
        }
        SCREEN_POWER_EXEC.execute(() -> {
            if (activeInstance != this || touchBlankRequest != request) return;
            CarDisplayController.setHeadlessWakeLock(true);
            boolean woke = !wakeSharedGroup || CarDisplayController.wakeUpDevice();
            CarDisplayController.logSessionEvent("HEADLESS_SCREEN_ACTION",
                "action=TOUCH_BLANK sharedWake=" + wakeSharedGroup + " ok=" + woke);
        });
        refreshNotificationOnMain("手机黑屏 · 双击手机屏幕或点亮屏恢复");
    }

    private void restoreSamsungScreen(boolean wakeIfAsleep) {
        final long request = ++touchBlankRequest;
        CarPlayAccessibilityService.hideTouchBlankOverlay(wakeIfAsleep ? "wake_request" : "double_tap");
        touchBlankOverlayVisible = false;
        sPhysicalScreenOff = false;
        screenState.onNativePhysicalScreenWake(SystemClock.elapsedRealtime());
        syncDisplayWakeLock();
        CarDisplayController.notifyExternalStateChanged();
        SCREEN_POWER_EXEC.execute(() -> {
            if (activeInstance != this || touchBlankRequest != request) return;
            if (CarDisplayController.isPhysicalScreenOff()) {
                CarDisplayController.setPhysicalScreenOff(false);
            } else if (wakeIfAsleep && !isPhoneInteractive()) {
                CarDisplayController.wakeUpDevice();
            }
            CarDisplayController.setHeadlessWakeLock(false);
            CarDisplayController.logSessionEvent("HEADLESS_SCREEN_ACTION", "action=TOUCH_OR_NATIVE_RESTORE");
        });
        refreshNotificationOnMain("车机独立虚拟屏推流中 · 支持熄屏保持");
    }

    private void restoreFromUser() {
        sPhysicalScreenOff = false;
        screenState.onNativePhysicalScreenWake(SystemClock.elapsedRealtime());
        mainHandler.removeCallbacks(lockscreenVdKeepAliveTask);
        SCREEN_POWER_EXEC.execute(() -> {
            if (activeInstance == this && !screenState.isPhysicalScreenOff()) {
                executeHeadlessAction(HeadlessScreenState.Action.RESTORE_PHYSICAL_ON, true, 0);
            }
        });
    }

    private void handleManualToggleOnMain() {
        if (usesTouchBlanking()) {
            if (sPhysicalScreenOff || !isPhoneInteractive() || CarDisplayController.isPhysicalScreenOff()) {
                restoreSamsungScreen(true);
            } else if (CarDisplayController.isVirtualDisplaySessionMounted()) {
            showSamsungTouchBlank(false, "manual_toggle");
            }
            return;
        }
        if (screenState.isPhysicalScreenOff() || CarDisplayController.isPhysicalScreenOff()) {
            restoreFromUser();
            return;
        }
        if (AppPreferences.loadFakeScreenOffMode(this)) {
            if (!CarDisplayController.isVirtualDisplayActive()) {
                dev.carbridge.probe.ui.FakeScreenOffActivity.dismissIfRunning();
                sPhysicalScreenOff = false;
                return;
            }
            if (dev.carbridge.probe.ui.FakeScreenOffActivity.isRunning()) {
                dev.carbridge.probe.ui.FakeScreenOffActivity.dismissIfRunning();
                sPhysicalScreenOff = false;
                syncDisplayWakeLock();
                CarDisplayController.notifyExternalStateChanged();
                refreshNotificationOnMain("车机独立虚拟屏推流中 · 支持熄屏保持");
            } else {
                sPhysicalScreenOff = true;
                syncDisplayWakeLock();
                dev.carbridge.probe.ui.FakeScreenOffActivity.launch(this);
                CarDisplayController.notifyExternalStateChanged();
                refreshNotificationOnMain("纯黑假息屏运行中 · 双击手机屏幕或点下方恢复");
            }
            return;
        }
        boolean deviceAsleep = false;
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            deviceAsleep = (pm != null && !pm.isInteractive());
        } catch (Throwable ignored) {}
        HeadlessScreenState.Action toggleAction = screenState.onManualToggle(
            CarDisplayController.isVirtualDisplayActive(), SystemClock.elapsedRealtime());
        if (deviceAsleep && toggleAction != HeadlessScreenState.Action.RESTORE_PHYSICAL_ON) {
            screenState.onNativePhysicalScreenWake(SystemClock.elapsedRealtime());
            toggleAction = HeadlessScreenState.Action.RESTORE_PHYSICAL_ON;
        }
        final HeadlessScreenState.Action finalAction = toggleAction;
        if (finalAction != HeadlessScreenState.Action.NONE) {
            try {
                SCREEN_POWER_EXEC.execute(() -> executeHeadlessAction(
                    finalAction, true, HeadlessScreenState.SLEEP_REASON_UNKNOWN));
            } catch (Throwable ignored) {}
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private Notification buildNotification(String contentText) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, "车机投屏与息屏保活", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("保持 CarPlay 蓝牙与车载 Wi-Fi 在息屏后稳定运行");
            nm.createNotificationChannel(ch);
        }

        Intent openApp = new Intent(this, MainActivity.class);
        openApp.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPi = PendingIntent.getActivity(
            this, 0, openApp, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Intent stopSession = new Intent(this, CarPlaySessionService.class);
        stopSession.setAction(ACTION_STOP_SESSION);
        PendingIntent stopPi = PendingIntent.getService(
            this, 1, stopSession, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Intent toggleScreen = new Intent(this, CarPlaySessionService.class);
        toggleScreen.setAction(ACTION_TOGGLE_PHONE_SCREEN);
        PendingIntent togglePi = PendingIntent.getService(
            this, 2, toggleScreen, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        String toggleLabel = sPhysicalScreenOff ? "点亮手机屏" : "熄灭手机屏";

        Intent refreshDisplay = new Intent(this, CarPlaySessionService.class);
        refreshDisplay.setAction(ACTION_REFRESH_DISPLAY);
        PendingIntent refreshPi = PendingIntent.getService(
            this, 3, refreshDisplay, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        int smallIconRes = getResources().getIdentifier("ic_stat_carbridge", "drawable", getPackageName());
        return new Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("CarBridge")
            .setContentText(contentText)
            .setSmallIcon(smallIconRes != 0 ? smallIconRes : android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .setContentIntent(openPi)
            .addAction(new Notification.Action.Builder(null, "停止投屏", stopPi).build())
            .addAction(new Notification.Action.Builder(null, toggleLabel, togglePi).build())
            .addAction(new Notification.Action.Builder(null, "刷新画面", refreshPi).build())
            .build();
    }

    private void registerScreenOffReceiverIfNeeded() {
        if (screenOffReceiverRegistered) return;
        try {
            IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
            filter.addAction(Intent.ACTION_SCREEN_ON);
            filter.addAction(Intent.ACTION_USER_PRESENT);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(screenOffReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(screenOffReceiver, filter);
            }
            screenOffReceiverRegistered = true;
        } catch (Throwable ignored) {}
    }

    private void unregisterScreenOffReceiver() {
        if (!screenOffReceiverRegistered) return;
        screenOffReceiverRegistered = false;
        try {
            unregisterReceiver(screenOffReceiver);
        } catch (Throwable ignored) {}
    }

    private void registerDisplayGuardIfNeeded() {
        if (usesTouchBlanking()) return;
        if (displayListenerRegistered) return;
        try {
            DisplayManager dm = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
            if (dm == null) return;
            if (displayListener == null) {
                displayListener = new DisplayManager.DisplayListener() {
                    @Override public void onDisplayAdded(int displayId) {}
                    @Override public void onDisplayRemoved(int displayId) {}
                    @Override
                    public void onDisplayChanged(int displayId) {
                        if (displayId != Display.DEFAULT_DISPLAY) return;
                        maybeReassertPhysicalScreenOff(dm);
                    }
                };
            }
            dm.registerDisplayListener(displayListener, mainHandler);
            displayListenerRegistered = true;
        } catch (Throwable ignored) {}
    }

    private void unregisterDisplayGuard() {
        if (!displayListenerRegistered) return;
        displayListenerRegistered = false;
        try {
            DisplayManager dm = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
            if (dm != null && displayListener != null) {
                dm.unregisterDisplayListener(displayListener);
            }
        } catch (Throwable ignored) {}
    }

    private void maybeReassertPhysicalScreenOff(DisplayManager dm) {
        if (independentPowerGroupMode) return;
        if (!sPhysicalScreenOff || !screenState.isPhysicalScreenOff()) return;
        if (!CarDisplayController.isVirtualDisplayActive() || !CarDisplayController.isDaemonConnected()) return;
        if (dm != null) {
            try {
                Display d = dm.getDisplay(Display.DEFAULT_DISPLAY);
                if (d != null && d.getState() == Display.STATE_OFF) {
                    return;
                }
            } catch (Throwable ignored) {}
        }
        long nowMs = SystemClock.elapsedRealtime();
        if (nowMs - lastDisplayGuardMs < DaemonRecoveryPolicy.DISPLAY_GUARD_COOLDOWN_MS) {
            return;
        }
        lastDisplayGuardMs = nowMs;
        try {
            SCREEN_POWER_EXEC.execute(() -> {
                if (!sPhysicalScreenOff || !screenState.isPhysicalScreenOff()) return;
                if (!CarDisplayController.isVirtualDisplayActive() || !CarDisplayController.isDaemonConnected()) return;
                CarDisplayController.setPhysicalScreenOff(true);
            });
        } catch (Throwable ignored) {}
    }

    private void restoreScreenIfNeededAndUnregister() {
        ++touchBlankRequest;
        touchBlankOverlayVisible = false;
        if (usesTouchBlanking()) CarPlayAccessibilityService.hideTouchBlankOverlay("session_stop");
        dev.carbridge.probe.ui.FakeScreenOffActivity.dismissIfRunning();
        unregisterScreenOffReceiver();
        AmapAutoNavTracker.unregister(getApplicationContext());
        AmapLinkNavTracker.unregister(getApplicationContext());
        unregisterDisplayGuard();
        keepDisplayAwake = false;
        independentPowerGroupMode = false;
        sPhysicalScreenOff = false;
        CarDisplayController.notifyExternalStateChanged();
        boolean wasOff = screenState.onSessionStopped();
        final int stopGen = CarDisplayController.getSessionGeneration();
        try {
            SCREEN_POWER_EXEC.execute(() -> {
                if (sPhysicalScreenOff
                        || activeInstance != null
                        || CarDisplayController.getSessionGeneration() != stopGen) {
                    return;
                }
                CarDisplayController.setHeadlessWakeLock(false);
                if (wasOff) {
                    CarDisplayController.restorePanelOnDetach();
                }
            });
        } catch (Throwable ignored) {}
    }

    private void executeHeadlessAction(HeadlessScreenState.Action action, boolean manual, int sleepReason) {
        if (action == HeadlessScreenState.Action.ENTER_HEADLESS_OFF
                || action == HeadlessScreenState.Action.REASSERT_HEADLESS_OFF) {
            if (!CarDisplayController.isDaemonConnected()) {
                screenState.onSessionStopped();
                independentPowerGroupMode = false;
                sPhysicalScreenOff = false;
                syncDisplayWakeLock();
                CarDisplayController.triggerRecoveryIfNeeded();
                return;
            }
            if (!screenState.isPhysicalScreenOff() || activeInstance != this) return;
            lastBlankStarted = SystemClock.elapsedRealtime();
            sPhysicalScreenOff = true;
            syncDisplayWakeLock();
            lastDisplayGuardMs = SystemClock.elapsedRealtime();
            boolean ok = false;
            String modeLabel = "manual_hwc_off";
            if (!manual) {
                int wakeMode = CarDisplayController.wakeUpVirtualDisplay();
                if (wakeMode == CarDisplayProtocol.WAKE_MODE_INDEPENDENT_GROUP) {
                    independentPowerGroupMode = true;
                    ok = true;
                    modeLabel = "independent_power_group";
                } else {
                    independentPowerGroupMode = false;
                    ok = (wakeMode == CarDisplayProtocol.WAKE_MODE_SHARED_GROUP0);
                    modeLabel = "shared_group0_uid2000_wl";
                    long[] fastDelays = new long[] {
                        DaemonRecoveryPolicy.HEADLESS_FAST_REASSERT_DELAY_2_MS,
                        DaemonRecoveryPolicy.HEADLESS_FAST_REASSERT_DELAY_3_MS,
                        DaemonRecoveryPolicy.HEADLESS_FAST_REASSERT_DELAY_4_MS,
                        DaemonRecoveryPolicy.HEADLESS_FAST_REASSERT_DELAY_5_MS
                    };
                    for (long delayMs : fastDelays) {
                        try {
                            Thread.sleep(delayMs);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        }
                        if (!screenState.isPhysicalScreenOff()) {
                            return;
                        }
                        lastDisplayGuardMs = SystemClock.elapsedRealtime();
                        ok = CarDisplayController.setPhysicalScreenOff(true) || ok;
                    }
                }
            } else {
                independentPowerGroupMode = false;
                CarDisplayController.setHeadlessWakeLock(true);
                ok = CarDisplayController.setPhysicalScreenOff(true);
                try {
                    Thread.sleep(DaemonRecoveryPolicy.HEADLESS_POWER_OFF_PRE_ASSERT_DELAY_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                if (!screenState.isPhysicalScreenOff()) {
                    return;
                }
                lastDisplayGuardMs = SystemClock.elapsedRealtime();
                ok = CarDisplayController.setPhysicalScreenOff(true) || ok;
                try {
                    Thread.sleep(DaemonRecoveryPolicy.HEADLESS_POWER_OFF_MANUAL_SETTLE_DELAY_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                if (!screenState.isPhysicalScreenOff()) {
                    return;
                }
                lastDisplayGuardMs = SystemClock.elapsedRealtime();
                ok = CarDisplayController.setPhysicalScreenOff(true) || ok;
            }
            if (!ok) {
                boolean daemonUp = CarDisplayController.isDaemonConnected();
                screenState.onSessionStopped();
                independentPowerGroupMode = false;
                sPhysicalScreenOff = false;
                CarDisplayController.setHeadlessWakeLock(false);
                syncDisplayWakeLock();
                CarDisplayController.logSessionEvent("HEADLESS_SCREEN_ACTION",
                    "action=" + action.name() + " manual=" + manual
                        + " mode=" + modeLabel + " sleepReason=" + sleepReason
                        + " ok=false daemonUp=" + daemonUp
                        + " proto=" + CarDisplayController.getDaemonProtocolVersion());
                CarDisplayController.notifyExternalStateChanged();
                if (!daemonUp) {
                    CarDisplayController.triggerRecoveryIfNeeded();
                }
                return;
            }
            CarDisplayController.logSessionEvent("HEADLESS_SCREEN_ACTION",
                "action=" + action.name() + " manual=" + manual
                    + " mode=" + modeLabel + " sleepReason=" + sleepReason
                    + " ok=true proto=" + CarDisplayController.getDaemonProtocolVersion());
            CarDisplayController.notifyExternalStateChanged();
            mainHandler.removeCallbacks(lockscreenVdKeepAliveTask);
            mainHandler.postDelayed(lockscreenVdKeepAliveTask, LOCKSCREEN_VD_KEEPALIVE_MS);
            refreshNotificationOnMain(manual
                ? "手机已熄屏 · 车机虚拟屏保持运行（再按电源键或点下方恢复）"
                : "手机已熄屏 · 车机虚拟屏保持运行（再按电源键恢复手机屏）");
        } else if (action == HeadlessScreenState.Action.RESTORE_PHYSICAL_ON) {
            mainHandler.removeCallbacks(lockscreenVdKeepAliveTask);
            boolean keyguardLocked = isKeyguardLockedSafe();
            independentPowerGroupMode = false;
            sPhysicalScreenOff = false;
            syncDisplayWakeLock();
            CarDisplayController.notifyExternalStateChanged();
            if (DaemonRecoveryPolicy.shouldRetainHeadlessWakeLockOnRestore(keyguardLocked)) {
                CarDisplayController.setHeadlessWakeLock(true);
            } else {
                CarDisplayController.setHeadlessWakeLock(false);
            }
            if (manual || DaemonRecoveryPolicy.shouldWakeDeviceOnRestore(manual, keyguardLocked)) {
                CarDisplayController.wakeUpDevice();
            }
            boolean restored = CarDisplayController.setPhysicalScreenOff(false);
            CarDisplayController.logSessionEvent("PANEL_RESTORE", "ok=" + restored + " manual=" + manual);
            CarDisplayController.logSessionEvent("HEADLESS_SCREEN_ACTION",
                "action=RESTORE_PHYSICAL_ON manual=" + manual
                    + " sleepReason=" + sleepReason
                    + " keyguard=" + keyguardLocked);
            refreshNotificationOnMain("车机独立虚拟屏推流中 · 支持熄屏保持");
        }
    }

    private boolean isKeyguardLockedSafe() {
        try {
            KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
            return km != null && km.isKeyguardLocked();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void refreshNotificationOnMain(final String statusText) {
        mainHandler.post(() -> {
            lastStatusText = statusText;
            try {
                NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) {
                    nm.notify(NOTIFICATION_ID, buildNotification(statusText));
                }
            } catch (Throwable ignored) {}
        });
    }

    @SuppressWarnings("deprecation")
    private void acquireLocks() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CarBridge:CarPlaySession");
                    wakeLock.setReferenceCounted(false);
                }
            }
            if (wakeLock != null && !wakeLock.isHeld()) {
                wakeLock.acquire();
            }
        } catch (Throwable ignored) {}

        syncDisplayWakeLock();

        try {
            if (wifiLock == null) {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    try {
                        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "CarBridge:CarPlayWifi");
                    } catch (Throwable ignoredMode) {
                        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "CarBridge:CarPlayWifi");
                    }
                    if (wifiLock != null) {
                        wifiLock.setReferenceCounted(false);
                    }
                }
            }
            if (wifiLock != null && !wifiLock.isHeld()) {
                wifiLock.acquire();
            }
        } catch (Throwable ignored) {}
    }

    private int displayWakeLockLevel = 0;

    @SuppressWarnings("deprecation")
    private synchronized void syncDisplayWakeLock() {
        try {
            boolean needAwake = usesTouchBlanking()
                ? keepDisplayAwake && !sPhysicalScreenOff : keepDisplayAwake || sPhysicalScreenOff;
            if (needAwake) {
                int desiredLevel = DaemonRecoveryPolicy.resolveDisplayWakeLockBright(sPhysicalScreenOff)
                    ? PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                    : PowerManager.SCREEN_DIM_WAKE_LOCK;
                if (displayWakeLock == null || displayWakeLockLevel != desiredLevel) {
                    PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                    if (pm != null) {
                        PowerManager.WakeLock prev = displayWakeLock;
                        PowerManager.WakeLock next = pm.newWakeLock(desiredLevel, "CarBridge:CarDisplayAwake");
                        next.setReferenceCounted(false);
                        next.acquire();
                        displayWakeLock = next;
                        displayWakeLockLevel = desiredLevel;
                        if (prev != null) {
                            try {
                                if (prev.isHeld()) prev.release();
                            } catch (Throwable ignored) {}
                        }
                    }
                } else if (!displayWakeLock.isHeld()) {
                    displayWakeLock.acquire();
                }
            } else if (displayWakeLock != null) {
                try {
                    if (displayWakeLock.isHeld()) displayWakeLock.release();
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
    }

    private void releaseLocks() {
        if (wakeLock != null) {
            try {
                if (wakeLock.isHeld()) wakeLock.release();
            } catch (Throwable ignored) {}
            wakeLock = null;
        }
        if (displayWakeLock != null) {
            try {
                if (displayWakeLock.isHeld()) displayWakeLock.release();
            } catch (Throwable ignored) {}
            displayWakeLock = null;
            displayWakeLockLevel = 0;
        }
        if (wifiLock != null) {
            try {
                if (wifiLock.isHeld()) wifiLock.release();
            } catch (Throwable ignored) {}
            wifiLock = null;
        }
    }

    private void stopForegroundSafely() {
        try {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } catch (Throwable ignored) {}
    }
}
