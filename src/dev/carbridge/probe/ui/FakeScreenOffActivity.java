// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.ui;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;
import java.lang.ref.WeakReference;

import dev.carbridge.probe.data.CarPlaySessionService;

/**
 * Pure-black OLED fake screen-off overlay activity (zero extra overlay permission).
 *
 * <p>Keeps the physical display awake at minimal backlight on pure {@code #000000} pixels so
 * CarPlay virtual display stays active without toggling SurfaceFlinger hardware power or
 * disturbing OEM adaptive brightness. Double-tap anywhere or press Back to dismiss.
 */
public final class FakeScreenOffActivity extends Activity {
    private static final long DOUBLE_TAP_WINDOW_MS = 450L;
    private static final long HINT_HIDE_DELAY_MS = 2500L;

    private static volatile WeakReference<FakeScreenOffActivity> activeRef = new WeakReference<>(null);

    private final Handler handler = new Handler(Looper.getMainLooper());
    private long lastTapElapsedMs = 0L;
    private TextView hintView;

    public static void launch(Context ctx) {
        if (ctx == null) return;
        try {
            Intent intent = new Intent(ctx.getApplicationContext(), FakeScreenOffActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            ctx.getApplicationContext().startActivity(intent);
        } catch (Throwable ignored) {}
    }

    public static boolean isRunning() {
        FakeScreenOffActivity act = activeRef.get();
        return act != null && !act.isFinishing() && !act.isDestroyed();
    }

    public static void dismissIfRunning() {
        FakeScreenOffActivity act = activeRef.get();
        if (act != null && !act.isFinishing()) {
            act.runOnUiThread(() -> {
                try { act.finish(); } catch (Throwable ignored) {}
            });
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        activeRef = new WeakReference<>(this);

        Window win = getWindow();
        if (win != null) {
            win.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            WindowManager.LayoutParams lp = win.getAttributes();
            lp.screenBrightness = 0.01f;
            if (Build.VERSION.SDK_INT >= 28) {
                lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            }
            win.setAttributes(lp);
            win.setStatusBarColor(Color.BLACK);
            win.setNavigationBarColor(Color.BLACK);
        }

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        root.setKeepScreenOn(true);

        hintView = new TextView(this);
        hintView.setText("纯黑假息屏运行中 · 双击屏幕恢复");
        hintView.setTextColor(0x55FFFFFF);
        hintView.setTextSize(13f);
        hintView.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams hintLp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        root.addView(hintView, hintLp);

        root.setOnTouchListener((v, event) -> {
            if (event.getAction() == MotionEvent.ACTION_DOWN) {
                long now = SystemClock.elapsedRealtime();
                if (now - lastTapElapsedMs <= DOUBLE_TAP_WINDOW_MS) {
                    lastTapElapsedMs = 0L;
                    finish();
                    return true;
                }
                lastTapElapsedMs = now;
                showHintBriefly();
            }
            return true;
        });

        setContentView(root);
        applyImmersiveFullscreen();
        showHintBriefly();
    }

    private void showHintBriefly() {
        if (hintView == null) return;
        handler.removeCallbacksAndMessages(null);
        hintView.setVisibility(View.VISIBLE);
        handler.postDelayed(() -> {
            if (hintView != null) {
                hintView.setVisibility(View.GONE);
            }
        }, HINT_HIDE_DELAY_MS);
    }

    @SuppressWarnings("deprecation")
    private void applyImmersiveFullscreen() {
        Window win = getWindow();
        if (win == null) return;
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController controller = win.getInsetsController();
            if (controller != null) {
                controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                controller.setSystemBarsBehavior(
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            win.getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applyImmersiveFullscreen();
        }
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (activeRef.get() == this) {
            activeRef = new WeakReference<>(null);
        }
        CarPlaySessionService.notifyFakeScreenOffDismissed();
        super.onDestroy();
    }
}
