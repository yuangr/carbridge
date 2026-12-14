// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.util.Locale;

/**
 * Pure-Java PCM16 little-endian audio helpers for glitch-free 5ms recovery fade-ins and
 * payload-free RMS/activity telemetry. Zero {@code android.*} imports.
 */
public final class AudioPcmProcessor {

    /** Duration of linear gain ramp applied immediately after capture stalls or drops. */
    public static final int FADE_IN_MS = 5;

    private AudioPcmProcessor() {}

    /**
     * Applies an in-place {@link #FADE_IN_MS} linear fade-in across little-endian signed 16-bit
     * interleaved PCM frames to eliminate audible clicks after audio clock advances or packet drops.
     */
    public static void applyLinearFadeInStereo16Le(
            byte[] pcm,
            int offset,
            int lengthBytes,
            int sampleRate,
            int channels) {
        if (pcm == null || offset < 0 || lengthBytes <= 0 || offset + lengthBytes > pcm.length) {
            return;
        }
        int ch = Math.max(1, channels);
        int bytesPerFrame = ch * 2;
        int availFrames = lengthBytes / bytesPerFrame;
        if (availFrames <= 0) return;

        int sr = Math.max(8000, sampleRate);
        int fadeFrames = Math.max(1, (sr * FADE_IN_MS) / 1000);
        int applyFrames = Math.min(availFrames, fadeFrames);

        for (int f = 0; f < applyFrames; f++) {
            double gain = (double) f / (double) fadeFrames;
            int frameOff = offset + (f * bytesPerFrame);
            for (int c = 0; c < ch; c++) {
                int sOff = frameOff + (c * 2);
                short sample = (short) ((pcm[sOff] & 0xFF) | (pcm[sOff + 1] << 8));
                int scaled = (int) Math.round(sample * gain);
                if (scaled > Short.MAX_VALUE) scaled = Short.MAX_VALUE;
                else if (scaled < Short.MIN_VALUE) scaled = Short.MIN_VALUE;
                pcm[sOff] = (byte) (scaled & 0xFF);
                pcm[sOff + 1] = (byte) ((scaled >>> 8) & 0xFF);
            }
        }
    }

    /**
     * Thread-safe windowed PCM16 level accumulator distinguishing silence from valid audio signal
     * in {@code AUDIO_STREAM_PUMPING} without logging raw audio samples.
     */
    public static final class LevelWindow {
        private long totalSamples;
        private long nonZeroSamples;
        private double sumSquares;
        private int peakAbs;

        public synchronized void recordPcm16Le(byte[] pcm, int offset, int lengthBytes) {
            if (pcm == null || offset < 0 || lengthBytes < 2 || offset + lengthBytes > pcm.length) {
                return;
            }
            int end = offset + (lengthBytes & ~1);
            for (int i = offset; i < end; i += 2) {
                short sample = (short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8));
                totalSamples++;
                if (sample != 0) {
                    nonZeroSamples++;
                    int abs = (sample == Short.MIN_VALUE) ? 32768 : Math.abs(sample);
                    if (abs > peakAbs) {
                        peakAbs = abs;
                    }
                    double norm = sample / 32768.0;
                    sumSquares += norm * norm;
                }
            }
        }

        public synchronized String drainSummary() {
            if (totalSamples == 0L) {
                return null;
            }
            long tot = totalSamples;
            long nz = nonZeroSamples;
            double ss = sumSquares;
            int peak = peakAbs;

            totalSamples = 0L;
            nonZeroSamples = 0L;
            sumSquares = 0.0;
            peakAbs = 0;

            long pct = Math.round((nz * 100.0) / (double) tot);
            String rmsStr;
            if (nz == 0L || ss <= 0.0) {
                rmsStr = "-inf";
            } else {
                double rms = Math.sqrt(ss / (double) tot);
                double dbfs = 20.0 * Math.log10(Math.max(1e-9, rms));
                rmsStr = String.format(Locale.ROOT, "%.1f", dbfs);
            }
            return "nonZeroPct=" + pct + " rmsDbfs=" + rmsStr + " peak=" + peak;
        }
    }

    /**
     * Pure-Java 2000ms hysteresis gate for the experimental independent navigation audio channel
     * ({@code type=101}). Keeps the nav stream active while speech RMS exceeds threshold or within
     * {@link #SILENCE_RELEASE_MS} of the last active frame, releasing cleanly after sustained silence.
     */
    public static final class NavAudioSilenceGate {
        public static final long SILENCE_RELEASE_MS = 2000L;
        public static final double DEFAULT_RMS_THRESHOLD_DBFS = -52.0;

        private final double rmsThresholdDbfs;
        private long lastActiveMs = -1L;
        private boolean active = false;

        public NavAudioSilenceGate() {
            this(DEFAULT_RMS_THRESHOLD_DBFS);
        }

        public NavAudioSilenceGate(double rmsThresholdDbfs) {
            this.rmsThresholdDbfs = rmsThresholdDbfs;
        }

        public synchronized boolean onPcmFrame(byte[] pcm, int offset, int lengthBytes, long nowMs) {
            double dbfs = computeRmsDbfs(pcm, offset, lengthBytes);
            if (dbfs >= rmsThresholdDbfs) {
                lastActiveMs = nowMs;
                active = true;
                return true;
            }
            if (active && lastActiveMs >= 0L && (nowMs - lastActiveMs) < SILENCE_RELEASE_MS) {
                return true;
            }
            active = false;
            return false;
        }

        public synchronized boolean isActive() {
            return active;
        }

        public synchronized void reset() {
            lastActiveMs = -1L;
            active = false;
        }

        public static double computeRmsDbfs(byte[] pcm, int offset, int lengthBytes) {
            if (pcm == null || offset < 0 || lengthBytes < 2 || offset + lengthBytes > pcm.length) {
                return -120.0;
            }
            int end = offset + (lengthBytes & ~1);
            long samples = 0L;
            double sumSquares = 0.0;
            for (int i = offset; i < end; i += 2) {
                short s = (short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8));
                double norm = s / 32768.0;
                sumSquares += norm * norm;
                samples++;
            }
            if (samples == 0L || sumSquares <= 0.0) {
                return -120.0;
            }
            double rms = Math.sqrt(sumSquares / (double) samples);
            return 20.0 * Math.log10(Math.max(1e-9, rms));
        }
    }
}
