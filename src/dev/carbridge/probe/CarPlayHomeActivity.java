// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe;

import android.app.Activity;
import android.app.ActivityOptions;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import dev.carbridge.probe.data.CarDisplayController;
import dev.carbridge.probe.domain.CarDisplayLayout;
import dev.carbridge.probe.ui.CarUiTokens;
import dev.carbridge.probe.ui.UiTheme;

/**
 * Apple CarPlay & Google Design-for-Driving compliant car launcher inside the Primary
 * {@link android.hardware.display.VirtualDisplay}. Enforces >=76dp touch targets, >=24sp body text,
 * >=7:1 contrast on dark obsidian surfaces, rotary focus rings, and instant split/slot routing.
 */
public final class CarPlayHomeActivity extends Activity implements CarDisplayController.StateListener {

    private static final int BG_OBSIDIAN = CarUiTokens.NIGHT_BG;
    private static final int BG_CARD = CarUiTokens.NIGHT_CARD;
    private static final int BG_ELEVATED = CarUiTokens.NIGHT_ELEVATED;
    private static final int BG_ELEVATED_PRESS = 0xFF283754;
    private static final int APPLE_BLUE = CarUiTokens.NIGHT_ACCENT;
    private static final int APPLE_GREEN = CarUiTokens.NIGHT_SUCCESS;
    private static final int APPLE_RED = CarUiTokens.NIGHT_DANGER;
    private static final int BORDER_SUBTLE = 0xFF28344A;

    private final Handler main = new Handler(Looper.getMainLooper());
    private TextView clockView;
    private Button splitPairBtn;
    private Button toggleModeBtn;
    private GridLayout appGrid;
    private TextView emptyHint;
    private final Map<String, Drawable> iconCache = new HashMap<>();
    private final SimpleDateFormat clockFormat = new SimpleDateFormat("HH:mm", Locale.getDefault());
    private String lastGridSignature = null;

    private final Runnable clockTicker = new Runnable() {
        @Override
        public void run() {
            updateHeader();
            main.postDelayed(this, 15_000L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (android.os.Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
        } else {
            getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED);
        }
        getWindow().setWindowAnimations(0);
        disableTransitions();
        CarDisplayController.init(this);
        buildUi();
        CarDisplayController.addListener(this);
        refreshAppGrid();
        updateHeader();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        disableTransitions();
    }

    @Override
    protected void onResume() {
        super.onResume();
        disableTransitions();
        refreshAppGrid();
        updateHeader();
        main.removeCallbacks(clockTicker);
        main.post(clockTicker);
    }

    @SuppressWarnings("deprecation")
    private void disableTransitions() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 34) {
                overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0);
                overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0);
            } else {
                overridePendingTransition(0, 0);
            }
        } catch (Throwable ignored) {}
    }

    @Override
    protected void onPause() {
        main.removeCallbacks(clockTicker);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        CarDisplayController.removeListener(this);
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override
    public void onCarDisplayStateChanged() {
        updateHeader();
        refreshAppGrid();
    }

    private void buildUi() {
        getWindow().setStatusBarColor(BG_OBSIDIAN);
        getWindow().setNavigationBarColor(BG_OBSIDIAN);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG_OBSIDIAN);
        root.setPadding(dp(24), dp(16), dp(24), dp(16));

        // Header bar (>= 76dp interactive height, 32sp bold title)
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(0, 0, 0, dp(16));

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);

        TextView title = new TextView(this);
        title.setText("CarPlay 应用");
        title.setTextSize(32);
        title.setTextColor(CarUiTokens.NIGHT_TEXT_PRIMARY);
        title.setTypeface(UiTheme.font(700));
        titleCol.addView(title);

        clockView = new TextView(this);
        clockView.setTextSize(22);
        clockView.setTextColor(CarUiTokens.NIGHT_TEXT_SECONDARY);
        clockView.setTypeface(UiTheme.font(600));
        UiTheme.applyTabularNums(clockView);
        titleCol.addView(clockView);

        header.addView(titleCol, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        splitPairBtn = createCarPillButton("一键双开 (地图+音乐)", APPLE_BLUE, 0xFF0E6CE0);
        splitPairBtn.setOnClickListener(v -> CarDisplayController.launchSplitDashboardPair(null));
        header.addView(splitPairBtn, headerBtnLp(false));

        toggleModeBtn = createCarPillButton("切换全屏", BG_ELEVATED, BG_ELEVATED_PRESS);
        toggleModeBtn.setOnClickListener(v -> CarDisplayController.toggleSplitMode(null));
        header.addView(toggleModeBtn, headerBtnLp(true));

        Button stopBtn = createCarPillButton("结束投屏", APPLE_RED, 0xFFD93025);
        stopBtn.setOnClickListener(v -> {
            CarDisplayController.requestStopSession();
            finish();
        });
        header.addView(stopBtn, headerBtnLp(true));

        root.addView(header, new LinearLayout.LayoutParams(-1, LinearLayout.LayoutParams.WRAP_CONTENT));

        emptyHint = new TextView(this);
        emptyHint.setText("尚未选择车机应用。\n请在手机端【应用】页勾选常用地图与音乐，或点击【恢复推荐】。");
        emptyHint.setTextSize(24);
        emptyHint.setTextColor(0xFFC4CFDF);
        emptyHint.setGravity(Gravity.CENTER);
        emptyHint.setPadding(dp(24), dp(48), dp(24), dp(24));
        emptyHint.setVisibility(View.GONE);
        root.addView(emptyHint);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOnGenericMotionListener((v, event) -> {
            if (event != null && event.getAction() == android.view.MotionEvent.ACTION_SCROLL) {
                float vScroll = event.getAxisValue(android.view.MotionEvent.AXIS_VSCROLL);
                if (vScroll != 0f) {
                    scroll.smoothScrollBy(0, -Math.round(vScroll * dp(96)));
                    return true;
                }
            }
            return false;
        });
        appGrid = new GridLayout(this);
        appGrid.setAlignmentMode(GridLayout.ALIGN_BOUNDS);
        scroll.addView(appGrid, new ScrollView.LayoutParams(-1, LinearLayout.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1f));

        setContentView(root);
        try {
            WindowInsetsController wic = getWindow().getInsetsController();
            if (wic != null) {
                wic.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                wic.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
            }
        } catch (Throwable ignored) {}
    }

    private LinearLayout.LayoutParams headerBtnLp(boolean marginLeft) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, dp(76));
        if (marginLeft) lp.leftMargin = dp(12);
        return lp;
    }

    private Button createCarPillButton(String text, int bgColor, int pressedColor) {
        Button btn = new Button(this);
        btn.setText(text);
        btn.setAllCaps(false);
        btn.setTextColor(Color.WHITE);
        btn.setTextSize(22);
        btn.setTypeface(UiTheme.font(600));
        btn.setMinimumHeight(dp(CarUiTokens.MIN_TOUCH_TARGET_DP));
        btn.setMinHeight(dp(CarUiTokens.MIN_TOUCH_TARGET_DP));
        btn.setPadding(dp(22), dp(12), dp(22), dp(12));
        btn.setFocusable(true);
        btn.setBackground(createInteractiveBg(bgColor, pressedColor, 20));
        return btn;
    }

    private void updateHeader() {
        boolean split = CarDisplayController.isSplitModeActive();
        if (clockView != null) {
            String time = clockFormat.format(new Date());
            clockView.setText(time + (split ? " · 双卡分屏中" : " · 全屏模式"));
        }
        if (toggleModeBtn != null) {
            toggleModeBtn.setText(split ? "切换全屏" : "切换分屏");
        }
        if (splitPairBtn != null) {
            boolean canSplit = CarDisplayController.getActiveSplitGeometry() != null
                && CarDisplayController.getActiveSplitGeometry().supportsSplit();
            splitPairBtn.setVisibility(canSplit ? View.VISIBLE : View.GONE);
            splitPairBtn.setText(CarDisplayController.getSecondaryDisplayId() > 0
                ? "一键双开 (地图+音乐)" : "分屏进入导航");
        }
    }

    private void refreshAppGrid() {
        if (appGrid == null) return;

        List<String> whitelist = CarDisplayController.loadWhitelistPackages(this);
        DisplayMetrics dm = getResources().getDisplayMetrics();
        int availDp = Math.round(dm.widthPixels / dm.density) - 48;
        int cols = Math.max(3, Math.min(5, availDp / 210));
        String signature = cols + ":" + String.join(",", whitelist);
        if (signature.equals(lastGridSignature)) {
            return;
        }
        lastGridSignature = signature;

        appGrid.removeAllViews();
        List<CarDisplayController.AppEntry> displayApps = CarDisplayController.getWhitelistAppEntries(this);

        if (displayApps.isEmpty()) {
            emptyHint.setVisibility(View.VISIBLE);
            appGrid.setVisibility(View.GONE);
            return;
        }
        emptyHint.setVisibility(View.GONE);
        appGrid.setVisibility(View.VISIBLE);

        appGrid.setColumnCount(cols);

        PackageManager pm = getPackageManager();
        for (int i = 0; i < displayApps.size(); i++) {
            CarDisplayController.AppEntry app = displayApps.get(i);
            LinearLayout card = buildAppCard(pm, app, i);
            GridLayout.LayoutParams lp = new GridLayout.LayoutParams();
            lp.width = 0;
            lp.height = GridLayout.LayoutParams.WRAP_CONTENT;
            lp.columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f);
            lp.setMargins(dp(10), dp(10), dp(10), dp(10));
            appGrid.addView(card, lp);
        }
    }

    private LinearLayout buildAppCard(PackageManager pm, CarDisplayController.AppEntry app, int rank) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setPadding(dp(14), dp(18), dp(14), dp(18));
        card.setMinimumHeight(dp(168));
        card.setFocusable(true);
        card.setClickable(true);
        card.setBackground(createInteractiveBg(BG_CARD, BG_ELEVATED_PRESS, 24));

        ImageView iconView = new ImageView(this);
        iconView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        try {
            Drawable d = iconCache.get(app.packageName);
            if (d == null) {
                d = CarDisplayController.getCachedAppIcon(this, app.packageName);
                if (d == null) {
                    d = pm.getApplicationIcon(app.packageName);
                }
                if (d != null) {
                    iconCache.put(app.packageName, d);
                }
            }
            iconView.setImageDrawable(d);
        } catch (Throwable ignored) {}
        card.addView(iconView, new LinearLayout.LayoutParams(dp(92), dp(92)));

        TextView label = new TextView(this);
        label.setText(app.label);
        label.setTextColor(CarUiTokens.NIGHT_TEXT_PRIMARY);
        label.setTextSize(24);
        label.setTypeface(UiTheme.font(600));
        label.setGravity(Gravity.CENTER);
        label.setMaxLines(1);
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setPadding(dp(4), dp(12), dp(4), 0);
        card.addView(label, new LinearLayout.LayoutParams(-1, LinearLayout.LayoutParams.WRAP_CONTENT));

        int slotHint = CarDisplayLayout.classifyAppSlot(app.packageName);
        if (rank == 0 || rank == 1 || slotHint == CarDisplayLayout.SLOT_SECONDARY) {
            boolean isRight = (rank == 1) || (rank != 0 && slotHint == CarDisplayLayout.SLOT_SECONDARY);
            TextView badge = new TextView(this);
            badge.setText(isRight ? "右屏·音乐" : "左屏·主卡");
            badge.setTextSize(16);
            badge.setTypeface(UiTheme.font(600));
            badge.setTextColor(isRight ? APPLE_GREEN : APPLE_BLUE);
            badge.setPadding(dp(10), dp(3), dp(10), dp(3));
            GradientDrawable bBg = new GradientDrawable();
            bBg.setColor(isRight ? 0xFF102E1C : 0xFF102644);
            bBg.setCornerRadius(dp(99));
            badge.setBackground(bBg);
            LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(-2, -2);
            bLp.topMargin = dp(8);
            card.addView(badge, bLp);
        }

        card.setOnClickListener(v -> launchTargetAppSmart(app));
        card.setOnLongClickListener(v -> {
            showSlotPickerDialog(app);
            return true;
        });
        return card;
    }

    private StateListDrawable createInteractiveBg(int normalColor, int pressedColor, int radiusDp) {
        GradientDrawable focused = new GradientDrawable();
        focused.setColor(BG_ELEVATED);
        focused.setStroke(dp(3), CarUiTokens.FOCUS_RING_BLUE);
        focused.setCornerRadius(dp(radiusDp));

        GradientDrawable pressed = new GradientDrawable();
        pressed.setColor(pressedColor);
        pressed.setStroke(dp(2), Color.WHITE);
        pressed.setCornerRadius(dp(radiusDp));

        GradientDrawable normal = new GradientDrawable();
        normal.setColor(normalColor);
        normal.setStroke(dp(1), BORDER_SUBTLE);
        normal.setCornerRadius(dp(radiusDp));

        StateListDrawable states = new StateListDrawable();
        states.addState(new int[] { android.R.attr.state_pressed }, pressed);
        states.addState(new int[] { android.R.attr.state_focused }, focused);
        states.addState(new int[0], normal);
        return states;
    }

    private void launchTargetAppSmart(CarDisplayController.AppEntry app) {
        int slot = CarDisplayLayout.SLOT_PRIMARY;
        if (CarDisplayController.isSplitModeActive()
                && CarDisplayLayout.classifyAppSlot(app.packageName) == CarDisplayLayout.SLOT_SECONDARY) {
            slot = CarDisplayLayout.SLOT_SECONDARY;
        }
        if (CarDisplayController.launchPackageOnSlot(app.packageName, slot, null)) {
            return;
        }
        fallbackStartHere(app);
    }

    private void showSlotPickerDialog(CarDisplayController.AppEntry app) {
        String[] choices = CarDisplayController.getSecondaryDisplayId() > 0
            ? new String[] { "在左侧主屏打开", "在右侧副屏打开", "全屏模式打开" }
            : new String[] { "直接打开" };
        new AlertDialog.Builder(this)
            .setTitle(app.label)
            .setItems(choices, (d, which) -> {
                if (choices.length == 1) {
                    launchTargetAppSmart(app);
                } else if (which == 0) {
                    CarDisplayController.launchPackageOnSlot(app.packageName, CarDisplayLayout.SLOT_PRIMARY, null);
                } else if (which == 1) {
                    CarDisplayController.launchPackageOnSlot(app.packageName, CarDisplayLayout.SLOT_SECONDARY, null);
                } else {
                    if (CarDisplayController.isSplitModeActive()) {
                        CarDisplayController.toggleSplitMode(null);
                    }
                    CarDisplayController.launchPackageOnSlot(app.packageName, CarDisplayLayout.SLOT_PRIMARY, null);
                }
            })
            .show();
    }

    private void fallbackStartHere(CarDisplayController.AppEntry app) {
        try {
            Intent launch = getPackageManager().getLaunchIntentForPackage(app.packageName);
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ActivityOptions opts = ActivityOptions.makeBasic();
                Display d = getDisplay();
                if (d != null) {
                    opts.setLaunchDisplayId(d.getDisplayId());
                }
                startActivity(launch, opts.toBundle());
                return;
            }
        } catch (Throwable ignored) {}
        Toast.makeText(this, "无法在车机屏打开 " + app.label, Toast.LENGTH_SHORT).show();
    }

    private int dp(int v) {
        return Math.max(1, Math.round(v * getResources().getDisplayMetrics().density));
    }
}
