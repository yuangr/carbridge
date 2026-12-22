// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.ui;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Built-in 5-page vector-illustrated beginner onboarding handbook.
 * Uses pure Android Canvas drawing (zero external images, auto dark/light theme adaptation).
 */
public final class VisualGuideSheet {

    public interface Actions {
        void onOpenModePage();
        void onOpenWirelessDebugWizard();
        void onOpenEnvironmentPage();
        void onOpenVehiclePairing();
    }

    private static final int PAGE_COUNT = 5;

    private static final String[] TITLES = new String[] {
        "1/5 · 选投屏方式 & 允许蓝牙通知权限",
        "2/5 · 前置开启无障碍（自动读 6 位配对码）",
        "3/5 · 连一次 Wi-Fi 完成无线调试配对",
        "4/5 · 自动补齐全部权限 & 配对爱车",
        "5/5 · 触屏与原车旋钮顺手操作"
    };

    private static final String[] DESCS = new String[] {
        "推荐选「独立车机屏」：车机单独显示导航和音乐，手机可锁屏省电。首次使用先允许「蓝牙与通知权限」（仅弹窗 5 秒），通知权限用于下一步无线调试填码提示。\n若当前在车上没连 Wi-Fi，可先选「直接投屏」免配对使用。",
        "为方便下一步无线配对，推荐提前开启「CarBridge 触控服务」无障碍：\n• 若开关呈灰色提示受限（Android 13–17）：点应用详情 → 右上角 ⋮ →「允许受限设置」→ 验证后返回开启；\n• 也可跳过此步，第 3 步改为在通知栏手动输入 6 位码，激活后会自动补开无障碍。",
        "开启「独立车机屏」只需连一次 Wi-Fi（家里 Wi-Fi 或热点都行，无需外网）：\n①【推荐设置】先在「开发者选项 → 默认 USB 配置」设为「仅充电」（或「仅调试」），避免切 Wi-Fi 或连电脑后需重新授权；\n② 打开「无线调试 → 使用配对码配对设备」（保持 6 位数字弹窗）；\n③ 已开无障碍会几秒自动完成；未开或被屏蔽时下拉通知栏直接输入 6 位码即可。",
        "配对激活成功后，App 会自动静默补齐自启权限（WRITE_SECURE）、后台保活、音乐封面/歌词监听、无障碍与手机蓝牙识别码。\n随后点「我的车机 → 配对新车机」开启 CarPlay；若手机提示热点没网，在 Wi-Fi 列表「忘记」车机热点即可边投屏边 5G 上网。",
        "车机上支持触屏和原车旋钮同时操作：\n• 转动或左推旋钮可快速切回左侧快捷栏，按确定键切换分屏、切歌或打开全部应用；\n• 右推旋钮进入右侧主画面逐个选中按钮；\n• 随时直接用手指点屏幕，旋钮选框会自动隐藏，不挡视线。"
    };

    private static final String[] CTAS = new String[] {
        "去选择投屏方式与授权",
        "去使用准备开启无障碍",
        "开始 6 位码配对向导",
        "去选择或配对我的车机",
        "明白了，开始使用"
    };

    private VisualGuideSheet() {}

    public static void show(Activity host, UiTheme theme, int initialPage, Actions actions) {
        if (host == null || host.isFinishing() || host.isDestroyed()) return;
        final int[] pageIdx = new int[] { Math.max(0, Math.min(PAGE_COUNT - 1, initialPage)) };

        LinearLayout body = new LinearLayout(host);
        body.setOrientation(LinearLayout.VERTICAL);

        // Header row
        LinearLayout topRow = new LinearLayout(host);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);
        topRow.addView(theme.label(host, "新手使用指南", 18, theme.textPrimary, 700),
            new LinearLayout.LayoutParams(0, -2, 1f));
        TextView pageChip = theme.badge(host, "1 / 5", theme.primaryContainer, theme.onPrimaryContainer);
        theme.applyTabularNums(pageChip);
        topRow.addView(pageChip);
        LinearLayout.LayoutParams trLp = new LinearLayout.LayoutParams(-1, -2);
        trLp.bottomMargin = UiTheme.dp(host, 10);
        body.addView(topRow, trLp);

        // 5-segment interactive progress bar
        LinearLayout segRow = new LinearLayout(host);
        segRow.setOrientation(LinearLayout.HORIZONTAL);
        View[] segBars = new View[PAGE_COUNT];
        for (int i = 0; i < PAGE_COUNT; i++) {
            View bar = new View(host);
            LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(0, UiTheme.dp(host, 4), 1f);
            if (i < PAGE_COUNT - 1) sLp.rightMargin = UiTheme.dp(host, 5);
            segRow.addView(bar, sLp);
            segBars[i] = bar;
        }
        LinearLayout.LayoutParams srLp = new LinearLayout.LayoutParams(-1, -2);
        srLp.bottomMargin = UiTheme.dp(host, 12);
        body.addView(segRow, srLp);

        // Title
        TextView titleTv = theme.label(host, "", 15, theme.textPrimary, 700);
        titleTv.setPadding(0, 0, 0, UiTheme.dp(host, 10));
        body.addView(titleTv);

        // Vector schematic illustration
        GuideIllustrationView illus = new GuideIllustrationView(host, theme);
        LinearLayout.LayoutParams ilLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(host, 152));
        ilLp.bottomMargin = UiTheme.dp(host, 12);
        body.addView(illus, ilLp);

        // Description
        TextView descTv = theme.label(host, "", 13, theme.textSecondary, 400);
        descTv.setLineSpacing(UiTheme.dp(host, 4), 1f);
        descTv.setPadding(0, 0, 0, UiTheme.dp(host, 14));
        body.addView(descTv);

        // Direct action CTA
        final Dialog[] holder = new Dialog[1];
        Button ctaBtn = theme.primaryButton(host, CTAS[0]);
        LinearLayout.LayoutParams ctaLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(host, 46));
        ctaLp.bottomMargin = UiTheme.dp(host, 10);
        body.addView(ctaBtn, ctaLp);

        // Prev / Next row
        LinearLayout navRow = new LinearLayout(host);
        navRow.setOrientation(LinearLayout.HORIZONTAL);
        Button prevBtn = theme.tonalButton(host, "‹ 上一步");
        Button nextBtn = theme.tonalButton(host, "下一步 ›");
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(0, UiTheme.dp(host, 42), 1f);
        pLp.rightMargin = UiTheme.dp(host, 8);
        LinearLayout.LayoutParams nLp = new LinearLayout.LayoutParams(0, UiTheme.dp(host, 42), 1f);
        navRow.addView(prevBtn, pLp);
        navRow.addView(nextBtn, nLp);
        body.addView(navRow);

        Runnable renderPage = () -> {
            int p = pageIdx[0];
            pageChip.setText((p + 1) + " / " + PAGE_COUNT);
            titleTv.setText(TITLES[p]);
            descTv.setText(DESCS[p]);
            ctaBtn.setText(CTAS[p]);
            illus.setPage(p);
            for (int i = 0; i < PAGE_COUNT; i++) {
                segBars[i].setBackground(theme.roundedBg(
                    host, i == p ? theme.primary : theme.elevated, Color.TRANSPARENT, 0, 99));
            }
            prevBtn.setEnabled(p > 0);
            prevBtn.setAlpha(p > 0 ? 1f : 0.4f);
            nextBtn.setEnabled(p < PAGE_COUNT - 1);
            nextBtn.setAlpha(p < PAGE_COUNT - 1 ? 1f : 0.4f);
        };

        for (int i = 0; i < PAGE_COUNT; i++) {
            final int target = i;
            segBars[i].setOnClickListener(v -> {
                pageIdx[0] = target;
                renderPage.run();
            });
        }

        prevBtn.setOnClickListener(v -> {
            if (pageIdx[0] > 0) {
                pageIdx[0]--;
                renderPage.run();
            }
        });
        nextBtn.setOnClickListener(v -> {
            if (pageIdx[0] < PAGE_COUNT - 1) {
                pageIdx[0]++;
                renderPage.run();
            }
        });
        ctaBtn.setOnClickListener(v -> {
            int p = pageIdx[0];
            if (holder[0] != null) holder[0].dismiss();
            if (actions == null) return;
            if (p == 0) actions.onOpenModePage();
            else if (p == 1) actions.onOpenWirelessDebugWizard();
            else if (p == 2) actions.onOpenEnvironmentPage();
            else if (p == 3) actions.onOpenVehiclePairing();
        });

        renderPage.run();
        holder[0] = BottomSheetDialogHelper.showCustom(host, theme, body);
    }

    /**
     * Pure Canvas vector schematic renderer for the 5 onboarding manual pages.
     */
    private static final class GuideIllustrationView extends View {
        private final UiTheme theme;
        private int page = 0;
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dashStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rf = new RectF();
        private final Path path = new Path();

        GuideIllustrationView(Context ctx, UiTheme theme) {
            super(ctx);
            this.theme = theme;
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeCap(Paint.Cap.ROUND);
            stroke.setStrokeJoin(Paint.Join.ROUND);
            dashStroke.setStyle(Paint.Style.STROKE);
            dashStroke.setPathEffect(new DashPathEffect(new float[]{10f, 6f}, 0f));
            text.setTypeface(theme.typefaceMedium);
        }

        void setPage(int p) {
            this.page = p;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            super.onDraw(c);
            float w = getWidth();
            float h = getHeight();
            if (w <= 0 || h <= 0) return;

            float d = getResources().getDisplayMetrics().density;
            rf.set(0, 0, w, h);
            fill.setColor(theme.elevated);
            c.drawRoundRect(rf, 16f * d, 16f * d, fill);
            stroke.setColor(theme.border);
            stroke.setStrokeWidth(1f * d);
            c.drawRoundRect(rf, 16f * d, 16f * d, stroke);

            float pad = 12f * d;
            switch (page) {
                case 0:
                    drawModeComparison(c, w, h, d, pad);
                    break;
                case 1:
                    drawWirelessDebug(c, w, h, d, pad);
                    break;
                case 2:
                    drawOneClickGrant(c, w, h, d, pad);
                    break;
                case 3:
                    drawBmwPairingAndWifi(c, w, h, d, pad);
                    break;
                default:
                    drawCarCockpitKnob(c, w, h, d, pad);
                    break;
            }
        }

        private void drawModeComparison(Canvas c, float w, float h, float d, float pad) {
            float gap = 10f * d;
            float cardW = (w - pad * 2f - gap) * 0.5f;
            float cardH = h - pad * 2f;

            // Left: Virtual Display (recommended)
            rf.set(pad, pad, pad + cardW, pad + cardH);
            fill.setColor(theme.dark ? 0x261890FF : 0x1A1265E8);
            c.drawRoundRect(rf, 12f * d, 12f * d, fill);
            stroke.setColor(theme.primary);
            stroke.setStrokeWidth(1.8f * d);
            c.drawRoundRect(rf, 12f * d, 12f * d, stroke);

            text.setTextAlign(Paint.Align.LEFT);
            text.setColor(theme.textPrimary);
            text.setTextSize(12f * d);
            text.setTypeface(theme.typefaceBold);
            c.drawText("独立虚拟屏 (推荐)", pad + 10f * d, pad + 24f * d, text);

            text.setTypeface(theme.typefaceRegular);
            text.setTextSize(10f * d);
            text.setColor(theme.textSecondary);
            c.drawText("• 手机可息屏/自由使用", pad + 10f * d, pad + 46f * d, text);
            c.drawText("• 双区桌面 + 独立音轨", pad + 10f * d, pad + 64f * d, text);
            text.setColor(theme.success);
            c.drawText("• 一键授权 + 自动读MAC", pad + 10f * d, pad + 82f * d, text);

            rf.set(pad + 10f * d, h - pad - 28f * d, pad + cardW - 10f * d, h - pad - 10f * d);
            fill.setColor(theme.primary);
            c.drawRoundRect(rf, 9f * d, 9f * d, fill);
            text.setColor(Color.WHITE);
            text.setTextAlign(Paint.Align.CENTER);
            text.setTypeface(theme.typefaceBold);
            text.setTextSize(9.5f * d);
            c.drawText("需 1 次无线调试", rf.centerX(), rf.centerY() + 3.5f * d, text);

            // Right: Pure Mirroring
            float rx = pad + cardW + gap;
            rf.set(rx, pad, rx + cardW, pad + cardH);
            fill.setColor(theme.card);
            c.drawRoundRect(rf, 12f * d, 12f * d, fill);
            stroke.setColor(theme.border);
            stroke.setStrokeWidth(1.2f * d);
            c.drawRoundRect(rf, 12f * d, 12f * d, stroke);

            text.setTextAlign(Paint.Align.LEFT);
            text.setColor(theme.textPrimary);
            text.setTextSize(12f * d);
            text.setTypeface(theme.typefaceBold);
            c.drawText("纯整机投屏", rx + 10f * d, pad + 24f * d, text);

            text.setTypeface(theme.typefaceRegular);
            text.setTextSize(10f * d);
            text.setColor(theme.textSecondary);
            c.drawText("• 免开发者/无线调试", rx + 10f * d, pad + 46f * d, text);
            c.drawText("• 手机画面直接镜像", rx + 10f * d, pad + 64f * d, text);
            c.drawText("• 投屏时手机需亮屏", rx + 10f * d, pad + 82f * d, text);

            rf.set(rx + 10f * d, h - pad - 28f * d, rx + cardW - 10f * d, h - pad - 10f * d);
            fill.setColor(theme.elevated);
            c.drawRoundRect(rf, 9f * d, 9f * d, fill);
            text.setColor(theme.textPrimary);
            text.setTextAlign(Paint.Align.CENTER);
            text.setTypeface(theme.typefaceBold);
            text.setTextSize(9.5f * d);
            c.drawText("开箱即用免调试", rf.centerX(), rf.centerY() + 3.5f * d, text);
        }

        private void drawWirelessDebug(Canvas c, float w, float h, float d, float pad) {
            float mid = w * 0.5f;
            float leftW = mid - pad - 14f * d;

            // Left phone card: Settings -> Wireless Debugging
            rf.set(pad, pad, pad + leftW, h - pad);
            fill.setColor(theme.card);
            c.drawRoundRect(rf, 12f * d, 12f * d, fill);
            stroke.setColor(theme.border);
            stroke.setStrokeWidth(1.2f * d);
            c.drawRoundRect(rf, 12f * d, 12f * d, stroke);

            text.setTextAlign(Paint.Align.LEFT);
            text.setColor(theme.textSecondary);
            text.setTextSize(9.5f * d);
            text.setTypeface(theme.typefaceMedium);
            c.drawText("系统设置 → 无线调试", pad + 10f * d, pad + 20f * d, text);

            rf.set(pad + 8f * d, pad + 30f * d, pad + leftW - 8f * d, pad + 56f * d);
            fill.setColor(theme.elevated);
            c.drawRoundRect(rf, 7f * d, 7f * d, fill);
            text.setColor(theme.textPrimary);
            text.setTextSize(10f * d);
            c.drawText("使用无线调试", rf.left + 8f * d, rf.centerY() + 3.5f * d, text);
            fill.setColor(theme.success);
            c.drawRoundRect(new RectF(rf.right - 26f * d, rf.centerY() - 6f * d, rf.right - 6f * d, rf.centerY() + 6f * d), 6f * d, 6f * d, fill);

            rf.set(pad + 8f * d, pad + 64f * d, pad + leftW - 8f * d, pad + 96f * d);
            fill.setColor(theme.dangerBg);
            c.drawRoundRect(rf, 7f * d, 7f * d, fill);
            dashStroke.setColor(theme.danger);
            dashStroke.setStrokeWidth(1.6f * d);
            c.drawRoundRect(rf, 7f * d, 7f * d, dashStroke);
            text.setColor(theme.textPrimary);
            text.setTypeface(theme.typefaceBold);
            c.drawText("① 使用配对码配对", rf.left + 8f * d, rf.centerY() + 3.5f * d, text);

            // Arrow
            stroke.setColor(theme.primary);
            stroke.setStrokeWidth(2f * d);
            float ay = h * 0.54f;
            c.drawLine(mid - 10f * d, ay, mid + 10f * d, ay, stroke);
            path.reset();
            path.moveTo(mid + 5f * d, ay - 5f * d);
            path.lineTo(mid + 11f * d, ay);
            path.lineTo(mid + 5f * d, ay + 5f * d);
            c.drawPath(path, stroke);

            // Right card: Notification inline 6-digit code
            float rx = mid + 14f * d;
            rf.set(rx, pad + 8f * d, w - pad, h - pad - 8f * d);
            fill.setColor(theme.heroBg);
            c.drawRoundRect(rf, 12f * d, 12f * d, fill);
            stroke.setColor(theme.primary);
            stroke.setStrokeWidth(1.5f * d);
            c.drawRoundRect(rf, 12f * d, 12f * d, stroke);

            text.setColor(theme.primary);
            text.setTextSize(10f * d);
            text.setTypeface(theme.typefaceBold);
            c.drawText("② 通知栏快捷输入", rx + 10f * d, rf.top + 22f * d, text);

            RectF codeBox = new RectF(rx + 10f * d, rf.top + 32f * d, w - pad - 10f * d, rf.top + 64f * d);
            fill.setColor(theme.bg);
            c.drawRoundRect(codeBox, 8f * d, 8f * d, fill);
            stroke.setColor(theme.primary);
            stroke.setStrokeWidth(1.2f * d);
            c.drawRoundRect(codeBox, 8f * d, 8f * d, stroke);

            text.setTextAlign(Paint.Align.CENTER);
            text.setColor(theme.success);
            text.setTextSize(15f * d);
            text.setTypeface(theme.typefaceBold);
            c.drawText("4 8 2 9 1 6", codeBox.centerX(), codeBox.centerY() + 5f * d, text);

            text.setColor(theme.textSecondary);
            text.setTextSize(9f * d);
            text.setTypeface(theme.typefaceRegular);
            c.drawText("提交后 2 秒自动激活引擎", rf.centerX(), rf.bottom - 12f * d, text);
        }

        private void drawOneClickGrant(Canvas c, float w, float h, float d, float pad) {
            // Top blue pill button
            rf.set(pad + 10f * d, pad, w - pad - 10f * d, pad + 34f * d);
            fill.setColor(theme.primary);
            c.drawRoundRect(rf, 17f * d, 17f * d, fill);
            text.setTextAlign(Paint.Align.CENTER);
            text.setColor(Color.WHITE);
            text.setTextSize(12f * d);
            text.setTypeface(theme.typefaceBold);
            c.drawText("⚡ 一键静默授权全部运行环境", rf.centerX(), rf.centerY() + 4f * d, text);

            String[] items = new String[] {
                "✓ 蓝牙 MAC 自动读取",
                "✓ 电池白名单防杀",
                "✓ 媒体通知（免灰显）",
                "✓ 无障碍旋钮服务"
            };
            float gap = 8f * d;
            float cellW = (w - pad * 2f - gap) * 0.5f;
            float cellH = 34f * d;
            float topY = pad + 44f * d;
            for (int i = 0; i < 4; i++) {
                int col = i % 2;
                int row = i / 2;
                float x = pad + col * (cellW + gap);
                float y = topY + row * (cellH + gap);
                rf.set(x, y, x + cellW, y + cellH);
                fill.setColor(theme.successBg);
                c.drawRoundRect(rf, 10f * d, 10f * d, fill);
                stroke.setColor(theme.success);
                stroke.setStrokeWidth(1.1f * d);
                c.drawRoundRect(rf, 10f * d, 10f * d, stroke);
                text.setTextAlign(Paint.Align.CENTER);
                text.setColor(theme.success);
                text.setTextSize(10.5f * d);
                text.setTypeface(theme.typefaceBold);
                c.drawText(items[i], rf.centerX(), rf.centerY() + 4f * d, text);
            }
        }

        private void drawBmwPairingAndWifi(Canvas c, float w, float h, float d, float pad) {
            float gap = 10f * d;
            float cardW = (w - pad * 2f - gap) * 0.5f;
            float cardH = h - pad * 2f;

            // Left: BMW Headunit
            rf.set(pad, pad, pad + cardW, pad + cardH);
            fill.setColor(theme.card);
            c.drawRoundRect(rf, 12f * d, 12f * d, fill);
            stroke.setColor(theme.border);
            stroke.setStrokeWidth(1.2f * d);
            c.drawRoundRect(rf, 12f * d, 12f * d, stroke);

            text.setTextAlign(Paint.Align.LEFT);
            text.setColor(theme.textPrimary);
            text.setTextSize(11f * d);
            text.setTypeface(theme.typefaceBold);
            c.drawText("宝马中控 · 移动设备", pad + 10f * d, pad + 24f * d, text);

            RectF cpBox = new RectF(pad + 10f * d, pad + 38f * d, pad + cardW - 10f * d, pad + 70f * d);
            fill.setColor(theme.heroBg);
            c.drawRoundRect(cpBox, 8f * d, 8f * d, fill);
            stroke.setColor(theme.primary);
            stroke.setStrokeWidth(1.5f * d);
            c.drawRoundRect(cpBox, 8f * d, 8f * d, stroke);
            text.setColor(theme.primary);
            text.setTextSize(10.5f * d);
            c.drawText("● Apple CarPlay", cpBox.left + 10f * d, cpBox.centerY() + 4f * d, text);

            text.setColor(theme.textSecondary);
            text.setTextSize(9.5f * d);
            text.setTypeface(theme.typefaceRegular);
            c.drawText("配对时务必勾选 CarPlay", pad + 10f * d, h - pad - 16f * d, text);

            // Right: Phone WLAN forget DIRECT-BMW
            float rx = pad + cardW + gap;
            rf.set(rx, pad, rx + cardW, pad + cardH);
            fill.setColor(theme.card);
            c.drawRoundRect(rf, 12f * d, 12f * d, fill);
            stroke.setColor(theme.border);
            stroke.setStrokeWidth(1.2f * d);
            c.drawRoundRect(rf, 12f * d, 12f * d, stroke);

            text.setColor(theme.textPrimary);
            text.setTextSize(11f * d);
            text.setTypeface(theme.typefaceBold);
            c.drawText("手机 WLAN 设置", rx + 10f * d, pad + 24f * d, text);

            RectF ssidBox = new RectF(rx + 10f * d, pad + 36f * d, rx + cardW - 10f * d, pad + 62f * d);
            fill.setColor(theme.elevated);
            c.drawRoundRect(ssidBox, 7f * d, 7f * d, fill);
            text.setColor(theme.textSecondary);
            text.setTextSize(9.5f * d);
            c.drawText("DIRECT-BMW-xxxx", ssidBox.left + 8f * d, ssidBox.centerY() + 3.5f * d, text);

            RectF forgetBox = new RectF(rx + 10f * d, pad + 72f * d, rx + cardW - 10f * d, pad + 102f * d);
            fill.setColor(theme.dangerBg);
            c.drawRoundRect(forgetBox, 8f * d, 8f * d, fill);
            stroke.setColor(theme.danger);
            stroke.setStrokeWidth(1.4f * d);
            c.drawRoundRect(forgetBox, 8f * d, 8f * d, stroke);
            text.setTextAlign(Paint.Align.CENTER);
            text.setColor(theme.danger);
            text.setTextSize(10f * d);
            text.setTypeface(theme.typefaceBold);
            c.drawText("点「忘记网络」保留 5G", forgetBox.centerX(), forgetBox.centerY() + 3.5f * d, text);
        }

        private void drawCarCockpitKnob(Canvas c, float w, float h, float d, float pad) {
            rf.set(pad, pad, w - pad, h - pad);
            fill.setColor(CarUiTokens.NIGHT_BG);
            c.drawRoundRect(rf, 14f * d, 14f * d, fill);
            stroke.setColor(theme.border);
            stroke.setStrokeWidth(1.2f * d);
            c.drawRoundRect(rf, 14f * d, 14f * d, stroke);

            float innerPad = 6f * d;
            float ix = pad + innerPad;
            float iy = pad + innerPad;
            float ih = h - pad * 2f - innerPad * 2f;
            float dockW = 42f * d;

            // Left Dock with #2EB8FF focus blue outline
            RectF dock = new RectF(ix, iy, ix + dockW, iy + ih);
            fill.setColor(0xFF111622);
            c.drawRoundRect(dock, 10f * d, 10f * d, fill);
            stroke.setColor(CarUiTokens.FOCUS_RING_BLUE);
            stroke.setStrokeWidth(2f * d);
            c.drawRoundRect(dock, 10f * d, 10f * d, stroke);
            text.setTextAlign(Paint.Align.CENTER);
            text.setColor(CarUiTokens.FOCUS_RING_BLUE);
            text.setTextSize(9.5f * d);
            text.setTypeface(theme.typefaceBold);
            c.drawText("Dock", dock.centerX(), dock.centerY() + 3f * d, text);

            // Center-Left Nav Card (26px rounded!)
            float navX = dock.right + 7f * d;
            float remainW = w - pad - innerPad - navX;
            float navW = remainW * 0.64f;
            RectF nav = new RectF(navX, iy, navX + navW, iy + ih);
            fill.setColor(0xFF132238);
            c.drawRoundRect(nav, 12f * d, 12f * d, fill);
            stroke.setColor(0x38FFFFFF);
            stroke.setStrokeWidth(1.2f * d);
            c.drawRoundRect(nav, 12f * d, 12f * d, stroke);
            text.setColor(Color.WHITE);
            text.setTextSize(11f * d);
            c.drawText("左屏导航（圆角主卡）", nav.centerX(), nav.centerY() - 4f * d, text);
            text.setColor(CarUiTokens.FOCUS_RING_BLUE);
            text.setTextSize(9.5f * d);
            text.setTypeface(theme.typefaceMedium);
            c.drawText("← 左推回 Dock · 右推进 App →", nav.centerX(), nav.centerY() + 14f * d, text);

            // Right Media Card
            float medX = nav.right + 7f * d;
            RectF med = new RectF(medX, iy, w - pad - innerPad, iy + ih);
            fill.setColor(0xFF172540);
            c.drawRoundRect(med, 12f * d, 12f * d, fill);
            stroke.setColor(0x38FFFFFF);
            stroke.setStrokeWidth(1.2f * d);
            c.drawRoundRect(med, 12f * d, 12f * d, stroke);
            text.setColor(Color.WHITE);
            text.setTextSize(10.5f * d);
            text.setTypeface(theme.typefaceBold);
            c.drawText("右屏媒体卡", med.centerX(), med.centerY() + 3f * d, text);
        }
    }
}
