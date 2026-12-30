// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.ui;

import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import dev.carbridge.probe.data.CarBridgeEngine;
import dev.carbridge.probe.data.CarDisplayController;
import dev.carbridge.probe.domain.CarDisplayLayout;

/**
 * Tab 2 (应用): Apple CarPlay minimalist whitelist manager featuring a top dual-slot Dock card
 * and a smooth recycled {@link ListView} (zero {@code androidx} dependency) with Day/Night support.
 */
public final class AppsTabView extends LinearLayout {

    private static final class LoadedApp {
        final CarDisplayController.AppEntry entry;
        final Drawable icon;

        LoadedApp(CarDisplayController.AppEntry entry, Drawable icon) {
            this.entry = entry;
            this.icon = icon;
        }
    }

    private static final class ListRow {
        final boolean isHeader;
        final String headerTitle;
        final LoadedApp app;
        final int slotRank;
        final boolean showPkg;

        static ListRow header(String title) {
            return new ListRow(true, title, null, -1, false);
        }

        static ListRow app(LoadedApp app, int slotRank, boolean showPkg) {
            return new ListRow(false, null, app, slotRank, showPkg);
        }

        private ListRow(boolean isHeader, String headerTitle, LoadedApp app, int slotRank, boolean showPkg) {
            this.isHeader = isHeader;
            this.headerTitle = headerTitle;
            this.app = app;
            this.slotRank = slotRank;
            this.showPkg = showPkg;
        }
    }

    private final Context ctx;
    private final CarBridgeEngine engine;
    private final UiTheme theme;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService loader = Executors.newSingleThreadExecutor();

    private static final int FILTER_ALL = 0;
    private static final int FILTER_SELECTED = 1;
    private static final int FILTER_NAV = 2;
    private static final int FILTER_AUDIO = 3;

    private final TextView summaryText;
    private final Button restoreBtn;
    private final EditText searchInput;
    private final ImageView clearSearchBtn;
    private final TextView[] filterChips = new TextView[4];
    private int activeFilter = FILTER_ALL;

    // Top Dual-Slot CarPlay Dock Card
    private final LinearLayout dockSlotsCard;
    private final LinearLayout slot0Box;
    private final ImageView slot0Icon;
    private final TextView slot0Title;
    private final LinearLayout slot1Box;
    private final ImageView slot1Icon;
    private final TextView slot1Title;
    private final ImageView swapBtn;

    private final ListView listView;
    private final AppsAdapter adapter;

    private List<LoadedApp> allApps = new ArrayList<>();
    private final Map<String, LoadedApp> appByPkg = new HashMap<>();
    private final List<ListRow> rows = new ArrayList<>();
    private boolean appsLoaded = false;
    private String queryText = "";

    public AppsTabView(Context ctx, CarBridgeEngine engine, UiTheme theme) {
        super(ctx);
        this.ctx = ctx;
        this.engine = engine;
        this.theme = theme;
        setOrientation(VERTICAL);

        int pad = UiTheme.dp(ctx, 16);
        LinearLayout top = new LinearLayout(ctx);
        top.setOrientation(VERTICAL);
        top.setPadding(pad, UiTheme.dp(ctx, 12), pad, UiTheme.dp(ctx, 8));

        LinearLayout headerRow = new LinearLayout(ctx);
        headerRow.setOrientation(HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout titleBox = new LinearLayout(ctx);
        titleBox.setOrientation(VERTICAL);
        titleBox.addView(theme.label(ctx, "车机应用", 24, theme.textPrimary, 700));
        summaryText = theme.label(ctx, "正在读取手机里的应用...", 12, theme.textSecondary, 400);
        titleBox.addView(summaryText);
        headerRow.addView(titleBox, new LayoutParams(0, -2, 1f));

        restoreBtn = theme.tonalButton(ctx, "恢复推荐");
        restoreBtn.setTextSize(13);
        restoreBtn.setOnClickListener(v -> restoreDefaults());
        headerRow.addView(restoreBtn, new LayoutParams(-2, UiTheme.dp(ctx, 38)));
        top.addView(headerRow);

        // Material 3 pill SearchBar (tonal surfaceLow, borderless)
        LinearLayout searchBox = new LinearLayout(ctx);
        searchBox.setOrientation(HORIZONTAL);
        searchBox.setGravity(Gravity.CENTER_VERTICAL);
        searchBox.setBackground(theme.roundedBg(ctx, theme.surfaceLow, Color.TRANSPARENT, 0, 99));
        searchBox.setPadding(UiTheme.dp(ctx, 16), 0, UiTheme.dp(ctx, 12), 0);
        ImageView searchIcon = new ImageView(ctx);
        searchIcon.setImageDrawable(CarBridgeIcons.create(ctx, CarBridgeIcons.Kind.SEARCH, 18, theme.textSecondary));
        LayoutParams siLp = new LayoutParams(UiTheme.dp(ctx, 18), UiTheme.dp(ctx, 18));
        siLp.rightMargin = UiTheme.dp(ctx, 10);
        searchBox.addView(searchIcon, siLp);

        searchInput = new EditText(ctx);
        searchInput.setSingleLine(true);
        searchInput.setHint("搜索应用（如高德地图、QQ音乐）");
        searchInput.setTextColor(theme.textPrimary);
        searchInput.setHintTextColor(theme.textSecondary);
        searchInput.setTextSize(14);
        searchInput.setBackground(null);
        searchInput.setPadding(0, UiTheme.dp(ctx, 10), 0, UiTheme.dp(ctx, 10));
        searchInput.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            public void onTextChanged(CharSequence s, int start, int before, int count) {}
            public void afterTextChanged(Editable s) {
                queryText = s != null ? s.toString().trim().toLowerCase(Locale.ROOT) : "";
                clearSearchBtn.setVisibility(queryText.isEmpty() ? GONE : VISIBLE);
                rebuildList();
            }
        });
        searchBox.addView(searchInput, new LayoutParams(0, -1, 1f));

        clearSearchBtn = new ImageView(ctx);
        clearSearchBtn.setImageDrawable(CarBridgeIcons.create(ctx, CarBridgeIcons.Kind.CLOSE, 16, theme.textSecondary));
        clearSearchBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        clearSearchBtn.setBackground(theme.rippleBg(ctx, Color.TRANSPARENT, Color.TRANSPARENT, 0, 99));
        int clrPad = UiTheme.dp(ctx, 6);
        clearSearchBtn.setPadding(clrPad, clrPad, clrPad, clrPad);
        clearSearchBtn.setVisibility(GONE);
        clearSearchBtn.setOnClickListener(v -> searchInput.setText(""));
        searchBox.addView(clearSearchBtn, new LayoutParams(UiTheme.dp(ctx, 28), UiTheme.dp(ctx, 28)));

        LayoutParams searchLp = new LayoutParams(-1, UiTheme.dp(ctx, 48));
        searchLp.topMargin = UiTheme.dp(ctx, 12);
        top.addView(searchBox, searchLp);

        // 4 Material 3 Filter Chips (全部 / 已添加 / 导航 / 音乐音频)
        LinearLayout filterStrip = new LinearLayout(ctx);
        filterStrip.setOrientation(HORIZONTAL);
        filterStrip.setGravity(Gravity.CENTER_VERTICAL);
        String[] filterLabels = new String[]{"全部", "已添加", "导航", "音乐音频"};
        for (int i = 0; i < 4; i++) {
            final int filterIdx = i;
            TextView chip = theme.label(ctx, filterLabels[i], 13, theme.textSecondary, 600);
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(UiTheme.dp(ctx, 14), UiTheme.dp(ctx, 7), UiTheme.dp(ctx, 14), UiTheme.dp(ctx, 7));
            chip.setOnClickListener(v -> {
                if (activeFilter != filterIdx) {
                    activeFilter = filterIdx;
                    updateFilterChipStyles();
                    rebuildList();
                }
            });
            LayoutParams cLp = new LayoutParams(-2, -2);
            if (i < 3) cLp.rightMargin = UiTheme.dp(ctx, 8);
            filterStrip.addView(chip, cLp);
            filterChips[i] = chip;
        }
        updateFilterChipStyles();
        LayoutParams fsLp = new LayoutParams(-1, -2);
        fsLp.topMargin = UiTheme.dp(ctx, 10);
        top.addView(filterStrip, fsLp);

        // Compact 2-Slot Quick Preview Card (borderless M3 card)
        dockSlotsCard = theme.card(ctx, 14);
        LinearLayout dockHead = new LinearLayout(ctx);
        dockHead.setOrientation(HORIZONTAL);
        dockHead.setGravity(Gravity.CENTER_VERTICAL);
        dockHead.addView(theme.label(ctx, "车机常驻快捷位", 13, theme.textPrimary, 600),
            new LayoutParams(0, -2, 1f));
        dockHead.addView(theme.label(ctx, "点击更换 · 中间互换", 11, theme.textSecondary, 400));
        dockSlotsCard.addView(dockHead);

        LinearLayout slotsRow = new LinearLayout(ctx);
        slotsRow.setOrientation(HORIZONTAL);
        slotsRow.setGravity(Gravity.CENTER_VERTICAL);
        slotsRow.setPadding(0, UiTheme.dp(ctx, 10), 0, 0);

        slot0Icon = new ImageView(ctx);
        slot0Title = theme.label(ctx, "未设置", 13, theme.textPrimary, 600);
        slot0Box = buildDockSlotBox("主画面常用", theme.primaryContainer, theme.primary, slot0Icon, slot0Title);
        slot0Box.setOnClickListener(v -> showDockSlotPickerSheet(0));
        slotsRow.addView(slot0Box, new LayoutParams(0, -2, 1f));

        swapBtn = new ImageView(ctx);
        swapBtn.setImageDrawable(CarBridgeIcons.create(ctx, CarBridgeIcons.Kind.SWAP, 18, theme.primary));
        swapBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        swapBtn.setBackground(theme.rippleBg(ctx, theme.surfaceLow, Color.TRANSPARENT, 0, 99));
        int sp = UiTheme.dp(ctx, 8);
        swapBtn.setPadding(sp, sp, sp, sp);
        swapBtn.setOnClickListener(v -> swapTopTwoSlots());
        LayoutParams swpLp = new LayoutParams(UiTheme.dp(ctx, 34), UiTheme.dp(ctx, 34));
        swpLp.leftMargin = UiTheme.dp(ctx, 8);
        swpLp.rightMargin = UiTheme.dp(ctx, 8);
        slotsRow.addView(swapBtn, swpLp);

        slot1Icon = new ImageView(ctx);
        slot1Title = theme.label(ctx, "未设置", 13, theme.textPrimary, 600);
        slot1Box = buildDockSlotBox("音乐快捷位", theme.successBg, theme.success, slot1Icon, slot1Title);
        slot1Box.setOnClickListener(v -> showDockSlotPickerSheet(1));
        slotsRow.addView(slot1Box, new LayoutParams(0, -2, 1f));

        dockSlotsCard.addView(slotsRow);
        LayoutParams dockLp = new LayoutParams(-1, -2);
        dockLp.topMargin = UiTheme.dp(ctx, 10);
        top.addView(dockSlotsCard, dockLp);
        addView(top);

        // Recycled ListView for smooth 60fps scrolling even with 150+ installed apps
        listView = new ListView(ctx);
        listView.setDivider(new ColorDrawable(Color.TRANSPARENT));
        listView.setDividerHeight(0);
        listView.setVerticalScrollBarEnabled(false);
        listView.setSelector(new ColorDrawable(Color.TRANSPARENT));
        listView.setPadding(pad, 0, pad, UiTheme.dp(ctx, 20));
        listView.setClipToPadding(false);
        adapter = new AppsAdapter();
        listView.setAdapter(adapter);
        addView(listView, new LayoutParams(-1, 0, 1f));

        loadAppsAsync();
    }

    private void updateFilterChipStyles() {
        for (int i = 0; i < filterChips.length; i++) {
            boolean on = (i == activeFilter);
            filterChips[i].setBackground(theme.rippleBg(
                ctx,
                on ? theme.secondaryContainer : theme.surfaceLow,
                Color.TRANSPARENT,
                0, 99));
            filterChips[i].setTextColor(on ? theme.onSecondaryContainer : theme.textSecondary);
        }
    }

    private void showDockSlotPickerSheet(int targetRank) {
        List<String> whitelist = CarDisplayController.loadWhitelistPackages(ctx);
        Set<String> whitelistSet = new LinkedHashSet<>(whitelist);
        List<LoadedApp> candidates = new ArrayList<>();
        for (String pkg : whitelist) {
            LoadedApp la = appByPkg.get(pkg);
            if (la != null) candidates.add(la);
        }
        List<LoadedApp> extraInstalled = new ArrayList<>();
        for (LoadedApp la : allApps) {
            if (!whitelistSet.contains(la.entry.packageName)) {
                extraInstalled.add(la);
            }
        }
        candidates.addAll(extraInstalled);
        if (candidates.isEmpty()) {
            Toast.makeText(ctx, "尚未加载到可固定的应用", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] labels = new String[candidates.size()];
        for (int i = 0; i < candidates.size(); i++) {
            LoadedApp la = candidates.get(i);
            labels[i] = whitelistSet.contains(la.entry.packageName)
                ? la.entry.label
                : (la.entry.label + "（自动加入白名单）");
        }
        int selected = targetRank < whitelist.size() ? targetRank : 0;
        BottomSheetDialogHelper.showSingleChoice(
            ctx,
            theme,
            targetRank == 0 ? "更换左屏主卡快捷应用" : "更换右屏副卡快捷应用",
            "可直接从全部已安装应用中选择（将固定在左侧 Dock 槽位 " + (targetRank + 1) + "）",
            labels,
            selected,
            which -> assignAppToSlot(candidates.get(which).entry.packageName, targetRank));
    }

    private LinearLayout buildDockSlotBox(
            String roleLabel, int badgeBg, int badgeFg, ImageView iconOut, TextView titleOut) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setBackground(theme.rippleBg(ctx, theme.surfaceLow, Color.TRANSPARENT, 0, 14));
        box.setPadding(UiTheme.dp(ctx, 10), UiTheme.dp(ctx, 8), UiTheme.dp(ctx, 10), UiTheme.dp(ctx, 8));

        LayoutParams iconLp = new LayoutParams(UiTheme.dp(ctx, 30), UiTheme.dp(ctx, 30));
        iconLp.rightMargin = UiTheme.dp(ctx, 8);
        box.addView(iconOut, iconLp);

        LinearLayout texts = new LinearLayout(ctx);
        texts.setOrientation(VERTICAL);
        TextView role = theme.label(ctx, roleLabel, 10, badgeFg, true);
        titleOut.setSingleLine(true);
        texts.addView(role);
        texts.addView(titleOut);
        box.addView(texts, new LayoutParams(0, -2, 1f));
        return box;
    }

    private void loadAppsAsync() {
        loader.execute(() -> {
            List<CarDisplayController.AppEntry> entries = CarDisplayController.getInstalledLaunchableApps(ctx);
            PackageManager pm = ctx.getPackageManager();
            List<LoadedApp> loaded = new ArrayList<>(entries.size());
            Map<String, LoadedApp> byPkg = new HashMap<>(entries.size());
            for (CarDisplayController.AppEntry e : entries) {
                Drawable icon = null;
                try {
                    icon = pm.getApplicationIcon(e.packageName);
                } catch (Throwable ignored) {}
                LoadedApp item = new LoadedApp(e, icon);
                loaded.add(item);
                byPkg.put(e.packageName, item);
            }
            main.post(() -> {
                allApps = loaded;
                appByPkg.clear();
                appByPkg.putAll(byPkg);
                appsLoaded = true;
                rebuildList();
            });
        });
    }

    public void refresh() {
        restoreBtn.setEnabled(!engine.isBusy());
        if (appsLoaded) {
            rebuildList();
        }
    }

    private void restoreDefaults() {
        if (!appsLoaded || allApps.isEmpty()) return;
        List<String> installed = new ArrayList<>(allApps.size());
        for (LoadedApp a : allApps) {
            installed.add(a.entry.packageName);
        }
        List<String> defaults = CarDisplayLayout.resolveDefaultWhitelist(installed);
        CarDisplayController.saveWhitelistPackages(ctx, defaults);
        Toast.makeText(ctx, "已恢复推荐白名单（" + defaults.size() + " 个应用）", Toast.LENGTH_SHORT).show();
        rebuildList();
    }

    private void swapTopTwoSlots() {
        List<String> current = new ArrayList<>(CarDisplayController.loadWhitelistPackages(ctx));
        List<String> installedWl = new ArrayList<>();
        for (String p : current) {
            if (appByPkg.containsKey(p)) installedWl.add(p);
        }
        if (installedWl.size() < 2) {
            Toast.makeText(ctx, "请至少勾选 2 个车载应用", Toast.LENGTH_SHORT).show();
            return;
        }
        String first = installedWl.get(0);
        String second = installedWl.get(1);
        int i0 = current.indexOf(first);
        int i1 = current.indexOf(second);
        if (i0 >= 0 && i1 >= 0) {
            current.set(i0, second);
            current.set(i1, first);
            CarDisplayController.saveWhitelistPackages(ctx, current);
            Toast.makeText(ctx, "已互换车机左屏主卡与右屏副卡", Toast.LENGTH_SHORT).show();
            rebuildList();
        }
    }

    private void rebuildList() {
        if (!appsLoaded) return;
        List<String> whitelist = new ArrayList<>(CarDisplayController.loadWhitelistPackages(ctx));
        Map<String, Integer> rankMap = new HashMap<>();
        List<LoadedApp> installedSelected = new ArrayList<>();
        for (int i = 0; i < whitelist.size(); i++) {
            String pkg = whitelist.get(i);
            rankMap.put(pkg, i);
            LoadedApp la = appByPkg.get(pkg);
            if (la != null) installedSelected.add(la);
        }

        // Update top dual-slot Dock card
        dockSlotsCard.setVisibility(queryText.isEmpty() ? VISIBLE : GONE);
        if (installedSelected.size() > 0) {
            LoadedApp s0 = installedSelected.get(0);
            slot0Icon.setImageDrawable(s0.icon);
            slot0Title.setText(s0.entry.label);
        } else {
            slot0Icon.setImageDrawable(null);
            slot0Title.setText("未配置");
        }
        if (installedSelected.size() > 1) {
            LoadedApp s1 = installedSelected.get(1);
            slot1Icon.setImageDrawable(s1.icon);
            slot1Title.setText(s1.entry.label);
            swapBtn.setAlpha(1.0f);
        } else {
            slot1Icon.setImageDrawable(null);
            slot1Title.setText("未配置");
            swapBtn.setAlpha(0.4f);
        }

        List<LoadedApp> selectedRows = new ArrayList<>();
        List<LoadedApp> unselectedRows = new ArrayList<>();
        for (LoadedApp app : allApps) {
            boolean matchesQuery = queryText.isEmpty()
                || app.entry.label.toLowerCase(Locale.ROOT).contains(queryText)
                || app.entry.packageName.toLowerCase(Locale.ROOT).contains(queryText);
            if (!matchesQuery) continue;
            boolean isSelected = rankMap.containsKey(app.entry.packageName);
            if (activeFilter == FILTER_SELECTED && !isSelected) continue;
            if (activeFilter == FILTER_NAV
                    && CarDisplayLayout.classifyAppSlot(app.entry.packageName) != CarDisplayLayout.SLOT_PRIMARY) {
                continue;
            }
            if (activeFilter == FILTER_AUDIO
                    && CarDisplayLayout.classifyAppSlot(app.entry.packageName) != CarDisplayLayout.SLOT_SECONDARY) {
                continue;
            }
            if (isSelected) {
                selectedRows.add(app);
            } else {
                unselectedRows.add(app);
            }
        }
        summaryText.setText("已添加 " + installedSelected.size() + " 个应用 · 前 2 个常驻左侧栏");

        Collections.sort(selectedRows, (a, b) -> Integer.compare(
            rankMap.getOrDefault(a.entry.packageName, 999),
            rankMap.getOrDefault(b.entry.packageName, 999)));
        Collections.sort(unselectedRows, (a, b) -> a.entry.label.compareToIgnoreCase(b.entry.label));

        rows.clear();
        if (!selectedRows.isEmpty()) {
            rows.add(ListRow.header("已加入车机桌面 (" + selectedRows.size() + ")"));
            for (LoadedApp a : selectedRows) {
                boolean showPkg = !queryText.isEmpty()
                    && !a.entry.label.toLowerCase(Locale.ROOT).contains(queryText);
                rows.add(ListRow.app(a, rankMap.getOrDefault(a.entry.packageName, 0), showPkg));
            }
        }
        if (!unselectedRows.isEmpty()) {
            rows.add(ListRow.header("全部手机应用 (" + unselectedRows.size() + ")"));
            for (LoadedApp a : unselectedRows) {
                boolean showPkg = !queryText.isEmpty()
                    && !a.entry.label.toLowerCase(Locale.ROOT).contains(queryText);
                rows.add(ListRow.app(a, -1, showPkg));
            }
        }
        if (rows.isEmpty()) {
            rows.add(ListRow.header("没有匹配的应用"));
        }
        adapter.notifyDataSetChanged();
    }

    private void assignAppToSlot(String packageName, int targetRank) {
        List<String> current = new ArrayList<>(CarDisplayController.loadWhitelistPackages(ctx));
        current.remove(packageName);
        int insertIdx = Math.max(0, Math.min(targetRank, current.size()));
        current.add(insertIdx, packageName);
        CarDisplayController.saveWhitelistPackages(ctx, current);
        Toast.makeText(ctx,
            targetRank == 0 ? "已设为车机左屏主卡快捷位" : "已设为车机右屏副卡快捷位",
            Toast.LENGTH_SHORT).show();
        rebuildList();
    }

    private final class AppsAdapter extends BaseAdapter {
        private static final int TYPE_HEADER = 0;
        private static final int TYPE_APP = 1;

        @Override
        public int getCount() {
            return rows.size();
        }

        @Override
        public Object getItem(int position) {
            return rows.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public int getViewTypeCount() {
            return 2;
        }

        @Override
        public int getItemViewType(int position) {
            return rows.get(position).isHeader ? TYPE_HEADER : TYPE_APP;
        }

        @Override
        public boolean isEnabled(int position) {
            return !rows.get(position).isHeader;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            ListRow row = rows.get(position);
            if (row.isHeader) {
                TextView tv = (convertView instanceof TextView)
                    ? (TextView) convertView
                    : theme.sectionTitle(ctx, "");
                tv.setText(row.headerTitle);
                return tv;
            }

            AppHolder h;
            if (convertView == null || !(convertView.getTag() instanceof AppHolder)) {
                h = createAppHolder();
                convertView = h.root;
                convertView.setTag(h);
            } else {
                h = (AppHolder) convertView.getTag();
            }
            bindAppHolder(h, row);
            return convertView;
        }

        private AppHolder createAppHolder() {
            LinearLayout wrap = new LinearLayout(ctx);
            wrap.setOrientation(VERTICAL);
            wrap.setPadding(0, UiTheme.dp(ctx, 4), 0, UiTheme.dp(ctx, 4));

            LinearLayout card = new LinearLayout(ctx);
            card.setOrientation(HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setBackground(theme.rippleBg(ctx, theme.card, Color.TRANSPARENT, 0, 18));
            if (!theme.dark) {
                card.setElevation(UiTheme.dp(ctx, 1));
            }
            card.setMinimumHeight(UiTheme.dp(ctx, 60));
            card.setPadding(UiTheme.dp(ctx, 14), UiTheme.dp(ctx, 10), UiTheme.dp(ctx, 14), UiTheme.dp(ctx, 10));

            ImageView iconView = new ImageView(ctx);
            LayoutParams iconLp = new LayoutParams(UiTheme.dp(ctx, 38), UiTheme.dp(ctx, 38));
            iconLp.rightMargin = UiTheme.dp(ctx, 12);
            card.addView(iconView, iconLp);

            LinearLayout info = new LinearLayout(ctx);
            info.setOrientation(VERTICAL);
            LinearLayout titleRow = new LinearLayout(ctx);
            titleRow.setOrientation(HORIZONTAL);
            titleRow.setGravity(Gravity.CENTER_VERTICAL);
            TextView labelTv = theme.label(ctx, "", 15, theme.textPrimary, 600);
            labelTv.setSingleLine(true);
            titleRow.addView(labelTv);
            TextView slotBadge = theme.badge(ctx, "", theme.heroBg, theme.primary);
            slotBadge.setTextSize(10);
            LayoutParams sbLp = new LayoutParams(-2, -2);
            sbLp.leftMargin = UiTheme.dp(ctx, 6);
            titleRow.addView(slotBadge, sbLp);
            info.addView(titleRow);

            TextView pkgTv = theme.label(ctx, "", 11, theme.textSecondary, 400);
            pkgTv.setSingleLine(true);
            info.addView(pkgTv);
            card.addView(info, new LayoutParams(0, -2, 1f));

            Switch sw = theme.createStyledSwitch(ctx, false);
            LayoutParams swLp = new LayoutParams(-2, -2);
            swLp.leftMargin = UiTheme.dp(ctx, 8);
            card.addView(sw, swLp);
            wrap.addView(card, new LayoutParams(-1, -2));

            return new AppHolder(wrap, card, iconView, labelTv, slotBadge, pkgTv, sw);
        }

        private void bindAppHolder(AppHolder h, ListRow row) {
            final LoadedApp app = row.app;
            final boolean selected = row.slotRank >= 0;
            h.iconView.setImageDrawable(app.icon);
            h.labelTv.setText(app.entry.label);

            if (row.slotRank == 0) {
                h.slotBadge.setText("左主卡");
                h.slotBadge.setBackground(theme.roundedBg(ctx, theme.heroBg, Color.TRANSPARENT, 0, 99));
                h.slotBadge.setTextColor(theme.primary);
                h.slotBadge.setVisibility(VISIBLE);
            } else if (row.slotRank == 1) {
                h.slotBadge.setText("右副卡");
                h.slotBadge.setBackground(theme.roundedBg(ctx, theme.successBg, Color.TRANSPARENT, 0, 99));
                h.slotBadge.setTextColor(theme.success);
                h.slotBadge.setVisibility(VISIBLE);
            } else {
                h.slotBadge.setVisibility(GONE);
            }

            if (row.showPkg) {
                h.pkgTv.setText(app.entry.packageName);
                h.pkgTv.setVisibility(VISIBLE);
            } else if (selected) {
                h.pkgTv.setText("点这里可设为快捷位");
                h.pkgTv.setVisibility(VISIBLE);
            } else {
                h.pkgTv.setVisibility(GONE);
            }

            h.card.setOnClickListener(v -> {
                if (selected) {
                    BottomSheetDialogHelper.showActionList(
                        ctx,
                        theme,
                        app.entry.label,
                        app.entry.packageName,
                        new String[] {
                            "设为左屏主卡（Dock 槽位 1）",
                            "设为右屏副卡（Dock 槽位 2）",
                            "查看包名"
                        },
                        new Runnable[] {
                            () -> assignAppToSlot(app.entry.packageName, 0),
                            () -> assignAppToSlot(app.entry.packageName, 1),
                            () -> Toast.makeText(ctx, app.entry.label + "\n" + app.entry.packageName, Toast.LENGTH_LONG).show()
                        });
                } else {
                    h.sw.toggle();
                }
            });

            h.card.setOnLongClickListener(v -> {
                Toast.makeText(ctx, app.entry.label + "\n" + app.entry.packageName, Toast.LENGTH_SHORT).show();
                return true;
            });

            h.sw.setOnCheckedChangeListener(null);
            h.sw.setChecked(selected);
            h.sw.setOnCheckedChangeListener((btn, checked) -> {
                Set<String> updated = new LinkedHashSet<>(CarDisplayController.loadWhitelistPackages(ctx));
                if (checked) {
                    updated.add(app.entry.packageName);
                } else {
                    updated.remove(app.entry.packageName);
                }
                CarDisplayController.saveWhitelistPackages(ctx, new ArrayList<>(updated));
                main.post(AppsTabView.this::rebuildList);
            });
        }
    }

    private static final class AppHolder {
        final LinearLayout root;
        final LinearLayout card;
        final ImageView iconView;
        final TextView labelTv;
        final TextView slotBadge;
        final TextView pkgTv;
        final Switch sw;

        AppHolder(LinearLayout root, LinearLayout card, ImageView iconView, TextView labelTv,
                  TextView slotBadge, TextView pkgTv, Switch sw) {
            this.root = root;
            this.card = card;
            this.iconView = iconView;
            this.labelTv = labelTv;
            this.slotBadge = slotBadge;
            this.pkgTv = pkgTv;
            this.sw = sw;
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        loader.shutdownNow();
    }
}
