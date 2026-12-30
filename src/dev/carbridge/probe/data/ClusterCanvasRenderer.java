// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import dev.carbridge.probe.domain.AmapTrafficLightHelper;
import dev.carbridge.probe.domain.ClusterMapLayout;
import dev.carbridge.probe.domain.Iap2RouteGuidanceHelper;

/**
 * Canvas renderer for instrument cluster ({@code type=111}) Style A standby/navigation cards
 * and live-map HUD banners, extracted from {@link CarDisplayGlCompositor}.
 */
final class ClusterCanvasRenderer {

    private static final Typeface TF_BOLD = Typeface.create(Typeface.SANS_SERIF, 700, false);
    private static final Typeface TF_SEMIBOLD = Typeface.create(Typeface.SANS_SERIF, 600, false);

    private ClusterCanvasRenderer() {}

    static final class ClusterCardRenderState {
        final boolean showLiveMap;
        final boolean night;
        final Iap2RouteGuidanceHelper.RouteGuidanceSnapshot snap;
        final ClusterMapLayout.BannerModel model;
        final String secondaryText;
        final String remainTimeText;
        final String etaClock;
        final int signalColor;
        final String signalText;
        final float routeProgress;
        final String mediaLabel;
        final String standbyTitle;
        final String standbySubtitle;
        final String fingerprint;

        ClusterCardRenderState(
                boolean showLiveMap,
                boolean night,
                Iap2RouteGuidanceHelper.RouteGuidanceSnapshot snap,
                ClusterMapLayout.BannerModel model,
                String secondaryText,
                String remainTimeText,
                String etaClock,
                int signalColor,
                String signalText,
                float routeProgress,
                String mediaLabel,
                String standbyTitle,
                String standbySubtitle,
                String fingerprint) {
            this.showLiveMap = showLiveMap;
            this.night = night;
            this.snap = snap;
            this.model = model;
            this.secondaryText = secondaryText;
            this.remainTimeText = remainTimeText;
            this.etaClock = etaClock;
            this.signalColor = signalColor;
            this.signalText = signalText;
            this.routeProgress = routeProgress;
            this.mediaLabel = mediaLabel;
            this.standbyTitle = standbyTitle;
            this.standbySubtitle = standbySubtitle;
            this.fingerprint = fingerprint;
        }
    }

    static void drawClusterStyleACard(
            Canvas canvas,
            ClusterMapLayout.Layout layout,
            ClusterCardRenderState state) {
        if (canvas == null || layout == null || state == null) return;
        float vw = layout.viewW;
        float vh = layout.viewH;
        float cx = layout.safeX + layout.safeW * 0.5f;
        float cy = layout.safeY + layout.safeH * 0.5f;
        float s = Math.min(layout.safeW / 612f, layout.safeH / 526f);
        float originX = cx - 306f * s;
        float originY = layout.safeY + Math.max(0f, (layout.safeH - 526f * s) * 0.5f);

        // 1. Ambient radial gradient background centered on safeArea
        Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        bgPaint.setShader(new RadialGradient(
            cx, cy, Math.max(vw, vh) * 0.52f,
            state.night
                ? new int[] { Color.rgb(18, 32, 54), Color.rgb(11, 18, 30), Color.rgb(5, 8, 13) }
                : new int[] { Color.rgb(27, 45, 71), Color.rgb(16, 27, 44), Color.rgb(9, 16, 26) },
            new float[] { 0f, 0.55f, 1f },
            Shader.TileMode.CLAMP));
        canvas.drawRect(0f, 0f, vw, vh, bgPaint);

        // Subtle perspective horizon lines
        Paint lineP = new Paint(Paint.ANTI_ALIAS_FLAG);
        lineP.setColor(state.night ? Color.argb(15, 56, 189, 248) : Color.argb(23, 125, 211, 252));
        lineP.setStrokeWidth(Math.max(1f, 1.5f * s));
        for (int i = -3; i <= 3; i++) {
            canvas.drawLine(cx + i * 24f * s, originY + 270f * s, cx + i * 180f * s, vh, lineP);
        }

        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        if (!state.model.activeRoute) {
            // Standby / Cruise card
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(2f, 3f * s));
            p.setColor(Color.argb(115, 56, 189, 248));
            canvas.drawCircle(cx, originY + 128f * s, 34f * s, p);

            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.rgb(56, 189, 248));
            Path navTri = new Path();
            navTri.moveTo(cx, originY + 106f * s);
            navTri.lineTo(cx + 12f * s, originY + 144f * s);
            navTri.lineTo(cx, originY + 136f * s);
            navTri.lineTo(cx - 12f * s, originY + 144f * s);
            navTri.close();
            canvas.drawPath(navTri, p);

            p.setTextAlign(Paint.Align.CENTER);
            p.setTypeface(TF_BOLD);
            p.setFontFeatureSettings("tnum");
            p.setColor(Color.rgb(248, 250, 252));
            p.setTextSize(104f * s);
            canvas.drawText(state.etaClock, cx, originY + 266f * s, p);

            p.setFontFeatureSettings(null);
            p.setTypeface(Typeface.SANS_SERIF);
            p.setColor(Color.rgb(203, 213, 225));
            p.setTextSize(26f * s);
            canvas.drawText(state.standbyTitle, cx, originY + 328f * s, p);

            p.setColor(Color.rgb(100, 116, 139));
            p.setTextSize(20f * s);
            canvas.drawText(state.standbySubtitle, cx, originY + 364f * s, p);

            if (!state.mediaLabel.isEmpty()) {
                p.setTextSize(22f * s);
                String mTxt = android.text.TextUtils.ellipsize(
                    "♪  " + state.mediaLabel,
                    new android.text.TextPaint(p),
                    layout.safeW - 84f * s,
                    android.text.TextUtils.TruncateAt.END).toString();
                float mw = p.measureText(mTxt) + 52f * s;
                RectF pillRect = new RectF(cx - mw * 0.5f, originY + 422f * s, cx + mw * 0.5f, originY + 470f * s);
                p.setColor(Color.argb(18, 255, 255, 255));
                canvas.drawRoundRect(pillRect, 24f * s, 24f * s, p);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(Math.max(1f, 1.5f * s));
                p.setColor(Color.argb(36, 255, 255, 255));
                canvas.drawRoundRect(pillRect, 24f * s, 24f * s, p);
                p.setStyle(Paint.Style.FILL);
                p.setColor(Color.rgb(226, 232, 240));
                float baseY = pillRect.centerY() - (p.ascent() + p.descent()) * 0.5f;
                canvas.drawText(mTxt, cx, baseY, p);
            }
            return;
        }

        // Active navigation Style A
        // 1. Top traffic signal pill or subtitle
        if (!state.signalText.isEmpty()) {
            int dotColor;
            int bgColor;
            int borderColor;
            int txtColor;
            if (state.signalColor == AmapTrafficLightHelper.COLOR_RED) {
                dotColor = Color.rgb(239, 68, 68);
                bgColor = Color.argb(56, 239, 68, 68);
                borderColor = Color.argb(190, 248, 113, 113);
                txtColor = Color.rgb(254, 202, 202);
            } else if (state.signalColor == AmapTrafficLightHelper.COLOR_GREEN) {
                dotColor = Color.rgb(34, 197, 94);
                bgColor = Color.argb(56, 34, 197, 94);
                borderColor = Color.argb(190, 74, 222, 128);
                txtColor = Color.rgb(187, 247, 208);
            } else {
                dotColor = Color.rgb(250, 204, 21);
                bgColor = Color.argb(56, 234, 179, 8);
                borderColor = Color.argb(190, 250, 204, 21);
                txtColor = Color.rgb(254, 240, 138);
            }
            p.setTypeface(TF_SEMIBOLD);
            p.setFontFeatureSettings("tnum");
            p.setTextSize(22f * s);
            float tw = p.measureText(state.signalText);
            float pw = tw + 56f * s;
            float ph = 40f * s;
            float py = originY + 20f * s;
            RectF sigRect = new RectF(cx - pw * 0.5f, py, cx + pw * 0.5f, py + ph);
            p.setColor(bgColor);
            canvas.drawRoundRect(sigRect, ph * 0.5f, ph * 0.5f, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(1.5f, 2f * s));
            p.setColor(borderColor);
            canvas.drawRoundRect(sigRect, ph * 0.5f, ph * 0.5f, p);
            p.setStyle(Paint.Style.FILL);
            p.setColor(dotColor);
            canvas.drawCircle(sigRect.left + 22f * s, sigRect.centerY(), 7.5f * s, p);
            p.setColor(txtColor);
            p.setTextAlign(Paint.Align.LEFT);
            canvas.drawText(state.signalText, sigRect.left + 38f * s,
                sigRect.centerY() - (p.ascent() + p.descent()) * 0.5f, p);
            p.setFontFeatureSettings(null);
        } else {
            p.setTextAlign(Paint.Align.CENTER);
            p.setColor(Color.argb(190, 148, 163, 184));
            p.setTextSize(21f * s);
            canvas.drawText("实时导航指引", cx, originY + 46f * s, p);
        }

        // 2. Soft glow + Large maneuver icon + Big distance
        Paint glowP = new Paint(Paint.ANTI_ALIAS_FLAG);
        glowP.setShader(new RadialGradient(
            cx, originY + 152f * s, 110f * s,
            new int[] { Color.argb(56, 56, 189, 248), Color.argb(0, 56, 189, 248) },
            null, Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, originY + 152f * s, 110f * s, glowP);

        String[] distParts = ClusterMapLayout.splitDistance(state.snap != null ? state.snap.segRemainDisM : 0);
        p.setStyle(Paint.Style.FILL);
        p.setTypeface(TF_BOLD);
        p.setFontFeatureSettings("tnum");
        p.setTextSize(84f * s);
        float numW = p.measureText(distParts[0]);
        p.setTypeface(TF_SEMIBOLD);
        p.setTextSize(34f * s);
        float unitW = distParts[1].isEmpty() ? 0f : p.measureText(distParts[1]);
        float gapAfterIcon = 22f * s;
        float gapAfterNum = distParts[1].isEmpty() ? 0f : 8f * s;
        float iconW = 104f * s;
        float totalW = iconW + gapAfterIcon + numW + gapAfterNum + unitW;
        float startX = cx - totalW * 0.5f;

        drawManeuverGlyph(canvas, startX + iconW * 0.5f, originY + 158f * s, 52f * s, state.model.maneuverType);
        p.setTextAlign(Paint.Align.LEFT);
        p.setTypeface(TF_BOLD);
        p.setFontFeatureSettings("tnum");
        p.setColor(Color.WHITE);
        p.setTextSize(84f * s);
        canvas.drawText(distParts[0], startX + iconW + gapAfterIcon, originY + 188f * s, p);
        if (!distParts[1].isEmpty()) {
            p.setTypeface(TF_SEMIBOLD);
            p.setColor(Color.rgb(203, 213, 225));
            p.setTextSize(34f * s);
            canvas.drawText(distParts[1], startX + iconW + gapAfterIcon + numW + gapAfterNum, originY + 184f * s, p);
        }

        // 3. Prefix + Road name + Secondary maneuver
        p.setFontFeatureSettings(null);
        p.setTextAlign(Paint.Align.CENTER);
        p.setTypeface(Typeface.SANS_SERIF);
        p.setColor(Color.rgb(148, 163, 184));
        p.setTextSize(22f * s);
        String prefix = (state.snap != null && state.snap.afterRoadName != null && !state.snap.afterRoadName.trim().isEmpty())
            ? "进入" : "沿当前";
        canvas.drawText(prefix, cx, originY + 236f * s, p);

        p.setTypeface(TF_BOLD);
        p.setColor(Color.rgb(248, 250, 252));
        p.setTextSize(40f * s);
        String roadEllip = android.text.TextUtils.ellipsize(
            state.model.roadText, new android.text.TextPaint(p),
            layout.safeW - 36f * s, android.text.TextUtils.TruncateAt.END).toString();
        canvas.drawText(roadEllip, cx, originY + 282f * s, p);

        if (!state.secondaryText.isEmpty()) {
            p.setTypeface(Typeface.SANS_SERIF);
            p.setColor(Color.rgb(148, 163, 184));
            p.setTextSize(22f * s);
            canvas.drawText(state.secondaryText, cx, originY + 324f * s, p);
        }

        // 4. Centered lane-guidance pill
        if (!state.model.lanes.isEmpty()) {
            int count = state.model.lanes.size();
            float laneW = 54f * s;
            float boxW = count * laneW + 24f * s;
            float boxH = 58f * s;
            float bx = cx - boxW * 0.5f;
            float by = originY + 354f * s;
            RectF laneRect = new RectF(bx, by, bx + boxW, by + boxH);
            p.setColor(Color.argb(15, 255, 255, 255));
            canvas.drawRoundRect(laneRect, 16f * s, 16f * s, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(1f, 1.5f * s));
            p.setColor(Color.argb(30, 255, 255, 255));
            canvas.drawRoundRect(laneRect, 16f * s, 16f * s, p);
            p.setStyle(Paint.Style.FILL);
            Paint divP = new Paint(Paint.ANTI_ALIAS_FLAG);
            divP.setColor(Color.argb(30, 255, 255, 255));
            divP.setStrokeWidth(Math.max(1f, s));
            for (int i = 0; i < count; i++) {
                Iap2RouteGuidanceHelper.LaneInfo li = state.model.lanes.get(i);
                boolean good = li.status == Iap2RouteGuidanceHelper.LANE_STATUS_PREFERRED
                    || li.status == Iap2RouteGuidanceHelper.LANE_STATUS_GOOD;
                int deg = (li.angles != null && li.angles.length > 0) ? li.angles[0] : 0;
                int color = good ? Color.rgb(56, 189, 248) : Color.argb(88, 148, 163, 184);
                float lcx = bx + 12f * s + i * laneW + laneW * 0.5f;
                drawLaneArrowGlyph(canvas, lcx, by + boxH * 0.5f, 19f * s, deg, color);
                if (i < count - 1) {
                    canvas.drawLine(lcx + laneW * 0.5f, by + 12f * s, lcx + laneW * 0.5f, by + boxH - 12f * s, divP);
                }
            }
        }

        // 5. Divider + Progress bar + Bottom ETA summary
        float divY = originY + 434f * s;
        float divLeft = originX + 44f * s;
        float divRight = originX + 568f * s;
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(Math.max(1f, 1.5f * s));
        p.setColor(Color.argb(26, 255, 255, 255));
        canvas.drawLine(divLeft, divY, divRight, divY, p);
        if (state.routeProgress > 0f) {
            p.setStrokeWidth(Math.max(2f, 3f * s));
            p.setColor(Color.rgb(56, 189, 248));
            canvas.drawLine(divLeft, divY, divLeft + (divRight - divLeft) * state.routeProgress, divY, p);
        }

        p.setStyle(Paint.Style.FILL);
        p.setTextAlign(Paint.Align.CENTER);
        p.setTypeface(TF_SEMIBOLD);
        p.setFontFeatureSettings("tnum");
        p.setColor(Color.rgb(248, 250, 252));
        p.setTextSize(26f * s);
        String remDistClean = state.model.remainingText.replaceFirst("^剩余\\s*", "");
        String etaClean = state.model.etaText.replaceFirst("^预计\\s*", "");
        StringBuilder footer = new StringBuilder();
        if (!remDistClean.isEmpty()) footer.append(remDistClean);
        if (!state.remainTimeText.isEmpty()) {
            if (footer.length() > 0) footer.append("  ·  ");
            footer.append(state.remainTimeText);
        }
        if (!etaClean.isEmpty()) {
            if (footer.length() > 0) footer.append("  ·  ");
            footer.append(etaClean);
        }
        if (footer.length() > 0) {
            String footEllip = android.text.TextUtils.ellipsize(
                footer.toString(), new android.text.TextPaint(p),
                layout.safeW - 36f * s, android.text.TextUtils.TruncateAt.END).toString();
            canvas.drawText(footEllip, cx, originY + 478f * s, p);
        }
    }

    /** Renders a dark BMW CarPlay cluster navigation HUD banner inside {@code safeArea}. */
    static void drawClusterHudBanner(
            Canvas canvas,
            ClusterMapLayout.Layout layout,
            ClusterMapLayout.BannerModel model,
            boolean night) {
        if (canvas == null || layout == null || model == null) return;
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        float marginX = Math.max(12f, layout.padding);
        float barLeft = layout.safeX + marginX;
        float barRight = layout.safeX + layout.safeW - marginX;
        if (barRight <= barLeft + 80f) {
            barLeft = layout.safeX;
            barRight = layout.safeX + layout.safeW;
        }
        float bh = model.activeRoute
            ? ClusterMapLayout.liveBannerHeight(layout)
            : Math.max(46f, layout.bannerHeight * 0.65f);
        float top = layout.topBanner ? (layout.safeY + 10f) : (layout.safeY + layout.safeH - bh - 10f);
        float bottom = top + bh;
        RectF barRect = new RectF(barLeft, top, barRight, bottom);

        p.setStyle(Paint.Style.FILL);
        p.setColor(night ? Color.argb(220, 12, 18, 28) : Color.argb(228, 17, 24, 39));
        canvas.drawRoundRect(barRect, 20f, 20f, p);

        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(2f);
        p.setColor(Color.argb(64, 255, 255, 255));
        canvas.drawRoundRect(barRect, 20f, 20f, p);
        p.setStyle(Paint.Style.FILL);

        if (!model.activeRoute) {
            p.setColor(Color.rgb(226, 232, 240));
            p.setTextSize(Math.max(20f, bh * 0.45f));
            float baseY = top + bh * 0.5f - (p.ascent() + p.descent()) * 0.5f;
            canvas.drawText(model.roadText, barLeft + 22f, baseY, p);
            if (!model.etaText.isEmpty()) {
                p.setTextAlign(Paint.Align.RIGHT);
                p.setColor(Color.rgb(148, 163, 184));
                canvas.drawText(model.etaText, barRight - 22f, baseY, p);
            }
            return;
        }

        float iconSize = bh * 0.58f;
        float iconCx = barLeft + 22f + iconSize * 0.5f;
        float iconCy = top + bh * 0.5f;
        drawManeuverGlyph(canvas, iconCx, iconCy, iconSize * 0.45f, model.maneuverType);

        float rightReserve = 0f;
        if (!model.etaText.isEmpty() || !model.remainingText.isEmpty()) {
            p.setTextAlign(Paint.Align.RIGHT);
            p.setTypeface(TF_SEMIBOLD);
            p.setFontFeatureSettings("tnum");
            p.setColor(Color.rgb(226, 232, 240));
            p.setTextSize(Math.max(18f, bh * 0.28f));
            if (!model.etaText.isEmpty()) {
                canvas.drawText(model.etaText, barRight - 20f, top + bh * 0.42f, p);
                rightReserve = Math.max(rightReserve, p.measureText(model.etaText));
            }
            if (!model.remainingText.isEmpty()) {
                p.setColor(Color.rgb(148, 163, 184));
                canvas.drawText(model.remainingText, barRight - 20f, top + bh * 0.78f, p);
                rightReserve = Math.max(rightReserve, p.measureText(model.remainingText));
            }
            rightReserve += 36f;
        }

        float textLeft = barLeft + 34f + iconSize;
        float availW = Math.max(80f, barRight - rightReserve - textLeft - 16f);
        p.setTextAlign(Paint.Align.LEFT);
        p.setTypeface(TF_BOLD);
        p.setFontFeatureSettings("tnum");
        p.setColor(Color.WHITE);
        p.setTextSize(Math.max(24f, bh * 0.40f));
        canvas.drawText(model.distanceText, textLeft, top + bh * 0.45f, p);
        float distW = p.measureText(model.distanceText) + 16f;

        p.setTypeface(Typeface.SANS_SERIF);
        p.setFontFeatureSettings(null);
        p.setColor(Color.rgb(203, 213, 225));
        p.setTextSize(Math.max(18f, bh * 0.28f));
        float roadAvail = Math.max(60f, availW - distW);
        CharSequence roadEllip = android.text.TextUtils.ellipsize(
            model.roadText, new android.text.TextPaint(p), roadAvail, android.text.TextUtils.TruncateAt.END);
        canvas.drawText(roadEllip.toString(), textLeft + distW, top + bh * 0.44f, p);

        if (!model.lanes.isEmpty()) {
            float laneCy = top + bh * 0.74f;
            float laneX = textLeft;
            float laneSize = Math.max(18f, bh * 0.25f);
            float laneGap = 10f;
            for (int i = 0; i < model.lanes.size() && (laneX + laneSize) < (textLeft + availW); i++) {
                Iap2RouteGuidanceHelper.LaneInfo li = model.lanes.get(i);
                boolean good = li.status == Iap2RouteGuidanceHelper.LANE_STATUS_PREFERRED
                    || li.status == Iap2RouteGuidanceHelper.LANE_STATUS_GOOD;
                int deg = (li.angles != null && li.angles.length > 0) ? li.angles[0] : 0;
                int color = good ? Color.rgb(48, 209, 88) : Color.argb(98, 203, 213, 225);
                drawLaneArrowGlyph(canvas, laneX + laneSize * 0.5f, laneCy, laneSize * 0.46f, deg, color);
                laneX += laneSize + laneGap;
            }
        }
    }

    private static void drawLaneArrowGlyph(Canvas canvas, float cx, float cy, float r, int deg, int color) {
        Paint lp = new Paint(Paint.ANTI_ALIAS_FLAG);
        lp.setStyle(Paint.Style.STROKE);
        lp.setStrokeWidth(Math.max(2.8f, r * 0.34f));
        lp.setStrokeCap(Paint.Cap.ROUND);
        lp.setStrokeJoin(Paint.Join.ROUND);
        lp.setColor(color);

        Path path = new Path();
        if (deg <= -60) {
            path.moveTo(cx + r * 0.3f, cy + r * 0.9f);
            path.lineTo(cx + r * 0.3f, cy - r * 0.1f);
            path.lineTo(cx - r * 0.7f, cy - r * 0.1f);
            canvas.drawPath(path, lp);
            drawArrowHead(canvas, lp, cx - r * 0.7f, cy - r * 0.1f, -1f, 0f, r * 0.55f);
        } else if (deg <= -25) {
            path.moveTo(cx + r * 0.2f, cy + r * 0.9f);
            path.lineTo(cx + r * 0.2f, cy + r * 0.1f);
            path.lineTo(cx - r * 0.55f, cy - r * 0.75f);
            canvas.drawPath(path, lp);
            drawArrowHead(canvas, lp, cx - r * 0.55f, cy - r * 0.75f, -0.7f, -0.7f, r * 0.52f);
        } else if (deg >= 60) {
            path.moveTo(cx - r * 0.3f, cy + r * 0.9f);
            path.lineTo(cx - r * 0.3f, cy - r * 0.1f);
            path.lineTo(cx + r * 0.7f, cy - r * 0.1f);
            canvas.drawPath(path, lp);
            drawArrowHead(canvas, lp, cx + r * 0.7f, cy - r * 0.1f, 1f, 0f, r * 0.55f);
        } else if (deg >= 25) {
            path.moveTo(cx - r * 0.2f, cy + r * 0.9f);
            path.lineTo(cx - r * 0.2f, cy + r * 0.1f);
            path.lineTo(cx + r * 0.55f, cy - r * 0.75f);
            canvas.drawPath(path, lp);
            drawArrowHead(canvas, lp, cx + r * 0.55f, cy - r * 0.75f, 0.7f, -0.7f, r * 0.52f);
        } else {
            path.moveTo(cx, cy + r * 0.9f);
            path.lineTo(cx, cy - r * 0.85f);
            canvas.drawPath(path, lp);
            drawArrowHead(canvas, lp, cx, cy - r * 0.85f, 0f, -1f, r * 0.55f);
        }
    }

    private static void drawManeuverGlyph(Canvas canvas, float cx, float cy, float r, int maneuverType) {
        Paint mp = new Paint(Paint.ANTI_ALIAS_FLAG);
        mp.setStyle(Paint.Style.STROKE);
        mp.setStrokeWidth(Math.max(5f, r * 0.22f));
        mp.setStrokeCap(Paint.Cap.ROUND);
        mp.setStrokeJoin(Paint.Join.ROUND);
        mp.setColor(Color.rgb(56, 189, 248));

        Path path = new Path();
        if (maneuverType == Iap2RouteGuidanceHelper.MAN_TYPE_LEFT_TURN
                || maneuverType == Iap2RouteGuidanceHelper.MAN_TYPE_SHARP_LEFT_TURN) {
            path.moveTo(cx + r * 0.35f, cy + r * 0.85f);
            path.lineTo(cx + r * 0.35f, cy - r * 0.15f);
            path.lineTo(cx - r * 0.65f, cy - r * 0.15f);
            canvas.drawPath(path, mp);
            drawArrowHead(canvas, mp, cx - r * 0.65f, cy - r * 0.15f, -1f, 0f, r * 0.38f);
        } else if (maneuverType == Iap2RouteGuidanceHelper.MAN_TYPE_RIGHT_TURN
                || maneuverType == Iap2RouteGuidanceHelper.MAN_TYPE_SHARP_RIGHT_TURN) {
            path.moveTo(cx - r * 0.35f, cy + r * 0.85f);
            path.lineTo(cx - r * 0.35f, cy - r * 0.15f);
            path.lineTo(cx + r * 0.65f, cy - r * 0.15f);
            canvas.drawPath(path, mp);
            drawArrowHead(canvas, mp, cx + r * 0.65f, cy - r * 0.15f, 1f, 0f, r * 0.38f);
        } else if (maneuverType == Iap2RouteGuidanceHelper.MAN_TYPE_SLIGHT_LEFT_TURN
                || maneuverType == Iap2RouteGuidanceHelper.MAN_TYPE_KEEP_LEFT) {
            path.moveTo(cx + r * 0.25f, cy + r * 0.85f);
            path.lineTo(cx + r * 0.25f, cy + r * 0.10f);
            path.lineTo(cx - r * 0.45f, cy - r * 0.65f);
            canvas.drawPath(path, mp);
            drawArrowHead(canvas, mp, cx - r * 0.45f, cy - r * 0.65f, -0.7f, -0.7f, r * 0.36f);
        } else if (maneuverType == Iap2RouteGuidanceHelper.MAN_TYPE_SLIGHT_RIGHT_TURN
                || maneuverType == Iap2RouteGuidanceHelper.MAN_TYPE_KEEP_RIGHT
                || maneuverType == Iap2RouteGuidanceHelper.MAN_TYPE_OFF_RAMP) {
            path.moveTo(cx - r * 0.25f, cy + r * 0.85f);
            path.lineTo(cx - r * 0.25f, cy + r * 0.10f);
            path.lineTo(cx + r * 0.45f, cy - r * 0.65f);
            canvas.drawPath(path, mp);
            drawArrowHead(canvas, mp, cx + r * 0.45f, cy - r * 0.65f, 0.7f, -0.7f, r * 0.36f);
        } else if (maneuverType == Iap2RouteGuidanceHelper.MAN_TYPE_U_TURN) {
            path.moveTo(cx + r * 0.40f, cy + r * 0.85f);
            path.lineTo(cx + r * 0.40f, cy - r * 0.25f);
            path.arcTo(new RectF(cx - r * 0.45f, cy - r * 0.75f, cx + r * 0.40f, cy + r * 0.15f), 0f, -180f, false);
            path.lineTo(cx - r * 0.45f, cy + r * 0.50f);
            canvas.drawPath(path, mp);
            drawArrowHead(canvas, mp, cx - r * 0.45f, cy + r * 0.50f, 0f, 1f, r * 0.36f);
        } else if (maneuverType == Iap2RouteGuidanceHelper.MAN_TYPE_ARRIVE_AT_DESTINATION) {
            mp.setColor(Color.rgb(34, 197, 94));
            canvas.drawCircle(cx, cy, r * 0.55f, mp);
            mp.setStyle(Paint.Style.FILL);
            canvas.drawCircle(cx, cy, r * 0.22f, mp);
        } else {
            path.moveTo(cx, cy + r * 0.85f);
            path.lineTo(cx, cy - r * 0.75f);
            canvas.drawPath(path, mp);
            drawArrowHead(canvas, mp, cx, cy - r * 0.75f, 0f, -1f, r * 0.38f);
        }
    }

    private static void drawArrowHead(Canvas canvas, Paint p, float tipX, float tipY, float dx, float dy, float size) {
        float px = -dy;
        float py = dx;
        Path head = new Path();
        head.moveTo(tipX - dx * size + px * size * 0.6f, tipY - dy * size + py * size * 0.6f);
        head.lineTo(tipX, tipY);
        head.lineTo(tipX - dx * size - px * size * 0.6f, tipY - dy * size - py * size * 0.6f);
        canvas.drawPath(head, p);
    }
}
