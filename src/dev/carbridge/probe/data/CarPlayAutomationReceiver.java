// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import dev.carbridge.probe.domain.DaemonRecoveryPolicy;

/**
 * Handles external automation intents (Tasker / Shortcuts: {@code ACTION_CONNECT},
 * {@code ACTION_DISCONNECT}) and Classic Bluetooth {@code ACL_CONNECTED} broadcasts when
 * auto-connect on Bluetooth is enabled.
 */
public final class CarPlayAutomationReceiver extends BroadcastReceiver {
    private static final String TAG = "CarBridgeAuto";
    public static final String ACTION_CONNECT = "dev.carbridge.probe.ACTION_CONNECT";
    public static final String ACTION_DISCONNECT = "dev.carbridge.probe.ACTION_DISCONNECT";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        String action = intent.getAction();
        if (action == null) return;
        Context appCtx = context.getApplicationContext();
        try {
            if (ACTION_CONNECT.equals(action)) {
                if (!AppPreferences.loadExternalAutomationEnabled(appCtx)) {
                    Log.i(TAG, "ACTION_CONNECT ignored: externalAutomation=false");
                    return;
                }
                CarBridgeEngine.getInstance(appCtx).startPrimaryConnectHeadless("AUTOMATION_INTENT");
                return;
            }
            if (ACTION_DISCONNECT.equals(action)) {
                if (!AppPreferences.loadExternalAutomationEnabled(appCtx)) {
                    Log.i(TAG, "ACTION_DISCONNECT ignored: externalAutomation=false");
                    return;
                }
                CarBridgeEngine.getInstance(appCtx).cancel("USER_STOP_AUTOMATION");
                return;
            }
            if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)) {
                if (!AppPreferences.loadAutoConnectOnBt(appCtx)) {
                    Log.i(TAG, "ACL_CONNECTED ignored: autoConnectOnBt=false");
                    return;
                }
                BluetoothDevice source = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (source == null) {
                    Log.i(TAG, "ACL_CONNECTED ignored: EXTRA_DEVICE=null");
                    return;
                }
                CarBridgeEngine engine = CarBridgeEngine.getInstance(appCtx);
                int transport = intent.getIntExtra(
                    "android.bluetooth.device.extra.TRANSPORT",
                    DaemonRecoveryPolicy.BT_TRANSPORT_AUTO);
                int deviceType = DaemonRecoveryPolicy.BT_DEVICE_TYPE_CLASSIC;
                try {
                    if (engine.hasBluetoothPermissions()) {
                        deviceType = source.getType();
                    }
                } catch (SecurityException ignored) {}
                engine.onClassicBluetoothAclConnected(source, transport, deviceType);
                return;
            }
        } catch (Throwable t) {
            Log.e(TAG, "onReceive failed for action=" + action + ": " + t.getClass().getSimpleName());
        }
    }
}
