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

    /** Linear gain (-12 dB) applied locally to main music while navigation speech is active. */
    public static final float NAV_LOCAL_DUCK_GAIN = 0.25f;

    /**
     * Smoothly ramps interleaved little-endian PCM16 gain from {@code currentGain} toward
     * {@code targetGain} (~30ms duck down, ~120ms recover up) without clicks or remote head-unit
     * duck-state lockups. Returns the ending gain for the next frame.
     */
    public static float applySmoothGainRampPcm16Le(
            byte[] pcm,
            int offset,
            int lengthBytes,
            int channels,
            float currentGain,
            float targetGain,
            int sampleRate) {
        if (pcm == null || offset < 0 || lengthBytes < 2 || offset + lengthBytes > pcm.length) {
            return currentGain;
        }
        float cur = Math.max(0.0f, Math.min(1.0f, currentGain));
        float tgt = Math.max(0.0f, Math.min(1.0f, targetGain));
        if (cur >= 0.999f && tgt >= 0.999f) {
            return 1.0f;
        }
        int ch = Math.max(1, channels);
        int bytesPerFrame = ch * 2;
        int frames = lengthBytes / bytesPerFrame;
        if (frames <= 0) {
            return cur;
        }
        int sr = Math.max(8000, sampleRate);
        boolean duckingDown = tgt < cur;
        float rampMs = duckingDown ? 30.0f : 120.0f;
        float maxStepPerFrame = 1.0f / Math.max(1.0f, (sr * rampMs) / 1000.0f);
        for (int f = 0; f < frames; f++) {
            float diff = tgt - cur;
            if (Math.abs(diff) <= maxStepPerFrame) {
                cur = tgt;
            } else {
                cur += (diff > 0f ? maxStepPerFrame : -maxStepPerFrame);
            }
            int frameOff = offset + (f * bytesPerFrame);
            for (int c = 0; c < ch; c++) {
                int sOff = frameOff + (c * 2);
                short s = (short) ((pcm[sOff] & 0xFF) | (pcm[sOff + 1] << 8));
                int scaled = Math.round(s * cur);
                if (scaled > Short.MAX_VALUE) scaled = Short.MAX_VALUE;
                else if (scaled < Short.MIN_VALUE) scaled = Short.MIN_VALUE;
                pcm[sOff] = (byte) (scaled & 0xFF);
                pcm[sOff + 1] = (byte) ((scaled >>> 8) & 0xFF);
            }
        }
        return cur;
    }

    /** Soft-knee peak limiter threshold (-6 dBFS); normal music/WeChat speech passes untouched. */
    public static final int SOFT_LIMITER_THRESHOLD = 16384;

    /** Soft-knee headroom above threshold; asymptotically caps full-scale nav peaks around -2.3 dBFS. */
    public static final int SOFT_LIMITER_KNEE = 9000;

    private AudioPcmProcessor() {}

    /**
     * Applies a transparent sample-wise soft-knee peak limiter to little-endian signed 16-bit PCM.
     * Samples with {@code |x| <= 16384} (-6 dBFS) are bit-for-bit untouched so music and quiet
     * voice messages keep full dynamic range, while 0 dBFS navigation TTS peaks are gently tamed
     * toward ~25000 (-2.3 dBFS) without harsh digital clipping.
     */
    public static void applySoftPeakLimiterPcm16Le(byte[] pcm, int offset, int lengthBytes) {
        if (pcm == null || offset < 0 || lengthBytes < 2 || offset + lengthBytes > pcm.length) {
            return;
        }
        int end = offset + (lengthBytes & ~1);
        for (int i = offset; i < end; i += 2) {
            int s = (short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8));
            int abs = (s == Short.MIN_VALUE) ? 32768 : Math.abs(s);
            if (abs <= SOFT_LIMITER_THRESHOLD) {
                continue;
            }
            double excess = (double) (abs - SOFT_LIMITER_THRESHOLD) / (double) SOFT_LIMITER_KNEE;
            int limited = SOFT_LIMITER_THRESHOLD + (int) Math.round(SOFT_LIMITER_KNEE * Math.tanh(excess));
            if (limited > Short.MAX_VALUE) {
                limited = Short.MAX_VALUE;
            }
            int signed = (s < 0) ? -limited : limited;
            pcm[i] = (byte) (signed & 0xFF);
            pcm[i + 1] = (byte) ((signed >>> 8) & 0xFF);
        }
    }

    /**
     * Downmixes interleaved stereo 16-bit little-endian PCM to mono 16-bit little-endian PCM
     * ({@code (L + R) >> 1}). Returns the number of mono bytes written to {@code monoOut}.
     */
    public static int downmixStereoToMonoPcm16Le(
            byte[] stereoPcm,
            int offset,
            int lengthBytes,
            byte[] monoOut) {
        if (stereoPcm == null || monoOut == null || offset < 0 || lengthBytes < 4
                || offset + lengthBytes > stereoPcm.length) {
            return 0;
        }
        int frameCount = Math.min(lengthBytes / 4, monoOut.length / 2);
        int inPos = offset;
        int outPos = 0;
        for (int i = 0; i < frameCount; i++) {
            int l = (short) ((stereoPcm[inPos] & 0xFF) | (stereoPcm[inPos + 1] << 8));
            int r = (short) ((stereoPcm[inPos + 2] & 0xFF) | (stereoPcm[inPos + 3] << 8));
            int mono = (l + r) >> 1;
            monoOut[outPos] = (byte) (mono & 0xFF);
            monoOut[outPos + 1] = (byte) ((mono >>> 8) & 0xFF);
            inPos += 4;
            outPos += 2;
        }
        return outPos;
    }

    /**
     * Returns {@code true} if any 16-bit little-endian sample in the range exceeds
     * {@code peakThreshold} in absolute magnitude.
     */
    public static boolean hasAudiblePcm16Le(byte[] pcm, int offset, int lengthBytes, int peakThreshold) {
        if (pcm == null || offset < 0 || lengthBytes < 2 || offset + lengthBytes > pcm.length) {
            return false;
        }
        int thresh = Math.max(0, peakThreshold);
        int end = offset + (lengthBytes & ~1);
        for (int i = offset; i < end; i += 2) {
            int s = (short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8));
            int abs = (s == Short.MIN_VALUE) ? 32768 : Math.abs(s);
            if (abs > thresh) {
                return true;
            }
        }
        return false;
    }

    /**
     * Attenuates little-endian signed 16-bit PCM in place by an arithmetic right shift
     * ({@code shiftBits = 1} for -6 dB / 0.5x, {@code shiftBits = 2} for -12 dB / 0.25x).
     */
    public static void attenuatePcm16Le(byte[] pcm, int offset, int lengthBytes, int shiftBits) {
        if (pcm == null || offset < 0 || lengthBytes < 2 || offset + lengthBytes > pcm.length || shiftBits <= 0) {
            return;
        }
        int shift = Math.min(8, shiftBits);
        int end = offset + (lengthBytes & ~1);
        for (int i = offset; i < end; i += 2) {
            int s = (short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8));
            int att = s >> shift;
            pcm[i] = (byte) (att & 0xFF);
            pcm[i + 1] = (byte) ((att >>> 8) & 0xFF);
        }
    }

    /**
     * Mixes an active communication-voice PCM16LE overlay (such as WeChat voice messages captured
     * via {@code AudioPolicy} for {@code USAGE_VOICE_COMMUNICATION}) into {@code dstSubmix} in place.
     * Ducks background media/nav by 6 dB (0.5x) while the overlay is present and saturates cleanly
     * to signed 16-bit bounds.
     */
    public static void mixCommOverlayPcm16Le(byte[] dstSubmix, byte[] commOverlay, int lengthBytes) {
        mixCommOverlayPcm16Le(dstSubmix, commOverlay, lengthBytes, 1);
    }

    /**
     * Mixes an active communication-voice PCM16LE overlay into {@code dstSubmix} in place while
     * ducking background media/nav by {@code bgShiftBits} ({@code 1} = -6 dB, {@code 2} = -12 dB).
     */
    public static void mixCommOverlayPcm16Le(
            byte[] dstSubmix, byte[] commOverlay, int lengthBytes, int bgShiftBits) {
        if (dstSubmix == null || commOverlay == null || lengthBytes < 2) {
            return;
        }
        int shift = Math.max(0, Math.min(8, bgShiftBits));
        int end = Math.min(lengthBytes, Math.min(dstSubmix.length, commOverlay.length)) & ~1;
        for (int i = 0; i < end; i += 2) {
            int bg = (short) ((dstSubmix[i] & 0xFF) | (dstSubmix[i + 1] << 8));
            int fg = (short) ((commOverlay[i] & 0xFF) | (commOverlay[i + 1] << 8));
            int mixed = (bg >> shift) + fg;
            if (mixed > Short.MAX_VALUE) {
                mixed = Short.MAX_VALUE;
            } else if (mixed < Short.MIN_VALUE) {
                mixed = Short.MIN_VALUE;
            }
            dstSubmix[i] = (byte) (mixed & 0xFF);
            dstSubmix[i + 1] = (byte) ((mixed >>> 8) & 0xFF);
        }
    }

    /**
     * Converts little-endian 16-bit PCM from {@code srcRate}/{@code srcChannels} to mono PCM16LE at
     * {@code dstRate}. Uses a 5-tap symmetric low-pass anti-aliasing FIR filter for exact integer
     * downsampling ratios (such as Android {@code c2.android.opus.decoder}'s fixed 48 kHz output
     * downsampled 3:1 to 16 kHz PSTN uplink) and linear interpolation for arbitrary ratios.
     */
    public static byte[] resamplePcm16LeToMono(
            byte[] src,
            int srcLen,
            int srcRate,
            int srcChannels,
            int dstRate) {
        if (src == null || srcLen < 2) {
            return new byte[0];
        }
        int ch = Math.max(1, srcChannels);
        int clampedLen = Math.min(srcLen, src.length);
        int bytesPerFrame = ch * 2;
        int srcFrames = clampedLen / bytesPerFrame;
        if (srcFrames <= 0) {
            return new byte[0];
        }
        int inRate = srcRate > 0 ? srcRate : dstRate;
        int outRate = dstRate > 0 ? dstRate : inRate;
        if (inRate == outRate && ch == 1) {
            if (clampedLen == src.length && (clampedLen & 1) == 0) {
                return src;
            }
            byte[] copy = new byte[srcFrames * 2];
            System.arraycopy(src, 0, copy, 0, copy.length);
            return copy;
        }
        short[] mono = new short[srcFrames];
        if (ch == 1) {
            for (int i = 0; i < srcFrames; i++) {
                int off = i * 2;
                mono[i] = (short) ((src[off] & 0xFF) | (src[off + 1] << 8));
            }
        } else {
            for (int i = 0; i < srcFrames; i++) {
                int base = i * bytesPerFrame;
                int sum = 0;
                for (int c = 0; c < ch; c++) {
                    int off = base + (c * 2);
                    sum += (short) ((src[off] & 0xFF) | (src[off + 1] << 8));
                }
                mono[i] = (short) (sum / ch);
            }
        }
        if (inRate == outRate) {
            byte[] out = new byte[srcFrames * 2];
            for (int i = 0; i < srcFrames; i++) {
                int s = mono[i];
                out[i * 2] = (byte) (s & 0xFF);
                out[i * 2 + 1] = (byte) ((s >>> 8) & 0xFF);
            }
            return out;
        }
        if (inRate > outRate && (inRate % outRate) == 0) {
            int factor = inRate / outRate;
            int outFrames = srcFrames / factor;
            byte[] out = new byte[outFrames * 2];
            if (factor == 3) {
                // 5-tap symmetric low-pass [1, 2, 3, 2, 1] / 9 centered at 3*i + 1:
                // rejects >8 kHz aliasing cleanly while keeping 0-7 kHz wideband speech crisp.
                for (int i = 0; i < outFrames; i++) {
                    int c = i * 3 + 1;
                    int s0 = mono[Math.max(0, c - 2)];
                    int s1 = mono[Math.max(0, c - 1)];
                    int s2 = mono[c];
                    int s3 = mono[Math.min(srcFrames - 1, c + 1)];
                    int s4 = mono[Math.min(srcFrames - 1, c + 2)];
                    int filtered = (s0 + 2 * s1 + 3 * s2 + 2 * s3 + s4) / 9;
                    if (filtered > Short.MAX_VALUE) filtered = Short.MAX_VALUE;
                    else if (filtered < Short.MIN_VALUE) filtered = Short.MIN_VALUE;
                    out[i * 2] = (byte) (filtered & 0xFF);
                    out[i * 2 + 1] = (byte) ((filtered >>> 8) & 0xFF);
                }
            } else {
                for (int i = 0; i < outFrames; i++) {
                    int base = i * factor;
                    int sum = 0;
                    for (int k = 0; k < factor; k++) {
                        sum += mono[base + k];
                    }
                    int avg = sum / factor;
                    out[i * 2] = (byte) (avg & 0xFF);
                    out[i * 2 + 1] = (byte) ((avg >>> 8) & 0xFF);
                }
            }
            return out;
        }
        int outFrames = Math.max(1, (int) Math.round((srcFrames * (double) outRate) / (double) inRate));
        byte[] out = new byte[outFrames * 2];
        double step = (double) inRate / (double) outRate;
        for (int i = 0; i < outFrames; i++) {
            double pos = i * step;
            int idx0 = (int) pos;
            if (idx0 >= srcFrames - 1) {
                int s = mono[srcFrames - 1];
                out[i * 2] = (byte) (s & 0xFF);
                out[i * 2 + 1] = (byte) ((s >>> 8) & 0xFF);
            } else {
                double frac = pos - idx0;
                int s = (int) Math.round(mono[idx0] * (1.0 - frac) + mono[idx0 + 1] * frac);
                if (s > Short.MAX_VALUE) s = Short.MAX_VALUE;
                else if (s < Short.MIN_VALUE) s = Short.MIN_VALUE;
                out[i * 2] = (byte) (s & 0xFF);
                out[i * 2 + 1] = (byte) ((s >>> 8) & 0xFF);
            }
        }
        return out;
    }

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
        private long samplesL;
        private long samplesR;
        private double sumSquaresL;
        private double sumSquaresR;

        public synchronized void recordPcm16Le(byte[] pcm, int offset, int lengthBytes) {
            recordPcm16Le(pcm, offset, lengthBytes, 0);
        }

        public synchronized void recordPcm16Le(byte[] pcm, int offset, int lengthBytes, int channels) {
            if (pcm == null || offset < 0 || lengthBytes < 2 || offset + lengthBytes > pcm.length) {
                return;
            }
            int end = offset + (lengthBytes & ~1);
            boolean splitStereo = (channels == 2);
            int sampleIdx = 0;
            for (int i = offset; i < end; i += 2) {
                short sample = (short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8));
                totalSamples++;
                double sq = 0.0;
                if (sample != 0) {
                    nonZeroSamples++;
                    int abs = (sample == Short.MIN_VALUE) ? 32768 : Math.abs(sample);
                    if (abs > peakAbs) {
                        peakAbs = abs;
                    }
                    double norm = sample / 32768.0;
                    sq = norm * norm;
                    sumSquares += sq;
                }
                if (splitStereo) {
                    if ((sampleIdx & 1) == 0) {
                        samplesL++;
                        sumSquaresL += sq;
                    } else {
                        samplesR++;
                        sumSquaresR += sq;
                    }
                    sampleIdx++;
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
            long sL = samplesL;
            long sR = samplesR;
            double ssL = sumSquaresL;
            double ssR = sumSquaresR;

            totalSamples = 0L;
            nonZeroSamples = 0L;
            sumSquares = 0.0;
            peakAbs = 0;
            samplesL = 0L;
            samplesR = 0L;
            sumSquaresL = 0.0;
            sumSquaresR = 0.0;

            long pct = Math.round((nz * 100.0) / (double) tot);
            String rmsStr;
            if (nz == 0L || ss <= 0.0) {
                rmsStr = "-inf";
            } else {
                double rms = Math.sqrt(ss / (double) tot);
                double dbfs = 20.0 * Math.log10(Math.max(1e-9, rms));
                rmsStr = String.format(Locale.ROOT, "%.1f", dbfs);
            }
            String out = "nonZeroPct=" + pct + " rmsDbfs=" + rmsStr + " peak=" + peak;
            if (sL > 0L && sR > 0L) {
                String lStr = ssL <= 0.0 ? "-inf"
                    : String.format(Locale.ROOT, "%.1f", 20.0 * Math.log10(Math.max(1e-9, Math.sqrt(ssL / (double) sL))));
                String rStr = ssR <= 0.0 ? "-inf"
                    : String.format(Locale.ROOT, "%.1f", 20.0 * Math.log10(Math.max(1e-9, Math.sqrt(ssR / (double) sR))));
                out = out + " rmsL=" + lStr + " rmsR=" + rStr;
            }
            return out;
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
        private final long silenceReleaseMs;
        private long lastActiveMs = -1L;
        private boolean active = false;

        public NavAudioSilenceGate() {
            this(DEFAULT_RMS_THRESHOLD_DBFS, SILENCE_RELEASE_MS);
        }

        public NavAudioSilenceGate(double rmsThresholdDbfs) {
            this(rmsThresholdDbfs, SILENCE_RELEASE_MS);
        }

        public NavAudioSilenceGate(double rmsThresholdDbfs, long silenceReleaseMs) {
            this.rmsThresholdDbfs = rmsThresholdDbfs;
            this.silenceReleaseMs = Math.max(0L, silenceReleaseMs);
        }

        public synchronized boolean onPcmFrame(byte[] pcm, int offset, int lengthBytes, long nowMs) {
            double dbfs = computeRmsDbfs(pcm, offset, lengthBytes);
            if (dbfs >= rmsThresholdDbfs) {
                lastActiveMs = nowMs;
                active = true;
                return true;
            }
            if (active && lastActiveMs >= 0L && (nowMs - lastActiveMs) < silenceReleaseMs) {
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

    /**
     * Applies a linear gain and soft-knee peak limiter in-place to 16-bit little-endian PCM
     * samples so downlink telephony audio preserves headroom and avoids hard +/-32768 clipping
     * that amplifies cabin speaker-to-mic acoustic echo.
     */
    public static int applySoftLimiterPcm16Le(byte[] pcm, int lengthBytes, float gain) {
        if (pcm == null || lengthBytes < 2) {
            return 0;
        }
        int end = Math.min(pcm.length, lengthBytes) & ~1;
        float safeGain = Float.isFinite(gain) && gain > 0f ? gain : 1.0f;
        final float knee = 26000.0f;
        final float ceiling = 31500.0f;
        final float headroom = ceiling - knee;
        int peak = 0;
        for (int i = 0; i < end; i += 2) {
            int raw = (short) ((pcm[i] & 0xFF) | ((pcm[i + 1] & 0xFF) << 8));
            float scaled = raw * safeGain;
            float abs = scaled < 0f ? -scaled : scaled;
            if (abs > knee) {
                float excess = abs - knee;
                float compressed = knee + headroom * (excess / (excess + headroom));
                scaled = scaled < 0f ? -compressed : compressed;
            }
            int out = Math.round(scaled);
            if (out > 32767) out = 32767;
            else if (out < -32768) out = -32768;
            pcm[i] = (byte) (out & 0xFF);
            pcm[i + 1] = (byte) ((out >> 8) & 0xFF);
            int outAbs = out < 0 ? -out : out;
            if (outAbs > peak) {
                peak = outAbs;
            }
        }
        return peak;
    }

    /**
     * Returns {@code true} when the first {@code len} bytes of {@code pcm} are all zero
     * (digital silence), or when the buffer is null or empty.
     */
    public static boolean isAllZeroPcm(byte[] pcm, int len) {
        if (pcm == null || len <= 0) {
            return true;
        }
        int end = Math.min(len, pcm.length);
        for (int i = 0; i < end; i++) {
            if (pcm[i] != 0) {
                return false;
            }
        }
        return true;
    }
}
