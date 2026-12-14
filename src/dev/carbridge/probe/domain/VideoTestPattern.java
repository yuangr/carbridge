// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

/**
 * Generates the I420 test pattern the hardware encoder is fed while the app cannot capture the real
 * display yet.
 *
 * <p>Each frame is one flat colour: the whole 2732x794 surface is a single Y/U/V value. There is no
 * edge, no gradient and no motion inside a frame, so an H.264 encoder turns it into a very small
 * access unit (a handful of DC-only macroblocks) that fits in one datagram. The colour changes every
 * {@value #BAND_FRAMES} frames (0.4 s at the 20 fps pump rate), cycling red / green / blue / white,
 * so a live stream is immediately distinguishable from a frozen frame or from the head unit's own UI.
 *
 * <p>Pure Java and deterministic: the same width, height and frame index always produce the same
 * bytes, which keeps unit tests honest without an Android device.
 */
public final class VideoTestPattern {

    /** Frames per colour step; 8 frames is 0.4 s at the 20 fps pump rate. */
    public static final int BAND_FRAMES = 8;

    /** Number of colours in the cycle. */
    public static final int STRIPE_COUNT = 4;

    /** Y value used for studio white. */
    public static final int Y_WHITE = 235;

    /** Y value used for studio black / dark. */
    public static final int Y_BLACK = 32;

    /** BT.601 limited-range luma (Y) for red, green, blue, white. */
    private static final int[] COLOR_Y = { 81, 145, 41, 235 };

    /** BT.601 limited-range chroma (U, V) for red, green, blue, white. */
    private static final int[][] COLOR_UV = {
        { 90, 240 },   // red
        { 54, 34 },    // green
        { 240, 110 },  // blue
        { 128, 128 }   // white
    };

    private static final String[] COLOR_NAMES = { "red", "green", "blue", "white" };

    /**
     * Builds one I420 frame filled with a single colour.
     *
     * @param width  frame width in pixels, at least 2
     * @param height frame height in pixels, at least 2
     * @param frameIndex monotonically increasing frame counter, drives the colour cycle
     * @return {@code width * height * 3 / 2} bytes of I420 data
     */
    public static byte[] build(int width, int height, long frameIndex) {
        int w = Math.max(2, width);
        int h = Math.max(2, height);
        byte[] yuv = new byte[w * h * 3 / 2];

        int phase = bandPhase(frameIndex);

        // Luma plane: every pixel of every scanline carries the same value.
        java.util.Arrays.fill(yuv, 0, w * h, (byte) COLOR_Y[phase]);

        // Chroma planes: U then V, each a quarter of the luma plane.
        int chromaOffset = w * h;
        int chromaSize = w * h / 4;
        java.util.Arrays.fill(yuv, chromaOffset, chromaOffset + chromaSize, (byte) COLOR_UV[phase][0]);
        java.util.Arrays.fill(yuv, chromaOffset + chromaSize, chromaOffset + 2 * chromaSize, (byte) COLOR_UV[phase][1]);

        return yuv;
    }

    /** Colour phase for a frame (the index of the colour currently displayed). */
    public static int bandPhase(long frameIndex) {
        long index = frameIndex < 0 ? 0 : frameIndex;
        return (int) ((index / BAND_FRAMES) % STRIPE_COUNT);
    }

    /** Human-readable colour name for a frame, for device logs. */
    public static String bandName(long frameIndex) {
        return COLOR_NAMES[bandPhase(frameIndex)];
    }

    /**
     * Describes the on-screen cues so a device log reader knows what to look for.
     */
    public static String describe() {
        return "整屏单一纯色（红/绿/蓝/白循环，每 " + BAND_FRAMES + " 帧即 0.4 秒切换一次，当前=" + bandName(0)
            + "），帧内零边缘零运动，编码后 NAL 极小可单包直发";
    }

    /** Bounded luma summary for local MediaCodec loopback pixel checks. */
    public static final class LumaStats {
        public final int sampleCount;
        public final int yMin;
        public final int yMax;
        public final int yMean;
        public final double nonBlackRatio;
        public final boolean nonBlack;

        public LumaStats(int sampleCount, int yMin, int yMax, int yMean, double nonBlackRatio, boolean nonBlack) {
            this.sampleCount = sampleCount;
            this.yMin = yMin;
            this.yMax = yMax;
            this.yMean = yMean;
            this.nonBlackRatio = nonBlackRatio;
            this.nonBlack = nonBlack;
        }

        public String formatSummary() {
            return "samples=" + sampleCount
                + " yMin=" + yMin
                + " yMax=" + yMax
                + " yMean=" + yMean
                + " nonBlackRatio=" + String.format(java.util.Locale.ROOT, "%.2f", nonBlackRatio)
                + " nonBlack=" + nonBlack;
        }
    }

    /**
     * Samples up to a bounded 16x16 grid (max 256 points) on a decoded Y plane to verify non-black output.
     */
    public static LumaStats analyzeYPlaneGrid(byte[] yPlane, int width, int height, int rowStride, int pixelStride) {
        if (yPlane == null || yPlane.length == 0 || width <= 0 || height <= 0
                || rowStride < width || pixelStride < 1) {
            return new LumaStats(0, 0, 0, 0, 0.0d, false);
        }
        final int gridCols = Math.min(16, width);
        final int gridRows = Math.min(16, height);
        int sampleCount = 0;
        int yMin = 255;
        int yMax = 0;
        long ySum = 0L;
        int nonBlackCount = 0;
        for (int r = 0; r < gridRows; r++) {
            int y = (gridRows == 1) ? 0 : (int) (((long) r * (height - 1)) / (gridRows - 1));
            for (int c = 0; c < gridCols; c++) {
                int x = (gridCols == 1) ? 0 : (int) (((long) c * (width - 1)) / (gridCols - 1));
                long idxLong = (long) y * rowStride + (long) x * pixelStride;
                if (idxLong < 0L || idxLong >= yPlane.length) {
                    continue;
                }
                int luma = yPlane[(int) idxLong] & 0xFF;
                sampleCount++;
                if (luma < yMin) yMin = luma;
                if (luma > yMax) yMax = luma;
                ySum += luma;
                if (luma > 24) {
                    nonBlackCount++;
                }
            }
        }
        if (sampleCount == 0) {
            return new LumaStats(0, 0, 0, 0, 0.0d, false);
        }
        int yMean = (int) (ySum / sampleCount);
        double nonBlackRatio = (double) nonBlackCount / (double) sampleCount;
        boolean nonBlack = yMax > 32 && nonBlackRatio >= 0.25d;
        return new LumaStats(sampleCount, yMin, yMax, yMean, nonBlackRatio, nonBlack);
    }

    private VideoTestPattern() {}
}
