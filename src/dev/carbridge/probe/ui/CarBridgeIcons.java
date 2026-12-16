// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;

/**
 * Pure Android SDK vector {@link Drawable} icon set in Apple CarPlay minimalist line-art style.
 * Replaces platform-inconsistent emojis across navigation tabs, health tiles, buttons, and cards
 * without requiring {@code androidx} or compiled {@code R.drawable} resources.
 */
public final class CarBridgeIcons {

    public enum Kind {
        CAR,
        APPS_GRID,
        SETTINGS,
        BLUETOOTH,
        DISPLAY,
        BELL,
        SHIELD,
        MOON,
        SUN,
        WRENCH,
        SEARCH,
        BOOK,
        BOLT,
        STOP,
        CHEVRON_DOWN,
        CHEVRON_UP,
        SWAP,
        CLOSE,
        MUSIC_NOTE,
        SKIP_PREV,
        PLAY,
        PAUSE,
        SKIP_NEXT,
        EXPAND,
        WIFI,
        CHECK_CIRCLE,
        UPDATE,
        INFO,
        USER,
        LINK,
        VOLUME,
        PALETTE
    }

    private CarBridgeIcons() {}

    public static Drawable create(Context ctx, Kind kind, int sizeDp, int color) {
        int px = Math.max(12, UiTheme.dp(ctx, sizeDp));
        return new VectorDrawable(kind, px, color);
    }

    private static final class VectorDrawable extends Drawable {
        private final Kind kind;
        private final int sizePx;
        private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final RectF rf = new RectF();

        VectorDrawable(Kind kind, int sizePx, int color) {
            this.kind = kind;
            this.sizePx = sizePx;
            strokePaint.setStyle(Paint.Style.STROKE);
            strokePaint.setStrokeCap(Paint.Cap.ROUND);
            strokePaint.setStrokeJoin(Paint.Join.ROUND);
            strokePaint.setColor(color);
            fillPaint.setStyle(Paint.Style.FILL);
            fillPaint.setColor(color);
            setBounds(0, 0, sizePx, sizePx);
        }

        @Override
        public int getIntrinsicWidth() {
            return sizePx;
        }

        @Override
        public int getIntrinsicHeight() {
            return sizePx;
        }

        @Override
        public void draw(Canvas c) {
            Rect b = getBounds();
            float w = b.width() > 0 ? b.width() : sizePx;
            float h = b.height() > 0 ? b.height() : sizePx;
            float s = Math.min(w, h) / 24f;
            c.save();
            c.translate(b.left + (w - 24f * s) * 0.5f, b.top + (h - 24f * s) * 0.5f);
            c.scale(s, s);
            strokePaint.setStrokeWidth(1.9f);
            path.reset();

            switch (kind) {
                case CAR:
                    // Minimalist CarPlay-style steering/car silhouette
                    path.moveTo(5.2f, 11.5f);
                    path.lineTo(7.1f, 6.8f);
                    path.quadTo(7.7f, 5.5f, 9.2f, 5.5f);
                    path.lineTo(14.8f, 5.5f);
                    path.quadTo(16.3f, 5.5f, 16.9f, 6.8f);
                    path.lineTo(18.8f, 11.5f);
                    c.drawPath(path, strokePaint);
                    rf.set(3.5f, 11.2f, 20.5f, 17.2f);
                    c.drawRoundRect(rf, 2.4f, 2.4f, strokePaint);
                    c.drawCircle(7.2f, 14.3f, 1.15f, fillPaint);
                    c.drawCircle(16.8f, 14.3f, 1.15f, fillPaint);
                    c.drawLine(6.2f, 17.2f, 6.2f, 19.2f, strokePaint);
                    c.drawLine(17.8f, 17.2f, 17.8f, 19.2f, strokePaint);
                    break;

                case APPS_GRID:
                    // Iconic CarPlay 2x2 rounded squircle grid
                    rf.set(4f, 4f, 10.4f, 10.4f);
                    c.drawRoundRect(rf, 2.2f, 2.2f, strokePaint);
                    rf.set(13.6f, 4f, 20f, 10.4f);
                    c.drawRoundRect(rf, 2.2f, 2.2f, strokePaint);
                    rf.set(4f, 13.6f, 10.4f, 20f);
                    c.drawRoundRect(rf, 2.2f, 2.2f, strokePaint);
                    rf.set(13.6f, 13.6f, 20f, 20f);
                    c.drawRoundRect(rf, 2.2f, 2.2f, strokePaint);
                    break;

                case SETTINGS:
                    // Clean precision slider/dial settings icon
                    c.drawLine(4f, 7f, 20f, 7f, strokePaint);
                    c.drawLine(4f, 12f, 20f, 12f, strokePaint);
                    c.drawLine(4f, 17f, 20f, 17f, strokePaint);
                    c.drawCircle(9f, 7f, 2.2f, fillPaint);
                    c.drawCircle(15.5f, 12f, 2.2f, fillPaint);
                    c.drawCircle(10.5f, 17f, 2.2f, fillPaint);
                    break;

                case BLUETOOTH:
                    path.moveTo(7.5f, 7.5f);
                    path.lineTo(16.5f, 16f);
                    path.lineTo(12f, 20f);
                    path.lineTo(12f, 4f);
                    path.lineTo(16.5f, 8f);
                    path.lineTo(7.5f, 16.5f);
                    c.drawPath(path, strokePaint);
                    break;

                case DISPLAY:
                    rf.set(3f, 5f, 21f, 16.2f);
                    c.drawRoundRect(rf, 2.4f, 2.4f, strokePaint);
                    c.drawLine(8.5f, 19.5f, 15.5f, 19.5f, strokePaint);
                    c.drawLine(12f, 16.2f, 12f, 19.5f, strokePaint);
                    // Split divider accent inside display
                    c.drawLine(14.5f, 7.6f, 14.5f, 13.6f, strokePaint);
                    break;

                case BELL:
                    path.moveTo(18f, 15.5f);
                    path.lineTo(18f, 10.5f);
                    path.cubicTo(18f, 6.8f, 15.3f, 4.5f, 12f, 4.5f);
                    path.cubicTo(8.7f, 4.5f, 6f, 6.8f, 6f, 10.5f);
                    path.lineTo(6f, 15.5f);
                    path.lineTo(4.2f, 17.3f);
                    path.lineTo(19.8f, 17.3f);
                    path.close();
                    c.drawPath(path, strokePaint);
                    c.drawCircle(12f, 20f, 1.3f, fillPaint);
                    break;

                case SHIELD:
                    path.moveTo(12f, 3.5f);
                    path.lineTo(19f, 6.5f);
                    path.lineTo(19f, 12f);
                    path.cubicTo(19f, 16.4f, 15.8f, 19.4f, 12f, 20.8f);
                    path.cubicTo(8.2f, 19.4f, 5f, 16.4f, 5f, 12f);
                    path.lineTo(5f, 6.5f);
                    path.close();
                    c.drawPath(path, strokePaint);
                    path.reset();
                    path.moveTo(9.2f, 12.1f);
                    path.lineTo(11.1f, 14f);
                    path.lineTo(15.2f, 9.8f);
                    c.drawPath(path, strokePaint);
                    break;

                case MOON:
                    path.moveTo(19.2f, 14.6f);
                    path.cubicTo(17.7f, 15.5f, 15.9f, 15.8f, 14.1f, 15.3f);
                    path.cubicTo(10.7f, 14.4f, 8.7f, 10.9f, 9.6f, 7.5f);
                    path.cubicTo(10f, 6f, 10.9f, 4.7f, 12.1f, 3.8f);
                    path.cubicTo(7.7f, 4f, 4.2f, 7.6f, 4.2f, 12.1f);
                    path.cubicTo(4.2f, 16.6f, 7.9f, 20.3f, 12.4f, 20.3f);
                    path.cubicTo(15.6f, 20.3f, 18.3f, 18.4f, 19.6f, 15.6f);
                    path.close();
                    c.drawPath(path, strokePaint);
                    break;

                case SUN:
                    c.drawCircle(12f, 12f, 4.2f, strokePaint);
                    for (int i = 0; i < 8; i++) {
                        double rad = i * Math.PI / 4.0;
                        float x1 = 12f + (float) Math.cos(rad) * 6.8f;
                        float y1 = 12f + (float) Math.sin(rad) * 6.8f;
                        float x2 = 12f + (float) Math.cos(rad) * 9.0f;
                        float y2 = 12f + (float) Math.sin(rad) * 9.0f;
                        c.drawLine(x1, y1, x2, y2, strokePaint);
                    }
                    break;

                case WRENCH:
                    path.moveTo(14.8f, 6.2f);
                    path.cubicTo(13.2f, 4.8f, 10.7f, 5f, 9.4f, 6.7f);
                    path.cubicTo(8.5f, 7.9f, 8.4f, 9.5f, 9.1f, 10.8f);
                    path.lineTo(4.8f, 15.1f);
                    path.cubicTo(4f, 15.9f, 4f, 17.2f, 4.8f, 18f);
                    path.lineTo(6f, 19.2f);
                    path.cubicTo(6.8f, 20f, 8.1f, 20f, 8.9f, 19.2f);
                    path.lineTo(13.2f, 14.9f);
                    path.cubicTo(14.5f, 15.6f, 16.1f, 15.5f, 17.3f, 14.6f);
                    path.cubicTo(19f, 13.3f, 19.2f, 10.8f, 17.8f, 9.2f);
                    path.lineTo(15.2f, 11.8f);
                    path.lineTo(12.2f, 8.8f);
                    path.close();
                    c.drawPath(path, strokePaint);
                    break;

                case SEARCH:
                    c.drawCircle(10.8f, 10.8f, 6.2f, strokePaint);
                    c.drawLine(15.4f, 15.4f, 19.8f, 19.8f, strokePaint);
                    break;

                case BOOK:
                    rf.set(4.5f, 4.5f, 19.5f, 19.5f);
                    c.drawRoundRect(rf, 2.2f, 2.2f, strokePaint);
                    c.drawLine(8.5f, 9f, 15.5f, 9f, strokePaint);
                    c.drawLine(8.5f, 12.5f, 15.5f, 12.5f, strokePaint);
                    c.drawLine(8.5f, 16f, 12.8f, 16f, strokePaint);
                    break;

                case BOLT:
                    path.moveTo(13.2f, 3.5f);
                    path.lineTo(6.5f, 13f);
                    path.lineTo(11.8f, 13f);
                    path.lineTo(10.8f, 20.5f);
                    path.lineTo(17.5f, 11f);
                    path.lineTo(12.2f, 11f);
                    path.close();
                    c.drawPath(path, strokePaint);
                    break;

                case STOP:
                    rf.set(6.5f, 6.5f, 17.5f, 17.5f);
                    c.drawRoundRect(rf, 2.5f, 2.5f, fillPaint);
                    break;

                case CHEVRON_DOWN:
                    path.moveTo(6.5f, 9.5f);
                    path.lineTo(12f, 15f);
                    path.lineTo(17.5f, 9.5f);
                    c.drawPath(path, strokePaint);
                    break;

                case CHEVRON_UP:
                    path.moveTo(6.5f, 14.5f);
                    path.lineTo(12f, 9f);
                    path.lineTo(17.5f, 14.5f);
                    c.drawPath(path, strokePaint);
                    break;

                case SWAP:
                    path.moveTo(5f, 8.5f);
                    path.lineTo(18.5f, 8.5f);
                    path.moveTo(15f, 5.5f);
                    path.lineTo(18.5f, 8.5f);
                    path.lineTo(15f, 11.5f);
                    path.moveTo(19f, 15.5f);
                    path.lineTo(5.5f, 15.5f);
                    path.moveTo(9f, 12.5f);
                    path.lineTo(5.5f, 15.5f);
                    path.lineTo(9f, 18.5f);
                    c.drawPath(path, strokePaint);
                    break;

                case CLOSE:
                    c.drawLine(6.5f, 6.5f, 17.5f, 17.5f, strokePaint);
                    c.drawLine(17.5f, 6.5f, 6.5f, 17.5f, strokePaint);
                    break;

                case MUSIC_NOTE:
                    path.moveTo(10f, 17f);
                    path.lineTo(10f, 6.5f);
                    path.lineTo(19f, 4.8f);
                    path.lineTo(19f, 15.2f);
                    c.drawPath(path, strokePaint);
                    c.drawCircle(7.8f, 17.4f, 2.3f, fillPaint);
                    c.drawCircle(16.8f, 15.6f, 2.3f, fillPaint);
                    break;

                case SKIP_PREV:
                    c.drawLine(6.5f, 6.2f, 6.5f, 17.8f, strokePaint);
                    path.moveTo(17.5f, 6.4f);
                    path.lineTo(9.5f, 12f);
                    path.lineTo(17.5f, 17.6f);
                    path.close();
                    c.drawPath(path, fillPaint);
                    break;

                case PLAY:
                    path.moveTo(7.5f, 5.5f);
                    path.lineTo(18.8f, 12f);
                    path.lineTo(7.5f, 18.5f);
                    path.close();
                    c.drawPath(path, fillPaint);
                    break;

                case PAUSE:
                    rf.set(6.5f, 5.5f, 10.2f, 18.5f);
                    c.drawRoundRect(rf, 1.3f, 1.3f, fillPaint);
                    rf.set(13.8f, 5.5f, 17.5f, 18.5f);
                    c.drawRoundRect(rf, 1.3f, 1.3f, fillPaint);
                    break;

                case SKIP_NEXT:
                    c.drawLine(17.5f, 6.2f, 17.5f, 17.8f, strokePaint);
                    path.moveTo(6.5f, 6.4f);
                    path.lineTo(14.5f, 12f);
                    path.lineTo(6.5f, 17.6f);
                    path.close();
                    c.drawPath(path, fillPaint);
                    break;

                case EXPAND:
                    path.moveTo(14.5f, 5f);
                    path.lineTo(19f, 5f);
                    path.lineTo(19f, 9.5f);
                    path.moveTo(19f, 5f);
                    path.lineTo(13.2f, 10.8f);
                    path.moveTo(9.5f, 19f);
                    path.lineTo(5f, 19f);
                    path.lineTo(5f, 14.5f);
                    path.moveTo(5f, 19f);
                    path.lineTo(10.8f, 13.2f);
                    c.drawPath(path, strokePaint);
                    break;

                case WIFI:
                    rf.set(3.5f, 6f, 20.5f, 23f);
                    c.drawArc(rf, 225f, 90f, false, strokePaint);
                    rf.set(7f, 9.5f, 17f, 19.5f);
                    c.drawArc(rf, 225f, 90f, false, strokePaint);
                    c.drawCircle(12f, 17.5f, 1.5f, fillPaint);
                    break;

                case CHECK_CIRCLE:
                    c.drawCircle(12f, 12f, 8.5f, strokePaint);
                    path.moveTo(8.3f, 12.2f);
                    path.lineTo(10.9f, 14.8f);
                    path.lineTo(16.1f, 9.5f);
                    c.drawPath(path, strokePaint);
                    break;

                case UPDATE:
                    rf.set(4.5f, 4.5f, 19.5f, 19.5f);
                    c.drawArc(rf, 35f, 290f, false, strokePaint);
                    path.moveTo(16.2f, 4.2f);
                    path.lineTo(19.5f, 5.2f);
                    path.lineTo(18.5f, 8.5f);
                    c.drawPath(path, strokePaint);
                    break;

                case INFO:
                    c.drawCircle(12f, 12f, 8.5f, strokePaint);
                    c.drawLine(12f, 11.2f, 12f, 16.2f, strokePaint);
                    c.drawCircle(12f, 8.2f, 1.05f, fillPaint);
                    break;

                case USER:
                    c.drawCircle(12f, 8.2f, 3.3f, strokePaint);
                    path.moveTo(5.5f, 19f);
                    path.cubicTo(5.5f, 15.2f, 8.2f, 13.6f, 12f, 13.6f);
                    path.cubicTo(15.8f, 13.6f, 18.5f, 15.2f, 18.5f, 19f);
                    c.drawPath(path, strokePaint);
                    break;

                case LINK:
                    path.moveTo(14f, 5f);
                    path.lineTo(19f, 5f);
                    path.lineTo(19f, 10f);
                    path.moveTo(19f, 5f);
                    path.lineTo(11.5f, 12.5f);
                    path.moveTo(18f, 13.5f);
                    path.lineTo(18f, 17.5f);
                    path.quadTo(18f, 19f, 16.5f, 19f);
                    path.lineTo(6.5f, 19f);
                    path.quadTo(5f, 19f, 5f, 17.5f);
                    path.lineTo(5f, 7.5f);
                    path.quadTo(5f, 6f, 6.5f, 6f);
                    path.lineTo(10.5f, 6f);
                    c.drawPath(path, strokePaint);
                    break;

                case VOLUME:
                    path.moveTo(4.5f, 9.6f);
                    path.lineTo(8.2f, 9.6f);
                    path.lineTo(12.6f, 6f);
                    path.lineTo(12.6f, 18f);
                    path.lineTo(8.2f, 14.4f);
                    path.lineTo(4.5f, 14.4f);
                    path.close();
                    c.drawPath(path, strokePaint);
                    rf.set(13.2f, 8.6f, 17.6f, 15.4f);
                    c.drawArc(rf, -50f, 100f, false, strokePaint);
                    rf.set(14.5f, 6.2f, 20.5f, 17.8f);
                    c.drawArc(rf, -50f, 100f, false, strokePaint);
                    break;

                case PALETTE:
                    c.drawCircle(12f, 12f, 8.5f, strokePaint);
                    rf.set(4.6f, 4.6f, 19.4f, 19.4f);
                    c.drawArc(rf, -90f, 180f, true, fillPaint);
                    break;
            }
            c.restore();
        }

        @Override
        public void setAlpha(int alpha) {
            strokePaint.setAlpha(alpha);
            fillPaint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
            strokePaint.setColorFilter(colorFilter);
            fillPaint.setColorFilter(colorFilter);
        }

        @Override
        @SuppressWarnings("deprecation")
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }
}
