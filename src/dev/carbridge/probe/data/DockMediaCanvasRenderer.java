// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import java.util.Locale;

/**
 * Pure-static Canvas drawing helpers for the CarPlay Dock, Right Media Card, and expanded
 * multi-line lyrics panel, extracted from {@link CarDisplayGlCompositor}.
 */
final class DockMediaCanvasRenderer {

    private static final Typeface TF_BOLD = Typeface.create(Typeface.SANS_SERIF, 700, false);
    private static final Typeface TF_SEMIBOLD = Typeface.create(Typeface.SANS_SERIF, 600, false);

    private DockMediaCanvasRenderer() {}

    static final int MEDIA_ICON_PREV = 0;
    static final int MEDIA_ICON_PLAY = 1;
    static final int MEDIA_ICON_PAUSE = 2;
    static final int MEDIA_ICON_NEXT = 3;

    static final int MEDIA_PILL_NONE = 0;
    static final int MEDIA_PILL_EXPAND = 1;
    static final int MEDIA_PILL_MOON = 2;
    static final int MEDIA_PILL_SUN = 3;
    static final int MEDIA_PILL_MUSIC = 4;

    static Paint makePressStroke(int color) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(2.4f);
        p.setColor(color);
        return p;
    }

    static int applyPressTint(int color, boolean night) {
        int a = Color.alpha(color);
        int r = Color.red(color);
        int g = Color.green(color);
        int b = Color.blue(color);
        if (night) {
            r = Math.min(255, r + Math.round((255 - r) * 0.22f));
            g = Math.min(255, g + Math.round((255 - g) * 0.22f));
            b = Math.min(255, b + Math.round((255 - b) * 0.22f));
        } else {
            r = Math.max(0, Math.round(r * 0.86f));
            g = Math.max(0, Math.round(g * 0.86f));
            b = Math.max(0, Math.round(b * 0.86f));
        }
        return Color.argb(a, r, g, b);
    }

    static int extractAmbientAccent(Bitmap art, int fallback) {
        if (art == null || art.isRecycled()) return fallback;
        try {
            int bw = art.getWidth();
            int bh = art.getHeight();
            if (bw <= 0 || bh <= 0) return fallback;
            long rSum = 0L, gSum = 0L, bSum = 0L;
            int count = 0;
            for (int yi = 1; yi <= 5; yi++) {
                int py = Math.min(bh - 1, (bh * yi) / 6);
                for (int xi = 1; xi <= 5; xi++) {
                    int px = Math.min(bw - 1, (bw * xi) / 6);
                    int p = art.getPixel(px, py);
                    if (Color.alpha(p) < 128) continue;
                    rSum += Color.red(p);
                    gSum += Color.green(p);
                    bSum += Color.blue(p);
                    count++;
                }
            }
            if (count <= 0) return fallback;
            return Color.rgb((int) (rSum / count), (int) (gSum / count), (int) (bSum / count));
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    static void drawVectorMusicNote(Canvas c, float cx, float cy, float size, int color) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(color);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(Math.max(4f, size * 0.14f));
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);

        float stemH = size * 1.15f;
        float x1 = cx - size * 0.25f;
        float x2 = cx + size * 0.55f;
        float yTop1 = cy - stemH * 0.45f;
        float yTop2 = cy - stemH * 0.62f;
        float yBot1 = cy + stemH * 0.52f;
        float yBot2 = cy + stemH * 0.36f;

        c.drawLine(x1, yBot1, x1, yTop1, p);
        c.drawLine(x2, yBot2, x2, yTop2, p);
        c.drawLine(x1, yTop1, x2, yTop2, p);

        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setColor(color);
        c.drawOval(new RectF(x1 - size * 0.42f, yBot1 - size * 0.24f, x1 + size * 0.08f, yBot1 + size * 0.22f), fill);
        c.drawOval(new RectF(x2 - size * 0.42f, yBot2 - size * 0.24f, x2 + size * 0.08f, yBot2 + size * 0.22f), fill);
    }

    static void drawMediaVectorTransport(
            Canvas c, float cx, float cy, float r, int bgColor, int fgColor, int iconKind, Paint ringStroke) {
        Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        bg.setColor(bgColor);
        c.drawCircle(cx, cy, r, bg);
        if (ringStroke != null) {
            c.drawCircle(cx, cy, r - 1f, ringStroke);
        }

        Paint fg = new Paint(Paint.ANTI_ALIAS_FLAG);
        fg.setColor(fgColor);
        fg.setStyle(Paint.Style.FILL);

        float s = r * 0.42f;
        Path path = new Path();
        if (iconKind == MEDIA_ICON_PLAY) {
            float ox = s * 0.14f;
            path.moveTo(cx - s * 0.62f + ox, cy - s * 0.86f);
            path.lineTo(cx + s * 0.92f + ox, cy);
            path.lineTo(cx - s * 0.62f + ox, cy + s * 0.86f);
            path.close();
            c.drawPath(path, fg);
        } else if (iconKind == MEDIA_ICON_PAUSE) {
            float barW = s * 0.46f;
            float barH = s * 1.56f;
            float gap = s * 0.34f;
            float cr = barW * 0.35f;
            c.drawRoundRect(new RectF(cx - gap * 0.5f - barW, cy - barH * 0.5f, cx - gap * 0.5f, cy + barH * 0.5f), cr, cr, fg);
            c.drawRoundRect(new RectF(cx + gap * 0.5f, cy - barH * 0.5f, cx + gap * 0.5f + barW, cy + barH * 0.5f), cr, cr, fg);
        } else if (iconKind == MEDIA_ICON_PREV) {
            float barW = s * 0.22f;
            float hHalf = s * 0.68f;
            c.drawRoundRect(new RectF(cx - s * 0.88f, cy - hHalf, cx - s * 0.88f + barW, cy + hHalf), 3f, 3f, fg);
            // Left triangle
            path.moveTo(cx - s * 0.62f, cy);
            path.lineTo(cx + s * 0.10f, cy - hHalf);
            path.lineTo(cx + s * 0.10f, cy + hHalf);
            path.close();
            // Right triangle
            path.moveTo(cx + s * 0.10f, cy);
            path.lineTo(cx + s * 0.84f, cy - hHalf);
            path.lineTo(cx + s * 0.84f, cy + hHalf);
            path.close();
            c.drawPath(path, fg);
        } else if (iconKind == MEDIA_ICON_NEXT) {
            float barW = s * 0.22f;
            float hHalf = s * 0.68f;
            c.drawRoundRect(new RectF(cx + s * 0.88f - barW, cy - hHalf, cx + s * 0.88f, cy + hHalf), 3f, 3f, fg);
            // Left triangle
            path.moveTo(cx - s * 0.84f, cy - hHalf);
            path.lineTo(cx - s * 0.10f, cy);
            path.lineTo(cx - s * 0.84f, cy + hHalf);
            path.close();
            // Right triangle
            path.moveTo(cx - s * 0.10f, cy - hHalf);
            path.lineTo(cx + s * 0.62f, cy);
            path.lineTo(cx - s * 0.10f, cy + hHalf);
            path.close();
            c.drawPath(path, fg);
        }
    }

    static void drawMediaIconPillButton(
            Canvas c, float l, float t, float r, float b,
            int bgColor, Paint border, int textColor, int iconKind, String label, float textSize) {
        Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        bg.setColor(bgColor);
        RectF rect = new RectF(l, t, r, b);
        c.drawRoundRect(rect, 22f, 22f, bg);
        if (border != null) {
            c.drawRoundRect(rect, 22f, 22f, border);
        }
        Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG);
        tp.setColor(textColor);
        tp.setFakeBoldText(true);
        tp.setTextSize(textSize);
        Paint.FontMetrics fm = tp.getFontMetrics();
        float textY = rect.centerY() - (fm.ascent + fm.descent) * 0.5f;

        if (iconKind == MEDIA_PILL_NONE) {
            tp.setTextAlign(Paint.Align.CENTER);
            c.drawText(label, rect.centerX(), textY, tp);
            return;
        }

        float iconSize = textSize * 0.92f;
        float gap = 10f;
        float textW = tp.measureText(label);
        float totalW = iconSize + gap + textW;
        float startX = rect.centerX() - totalW * 0.5f;
        float iconCx = startX + iconSize * 0.5f;
        float iconCy = rect.centerY();

        drawPillVectorIcon(c, iconCx, iconCy, iconSize * 0.48f, textColor, iconKind);
        tp.setTextAlign(Paint.Align.LEFT);
        c.drawText(label, startX + iconSize + gap, textY, tp);
    }

    static void drawPillVectorIcon(Canvas c, float cx, float cy, float rad, int color, int kind) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(color);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(Math.max(2.6f, rad * 0.24f));
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);

        if (kind == MEDIA_PILL_EXPAND) {
            // Clean expand-arrows icon
            float d = rad * 0.85f;
            float a = rad * 0.45f;
            c.drawLine(cx - d, cy + d, cx + d, cy - d, p);
            c.drawLine(cx + d - a, cy - d, cx + d, cy - d, p);
            c.drawLine(cx + d, cy - d, cx + d, cy - d + a, p);
            c.drawLine(cx - d, cy + d - a, cx - d, cy + d, p);
            c.drawLine(cx - d, cy + d, cx - d + a, cy + d, p);
        } else if (kind == MEDIA_PILL_MOON) {
            Path path = new Path();
            path.moveTo(cx + rad * 0.78f, cy + rad * 0.32f);
            path.cubicTo(cx + rad * 0.30f, cy + rad * 0.52f, cx - rad * 0.22f, cy + rad * 0.22f, cx - rad * 0.14f, cy - rad * 0.34f);
            path.cubicTo(cx - rad * 0.10f, cy - rad * 0.58f, cx + rad * 0.04f, cy - rad * 0.78f, cx + rad * 0.22f, cy - rad * 0.90f);
            path.cubicTo(cx - rad * 0.45f, cy - rad * 0.86f, cx - rad * 0.95f, cy - rad * 0.30f, cx - rad * 0.92f, cy + rad * 0.30f);
            path.cubicTo(cx - rad * 0.88f, cy + rad * 0.90f, cx - rad * 0.25f, cy + rad * 1.05f, cx + rad * 0.32f, cy + rad * 0.86f);
            path.cubicTo(cx + rad * 0.54f, cy + rad * 0.78f, cx + rad * 0.72f, cy + rad * 0.58f, cx + rad * 0.82f, cy + rad * 0.36f);
            path.close();
            c.drawPath(path, p);
        } else if (kind == MEDIA_PILL_SUN) {
            c.drawCircle(cx, cy, rad * 0.46f, p);
            for (int i = 0; i < 8; i++) {
                double ang = i * Math.PI / 4.0;
                float x1 = cx + (float) Math.cos(ang) * rad * 0.74f;
                float y1 = cy + (float) Math.sin(ang) * rad * 0.74f;
                float x2 = cx + (float) Math.cos(ang) * rad * 1.04f;
                float y2 = cy + (float) Math.sin(ang) * rad * 1.04f;
                c.drawLine(x1, y1, x2, y2, p);
            }
        } else if (kind == MEDIA_PILL_MUSIC) {
            drawVectorMusicNote(c, cx, cy, rad * 0.95f, color);
        }
    }

    static void drawMediaPillButton(
            Canvas c, float l, float t, float r, float b,
            int bgColor, Paint border, int textColor, String label, float textSize) {
        drawMediaIconPillButton(c, l, t, r, b, bgColor, border, textColor, MEDIA_PILL_NONE, label, textSize);
    }

    static String formatMediaMs(long ms) {
        long sec = Math.max(0L, ms / 1000L);
        return String.format(Locale.US, "%d:%02d", sec / 60L, sec % 60L);
    }

    static String ellipsize(String s, int maxChars) {
        if (s == null) return "";
        return s.length() <= maxChars ? s : (s.substring(0, Math.max(1, maxChars - 1)) + "…");
    }

    static String ellipsizeToWidth(String text, Paint p, float maxW) {
        if (text == null || text.isEmpty() || maxW <= 20f) return "";
        if (p.measureText(text) <= maxW) return text;
        int len = text.length();
        while (len > 1 && p.measureText(text, 0, len) + p.measureText("…") > maxW) {
            len--;
        }
        return text.substring(0, len) + "…";
    }

    /** Fits {@code text} into {@code maxW} by scaling Paint textSize between {@code minPx} and {@code maxPx}. */
    static float fitTextSize(String text, Paint p, float maxPx, float minPx, float maxW) {
        if (text == null || text.isEmpty() || maxW <= 20f) return maxPx;
        p.setTextSize(maxPx);
        float w = p.measureText(text);
        if (w <= maxW || w <= 1f) return maxPx;
        float scaled = maxPx * (maxW / w);
        return Math.max(minPx, Math.min(maxPx, scaled));
    }

    /** Produces a smooth low-resolution ambient backdrop from album art without extra GPU passes. */
    static Bitmap createSoftBackdropBitmap(Bitmap art) {
        if (art == null || art.isRecycled()) return null;
        Bitmap tiny = null;
        try {
            tiny = Bitmap.createScaledBitmap(art, 20, 20, true);
            return Bitmap.createScaledBitmap(tiny, 96, 96, true);
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (tiny != null && !tiny.isRecycled()) {
                tiny.recycle();
            }
        }
    }

    /**
     * Draws a HyperCar-inspired soft horizontal glow wash and ice-blue-to-white gradient lyric text.
     */
    static void drawLyricWashAndText(
            Canvas c,
            String text,
            float left,
            float top,
            float right,
            float bottom,
            float maxPx,
            float minPx,
            boolean darkPalette) {
        if (text == null || text.isEmpty()) return;
        float cx = (left + right) * 0.5f;
        float cy = (top + bottom) * 0.5f;

        Paint washP = new Paint(Paint.ANTI_ALIAS_FLAG);
        int washCenter = darkPalette ? Color.argb(46, 170, 232, 255) : Color.argb(34, 10, 118, 224);
        int washMid = darkPalette ? Color.argb(26, 255, 255, 255) : Color.argb(18, 10, 118, 224);
        washP.setShader(new LinearGradient(
            left, cy, right, cy,
            new int[] { Color.TRANSPARENT, washMid, washCenter, washMid, Color.TRANSPARENT },
            new float[] { 0f, 0.16f, 0.50f, 0.84f, 1f },
            Shader.TileMode.CLAMP));
        c.drawRoundRect(new RectF(left, top, right, bottom), 18f, 18f, washP);

        Paint lineP = new Paint(Paint.ANTI_ALIAS_FLAG);
        int lineCol = darkPalette ? Color.argb(56, 188, 244, 255) : Color.argb(42, 10, 118, 224);
        lineP.setShader(new LinearGradient(
            left, bottom, right, bottom,
            new int[] { Color.TRANSPARENT, lineCol, Color.TRANSPARENT },
            new float[] { 0.08f, 0.50f, 0.92f },
            Shader.TileMode.CLAMP));
        c.drawRect(left + 12f, bottom - 1.5f, right - 12f, bottom, lineP);

        Paint lyricP = new Paint(Paint.ANTI_ALIAS_FLAG);
        lyricP.setTypeface(TF_BOLD);
        lyricP.setTextAlign(Paint.Align.CENTER);
        float maxW = Math.max(40f, (right - left) - 24f);
        float fitted = fitTextSize(text, lyricP, maxPx, minPx, maxW);
        lyricP.setTextSize(fitted);
        String drawn = ellipsizeToWidth(text, lyricP, maxW);
        float halfW = Math.max(40f, lyricP.measureText(drawn) * 0.5f);
        if (darkPalette) {
            lyricP.setShadowLayer(10f, 0f, 2f, Color.argb(150, 0, 0, 0));
            lyricP.setShader(new LinearGradient(
                cx - halfW, cy, cx + halfW, cy,
                new int[] { Color.rgb(188, 244, 255), Color.WHITE, Color.rgb(217, 231, 255) },
                new float[] { 0f, 0.5f, 1f },
                Shader.TileMode.CLAMP));
        } else {
            lyricP.setShader(new LinearGradient(
                cx - halfW, cy, cx + halfW, cy,
                new int[] { Color.rgb(9, 68, 86), Color.rgb(16, 27, 53), Color.rgb(34, 57, 103) },
                new float[] { 0f, 0.5f, 1f },
                Shader.TileMode.CLAMP));
        }
        Paint.FontMetrics fm = lyricP.getFontMetrics();
        float baseY = cy - (fm.ascent + fm.descent) * 0.5f;
        c.drawText(drawn, cx, baseY, lyricP);
    }

    /**
     * Draws the full-card multi-line lyrics area (HyperCar-inspired: 5-line tiered-alpha centered view
     * with soft horizontal wash and ice-blue gradient current line) inside the upper half of the Right Media Card.
     */
    static void drawExpandedLyricsArea(
            Canvas c,
            int w,
            int h,
            CarMediaSessionTracker.NowPlayingSnapshot snap,
            boolean isPlaying,
            boolean darkPalette,
            boolean hasAlbumBackdrop,
            int cPrimaryText,
            int cSecondaryText,
            int cMutedText,
            int cAccent,
            int cPillBg,
            Paint hairline) {
        float areaLeft = w * 0.042f;
        float areaRight = w * 0.958f;
        float areaTop = h * 0.108f;
        float areaBot = h * 0.428f;
        float areaW = areaRight - areaLeft;
        float cx = (areaLeft + areaRight) * 0.5f;

        if (!hasAlbumBackdrop) {
            Paint boxBg = new Paint(Paint.ANTI_ALIAS_FLAG);
            boxBg.setColor(darkPalette ? Color.argb(118, 14, 21, 36) : Color.argb(150, 236, 242, 250));
            RectF boxRect = new RectF(areaLeft, areaTop, areaRight, areaBot);
            c.drawRoundRect(boxRect, 20f, 20f, boxBg);
            c.drawRoundRect(boxRect, 20f, 20f, hairline);
        }

        // Compact track title bar at the top of the lyrics panel so the song stays identifiable
        Paint miniTitleP = new Paint(Paint.ANTI_ALIAS_FLAG);
        miniTitleP.setColor(cSecondaryText);
        miniTitleP.setTypeface(TF_SEMIBOLD);
        miniTitleP.setTextSize(20f);
        miniTitleP.setTextAlign(Paint.Align.CENTER);
        String trackHead = snap.artist.isEmpty() ? snap.title : (snap.title + " · " + snap.artist);
        c.drawText(ellipsizeToWidth(trackHead, miniTitleP, areaW - 32f), cx, areaTop + 23f, miniTitleP);

        String[] win = snap.lyricWindow;
        boolean hasAny = false;
        if (isPlaying && win != null && win.length == 5) {
            for (String ln : win) {
                if (ln != null && !ln.isEmpty()) {
                    hasAny = true;
                    break;
                }
            }
        }
        float contentTop = areaTop + 32f;
        float contentBot = areaBot - 6f;
        float contentH = Math.max(40f, contentBot - contentTop);
        float maxTextW = areaW - 28f;

        if (!hasAny) {
            Paint emptyP = new Paint(Paint.ANTI_ALIAS_FLAG);
            emptyP.setColor(cMutedText);
            emptyP.setTypeface(TF_SEMIBOLD);
            emptyP.setTextSize(30f);
            emptyP.setTextAlign(Paint.Align.CENTER);
            String msg = isPlaying ? "暂无同步歌词（点此返回封面）" : "已暂停（点此返回封面）";
            Paint.FontMetrics fm = emptyP.getFontMetrics();
            float baseY = (contentTop + contentBot) * 0.5f - (fm.ascent + fm.descent) * 0.5f;
            c.drawText(ellipsizeToWidth(msg, emptyP, maxTextW), cx, baseY, emptyP);
            return;
        }

        String prev2 = win[0] != null ? win[0] : "";
        String prevLine = win[1] != null ? win[1] : "";
        String curLine = win[2] != null ? win[2] : "";
        String nextLine = win[3] != null ? win[3] : "";
        String next2 = win[4] != null ? win[4] : "";
        boolean singleLineOnly = prev2.isEmpty() && prevLine.isEmpty() && nextLine.isEmpty() && next2.isEmpty() && !curLine.isEmpty();

        if (singleLineOnly) {
            float hlTop = contentTop + contentH * 0.18f;
            float hlBot = contentBot - contentH * 0.18f;
            drawLyricWashAndText(c, curLine, areaLeft + 8f, hlTop, areaRight - 8f, hlBot, 44f, 28f, darkPalette);
            return;
        }

        boolean hasOuter = !prev2.isEmpty() || !next2.isEmpty();
        float rowPrev2Cy = contentTop + contentH * 0.10f;
        float rowPrev1Cy = contentTop + contentH * (hasOuter ? 0.27f : 0.20f);
        float rowCurTop = contentTop + contentH * (hasOuter ? 0.36f : 0.34f);
        float rowCurBot = contentTop + contentH * (hasOuter ? 0.64f : 0.68f);
        float rowNext1Cy = contentTop + contentH * (hasOuter ? 0.73f : 0.82f);
        float rowNext2Cy = contentTop + contentH * 0.90f;

        Paint outerP = new Paint(Paint.ANTI_ALIAS_FLAG);
        outerP.setColor(darkPalette ? Color.argb(104, 226, 232, 240) : Color.argb(105, 51, 65, 85));
        outerP.setTypeface(TF_SEMIBOLD);
        outerP.setTextAlign(Paint.Align.CENTER);

        Paint nearP = new Paint(Paint.ANTI_ALIAS_FLAG);
        nearP.setColor(darkPalette ? Color.argb(190, 236, 242, 250) : Color.argb(185, 51, 65, 85));
        nearP.setTypeface(TF_SEMIBOLD);
        nearP.setTextAlign(Paint.Align.CENTER);

        if (hasOuter && !prev2.isEmpty()) {
            float sz = fitTextSize(prev2, outerP, 20f, 16f, maxTextW);
            outerP.setTextSize(sz);
            Paint.FontMetrics fm = outerP.getFontMetrics();
            c.drawText(ellipsizeToWidth(prev2, outerP, maxTextW), cx, rowPrev2Cy - (fm.ascent + fm.descent) * 0.5f, outerP);
        }
        if (!prevLine.isEmpty()) {
            float sz = fitTextSize(prevLine, nearP, hasOuter ? 24f : 27f, 19f, maxTextW);
            nearP.setTextSize(sz);
            Paint.FontMetrics fm = nearP.getFontMetrics();
            c.drawText(ellipsizeToWidth(prevLine, nearP, maxTextW), cx, rowPrev1Cy - (fm.ascent + fm.descent) * 0.5f, nearP);
        }
        if (!nextLine.isEmpty()) {
            float sz = fitTextSize(nextLine, nearP, hasOuter ? 24f : 27f, 19f, maxTextW);
            nearP.setTextSize(sz);
            Paint.FontMetrics fm = nearP.getFontMetrics();
            c.drawText(ellipsizeToWidth(nextLine, nearP, maxTextW), cx, rowNext1Cy - (fm.ascent + fm.descent) * 0.5f, nearP);
        }
        if (hasOuter && !next2.isEmpty()) {
            float sz = fitTextSize(next2, outerP, 20f, 16f, maxTextW);
            outerP.setTextSize(sz);
            Paint.FontMetrics fm = outerP.getFontMetrics();
            c.drawText(ellipsizeToWidth(next2, outerP, maxTextW), cx, rowNext2Cy - (fm.ascent + fm.descent) * 0.5f, outerP);
        }
        if (!curLine.isEmpty()) {
            drawLyricWashAndText(
                c, curLine, areaLeft + 8f, rowCurTop, areaRight - 8f, rowCurBot,
                hasOuter ? 36f : 40f, 26f, darkPalette);
        }
    }

    static void drawStatusSignalAndBattery(Canvas canvas, int dockW, float cy, int batteryPct, boolean night) {
        boolean lowBat = batteryPct >= 0 && batteryPct <= 20;
        String batText = batteryPct >= 0 ? (batteryPct + "%") : "--";

        Paint batPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        batPaint.setTextAlign(Paint.Align.LEFT);
        batPaint.setTypeface(TF_SEMIBOLD);
        batPaint.setFontFeatureSettings("tnum");
        batPaint.setTextSize(Math.max(17f, dockW * 0.118f));
        batPaint.setColor(lowBat
            ? Color.rgb(255, 149, 0)
            : (night ? Color.rgb(208, 222, 242) : Color.rgb(55, 65, 81)));

        float dotR = 4.5f;
        float capW = Math.max(24f, dockW * 0.17f);
        float capH = Math.max(13f, capW * 0.52f);
        float nubW = 2.8f;
        float gap = 6f;
        float textW = batPaint.measureText(batText);
        float totalW = (dotR * 2f) + gap + capW + nubW + gap + textW;
        float x = (dockW - totalW) * 0.5f;

        // Live connected status dot (replaces static fake signal bars)
        Paint dotP = new Paint(Paint.ANTI_ALIAS_FLAG);
        dotP.setColor(night ? Color.rgb(48, 209, 88) : Color.rgb(22, 163, 74));
        canvas.drawCircle(x + dotR, cy, dotR, dotP);
        x += dotR * 2f + gap;

        // Vector battery capsule
        RectF body = new RectF(x, cy - capH * 0.5f, x + capW, cy + capH * 0.5f);
        Paint outline = new Paint(Paint.ANTI_ALIAS_FLAG);
        outline.setStyle(Paint.Style.STROKE);
        outline.setStrokeWidth(1.8f);
        outline.setColor(lowBat
            ? Color.rgb(255, 149, 0)
            : (night ? Color.argb(175, 208, 222, 242) : Color.argb(175, 55, 65, 81)));
        canvas.drawRoundRect(body, 3.5f, 3.5f, outline);

        Paint nub = new Paint(Paint.ANTI_ALIAS_FLAG);
        nub.setColor(outline.getColor());
        canvas.drawRoundRect(new RectF(body.right + 1f, cy - capH * 0.24f, body.right + 1f + nubW, cy + capH * 0.24f), 1.4f, 1.4f, nub);

        int pct = batteryPct >= 0 ? Math.max(4, Math.min(100, batteryPct)) : 65;
        float inset = 2.5f;
        float fillW = Math.max(2f, (capW - inset * 2f) * (pct / 100f));
        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setColor(lowBat
            ? Color.rgb(255, 149, 0)
            : (night ? Color.rgb(48, 209, 88) : Color.rgb(22, 163, 74)));
        canvas.drawRoundRect(new RectF(body.left + inset, body.top + inset, body.left + inset + fillW, body.bottom - inset), 1.8f, 1.8f, fill);

        x = body.right + nubW + gap;
        Paint.FontMetrics fm = batPaint.getFontMetrics();
        float textY = cy - (fm.ascent + fm.descent) * 0.5f;
        canvas.drawText(batText, x, textY, batPaint);
    }

    static void drawDockKnobFocusHalo(Canvas canvas, int dockW, RectF target, float radius) {
        RectF halo = new RectF(
            Math.max(4f, target.left - 5f),
            Math.max(4f, target.top - 5f),
            Math.min(dockW - 4f, target.right + 5f),
            target.bottom + 5f);
        Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
        glow.setStyle(Paint.Style.STROKE);
        glow.setStrokeWidth(9f);
        glow.setColor(Color.argb(95, 46, 184, 255));
        canvas.drawRoundRect(halo, radius + 4f, radius + 4f, glow);

        Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeWidth(4.5f);
        ring.setColor(Color.rgb(46, 184, 255));
        canvas.drawRoundRect(halo, radius + 4f, radius + 4f, ring);
    }

    static void drawDockAppIconSlot(
            Canvas canvas, int dockW, int dockH,
            float centerFracY, Bitmap iconBmp, String fallbackLabel,
            int accentColor, boolean showActiveCapsule, boolean knobFocused, boolean night) {
        float cy = dockH * centerFracY;
        float iconSize = Math.min(dockW * 0.54f, dockH * 0.115f);
        float left = (dockW - iconSize) * 0.5f;
        float top = cy - iconSize * 0.5f;
        RectF dst = new RectF(left, top, left + iconSize, top + iconSize);
        float radius = iconSize * 0.25f;

        if (showActiveCapsule) {
            Paint cap = new Paint(Paint.ANTI_ALIAS_FLAG);
            cap.setColor(accentColor);
            canvas.drawRoundRect(new RectF(5f, cy - iconSize * 0.26f, 11f, cy + iconSize * 0.26f), 3.5f, 3.5f, cap);
        }

        if (iconBmp != null && !iconBmp.isRecycled()) {
            canvas.save();
            Path clip = new Path();
            clip.addRoundRect(dst, radius, radius, Path.Direction.CW);
            canvas.clipPath(clip);
            Paint bmpPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            canvas.drawBitmap(iconBmp, new Rect(0, 0, iconBmp.getWidth(), iconBmp.getHeight()), dst, bmpPaint);
            canvas.restore();

            Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(1.5f);
            stroke.setColor(night ? Color.argb(45, 255, 255, 255) : Color.argb(32, 15, 23, 42));
            canvas.drawRoundRect(dst, radius, radius, stroke);
        } else {
            Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
            bg.setColor(night ? Color.rgb(30, 40, 62) : Color.rgb(226, 232, 240));
            canvas.drawRoundRect(dst, radius, radius, bg);
            Paint txt = new Paint(Paint.ANTI_ALIAS_FLAG);
            txt.setColor(night ? Color.WHITE : Color.rgb(17, 24, 39));
            txt.setTextAlign(Paint.Align.CENTER);
            txt.setFakeBoldText(true);
            txt.setTextSize(Math.max(20f, dockW * 0.15f));
            Paint.FontMetrics fm = txt.getFontMetrics();
            float ty = cy - (fm.ascent + fm.descent) * 0.5f;
            canvas.drawText(fallbackLabel != null ? fallbackLabel : "App", dockW * 0.5f, ty, txt);
        }
        if (knobFocused) {
            drawDockKnobFocusHalo(canvas, dockW, dst, radius);
        }
    }

    static void drawDockSplitToggleButton(
            Canvas canvas, int dockW, int dockH, float centerFracY,
            boolean splitMode, boolean knobFocused, boolean night) {
        float cy = dockH * centerFracY;
        float w = dockW * 0.66f;
        float h = dockH * 0.115f;
        RectF pill = new RectF((dockW - w) * 0.5f, cy - h * 0.5f, (dockW + w) * 0.5f, cy + h * 0.5f);

        Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        if (splitMode) {
            bg.setColor(night ? Color.argb(72, 10, 132, 255) : Color.rgb(219, 234, 254));
        } else {
            bg.setColor(night ? Color.argb(195, 28, 37, 54) : Color.rgb(231, 236, 245));
        }
        canvas.drawRoundRect(pill, 22f, 22f, bg);

        if (splitMode) {
            Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(2f);
            stroke.setColor(night ? Color.rgb(10, 132, 255) : Color.rgb(0, 122, 255));
            canvas.drawRoundRect(pill, 22f, 22f, stroke);
        }

        int ink = night ? Color.WHITE : (splitMode ? Color.rgb(0, 102, 220) : Color.rgb(17, 24, 39));

        // Vector split [■|□] or fullscreen [■■] glyph
        float gw = w * 0.50f;
        float gh = h * 0.34f;
        float gLeft = dockW * 0.5f - gw * 0.5f;
        float gTop = cy - h * 0.28f;
        Paint outline = new Paint(Paint.ANTI_ALIAS_FLAG);
        outline.setStyle(Paint.Style.STROKE);
        outline.setStrokeWidth(3f);
        outline.setColor(ink);
        canvas.drawRoundRect(new RectF(gLeft, gTop, gLeft + gw, gTop + gh), 6f, 6f, outline);
        if (splitMode) {
            float divX = gLeft + gw * 0.60f;
            canvas.drawLine(divX, gTop + 2f, divX, gTop + gh - 2f, outline);
        } else {
            Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
            fill.setColor(night ? Color.argb(120, 255, 255, 255) : Color.argb(70, 17, 24, 39));
            canvas.drawRoundRect(new RectF(gLeft + 5f, gTop + 5f, gLeft + gw - 5f, gTop + gh - 5f), 4f, 4f, fill);
        }

        Paint lbl = new Paint(Paint.ANTI_ALIAS_FLAG);
        lbl.setColor(ink);
        lbl.setTextAlign(Paint.Align.CENTER);
        lbl.setFakeBoldText(true);
        lbl.setTextSize(Math.max(20f, dockW * 0.145f));
        canvas.drawText(splitMode ? "分屏" : "全屏", dockW * 0.5f, cy + h * 0.36f, lbl);
        if (knobFocused) {
            drawDockKnobFocusHalo(canvas, dockW, pill, 22f);
        }
    }

    static void drawDockBackButton(
            Canvas canvas, int dockW, int dockH, float centerFracY, boolean knobFocused, boolean night) {
        float cy = dockH * centerFracY;
        float w = dockW * 0.66f;
        float h = dockH * 0.115f;
        RectF pill = new RectF((dockW - w) * 0.5f, cy - h * 0.5f, (dockW + w) * 0.5f, cy + h * 0.5f);

        Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        bg.setColor(night ? Color.argb(195, 28, 37, 54) : Color.rgb(231, 236, 245));
        canvas.drawRoundRect(pill, 22f, 22f, bg);

        // Crisp vector "<" chevron
        Paint chevron = new Paint(Paint.ANTI_ALIAS_FLAG);
        chevron.setStyle(Paint.Style.STROKE);
        chevron.setStrokeCap(Paint.Cap.ROUND);
        chevron.setStrokeJoin(Paint.Join.ROUND);
        chevron.setStrokeWidth(4.5f);
        chevron.setColor(night ? Color.WHITE : Color.rgb(17, 24, 39));
        Path p = new Path();
        float cx = dockW * 0.5f;
        float arrowCy = cy - h * 0.12f;
        p.moveTo(cx + 8f, arrowCy - 12f);
        p.lineTo(cx - 8f, arrowCy);
        p.lineTo(cx + 8f, arrowCy + 12f);
        canvas.drawPath(p, chevron);

        Paint lbl = new Paint(Paint.ANTI_ALIAS_FLAG);
        lbl.setColor(night ? Color.rgb(224, 232, 245) : Color.rgb(31, 41, 55));
        lbl.setTextAlign(Paint.Align.CENTER);
        lbl.setFakeBoldText(true);
        lbl.setTextSize(Math.max(20f, dockW * 0.145f));
        canvas.drawText("返回", dockW * 0.5f, cy + h * 0.36f, lbl);
        if (knobFocused) {
            drawDockKnobFocusHalo(canvas, dockW, pill, 22f);
        }
    }

    static void drawDockCarPlayHomeGrid(
            Canvas canvas, int dockW, int dockH, float centerFracY,
            boolean active, boolean knobFocused, boolean night) {
        float cy = dockH * centerFracY;
        float w = dockW * 0.66f;
        float h = dockH * 0.12f;
        RectF pill = new RectF((dockW - w) * 0.5f, cy - h * 0.5f, (dockW + w) * 0.5f, cy + h * 0.5f);

        Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        if (active) {
            bg.setColor(night ? Color.rgb(10, 132, 255) : Color.rgb(0, 122, 255));
        } else {
            bg.setColor(night ? Color.argb(215, 34, 45, 66) : Color.rgb(231, 236, 245));
        }
        canvas.drawRoundRect(pill, 24f, 24f, bg);

        // Iconic Apple CarPlay 3x3 rounded-square dot matrix
        Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
        dot.setColor((active || night) ? Color.WHITE : Color.rgb(17, 24, 39));
        float dotSize = Math.max(9f, dockW * 0.068f);
        float gap = Math.max(7f, dockW * 0.052f);
        float gridW = dotSize * 3f + gap * 2f;
        float startX = dockW * 0.5f - gridW * 0.5f;
        float startY = cy - gridW * 0.5f;
        for (int r = 0; r < 3; r++) {
            for (int c = 0; c < 3; c++) {
                float x = startX + c * (dotSize + gap);
                float y = startY + r * (dotSize + gap);
                canvas.drawRoundRect(new RectF(x, y, x + dotSize, y + dotSize), 3.5f, 3.5f, dot);
            }
        }
        if (knobFocused) {
            drawDockKnobFocusHalo(canvas, dockW, pill, 24f);
        }
    }
}
