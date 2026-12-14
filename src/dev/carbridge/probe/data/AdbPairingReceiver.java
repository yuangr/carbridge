// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.app.RemoteInput;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.widget.Toast;

/**
 * Handles inline notification {@link RemoteInput} 6-digit Wireless ADB pairing codes submitted
 * directly from the Android Notification Shade while the user stays inside Developer Options.
 */
public final class AdbPairingReceiver extends BroadcastReceiver {

    public static final String ACTION_SUBMIT_CODE = "dev.carbridge.probe.ACTION_SUBMIT_ADB_PAIR_CODE";
    public static final String ACTION_CANCEL_PAIRING = "dev.carbridge.probe.ACTION_CANCEL_ADB_PAIR";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        final String action = intent.getAction();
        final Context app = context.getApplicationContext();

        if (ACTION_CANCEL_PAIRING.equals(action)) {
            BuiltinAdbEngine.stopPairingAssistant(app);
            return;
        }

        if (ACTION_SUBMIT_CODE.equals(action)) {
            Bundle remote = RemoteInput.getResultsFromIntent(intent);
            CharSequence codeCs = remote != null ? remote.getCharSequence(BuiltinAdbEngine.REMOTE_INPUT_KEY) : null;
            String code = codeCs != null ? codeCs.toString().trim() : "";

            BuiltinAdbEngine.showPairingNotification(app,
                "正在通过无线调试配对并激活...",
                "正在验证 6 位配对码与 TLS 证书，完成后自动启动虚拟屏引擎",
                false);

            final PendingResult pending = goAsync();
            BuiltinAdbEngine.pairAsync(app, code, null, 0, res -> {
                try {
                    if (res.success && res.daemonConnected) {
                        AdbPairingService.stop(app);
                        BuiltinAdbEngine.showPairingNotification(app,
                            "CarBridge 虚拟屏引擎已激活",
                            res.message,
                            false);
                    } else if (res.success) {
                        AdbPairingService.stop(app);
                        BuiltinAdbEngine.showPairingNotification(app,
                            "无线调试配对成功",
                            res.message,
                            false);
                    } else {
                        BuiltinAdbEngine.showPairingNotification(app,
                            "无线配对未成功（可重试输入）",
                            res.message,
                            true);
                    }
                    Toast.makeText(app, res.message, Toast.LENGTH_LONG).show();
                } finally {
                    pending.finish();
                }
            });
        }
    }
}
