// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe;

import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import dev.carbridge.probe.data.CarDisplayController;
import dev.carbridge.probe.data.CarMediaSessionTracker;
import dev.carbridge.probe.domain.CarDisplayLayout;

/**
 * Apple CarPlay Dashboard Secondary Right-Card Activity: displays live MediaSession "Now Playing"
 * (album art, 30sp song title, artist, live progress bar, >=80dp transport controls, 1-tap full
 * music app expand), falling back cleanly to a giant clock + music app launchers + screen-off
 * control when no music is playing.
 */
public final class CarPlayMediaCardActivity extends Activity
        implements CarDisplayController.StateListener, CarMediaSessionTracker.Listener {

    private static final int BG_CARD_SHELL = 0xFF0D121E;
    private static final int BG_PANEL = 0xFF151C2C;
    private static final int BG_ELEVATED = 0xFF1E283D;
    private static final int BG_PRESSED = 0xFF2B3B59;
    private static final int APPLE_BLUE = 0xFF0A84FF;
    private static final int APPLE_GREEN = 0xFF30D158;
    private static final int BORDER_SUBTLE = 0xFF28344A;

    private final Handler main = new Handler(Looper.getMainLooper());

    private LinearLayout idleHeaderBox;
    private TextView bigClockTv;
    private TextView dateTv;
    private TextView accessHintTv;

    private LinearLayout nowPlayingBox;
    private TextView appSourceTv;
    private TextView npClockTv;
    private ImageView albumArtIv;
    private TextView artPlaceholderTv;
    private TextView trackTitleTv;
    private TextView trackArtistTv;
    private View progressFillView;
    private View progressRestView;
    private TextView elapsedTv;
    private TextView durationTv;

    private Button playBtn;
    private LinearLayout quickAppsContainer;
    private Button openMusicAppBtn;
    private Button screenPowerBtn;

    private String currentMediaPkg = "";
    private String lastTrackKey = "";
    private Bitmap lastAlbumArt = null;
    private String lastClockStr = "";
    private String lastDateStr = "";
    private Boolean lastScreenOff = null;
    private Boolean lastHasSession = null;
    private Boolean lastHasAccess = null;
    private String lastAppSourceStr = "";
    private String lastTrackTitleStr = "";
    private String lastTrackArtistStr = "";
    private String lastPlayText = "";
    private String lastElapsedStr = "";
    private String lastDurationStr = "";
    private int lastProgressBucket = -1;
    private String lastQuickAppsSignature = null;
    private long nextTickerDelayMs = 1000L;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            refreshAllState();
            main.postDelayed(this, nextTickerDelayMs);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        CarDisplayController.init(this);
        buildUi();
        CarDisplayController.addListener(this);
        CarMediaSessionTracker.addListener(this);
        refreshQuickApps();
        refreshAllState();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshQuickApps();
        refreshAllState();
        main.removeCallbacks(ticker);
        main.postDelayed(ticker, nextTickerDelayMs);
    }

    @Override
    protected void onPause() {
        main.removeCallbacks(ticker);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        CarMediaSessionTracker.removeListener(this);
        CarDisplayController.removeListener(this);
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override
    public void onCarDisplayStateChanged() {
        main.post(() -> {
            refreshAllState();
            refreshQuickApps();
        });
    }

    @Override
    public void onMediaSessionChanged() {
        main.post(this::refreshAllState);
    }

    private void buildUi() {
        getWindow().setStatusBarColor(BG_CARD_SHELL);
        getWindow().setNavigationBarColor(BG_CARD_SHELL);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setBackgroundColor(BG_CARD_SHELL);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(16), dp(20), dp(16));

        // 1A. Idle Clock Header (shown when no active media session)
        idleHeaderBox = new LinearLayout(this);
        idleHeaderBox.setOrientation(LinearLayout.VERTICAL);
        idleHeaderBox.setPadding(dp(18), dp(14), dp(18), dp(14));
        idleHeaderBox.setBackground(panelBg(BG_PANEL, 22));

        LinearLayout statusLine = new LinearLayout(this);
        statusLine.setOrientation(LinearLayout.HORIZONTAL);
        statusLine.setGravity(Gravity.CENTER_VERTICAL);
        TextView dot = new TextView(this);
        dot.setText("● ");
        dot.setTextSize(16);
        dot.setTextColor(APPLE_GREEN);
        statusLine.addView(dot);
        TextView subTitle = new TextView(this);
        subTitle.setText("CarPlay 媒体与车联控制");
        subTitle.setTextSize(20);
        subTitle.getPaint().setFakeBoldText(true);
        subTitle.setTextColor(0xFFB8C4D8);
        statusLine.addView(subTitle);
        idleHeaderBox.addView(statusLine);

        bigClockTv = new TextView(this);
        bigClockTv.setTextSize(54);
        bigClockTv.setTextColor(Color.WHITE);
        bigClockTv.getPaint().setFakeBoldText(true);
        idleHeaderBox.addView(bigClockTv);

        dateTv = new TextView(this);
        dateTv.setTextSize(22);
        dateTv.getPaint().setFakeBoldText(true);
        dateTv.setTextColor(0xFFC4CFDF);
        idleHeaderBox.addView(dateTv);

        accessHintTv = new TextView(this);
        accessHintTv.setText("提示：手机端【设置 → 媒体卡片通知使用权】开启后可显示真实封面与歌名");
        accessHintTv.setTextSize(16);
        accessHintTv.setTextColor(0xFF9FB0C9);
        LinearLayout.LayoutParams ahLp = new LinearLayout.LayoutParams(-1, -2);
        ahLp.topMargin = dp(8);
        idleHeaderBox.addView(accessHintTv, ahLp);

        root.addView(idleHeaderBox, new LinearLayout.LayoutParams(-1, -2));

        // 1B. Live Apple CarPlay "Now Playing" Hero Card
        nowPlayingBox = new LinearLayout(this);
        nowPlayingBox.setOrientation(LinearLayout.VERTICAL);
        nowPlayingBox.setPadding(dp(18), dp(14), dp(18), dp(14));
        nowPlayingBox.setBackground(panelBg(BG_PANEL, 24));
        nowPlayingBox.setVisibility(View.GONE);

        LinearLayout npTopRow = new LinearLayout(this);
        npTopRow.setOrientation(LinearLayout.HORIZONTAL);
        npTopRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView npDot = new TextView(this);
        npDot.setText("● ");
        npDot.setTextSize(16);
        npDot.setTextColor(APPLE_GREEN);
        npTopRow.addView(npDot);

        appSourceTv = new TextView(this);
        appSourceTv.setTextSize(20);
        appSourceTv.getPaint().setFakeBoldText(true);
        appSourceTv.setTextColor(0xFFB8C4D8);
        npTopRow.addView(appSourceTv, new LinearLayout.LayoutParams(0, -2, 1f));

        npClockTv = new TextView(this);
        npClockTv.setTextSize(22);
        npClockTv.getPaint().setFakeBoldText(true);
        npClockTv.setTextColor(Color.WHITE);
        npTopRow.addView(npClockTv);
        nowPlayingBox.addView(npTopRow);

        LinearLayout heroRow = new LinearLayout(this);
        heroRow.setOrientation(LinearLayout.HORIZONTAL);
        heroRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams heroLp = new LinearLayout.LayoutParams(-1, -2);
        heroLp.topMargin = dp(12);

        LinearLayout artFrame = new LinearLayout(this);
        artFrame.setGravity(Gravity.CENTER);
        artFrame.setBackground(panelBg(BG_ELEVATED, 22));
        artFrame.setClipToOutline(true);

        albumArtIv = new ImageView(this);
        albumArtIv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        artFrame.addView(albumArtIv, new LinearLayout.LayoutParams(-1, -1));

        artPlaceholderTv = new TextView(this);
        artPlaceholderTv.setText("🎵");
        artPlaceholderTv.setTextSize(54);
        artPlaceholderTv.setGravity(Gravity.CENTER);
        artPlaceholderTv.setVisibility(View.GONE);
        artFrame.addView(artPlaceholderTv, new LinearLayout.LayoutParams(-1, -1));

        LinearLayout.LayoutParams artLp = new LinearLayout.LayoutParams(dp(140), dp(140));
        artLp.rightMargin = dp(16);
        heroRow.addView(artFrame, artLp);

        LinearLayout metaCol = new LinearLayout(this);
        metaCol.setOrientation(LinearLayout.VERTICAL);

        trackTitleTv = new TextView(this);
        trackTitleTv.setTextSize(30);
        trackTitleTv.getPaint().setFakeBoldText(true);
        trackTitleTv.setTextColor(Color.WHITE);
        trackTitleTv.setMaxLines(2);
        trackTitleTv.setEllipsize(TextUtils.TruncateAt.END);
        metaCol.addView(trackTitleTv);

        trackArtistTv = new TextView(this);
        trackArtistTv.setTextSize(22);
        trackArtistTv.getPaint().setFakeBoldText(true);
        trackArtistTv.setTextColor(0xFFC4CFDF);
        trackArtistTv.setSingleLine(true);
        trackArtistTv.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams artistLp = new LinearLayout.LayoutParams(-1, -2);
        artistLp.topMargin = dp(6);
        metaCol.addView(trackArtistTv, artistLp);

        heroRow.addView(metaCol, new LinearLayout.LayoutParams(0, -2, 1f));
        nowPlayingBox.addView(heroRow, heroLp);

        // Progress Bar
        LinearLayout trackBar = new LinearLayout(this);
        trackBar.setOrientation(LinearLayout.HORIZONTAL);
        trackBar.setBackground(panelBg(0xFF232D42, 6));
        trackBar.setClipToOutline(true);
        LinearLayout.LayoutParams tbLp = new LinearLayout.LayoutParams(-1, dp(10));
        tbLp.topMargin = dp(14);

        progressFillView = new View(this);
        progressFillView.setBackgroundColor(APPLE_BLUE);
        progressRestView = new View(this);
        progressRestView.setBackgroundColor(Color.TRANSPARENT);
        trackBar.addView(progressFillView, new LinearLayout.LayoutParams(0, -1, 0.01f));
        trackBar.addView(progressRestView, new LinearLayout.LayoutParams(0, -1, 0.99f));
        nowPlayingBox.addView(trackBar, tbLp);

        LinearLayout timeRow = new LinearLayout(this);
        timeRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams trLp = new LinearLayout.LayoutParams(-1, -2);
        trLp.topMargin = dp(6);
        elapsedTv = new TextView(this);
        elapsedTv.setTextSize(18);
        elapsedTv.getPaint().setFakeBoldText(true);
        elapsedTv.setTextColor(0xFFB8C4D8);
        durationTv = new TextView(this);
        durationTv.setTextSize(18);
        durationTv.getPaint().setFakeBoldText(true);
        durationTv.setTextColor(0xFFB8C4D8);
        timeRow.addView(elapsedTv, new LinearLayout.LayoutParams(0, -2, 1f));
        timeRow.addView(durationTv);
        nowPlayingBox.addView(timeRow, trLp);

        root.addView(nowPlayingBox, new LinearLayout.LayoutParams(-1, -2));

        // 2. Universal Media Transport Card (>= 80dp circular targets)
        LinearLayout mediaBox = new LinearLayout(this);
        mediaBox.setOrientation(LinearLayout.HORIZONTAL);
        mediaBox.setGravity(Gravity.CENTER);
        mediaBox.setPadding(dp(12), dp(14), dp(12), dp(14));
        mediaBox.setBackground(panelBg(BG_PANEL, 22));
        LinearLayout.LayoutParams mediaLp = new LinearLayout.LayoutParams(-1, -2);
        mediaLp.topMargin = dp(12);

        Button prevBtn = createTransportButton("⏮", BG_ELEVATED, BG_PRESSED, 80);
        prevBtn.setOnClickListener(v -> CarMediaSessionTracker.skipPrevious(this));

        playBtn = createTransportButton("⏯", APPLE_BLUE, 0xFF0E6CE0, 88);
        playBtn.setOnClickListener(v -> CarMediaSessionTracker.playPause(this));

        Button nextBtn = createTransportButton("⏭", BG_ELEVATED, BG_PRESSED, 80);
        nextBtn.setOnClickListener(v -> CarMediaSessionTracker.skipNext(this));

        mediaBox.addView(prevBtn, new LinearLayout.LayoutParams(dp(80), dp(80)));
        LinearLayout.LayoutParams playLp = new LinearLayout.LayoutParams(dp(88), dp(88));
        playLp.leftMargin = dp(22);
        playLp.rightMargin = dp(22);
        mediaBox.addView(playBtn, playLp);
        mediaBox.addView(nextBtn, new LinearLayout.LayoutParams(dp(80), dp(80)));
        root.addView(mediaBox, mediaLp);

        // 3. Quick Launch Music Apps container (shown when no session active)
        quickAppsContainer = new LinearLayout(this);
        quickAppsContainer.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams qaLp = new LinearLayout.LayoutParams(-1, 0, 1f);
        qaLp.topMargin = dp(12);
        root.addView(quickAppsContainer, qaLp);

        // 4. Bottom Action Row: Expand Full Music App + Screen Off (>= 76dp height)
        LinearLayout bottomRow = new LinearLayout(this);
        bottomRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams brLp = new LinearLayout.LayoutParams(-1, dp(76));
        brLp.topMargin = dp(12);

        openMusicAppBtn = new Button(this);
        openMusicAppBtn.setAllCaps(false);
        openMusicAppBtn.setText("展开完整 App");
        openMusicAppBtn.setTextColor(Color.WHITE);
        openMusicAppBtn.setTextSize(20);
        openMusicAppBtn.getPaint().setFakeBoldText(true);
        openMusicAppBtn.setMinimumHeight(dp(76));
        openMusicAppBtn.setPadding(dp(14), dp(10), dp(14), dp(10));
        openMusicAppBtn.setFocusable(true);
        openMusicAppBtn.setBackground(createInteractiveBg(BG_ELEVATED, BG_PRESSED, 20));
        openMusicAppBtn.setVisibility(View.GONE);
        openMusicAppBtn.setOnClickListener(v -> {
            if (!currentMediaPkg.isEmpty()) {
                CarDisplayController.launchPackageOnSlot(
                    currentMediaPkg, CarDisplayLayout.SLOT_SECONDARY, null);
            }
        });
        LinearLayout.LayoutParams omLp = new LinearLayout.LayoutParams(0, dp(76), 1f);
        omLp.rightMargin = dp(10);
        bottomRow.addView(openMusicAppBtn, omLp);

        screenPowerBtn = new Button(this);
        screenPowerBtn.setAllCaps(false);
        screenPowerBtn.setTextColor(Color.WHITE);
        screenPowerBtn.setTextSize(20);
        screenPowerBtn.getPaint().setFakeBoldText(true);
        screenPowerBtn.setMinimumHeight(dp(76));
        screenPowerBtn.setPadding(dp(14), dp(10), dp(14), dp(10));
        screenPowerBtn.setFocusable(true);
        screenPowerBtn.setBackground(createInteractiveBg(BG_ELEVATED, BG_PRESSED, 20));
        screenPowerBtn.setOnClickListener(v -> {
            boolean nextOff = !CarDisplayController.isPhysicalScreenOff();
            CarDisplayController.setPhysicalScreenOff(nextOff);
            refreshAllState();
        });
        bottomRow.addView(screenPowerBtn, new LinearLayout.LayoutParams(0, dp(76), 1f));
        root.addView(bottomRow, brLp);

        scroll.addView(root);
        setContentView(scroll);
        try {
            WindowInsetsController wic = getWindow().getInsetsController();
            if (wic != null) {
                wic.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                wic.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
            }
        } catch (Throwable ignored) {}
    }

    private GradientDrawable panelBg(int color, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setStroke(dp(1), BORDER_SUBTLE);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    private Button createTransportButton(String symbol, int normalColor, int pressedColor, int sizeDp) {
        Button btn = new Button(this);
        btn.setText(symbol);
        btn.setAllCaps(false);
        btn.setTextColor(Color.WHITE);
        btn.setTextSize(30);
        btn.setMinimumWidth(dp(sizeDp));
        btn.setMinimumHeight(dp(sizeDp));
        btn.setPadding(0, 0, 0, 0);
        btn.setFocusable(true);
        btn.setBackground(createInteractiveBg(normalColor, pressedColor, sizeDp / 2));
        return btn;
    }

    private void refreshAllState() {
        Date now = new Date();
        String timeStr = new SimpleDateFormat("HH:mm", Locale.getDefault()).format(now);
        if (!timeStr.equals(lastClockStr)) {
            lastClockStr = timeStr;
            if (bigClockTv != null) bigClockTv.setText(timeStr);
            if (npClockTv != null) npClockTv.setText(timeStr);
        }
        String dateStr = new SimpleDateFormat("M月d日 EEEE", Locale.CHINA).format(now);
        if (!dateStr.equals(lastDateStr)) {
            lastDateStr = dateStr;
            if (dateTv != null) dateTv.setText(dateStr);
        }
        boolean off = CarDisplayController.isPhysicalScreenOff();
        if (lastScreenOff == null || lastScreenOff.booleanValue() != off) {
            lastScreenOff = Boolean.valueOf(off);
            if (screenPowerBtn != null) {
                screenPowerBtn.setText(off ? "☀️ 点亮手机屏" : "🌙 熄灭手机屏");
            }
        }

        CarMediaSessionTracker.NowPlayingSnapshot snap =
            CarMediaSessionTracker.queryNowPlaying(this, lastTrackKey, lastAlbumArt);
        if (snap.hasSession) {
            currentMediaPkg = snap.packageName;
            if (lastHasSession == null || !lastHasSession.booleanValue()) {
                lastHasSession = Boolean.TRUE;
                idleHeaderBox.setVisibility(View.GONE);
                nowPlayingBox.setVisibility(View.VISIBLE);
                quickAppsContainer.setVisibility(View.GONE);
            }
            int expandVis = snap.packageName.isEmpty() ? View.GONE : View.VISIBLE;
            if (openMusicAppBtn.getVisibility() != expandVis) {
                openMusicAppBtn.setVisibility(expandVis);
            }

            String appSrc = snap.appLabel.isEmpty() ? "正在播放" : snap.appLabel;
            if (!appSrc.equals(lastAppSourceStr)) {
                lastAppSourceStr = appSrc;
                appSourceTv.setText(appSrc);
            }
            if (!snap.title.equals(lastTrackTitleStr)) {
                lastTrackTitleStr = snap.title;
                trackTitleTv.setText(snap.title);
            }
            String artistStr = snap.artist.isEmpty()
                ? (snap.album.isEmpty() ? "CarPlay 音频" : snap.album)
                : snap.artist;
            if (!artistStr.equals(lastTrackArtistStr)) {
                lastTrackArtistStr = artistStr;
                trackArtistTv.setText(artistStr);
            }

            if (!snap.trackKey.equals(lastTrackKey) || snap.albumArt != lastAlbumArt) {
                lastTrackKey = snap.trackKey;
                lastAlbumArt = snap.albumArt;
                if (snap.albumArt != null) {
                    albumArtIv.setImageBitmap(snap.albumArt);
                    if (albumArtIv.getVisibility() != View.VISIBLE) albumArtIv.setVisibility(View.VISIBLE);
                    if (artPlaceholderTv.getVisibility() != View.GONE) artPlaceholderTv.setVisibility(View.GONE);
                } else {
                    albumArtIv.setImageDrawable(null);
                    if (albumArtIv.getVisibility() != View.GONE) albumArtIv.setVisibility(View.GONE);
                    if (artPlaceholderTv.getVisibility() != View.VISIBLE) artPlaceholderTv.setVisibility(View.VISIBLE);
                }
            }

            String nextPlayText = snap.isPlaying ? "⏸" : "▶";
            if (!nextPlayText.equals(lastPlayText)) {
                lastPlayText = nextPlayText;
                playBtn.setText(nextPlayText);
            }

            int bucket = 1;
            if (snap.durationMs > 0L) {
                bucket = Math.max(1, Math.min(99, Math.round((snap.positionMs * 100f) / snap.durationMs)));
            }
            if (bucket != lastProgressBucket) {
                lastProgressBucket = bucket;
                float frac = bucket / 100f;
                LinearLayout.LayoutParams fp = (LinearLayout.LayoutParams) progressFillView.getLayoutParams();
                LinearLayout.LayoutParams rp = (LinearLayout.LayoutParams) progressRestView.getLayoutParams();
                fp.weight = frac;
                rp.weight = Math.max(0.01f, 1.0f - frac);
                progressFillView.setLayoutParams(fp);
                progressRestView.setLayoutParams(rp);
            }

            String elStr = formatMs(snap.positionMs);
            if (!elStr.equals(lastElapsedStr)) {
                lastElapsedStr = elStr;
                elapsedTv.setText(elStr);
            }
            String durStr = snap.durationMs > 0L ? formatMs(snap.durationMs) : "--:--";
            if (!durStr.equals(lastDurationStr)) {
                lastDurationStr = durStr;
                durationTv.setText(durStr);
            }
            nextTickerDelayMs = snap.isPlaying ? 1000L : 3000L;
        } else {
            currentMediaPkg = "";
            lastTrackKey = "";
            lastAlbumArt = null;
            lastProgressBucket = -1;
            if (lastHasSession == null || lastHasSession.booleanValue()) {
                lastHasSession = Boolean.FALSE;
                idleHeaderBox.setVisibility(View.VISIBLE);
                nowPlayingBox.setVisibility(View.GONE);
                quickAppsContainer.setVisibility(View.VISIBLE);
                openMusicAppBtn.setVisibility(View.GONE);
            }
            if (lastHasAccess == null || lastHasAccess.booleanValue() != snap.hasAccess) {
                lastHasAccess = Boolean.valueOf(snap.hasAccess);
                accessHintTv.setVisibility(snap.hasAccess ? View.GONE : View.VISIBLE);
            }
            if (!"⏯".equals(lastPlayText)) {
                lastPlayText = "⏯";
                playBtn.setText("⏯");
            }
            nextTickerDelayMs = 15_000L;
        }
    }

    private static String formatMs(long ms) {
        long sec = Math.max(0L, ms / 1000L);
        return String.format(Locale.US, "%d:%02d", sec / 60L, sec % 60L);
    }

    private void refreshQuickApps() {
        if (quickAppsContainer == null) return;

        List<String> whitelist = CarDisplayController.loadWhitelistPackages(this);
        String sig = String.join(",", whitelist);
        if (sig.equals(lastQuickAppsSignature)) {
            return;
        }
        lastQuickAppsSignature = sig;
        quickAppsContainer.removeAllViews();

        List<CarDisplayController.AppEntry> installed = CarDisplayController.getInstalledLaunchableApps(this);
        Map<String, CarDisplayController.AppEntry> byPkg = new LinkedHashMap<>();
        for (CarDisplayController.AppEntry e : installed) {
            byPkg.put(e.packageName, e);
        }

        List<CarDisplayController.AppEntry> musicApps = new ArrayList<>();
        List<CarDisplayController.AppEntry> fallbackApps = new ArrayList<>();
        for (String pkg : whitelist) {
            CarDisplayController.AppEntry e = byPkg.get(pkg);
            if (e == null) continue;
            if (CarDisplayLayout.classifyAppSlot(pkg) == CarDisplayLayout.SLOT_SECONDARY) {
                musicApps.add(e);
            } else {
                fallbackApps.add(e);
            }
        }
        List<CarDisplayController.AppEntry> chosen = new ArrayList<>(musicApps);
        for (CarDisplayController.AppEntry fb : fallbackApps) {
            if (chosen.size() >= 2) break;
            if (!chosen.contains(fb)) chosen.add(fb);
        }

        PackageManager pm = getPackageManager();
        int count = Math.min(2, chosen.size());
        for (int i = 0; i < count; i++) {
            quickAppsContainer.addView(buildQuickAppRow(pm, chosen.get(i), i < count - 1));
        }
    }

    private View buildQuickAppRow(PackageManager pm, CarDisplayController.AppEntry app, boolean bottomGap) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(76));
        row.setPadding(dp(16), dp(12), dp(16), dp(12));
        row.setFocusable(true);
        row.setClickable(true);
        row.setBackground(createInteractiveBg(BG_PANEL, BG_PRESSED, 18));

        ImageView icon = new ImageView(this);
        try {
            Drawable d = pm.getApplicationIcon(app.packageName);
            icon.setImageDrawable(d);
        } catch (Throwable ignored) {}
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(46), dp(46));
        iconLp.rightMargin = dp(14);
        row.addView(icon, iconLp);

        TextView name = new TextView(this);
        name.setText(app.label);
        name.setTextSize(24);
        name.getPaint().setFakeBoldText(true);
        name.setTextColor(Color.WHITE);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(name, new LinearLayout.LayoutParams(0, -2, 1f));

        TextView chevron = new TextView(this);
        chevron.setText("打开 ›");
        chevron.setTextSize(20);
        chevron.getPaint().setFakeBoldText(true);
        chevron.setTextColor(APPLE_BLUE);
        row.addView(chevron);

        row.setOnClickListener(v ->
            CarDisplayController.launchPackageOnSlot(app.packageName, CarDisplayLayout.SLOT_SECONDARY, null));

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        if (bottomGap) lp.bottomMargin = dp(10);
        row.setLayoutParams(lp);
        return row;
    }

    private StateListDrawable createInteractiveBg(int normalColor, int pressedColor, int radiusDp) {
        GradientDrawable focused = new GradientDrawable();
        focused.setColor(BG_ELEVATED);
        focused.setStroke(dp(3), APPLE_BLUE);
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

    private int dp(int v) {
        return Math.max(1, Math.round(v * getResources().getDisplayMetrics().density));
    }
}
