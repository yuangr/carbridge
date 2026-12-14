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

    private final TextView summaryText;
    private final Button restoreBtn;
    private final EditText searchInput;

    // Top Dual-Slot CarPlay Dock Card
    private final LinearLayout dockSlotsCard;
    private final ImageView slot0Icon;
    private final TextView slot0Title;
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
        titleBox.addView(theme.label(ctx, "车机桌面应用", 22, theme.textPrimary, true));
        summaryText = theme.label(ctx, "正在读取已安装应用...", 12, theme.textSecondary, false);
        titleBox.addView(summaryText);
        headerRow.addView(titleBox, new LayoutParams(0, -2, 1f));

        restoreBtn = theme.tonalButton(ctx, "恢复推荐");
        restoreBtn.setTextSize(13);
        restoreBtn.setOnClickListener(v -> restoreDefaults());
        headerRow.addView(restoreBtn, new LayoutParams(-2, UiTheme.dp(ctx, 38)));
        top.addView(headerRow);

        // Search box with crisp vector search icon
        LinearLayout searchBox = new LinearLayout(ctx);
        searchBox.setOrientation(HORIZONTAL);
        searchBox.setGravity(Gravity.CENTER_VERTICAL);
        searchBox.setBackground(theme.roundedBg(ctx, theme.card, theme.border, 1, 14));
        searchBox.setPadding(UiTheme.dp(ctx, 12), 0, UiTheme.dp(ctx, 12), 0);
        ImageView searchIcon = new ImageView(ctx);
        searchIcon.setImageDrawable(CarBridgeIcons.create(ctx, CarBridgeIcons.Kind.SEARCH, 16, theme.textSecondary));
        LayoutParams siLp = new LayoutParams(UiTheme.dp(ctx, 16), UiTheme.dp(ctx, 16));
        siLp.rightMargin = UiTheme.dp(ctx, 8);
        searchBox.addView(searchIcon, siLp);

        searchInput = new EditText(ctx);
        searchInput.setSingleLine(true);
        searchInput.setHint("搜索应用名称或包名（如：高德、音乐）");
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
                rebuildList();
            }
        });
        searchBox.addView(searchInput, new LayoutParams(0, -1, 1f));
        LayoutParams searchLp = new LayoutParams(-1, UiTheme.dp(ctx, 44));
        searchLp.topMargin = UiTheme.dp(ctx, 10);
        top.addView(searchBox, searchLp);

        // Dual-Slot CarPlay Dock Card
        dockSlotsCard = theme.card(ctx, 12);
        LinearLayout dockHead = new LinearLayout(ctx);
        dockHead.setOrientation(HORIZONTAL);
        dockHead.setGravity(Gravity.CENTER_VERTICAL);
        dockHead.addView(theme.label(ctx, "车机左侧 Dock 快捷位", 12, theme.textSecondary, true),
            new LayoutParams(0, -2, 1f));
        dockHead.addView(theme.label(ctx, "点中间互换左右卡", 11, theme.textSecondary, false));
        dockSlotsCard.addView(dockHead);

        LinearLayout slotsRow = new LinearLayout(ctx);
        slotsRow.setOrientation(HORIZONTAL);
        slotsRow.setGravity(Gravity.CENTER_VERTICAL);
        slotsRow.setPadding(0, UiTheme.dp(ctx, 8), 0, 0);

        slot0Icon = new ImageView(ctx);
        slot0Title = theme.label(ctx, "未配置", 13, theme.textPrimary, true);
        LinearLayout slot0Box = buildDockSlotBox("左屏主卡", theme.heroBg, theme.primary, slot0Icon, slot0Title);
        slotsRow.addView(slot0Box, new LayoutParams(0, -2, 1f));

        swapBtn = new ImageView(ctx);
        swapBtn.setImageDrawable(CarBridgeIcons.create(ctx, CarBridgeIcons.Kind.SWAP, 18, theme.primary));
        swapBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        swapBtn.setBackground(theme.rippleBg(ctx, theme.elevated, Color.TRANSPARENT, 0, 99));
        int sp = UiTheme.dp(ctx, 8);
        swapBtn.setPadding(sp, sp, sp, sp);
        swapBtn.setOnClickListener(v -> swapTopTwoSlots());
        LayoutParams swpLp = new LayoutParams(UiTheme.dp(ctx, 34), UiTheme.dp(ctx, 34));
        swpLp.leftMargin = UiTheme.dp(ctx, 8);
        swpLp.rightMargin = UiTheme.dp(ctx, 8);
        slotsRow.addView(swapBtn, swpLp);

        slot1Icon = new ImageView(ctx);
        slot1Title = theme.label(ctx, "未配置", 13, theme.textPrimary, true);
        LinearLayout slot1Box = buildDockSlotBox("右屏副卡", theme.successBg, theme.success, slot1Icon, slot1Title);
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

    private LinearLayout buildDockSlotBox(
            String roleLabel, int badgeBg, int badgeFg, ImageView iconOut, TextView titleOut) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setBackground(theme.roundedBg(ctx, theme.elevated, Color.TRANSPARENT, 0, 14));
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
            boolean matches = queryText.isEmpty()
                || app.entry.label.toLowerCase(Locale.ROOT).contains(queryText)
                || app.entry.packageName.toLowerCase(Locale.ROOT).contains(queryText);
            if (!matches) continue;
            if (rankMap.containsKey(app.entry.packageName)) {
                selectedRows.add(app);
            } else {
                unselectedRows.add(app);
            }
        }
        summaryText.setText("已选 " + installedSelected.size() + " 个 · 前 2 项固定在左侧 Dock");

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
            card.setBackground(theme.roundedBg(ctx, theme.card, theme.border, 1, 16));
            card.setMinimumHeight(UiTheme.dp(ctx, 58));
            card.setPadding(UiTheme.dp(ctx, 12), UiTheme.dp(ctx, 8), UiTheme.dp(ctx, 12), UiTheme.dp(ctx, 8));

            ImageView iconView = new ImageView(ctx);
            LayoutParams iconLp = new LayoutParams(UiTheme.dp(ctx, 36), UiTheme.dp(ctx, 36));
            iconLp.rightMargin = UiTheme.dp(ctx, 12);
            card.addView(iconView, iconLp);

            LinearLayout info = new LinearLayout(ctx);
            info.setOrientation(VERTICAL);
            LinearLayout titleRow = new LinearLayout(ctx);
            titleRow.setOrientation(HORIZONTAL);
            titleRow.setGravity(Gravity.CENTER_VERTICAL);
            TextView labelTv = theme.label(ctx, "", 15, theme.textPrimary, true);
            labelTv.setSingleLine(true);
            titleRow.addView(labelTv);
            TextView slotBadge = theme.badge(ctx, "", theme.heroBg, theme.primary);
            slotBadge.setTextSize(10);
            LayoutParams sbLp = new LayoutParams(-2, -2);
            sbLp.leftMargin = UiTheme.dp(ctx, 6);
            titleRow.addView(slotBadge, sbLp);
            info.addView(titleRow);

            TextView pkgTv = theme.label(ctx, "", 11, theme.textSecondary, false);
            pkgTv.setSingleLine(true);
            info.addView(pkgTv);
            card.addView(info, new LayoutParams(0, -2, 1f));

            TextView leftBtn = theme.badge(ctx, "置左", theme.elevated, theme.primary);
            leftBtn.setTextSize(11);
            LayoutParams lLp = new LayoutParams(-2, -2);
            lLp.rightMargin = UiTheme.dp(ctx, 6);
            card.addView(leftBtn, lLp);

            TextView rightBtn = theme.badge(ctx, "置右", theme.elevated, theme.success);
            rightBtn.setTextSize(11);
            LayoutParams rLp = new LayoutParams(-2, -2);
            rLp.rightMargin = UiTheme.dp(ctx, 8);
            card.addView(rightBtn, rLp);

            Switch sw = theme.createStyledSwitch(ctx, false);
            card.addView(sw);
            wrap.addView(card, new LayoutParams(-1, -2));

            return new AppHolder(wrap, card, iconView, labelTv, slotBadge, pkgTv, leftBtn, rightBtn, sw);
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
            } else {
                h.pkgTv.setVisibility(GONE);
            }

            h.leftBtn.setVisibility(selected && row.slotRank != 0 ? VISIBLE : GONE);
            h.leftBtn.setOnClickListener(v -> assignAppToSlot(app.entry.packageName, 0));

            h.rightBtn.setVisibility(selected && row.slotRank != 1 ? VISIBLE : GONE);
            h.rightBtn.setOnClickListener(v -> assignAppToSlot(app.entry.packageName, 1));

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
        final TextView leftBtn;
        final TextView rightBtn;
        final Switch sw;

        AppHolder(LinearLayout root, LinearLayout card, ImageView iconView, TextView labelTv,
                  TextView slotBadge, TextView pkgTv, TextView leftBtn, TextView rightBtn, Switch sw) {
            this.root = root;
            this.card = card;
            this.iconView = iconView;
            this.labelTv = labelTv;
            this.slotBadge = slotBadge;
            this.pkgTv = pkgTv;
            this.leftBtn = leftBtn;
            this.rightBtn = rightBtn;
            this.sw = sw;
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        loader.shutdownNow();
    }
}
