// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.app.Notification;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

/**
 * Short-lived Foreground Service (matching Shizuku's {@code PairingService} design) that keeps
 * CarBridge unfrozen while the user switches to Android's Developer Options -&gt; Wireless Debugging
 * screen so {@code NsdManager} reliably discovers {@code _adb-tls-pairing._tcp} without manual port entry.
 *
 * <p>Automatically stops itself after 180 seconds or as soon as pairing succeeds/cancels.
 */
public final class AdbPairingService extends Service {

    public static final String ACTION_START = "dev.carbridge.probe.ADB_PAIRING_START";
    public static final String ACTION_STOP = "dev.carbridge.probe.ADB_PAIRING_STOP";

    private static final long AUTO_STOP_TIMEOUT_MS = 180_000L;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable autoStopRunnable = () -> {
        BuiltinAdbEngine.stopPairingWatcher(this);
        CarPlayAccessibilityService.disarmPairingAutoRead();
        stopForegroundRemoveSafely();
        stopSelf();
    };

    public static boolean start(Context ctx) {
        if (ctx == null) return false;
        try {
            Intent i = new Intent(ctx, AdbPairingService.class);
            i.setAction(ACTION_START);
            ctx.startForegroundService(i);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void stop(Context ctx) {
        if (ctx == null) return;
        try {
            Intent i = new Intent(ctx, AdbPairingService.class);
            i.setAction(ACTION_STOP);
            ctx.stopService(i);
        } catch (Throwable ignored) {}
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_START;
        if (ACTION_STOP.equals(action)) {
            mainHandler.removeCallbacks(autoStopRunnable);
            BuiltinAdbEngine.stopPairingWatcher(this);
            CarPlayAccessibilityService.disarmPairingAutoRead();
            stopForegroundSafely();
            stopSelf();
            return START_NOT_STICKY;
        }

        BuiltinAdbEngine.Endpoint ep = BuiltinAdbEngine.getLastDiscoveredPairingEndpoint();
        boolean autoRead = CarPlayAccessibilityService.isServiceEnabled();
        String title = ep != null
            ? ("已自动捕获配对端口 :" + ep.port)
            : "CarBridge 无线配对服务运行中";
        String body = ep != null
            ? "端口已就绪！点击下方「输入 6 位配对码」填入屏幕上的 6 位数字即可（无需输端口）"
            : (autoRead
                ? "打开「无线调试 → 使用配对码配对」弹窗后将尝试自动读取配对码；亦可直接下拉通知填 6 位码（端口已自动监听）"
                : "打开「无线调试 → 使用配对码配对」后，下拉通知输入 6 位配对码即可（端口自动捕获，无需记忆）");
        Notification notif = BuiltinAdbEngine.buildPairingNotification(this, title, body, true);
        if (notif != null) {
            try {
                startForeground(BuiltinAdbEngine.PAIRING_NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            } catch (Throwable t) {
                try {
                    startForeground(BuiltinAdbEngine.PAIRING_NOTIF_ID, notif);
                } catch (Throwable ignored) {}
            }
        }

        BuiltinAdbEngine.startPairingWatcherIfNeeded(getApplicationContext());
        CarPlayAccessibilityService.armPairingAutoRead(90_000L);

        mainHandler.removeCallbacks(autoStopRunnable);
        mainHandler.postDelayed(autoStopRunnable, AUTO_STOP_TIMEOUT_MS);
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        mainHandler.removeCallbacks(autoStopRunnable);
        BuiltinAdbEngine.stopPairingWatcher(this);
        CarPlayAccessibilityService.disarmPairingAutoRead();
        stopForegroundSafely();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void stopForegroundSafely() {
        try {
            stopForeground(STOP_FOREGROUND_DETACH);
        } catch (Throwable ignored) {
            try {
                stopForeground(false);
            } catch (Throwable ignored2) {}
        }
    }

    private void stopForegroundRemoveSafely() {
        try {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } catch (Throwable ignored) {
            try {
                stopForeground(true);
            } catch (Throwable ignored2) {}
        }
    }
}
