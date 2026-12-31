// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure Java AirPlay 2 / CarPlay {@code MainHighAudio} ({@code type=102}, AAC-LC 48kHz stereo)
 * RTSP SETUP builder, buffered ChaCha20-Poly1305 packet framer, and TCP streaming loop.
 */
public final class CarPlayAudioStreamer {

    public static final long DROP_REANCHOR_COOLDOWN_NS = 2_500_000_000L;

    public static boolean shouldReanchorOnDrop(long lastReanchorNs, long nowNs, boolean firstFrame) {
        return DaemonRecoveryPolicy.shouldReanchorOnDrop(lastReanchorNs, nowNs, firstFrame);
    }

    public static final int STREAM_TYPE_MAIN_AUDIO = 100;
    public static final int STREAM_TYPE_ALT_AUDIO = 101;
    public static final int STREAM_TYPE_MAIN_HIGH_AUDIO = 102;
    public static final long AUDIO_FORMAT_OPUS_16K_MONO = 0x10000000L;
    public static final long AUDIO_FORMAT_OPUS_24K_MONO = 0x20000000L;
    public static final long AUDIO_FORMAT_ALT_DEFAULT_MASK = 0x40000000L;
    public static final long AUDIO_FORMAT_OPUS_48K_MONO = 0x40000000L;
    public static final long AUDIO_FORMAT_AAC_LC_48K_STEREO = 0x00800000L;
    public static final int COMPRESSION_TYPE_AAC_LC = 4;
    public static final int COMPRESSION_TYPE_OPUS = 8;
    public static final int SAMPLES_PER_FRAME = 1024;
    public static final int OPUS_48K_SAMPLES_PER_FRAME = 960;
    public static final int OPUS_24K_SAMPLES_PER_FRAME = 480;
    public static final int OPUS_16K_SAMPLES_PER_FRAME = 320;
    public static final int RTP_PT_REALTIME_AUDIO = 96;
    public static final int RTP_PT_BUFFERED_AAC = 103;
    // Keep the RTCP D4 lead offset at the previously selected conservative 300ms setting.
    public static final int DEFAULT_AUDIO_LATENCY_SAMPLES = 14400;
    public static final int DEFAULT_SETUP_AUDIO_LATENCY_MS = 200;
    public static final int DEFAULT_LOW_LATENCY_AUDIO_MS = 72;
    // BMW /info reports ~96ms (4608 samples) AltAudio (type=101) DAC latency; 9600 samples = 200ms.
    public static final int DEFAULT_NAV_AUDIO_LATENCY_SAMPLES = 9600;

    /** Negotiated codec parameters for independent navigation {@code AltAudio (type=101)}. */
    public static final class NavAudioFormatSpec {
        public final boolean opus;
        public final long formatMask;
        public final int compressionType;
        public final int sampleRateHz;
        public final int channelCount;
        public final int samplesPerFrame;

        public NavAudioFormatSpec(
                boolean opus,
                long formatMask,
                int compressionType,
                int sampleRateHz,
                int channelCount,
                int samplesPerFrame) {
            this.opus = opus;
            this.formatMask = formatMask;
            this.compressionType = compressionType;
            this.sampleRateHz = sampleRateHz;
            this.channelCount = channelCount;
            this.samplesPerFrame = samplesPerFrame;
        }

        public String codecLabel() {
            return opus ? "OPUS" : "AAC-LC";
        }

        public String summary() {
            return codecLabel() + "/" + sampleRateHz + "/" + channelCount
                + " mask=0x" + Long.toHexString(formatMask)
                + " ct=" + compressionType
                + " spf=" + samplesPerFrame;
        }
    }

    public static final NavAudioFormatSpec NAV_FORMAT_OPUS_48K_MONO = new NavAudioFormatSpec(
        true, AUDIO_FORMAT_OPUS_48K_MONO, COMPRESSION_TYPE_OPUS, 48_000, 1, OPUS_48K_SAMPLES_PER_FRAME);

    public static final NavAudioFormatSpec NAV_FORMAT_AAC_LC_48K_STEREO = new NavAudioFormatSpec(
        false, AUDIO_FORMAT_AAC_LC_48K_STEREO, COMPRESSION_TYPE_AAC_LC, 48_000, 2, SAMPLES_PER_FRAME);

    /**
     * Resolves a supported {@code type=101} navigation audio codec from the head unit's
     * {@code audioOutputFormats} bitmask. Prefers {@code OPUS/48000/1 (0x40000000)} (used by BMW
     * MGU), then {@code AAC-LC/48000/2 (0x00800000)}, returning {@code null} for unsupported masks
     * so callers fall back cleanly to {@code MainHighAudio (type=102)}.
     */
    public static NavAudioFormatSpec resolveNavAudioSpec(long audioFormatMask) {
        if ((audioFormatMask & AUDIO_FORMAT_OPUS_48K_MONO) != 0L) {
            return NAV_FORMAT_OPUS_48K_MONO;
        }
        if ((audioFormatMask & AUDIO_FORMAT_AAC_LC_48K_STEREO) != 0L) {
            return NAV_FORMAT_AAC_LC_48K_STEREO;
        }
        return null;
    }

    public static final NavAudioFormatSpec LOW_LATENCY_OPUS_48K_MONO = new NavAudioFormatSpec(
        true, AUDIO_FORMAT_OPUS_48K_MONO, COMPRESSION_TYPE_OPUS, 48_000, 1, OPUS_48K_SAMPLES_PER_FRAME);
    public static final NavAudioFormatSpec LOW_LATENCY_OPUS_24K_MONO = new NavAudioFormatSpec(
        true, AUDIO_FORMAT_OPUS_24K_MONO, COMPRESSION_TYPE_OPUS, 24_000, 1, OPUS_24K_SAMPLES_PER_FRAME);
    public static final NavAudioFormatSpec LOW_LATENCY_OPUS_16K_MONO = new NavAudioFormatSpec(
        true, AUDIO_FORMAT_OPUS_16K_MONO, COMPRESSION_TYPE_OPUS, 16_000, 1, OPUS_16K_SAMPLES_PER_FRAME);

    /**
     * Resolves the highest-fidelity supported Opus codec for low-latency {@code MainAudio (type=100,
     * audioType=default)} from the head unit's {@code audioOutputFormats} bitmask.
     * BMW MGU advertises {@code 0x30000000} ({@code OPUS_16 | OPUS_24}), selecting 24kHz Opus mono.
     */
    public static NavAudioFormatSpec resolveLowLatencyMainAudioSpec(long audioFormatMask) {
        if ((audioFormatMask & AUDIO_FORMAT_OPUS_48K_MONO) != 0L) {
            return LOW_LATENCY_OPUS_48K_MONO;
        }
        if ((audioFormatMask & AUDIO_FORMAT_OPUS_24K_MONO) != 0L) {
            return LOW_LATENCY_OPUS_24K_MONO;
        }
        if ((audioFormatMask & AUDIO_FORMAT_OPUS_16K_MONO) != 0L) {
            return LOW_LATENCY_OPUS_16K_MONO;
        }
        return null;
    }

    /**
     * Computes the RTCP D4 lead offset in audio samples for low-latency {@code type=100} streaming.
     * Adds a compact 48ms jitter margin over the head unit's reported DAC latency, clamped to [80ms, 150ms].
     */
    public static int computeLowLatencyLeadSamples(int sampleRateHz, int reportedLatencyMs) {
        int sr = Math.max(8000, sampleRateHz);
        int baseMs = reportedLatencyMs > 0 ? reportedLatencyMs : DEFAULT_LOW_LATENCY_AUDIO_MS;
        int leadMs = Math.max(80, Math.min(150, baseMs + 48));
        return Math.max(1, (sr * leadMs) / 1000);
    }

    /**
     * Computes a tightened RTCP D4 lead offset in samples for stereo {@code MainHighAudio (type=102)}.
     * Uses the head unit's advertised DAC latency plus 35 ms jitter margin clamped to [140 ms, 260 ms]
     * (BMW MGU 191 ms -> 226 ms / 10848 samples vs legacy 300 ms / 14400 samples).
     */
    public static int computeMainHighLeadSamples(int sampleRateHz, int reportedLatencyMs) {
        int sr = Math.max(8000, sampleRateHz);
        int leadMs = (reportedLatencyMs > 0)
            ? Math.max(140, Math.min(260, reportedLatencyMs + 35))
            : 220;
        return Math.max(1, (sr * leadMs) / 1000);
    }
    public static final int RTCP_SYNC_PACKET_BYTES = 20;
    public static final int RTCP_SYNC_INTERVAL_FRAMES = 48;
    public static final int RTCP_PT_RETRANSMIT_REQ = 85;
    public static final int RTCP_PT_RETRANSMIT_RESP = 86;
    public static final int TAG_BYTES = 16;
    public static final int NONCE_TRAILER_BYTES = 8;
    public static final int RTP_HEADER_BYTES = 12;
    public static final double POSITIVE_STALL_RESYNC_MS = 180.0;
    public static final double NEGATIVE_JUMP_RESYNC_MS = -600.0;
    public static final double MAX_SLEW_STEP_MS = 0.5;

    /** Result of evaluating wall-clock vs audio-sample clock alignment before sending a frame. */
    public static final class SyncDecision {
        public final long advanceSamples;
        public final boolean forceFirstSync;
        public final boolean forceRtpMarker;
        public final boolean reanchored;
        public final double errMs;
        public final String reason;

        public SyncDecision(
                long advanceSamples,
                boolean forceFirstSync,
                boolean forceRtpMarker,
                boolean reanchored,
                double errMs,
                String reason) {
            this.advanceSamples = advanceSamples;
            this.forceFirstSync = forceFirstSync;
            this.forceRtpMarker = forceRtpMarker;
            this.reanchored = reanchored;
            this.errMs = errMs;
            this.reason = reason;
        }
    }

    /**
     * Stateful wall-clock vs audio-sample clock tracker for UDP RTCP Sync ({@code PT=84}).
     * Prevents audio playout freezes when upstream capture (e.g. {@code REMOTE_SUBMIX}) stalls
     * longer than the receiver's jitter buffer by advancing RTP timestamps monotonically or
     * re-anchoring after large backward jumps, always followed by a {@code 0x90} sync packet and
     * an {@code M=1} RTP marker.
     */
    public static final class RtcpClockTracker {
        private static final long RESYNC_COOLDOWN_NS = DROP_REANCHOR_COOLDOWN_NS;
        private static final int CONSECUTIVE_STALL_THRESHOLD = 3;
        private static final double CATASTROPHIC_STALL_MS = 1200.0;

        private final int sampleRate;
        private double anchorWallMs;
        private long anchorNano;
        private long initialTs;
        private double driftOffsetMs;
        private boolean initialized;
        private long lastResyncNano;
        private int consecutiveStallCount;

        public RtcpClockTracker(int sampleRate) {
            this.sampleRate = Math.max(8000, sampleRate);
        }

        public SyncDecision evaluateBeforeSend(
                long currentTs,
                long nowNs,
                double currentWallMs,
                boolean isFirst) {
            if (isFirst || !initialized) {
                anchorWallMs = currentWallMs;
                anchorNano = nowNs;
                initialTs = currentTs;
                driftOffsetMs = 0.0;
                initialized = true;
                lastResyncNano = nowNs;
                consecutiveStallCount = 0;
                return new SyncDecision(0L, true, true, false, 0.0, "init");
            }
            double sampleMs = ((currentTs - initialTs) * 1000.0) / (double) sampleRate;
            double monoMs = (nowNs - anchorNano) / 1_000_000.0;
            double errMs = (monoMs - sampleMs) - driftOffsetMs;
            boolean inCooldown = lastResyncNano > 0L && (nowNs - lastResyncNano) < RESYNC_COOLDOWN_NS;
            if (errMs > POSITIVE_STALL_RESYNC_MS) {
                consecutiveStallCount++;
                boolean catastrophic = errMs > CATASTROPHIC_STALL_MS;
                if ((!inCooldown && consecutiveStallCount >= CONSECUTIVE_STALL_THRESHOLD) || catastrophic) {
                    long adv = Math.max(1L, Math.round((errMs * (double) sampleRate) / 1000.0));
                    lastResyncNano = nowNs;
                    consecutiveStallCount = 0;
                    return new SyncDecision(adv, true, true, false, errMs, "stall_advance");
                }
                return new SyncDecision(0L, false, false, false, errMs, "stall_hysteresis");
            }
            consecutiveStallCount = 0;
            if (errMs < NEGATIVE_JUMP_RESYNC_MS) {
                if (!inCooldown || errMs < -CATASTROPHIC_STALL_MS) {
                    anchorWallMs = currentWallMs;
                    anchorNano = nowNs;
                    initialTs = currentTs;
                    driftOffsetMs = 0.0;
                    lastResyncNano = nowNs;
                    return new SyncDecision(0L, true, true, true, errMs, "negative_reanchor");
                }
                return new SyncDecision(0L, false, false, false, errMs, "negative_cooldown");
            }
            return new SyncDecision(0L, false, false, false, errMs, "none");
        }

        public double computeSyncNtpMillis(long currentTs, long nowNs, boolean applySlew) {
            if (!initialized) {
                return NtpTimingResponder.currentMonotonicEpochMillis();
            }
            double sampleMs = ((currentTs - initialTs) * 1000.0) / (double) sampleRate;
            double monoMs = (nowNs - anchorNano) / 1_000_000.0;
            double errMs = (monoMs - sampleMs) - driftOffsetMs;
            if (applySlew) {
                driftOffsetMs += Math.max(-MAX_SLEW_STEP_MS, Math.min(MAX_SLEW_STEP_MS, errMs));
            }
            return anchorWallMs + sampleMs + driftOffsetMs;
        }
    }

    private CarPlayAudioStreamer() {}

    /**
     * Resolves the 32-byte ChaCha20-Poly1305 audio stream key: uses HAP
     * {@code DataStream-Salt<streamConnectionID>} key derivation when paired over HAP,
     * falling back to {@code fallbackRandomKey32} otherwise.
     */
    public static byte[] resolveAudioStreamKey(
            byte[] hapSharedKey,
            long streamConnectionId,
            byte[] fallbackRandomKey32) throws GeneralSecurityException {
        if (hapSharedKey != null && hapSharedKey.length >= 32) {
            long connId = streamConnectionId != 0L ? streamConnectionId : 2L;
            return VideoStreamCipher.deriveDataStreamOutputKey(hapSharedKey, connId);
        }
        if (fallbackRandomKey32 == null || fallbackRandomKey32.length != 32) {
            throw new IllegalArgumentException("Audio shared key must be 32 bytes");
        }
        return fallbackRandomKey32.clone();
    }

    /** Builds the CarPlay {@code SETUP /1} binary plist declaring {@code MainHighAudio (type=102)}. */
    public static byte[] buildMainHighAudioSetupPlist(long streamConnectionId, byte[] sharedKey32) {
        return buildMainHighAudioSetupPlist(streamConnectionId, sharedKey32, 0, DEFAULT_SETUP_AUDIO_LATENCY_MS);
    }

    /** Builds the CarPlay {@code SETUP /1} binary plist declaring {@code MainHighAudio (type=102)} with optional local {@code controlPort}. */
    public static byte[] buildMainHighAudioSetupPlist(
            long streamConnectionId,
            byte[] sharedKey32,
            int localControlPort) {
        return buildMainHighAudioSetupPlist(
            streamConnectionId, sharedKey32, localControlPort, DEFAULT_SETUP_AUDIO_LATENCY_MS);
    }

    /**
     * Builds the CarPlay {@code SETUP /1} binary plist declaring {@code MainHighAudio (type=102)}
     * with optional local {@code controlPort} and explicit {@code audioLatencyMs}.
     */
    public static byte[] buildMainHighAudioSetupPlist(
            long streamConnectionId,
            byte[] sharedKey32,
            int localControlPort,
            int audioLatencyMs) {
        if (sharedKey32 == null || sharedKey32.length != 32) {
            throw new IllegalArgumentException("Audio shared key must be 32 bytes");
        }
        int effLatencyMs = audioLatencyMs >= 0
            ? Math.min(2000, audioLatencyMs)
            : DEFAULT_SETUP_AUDIO_LATENCY_MS;
        Map<String, Object> stream = new LinkedHashMap<>();
        stream.put("type", Integer.valueOf(STREAM_TYPE_MAIN_HIGH_AUDIO));
        stream.put("audioType", "media");
        stream.put("audioFormat", Long.valueOf(AUDIO_FORMAT_AAC_LC_48K_STEREO));
        stream.put("ct", Integer.valueOf(COMPRESSION_TYPE_AAC_LC));
        stream.put("spf", Integer.valueOf(SAMPLES_PER_FRAME));
        stream.put("audioLatencyMs", Integer.valueOf(effLatencyMs));
        stream.put("shk", sharedKey32.clone());
        stream.put("streamConnectionID", Long.valueOf(streamConnectionId != 0L ? streamConnectionId : 2L));
        if (localControlPort > 0) {
            stream.put("controlPort", Integer.valueOf(localControlPort));
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("streams", Collections.singletonList(stream));
        return BinaryPlistWriter.write(root);
    }

    /**
     * Builds the CarPlay {@code SETUP /1} binary plist declaring low-latency {@code MainAudio
     * (type=100, audioType=default)} using Opus mono for reduced video-watching AV delay.
     */
    public static byte[] buildLowLatencyMainAudioSetupPlist(
            long streamConnectionId,
            byte[] sharedKey32,
            NavAudioFormatSpec spec,
            int localControlPort,
            int audioLatencyMs) {
        if (sharedKey32 == null || sharedKey32.length != 32) {
            throw new IllegalArgumentException("Audio shared key must be 32 bytes");
        }
        NavAudioFormatSpec effSpec = spec != null ? spec : LOW_LATENCY_OPUS_24K_MONO;
        int effLatencyMs = audioLatencyMs >= 0
            ? Math.min(2000, audioLatencyMs)
            : DEFAULT_LOW_LATENCY_AUDIO_MS;
        Map<String, Object> stream = new LinkedHashMap<>();
        stream.put("type", Integer.valueOf(STREAM_TYPE_MAIN_AUDIO));
        stream.put("audioType", "default");
        stream.put("audioFormat", Long.valueOf(effSpec.formatMask));
        stream.put("ct", Integer.valueOf(effSpec.compressionType));
        stream.put("spf", Integer.valueOf(effSpec.samplesPerFrame));
        stream.put("sr", Integer.valueOf(effSpec.sampleRateHz));
        stream.put("audioLatencyMs", Integer.valueOf(effLatencyMs));
        stream.put("shk", sharedKey32.clone());
        stream.put("streamConnectionID", Long.valueOf(streamConnectionId != 0L ? streamConnectionId : 2L));
        if (localControlPort > 0) {
            stream.put("controlPort", Integer.valueOf(localControlPort));
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("streams", Collections.singletonList(stream));
        return BinaryPlistWriter.write(root);
    }

    /** Builds the CarPlay {@code SETUP /1} binary plist declaring independent navigation {@code AltAudio (type=101)}. */
    public static byte[] buildNavAudioSetupPlist(
            long streamConnectionId,
            byte[] sharedKey32,
            long audioFormatMask,
            int localControlPort) {
        if (sharedKey32 == null || sharedKey32.length != 32) {
            throw new IllegalArgumentException("Audio shared key must be 32 bytes");
        }
        long effMask = audioFormatMask != 0L ? audioFormatMask : AUDIO_FORMAT_ALT_DEFAULT_MASK;
        NavAudioFormatSpec spec = resolveNavAudioSpec(effMask);
        if (spec == null) {
            spec = NAV_FORMAT_OPUS_48K_MONO;
        }
        Map<String, Object> stream = new LinkedHashMap<>();
        stream.put("type", Integer.valueOf(STREAM_TYPE_ALT_AUDIO));
        stream.put("audioType", "default");
        stream.put("audioFormat", Long.valueOf(spec.formatMask));
        stream.put("ct", Integer.valueOf(spec.compressionType));
        stream.put("spf", Integer.valueOf(spec.samplesPerFrame));
        stream.put("sr", Integer.valueOf(spec.sampleRateHz));
        stream.put("shk", sharedKey32.clone());
        stream.put("streamConnectionID", Long.valueOf(streamConnectionId != 0L ? streamConnectionId : 3L));
        if (localControlPort > 0) {
            stream.put("controlPort", Integer.valueOf(localControlPort));
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("streams", Collections.singletonList(stream));
        return BinaryPlistWriter.write(root);
    }

    /** Builds the CarPlay {@code SETUP /1} binary plist declaring {@code MainAudio (type=100, audioType=alert)}. */
    public static byte[] buildAlertAudioSetupPlist(
            long streamConnectionId,
            byte[] sharedKey32,
            long audioFormatMask,
            int localControlPort,
            int audioLatencyMs) {
        if (sharedKey32 == null || sharedKey32.length != 32) {
            throw new IllegalArgumentException("Audio shared key must be 32 bytes");
        }
        long effMask = (audioFormatMask & AUDIO_FORMAT_OPUS_48K_MONO) != 0L
            ? AUDIO_FORMAT_OPUS_48K_MONO
            : AUDIO_FORMAT_OPUS_48K_MONO;
        Map<String, Object> stream = new LinkedHashMap<>();
        stream.put("type", Integer.valueOf(STREAM_TYPE_MAIN_AUDIO));
        stream.put("audioType", "alert");
        stream.put("audioFormat", Long.valueOf(effMask));
        stream.put("ct", Integer.valueOf(COMPRESSION_TYPE_OPUS));
        stream.put("spf", Integer.valueOf(OPUS_48K_SAMPLES_PER_FRAME));
        stream.put("sr", Integer.valueOf(48_000));
        if (audioLatencyMs >= 0) {
            stream.put("audioLatencyMs", Integer.valueOf(Math.min(2000, audioLatencyMs)));
        }
        stream.put("shk", sharedKey32.clone());
        stream.put("streamConnectionID", Long.valueOf(streamConnectionId != 0L ? streamConnectionId : 4L));
        if (localControlPort > 0) {
            stream.put("controlPort", Integer.valueOf(localControlPort));
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("streams", Collections.singletonList(stream));
        return BinaryPlistWriter.write(root);
    }

    /** Builds the CarPlay {@code TEARDOWN /1} binary plist for {@code MainAudio (type=100, audioType=alert)}. */
    public static byte[] buildAlertAudioTeardownPlist(long streamConnectionId) {
        Map<String, Object> stream = new LinkedHashMap<>();
        stream.put("type", Integer.valueOf(STREAM_TYPE_MAIN_AUDIO));
        if (streamConnectionId > 0L) {
            stream.put("streamConnectionID", Long.valueOf(streamConnectionId));
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("streams", Collections.singletonList(stream));
        return BinaryPlistWriter.write(root);
    }

    /**
     * Synthesizes a clear dual-tone CarPlay incoming-call ringtone chime (659.25 Hz + 830.61 Hz
     * every 2.4 seconds, continuous phase across packet boundaries) into little-endian mono PCM16.
     */
    public static void generateAlertRingtonePcm16Le(byte[] outMonoPcm, long startFrameIndex, int sampleRateHz) {
        if (outMonoPcm == null || outMonoPcm.length < 2) {
            return;
        }
        int sr = Math.max(8000, sampleRateHz);
        long cycleFrames = (24L * sr) / 10L;
        int frames = outMonoPcm.length / 2;
        for (int i = 0; i < frames; i++) {
            long pos = (startFrameIndex + i) % cycleFrames;
            if (pos < 0L) pos += cycleFrames;
            double t = pos / (double) sr;
            double hz = 659.25;
            if (t >= 0.36) {
                t -= 0.36;
                hz = 830.61;
            }
            int sample = 0;
            if (t < 0.28) {
                double atk = Math.min(1.0, t / 0.012);
                double rel = Math.min(1.0, (0.28 - t) / 0.07);
                double env = atk * rel * Math.exp(-2.0 * t);
                double phase = 2.0 * Math.PI * hz * t;
                double wave = Math.sin(phase) + 0.22 * Math.sin(2.0 * phase);
                sample = (int) Math.round(env * wave * 20000.0);
                if (sample > Short.MAX_VALUE) sample = Short.MAX_VALUE;
                else if (sample < Short.MIN_VALUE) sample = Short.MIN_VALUE;
            }
            outMonoPcm[i * 2] = (byte) (sample & 0xFF);
            outMonoPcm[i * 2 + 1] = (byte) ((sample >>> 8) & 0xFF);
        }
    }

    /**
     * Builds a 20-byte AirPlay / CarPlay RTCP Sync packet ({@code PT=84}) sent on {@code controlPort}
     * to lock NTP clock time to the receiver's RTP jitter buffer timestamps.
     */
    public static byte[] buildRtcpSyncPacket(
            boolean firstSync,
            long rtpTimestampNow,
            long ntpTimestamp64,
            long rtpTimestampNext) {
        byte[] pkt = new byte[RTCP_SYNC_PACKET_BYTES];
        pkt[0] = (byte) (firstSync ? 0x90 : 0x80);
        pkt[1] = (byte) 0xD4; // M=1 | PT=84 (0x54)
        pkt[2] = 0x00;
        pkt[3] = 0x07;
        pkt[4] = (byte) ((rtpTimestampNow >>> 24) & 0xFF);
        pkt[5] = (byte) ((rtpTimestampNow >>> 16) & 0xFF);
        pkt[6] = (byte) ((rtpTimestampNow >>> 8) & 0xFF);
        pkt[7] = (byte) (rtpTimestampNow & 0xFF);
        pkt[8] = (byte) ((ntpTimestamp64 >>> 56) & 0xFF);
        pkt[9] = (byte) ((ntpTimestamp64 >>> 48) & 0xFF);
        pkt[10] = (byte) ((ntpTimestamp64 >>> 40) & 0xFF);
        pkt[11] = (byte) ((ntpTimestamp64 >>> 32) & 0xFF);
        pkt[12] = (byte) ((ntpTimestamp64 >>> 24) & 0xFF);
        pkt[13] = (byte) ((ntpTimestamp64 >>> 16) & 0xFF);
        pkt[14] = (byte) ((ntpTimestamp64 >>> 8) & 0xFF);
        pkt[15] = (byte) (ntpTimestamp64 & 0xFF);
        pkt[16] = (byte) ((rtpTimestampNext >>> 24) & 0xFF);
        pkt[17] = (byte) ((rtpTimestampNext >>> 16) & 0xFF);
        pkt[18] = (byte) ((rtpTimestampNext >>> 8) & 0xFF);
        pkt[19] = (byte) (rtpTimestampNext & 0xFF);
        return pkt;
    }

    /** Thread-safe 256-slot ring buffer holding recent sealed UDP RTP packets for PT=85 retransmit. */
    public static final class RetransmitCache {
        private static final int CAPACITY = 256;
        private final int[] seqs = new int[CAPACITY];
        private final byte[][] pkts = new byte[CAPACITY][];

        public RetransmitCache() {
            java.util.Arrays.fill(seqs, -1);
        }

        public synchronized void put(int seq, byte[] sealedRtp) {
            if (sealedRtp == null || sealedRtp.length == 0) return;
            int s = seq & 0xFFFF;
            int slot = s & (CAPACITY - 1);
            seqs[slot] = s;
            pkts[slot] = sealedRtp;
        }

        public synchronized byte[] get(int seq) {
            int s = seq & 0xFFFF;
            int slot = s & (CAPACITY - 1);
            return seqs[slot] == s ? pkts[slot] : null;
        }
    }

    /** Parses an AirPlay RTCP retransmit request ({@code PT=85}) into {@code [firstSeq, count]}, or null. */
    public static int[] parseRetransmitRequest(byte[] buf, int len) {
        if (buf == null || len < 8) return null;
        int pt = buf[1] & 0x7F;
        if (pt != RTCP_PT_RETRANSMIT_REQ) return null;
        int firstSeq = ((buf[4] & 0xFF) << 8) | (buf[5] & 0xFF);
        int count = ((buf[6] & 0xFF) << 8) | (buf[7] & 0xFF);
        if (count <= 0) count = 1;
        return new int[] { firstSeq, count };
    }

    /** Wraps one cached sealed RTP packet inside a {@code PT=86} RTCP retransmit response. */
    public static byte[] buildRetransmitResponsePacket(byte[] cachedRtp) {
        if (cachedRtp == null || cachedRtp.length == 0) return null;
        int len = cachedRtp.length;
        byte[] resp = new byte[4 + len];
        resp[0] = (byte) 0x80;
        resp[1] = (byte) (0x80 | RTCP_PT_RETRANSMIT_RESP);
        resp[2] = (byte) (len & 0xFF);
        resp[3] = (byte) ((len >>> 8) & 0xFF);
        System.arraycopy(cachedRtp, 0, resp, 4, len);
        return resp;
    }

    /** Builds the 8-byte {@code PT=86} cache-miss response echoing the missed sequence number. */
    public static byte[] buildRetransmitMissPacket(int seq) {
        int s = seq & 0xFFFF;
        return new byte[] {
            (byte) 0x80,
            (byte) (0x80 | RTCP_PT_RETRANSMIT_RESP),
            0x04,
            0x00,
            (byte) ((s >>> 8) & 0xFF),
            (byte) (s & 0xFF),
            0x00,
            0x00
        };
    }

    /** Converts fractional epoch milliseconds into a smooth 64-bit AirPlay NTP timestamp. */
    public static long ntpFromEpochMillisDouble(double epochMs) {
        long wholeMs = (long) Math.floor(epochMs);
        double subMs = epochMs - wholeMs;
        long seconds = (wholeMs / 1000L) + 2208988800L;
        double fracSec = ((wholeMs % 1000L) + subMs) / 1000.0;
        if (fracSec < 0.0) fracSec += 1.0;
        long fraction = (long) (fracSec * 4294967296.0);
        return (seconds << 32) | (fraction & 0xFFFFFFFFL);
    }

    /** Builds a reusable ChaCha20-Poly1305 Cipher when supported by the JVM/Android JCA provider. */
    public static Cipher createReusableCipherOrNull() {
        try {
            return Cipher.getInstance("ChaCha20-Poly1305");
        } catch (Throwable t) {
            try {
                return Cipher.getInstance("ChaCha20/Poly1305/NoPadding");
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    /**
     * Seals one raw AAC-LC access unit into an AirPlay 2 buffered TCP audio packet:
     * {@code [uint16_be totalLen][rtpHeader(12)][ciphertext+tag(N+16)][nonce8(8)]},
     * using {@code rtpHeader[4..11]} (timestamp + SSRC) as ChaCha20-Poly1305 AAD.
     */
    public static byte[] sealBufferedAudioPacket(
            byte[] rawAacFrame,
            int seq,
            long rtpTimestamp,
            int ssrc,
            byte[] sharedKey32,
            long nonceCounter) throws GeneralSecurityException {
        return sealBufferedAudioPacket(rawAacFrame, seq, rtpTimestamp, ssrc, sharedKey32, nonceCounter, null, null);
    }

    static byte[] sealBufferedAudioPacket(
            byte[] rawAacFrame,
            int seq,
            long rtpTimestamp,
            int ssrc,
            byte[] sharedKey32,
            long nonceCounter,
            SecretKeySpec cachedKeySpec,
            Cipher cachedCipher) throws GeneralSecurityException {
        byte[] body = buildSealedRtpBody(
            rawAacFrame, RTP_PT_BUFFERED_AAC, true, seq, rtpTimestamp, ssrc,
            sharedKey32, nonceCounter, cachedKeySpec, cachedCipher);
        int totalLen = 2 + body.length;
        byte[] packet = new byte[totalLen];
        packet[0] = (byte) ((totalLen >>> 8) & 0xFF);
        packet[1] = (byte) (totalLen & 0xFF);
        System.arraycopy(body, 0, packet, 2, body.length);
        return packet;
    }

    /**
     * Seals one raw AAC-LC access unit into an AirPlay 2 / CarPlay real-time UDP audio packet
     * ({@code [rtpHeader(12)][ciphertext+tag(N+16)][nonce8(8)]}, no 2-byte length prefix).
     */
    public static byte[] sealUdpAudioPacket(
            byte[] rawAacFrame,
            int seq,
            long rtpTimestamp,
            int ssrc,
            byte[] sharedKey32,
            long nonceCounter,
            boolean marker) throws GeneralSecurityException {
        return buildSealedRtpBody(
            rawAacFrame, RTP_PT_REALTIME_AUDIO, marker, seq, rtpTimestamp, ssrc,
            sharedKey32, nonceCounter, null, null);
    }

    private static byte[] buildSealedRtpBody(
            byte[] rawAacFrame,
            int payloadType,
            boolean marker,
            int seq,
            long rtpTimestamp,
            int ssrc,
            byte[] sharedKey32,
            long nonceCounter,
            SecretKeySpec cachedKeySpec,
            Cipher cachedCipher) throws GeneralSecurityException {
        if (rawAacFrame == null || rawAacFrame.length == 0) {
            throw new IllegalArgumentException("rawAacFrame cannot be empty");
        }
        if (sharedKey32 == null || sharedKey32.length != 32) {
            throw new IllegalArgumentException("sharedKey32 must be 32 bytes");
        }

        byte[] rtpHeader = new byte[RTP_HEADER_BYTES];
        rtpHeader[0] = (byte) 0x80;
        rtpHeader[1] = (byte) ((marker ? 0x80 : 0) | (payloadType & 0x7F));
        rtpHeader[2] = (byte) ((seq >>> 8) & 0xFF);
        rtpHeader[3] = (byte) (seq & 0xFF);
        rtpHeader[4] = (byte) ((rtpTimestamp >>> 24) & 0xFF);
        rtpHeader[5] = (byte) ((rtpTimestamp >>> 16) & 0xFF);
        rtpHeader[6] = (byte) ((rtpTimestamp >>> 8) & 0xFF);
        rtpHeader[7] = (byte) (rtpTimestamp & 0xFF);
        rtpHeader[8] = (byte) ((ssrc >>> 24) & 0xFF);
        rtpHeader[9] = (byte) ((ssrc >>> 16) & 0xFF);
        rtpHeader[10] = (byte) ((ssrc >>> 8) & 0xFF);
        rtpHeader[11] = (byte) (ssrc & 0xFF);

        byte[] aad = new byte[8];
        System.arraycopy(rtpHeader, 4, aad, 0, 8);

        byte[] nonce12 = HapStreamCipher.encodeCounterNonce(nonceCounter);
        byte[] nonce8 = new byte[NONCE_TRAILER_BYTES];
        System.arraycopy(nonce12, 4, nonce8, 0, NONCE_TRAILER_BYTES);

        byte[] cipherAndTag;
        if (cachedCipher != null && cachedKeySpec != null) {
            cachedCipher.init(Cipher.ENCRYPT_MODE, cachedKeySpec, new IvParameterSpec(nonce12));
            cachedCipher.updateAAD(aad);
            cipherAndTag = cachedCipher.doFinal(rawAacFrame);
        } else {
            cipherAndTag = HapCrypto.chacha20Poly1305Encrypt(sharedKey32, nonce12, rawAacFrame, aad);
        }

        byte[] body = new byte[RTP_HEADER_BYTES + cipherAndTag.length + NONCE_TRAILER_BYTES];
        System.arraycopy(rtpHeader, 0, body, 0, RTP_HEADER_BYTES);
        System.arraycopy(cipherAndTag, 0, body, RTP_HEADER_BYTES, cipherAndTag.length);
        System.arraycopy(nonce8, 0, body, RTP_HEADER_BYTES + cipherAndTag.length, NONCE_TRAILER_BYTES);
        return body;
    }

    private interface PacketSender {
        boolean isOpen();
        default boolean isPaused() { return false; }
        long send(byte[] frame, int seq, long ts, int ssrc, byte[] key, long nonce,
                  SecretKeySpec spec, Cipher cipher, long framesSent, boolean discontinuity, boolean droppedMarker)
            throws Exception;
    }

    /**
     * Launches a daemon thread encoding and streaming buffered AAC-LC frames to the vehicle audio TCP
     * port. Isolated from the video pump so any audio error never interrupts screen mirroring.
     */
    public static Thread startAudioPumpThread(
            final Socket audioTcp,
            final byte[] sharedKey32,
            final AudioFrameSource source,
            final AtomicBoolean stopFlag,
            final BooleanSupplier canceled,
            final ProbeSession.Log log) {
        PacketSender sender = new PacketSender() {
            private OutputStream out;

            @Override
            public boolean isOpen() {
                return !audioTcp.isClosed() && audioTcp.isConnected();
            }

            @Override
            public long send(byte[] aac, int seq, long ts, int ssrc, byte[] key, long nonce,
                             SecretKeySpec spec, Cipher cipher, long framesSent, boolean discontinuity, boolean droppedMarker)
                    throws Exception {
                if (out == null) out = audioTcp.getOutputStream();
                byte[] pkt = sealBufferedAudioPacket(aac, seq, ts, ssrc, key, nonce, spec, cipher);
                out.write(pkt);
                out.flush();
                return ts;
            }
        };
        return startPumpLoop(
            "tcp", RTP_PT_BUFFERED_AAC, "localPort=" + audioTcp.getLocalPort(),
            sender, sharedKey32, source, stopFlag, canceled, log);
    }

    /**
     * Launches a daemon thread streaming real-time CarPlay {@code MainHighAudio (type=102)} over UDP
     * RTP ({@code PT=96}) to real head units (such as BMW MGU-48) that allocate UDP {@code controlPort/dataPort}.
     */
    public static Thread startAudioUdpPumpThread(
            final DatagramSocket audioUdp,
            final InetAddress targetAddr,
            final int targetPort,
            final byte[] sharedKey32,
            final AudioFrameSource source,
            final AtomicBoolean stopFlag,
            final BooleanSupplier canceled,
            final ProbeSession.Log log) {
        return startAudioUdpPumpThread(
            audioUdp, targetAddr, targetPort, sharedKey32, source, stopFlag, canceled, log,
            null, 0, DEFAULT_AUDIO_LATENCY_SAMPLES, "shk");
    }

    /**
     * Launches a daemon thread streaming real-time CarPlay {@code MainHighAudio (type=102)} over UDP
     * RTP ({@code PT=96}, {@code M=1} only on packet 1) plus periodic {@code PT=84} RTCP Sync on {@code controlPort}.
     */
    public static Thread startAudioUdpPumpThread(
            final DatagramSocket audioUdp,
            final InetAddress targetAddr,
            final int targetPort,
            final byte[] sharedKey32,
            final AudioFrameSource source,
            final AtomicBoolean stopFlag,
            final BooleanSupplier canceled,
            final ProbeSession.Log log,
            final DatagramSocket audioControlUdp,
            final int remoteControlPort,
            final int latencySamples,
            final String keySourceTag) {
        return startAudioUdpPumpThread(
            audioUdp, targetAddr, targetPort, sharedKey32, source, stopFlag, canceled, log,
            audioControlUdp, remoteControlPort, latencySamples, keySourceTag, null);
    }

    /**
     * Launches a daemon thread streaming real-time CarPlay {@code MainHighAudio (type=102)} over UDP
     * RTP ({@code PT=96}, {@code M=1} only on packet 1), sample-anchored {@code PT=84} RTCP Sync,
     * and optional {@link RetransmitCache} population for {@code PT=85/86} recovery.
     */
    public static Thread startAudioUdpPumpThread(
            final DatagramSocket audioUdp,
            final InetAddress targetAddr,
            final int targetPort,
            final byte[] sharedKey32,
            final AudioFrameSource source,
            final AtomicBoolean stopFlag,
            final BooleanSupplier canceled,
            final ProbeSession.Log log,
            final DatagramSocket audioControlUdp,
            final int remoteControlPort,
            final int latencySamples,
            final String keySourceTag,
            final RetransmitCache retransmitCache) {
        return startAudioUdpPumpThread(
            audioUdp, targetAddr, targetPort, sharedKey32, source, stopFlag, canceled, log,
            audioControlUdp, remoteControlPort, latencySamples, keySourceTag, retransmitCache,
            null, null);
    }

    /**
     * Launches a daemon thread streaming real-time CarPlay {@code MainHighAudio (type=102)} over UDP
     * RTP with optional head-unit borrow pause and RTCP re-sync signals.
     */
    public static Thread startAudioUdpPumpThread(
            final DatagramSocket audioUdp,
            final InetAddress targetAddr,
            final int targetPort,
            final byte[] sharedKey32,
            final AudioFrameSource source,
            final AtomicBoolean stopFlag,
            final BooleanSupplier canceled,
            final ProbeSession.Log log,
            final DatagramSocket audioControlUdp,
            final int remoteControlPort,
            final int latencySamples,
            final String keySourceTag,
            final RetransmitCache retransmitCache,
            final AtomicBoolean pausedByCar,
            final AtomicBoolean resyncRequested) {
        final int effLatency = latencySamples > 0 ? latencySamples : DEFAULT_AUDIO_LATENCY_SAMPLES;
        final String effKeyTag = (keySourceTag != null && !keySourceTag.isEmpty()) ? keySourceTag : "shk";
        final int sampleRate = Math.max(8000, source.sampleRate());
        final boolean isMock = source.describe().startsWith("mock-");
        PacketSender sender = new PacketSender() {
            private final RtcpClockTracker clockTracker = new RtcpClockTracker(sampleRate);
            private long syncCount = 0L;
            private long resyncCount = 0L;
            private long lastDropReanchorNs = 0L;
            private boolean wasPausedByCar = false;

            @Override
            public boolean isOpen() {
                return !audioUdp.isClosed();
            }

            @Override
            public boolean isPaused() {
                if (pausedByCar != null && pausedByCar.get()) {
                    wasPausedByCar = true;
                    return true;
                }
                return false;
            }

            @Override
            public long send(byte[] aac, int seq, long ts, int ssrc, byte[] key, long nonce,
                             SecretKeySpec spec, Cipher cipher, long framesSent, boolean discontinuity, boolean droppedMarker)
                    throws Exception {
                if (pausedByCar != null && pausedByCar.get()) {
                    wasPausedByCar = true;
                    return ts;
                }
                boolean carUnpaused = wasPausedByCar;
                if (carUnpaused) {
                    wasPausedByCar = false;
                }
                boolean explicitResync = resyncRequested != null && resyncRequested.compareAndSet(true, false);
                boolean isFirst = (framesSent == 0L);
                long nowNs = System.nanoTime();
                double wallMs = NtpTimingResponder.currentMonotonicEpochMillis();
                boolean reanchor = isFirst || carUnpaused || explicitResync || (discontinuity
                    && shouldReanchorOnDrop(lastDropReanchorNs, nowNs, isFirst));
                if (reanchor && discontinuity) lastDropReanchorNs = nowNs;
                if (!isFirst && (carUnpaused || explicitResync)) {
                    source.requestRecoveryFadeIn();
                }
                double anchorCandidateWallMs = wallMs;
                if (reanchor) {
                    long capNs = source.lastFrameCaptureNanoTime();
                    if (capNs > 0L) {
                        double ageMs = (nowNs - capNs) / 1_000_000.0;
                        if (ageMs > 0.0) {
                            anchorCandidateWallMs = wallMs - Math.min(180.0, ageMs);
                        }
                    }
                }
                SyncDecision decision = !isMock
                    ? clockTracker.evaluateBeforeSend(ts, nowNs, anchorCandidateWallMs, reanchor)
                    : (reanchor
                        ? clockTracker.evaluateBeforeSend(ts, nowNs, anchorCandidateWallMs, true)
                        : new SyncDecision(0L, false, false, false, 0.0, "mock"));
                long effTs = ts + decision.advanceSamples;
                boolean sendSync = reanchor || decision.forceFirstSync || ((framesSent % RTCP_SYNC_INTERVAL_FRAMES) == 0L);
                boolean firstSyncHdr = reanchor || decision.forceFirstSync;
                boolean rtpMarker = reanchor || droppedMarker || decision.forceRtpMarker;
                if (audioControlUdp != null && !audioControlUdp.isClosed()
                        && remoteControlPort > 0 && targetAddr != null
                        && sendSync) {
                    try {
                        long rtpNow = (effTs - effLatency) & 0xFFFFFFFFL;
                        double syncWallMs = !isMock
                            ? clockTracker.computeSyncNtpMillis(effTs, nowNs, !isFirst && !decision.forceFirstSync)
                            : anchorCandidateWallMs;
                        long ntpNow = ntpFromEpochMillisDouble(syncWallMs);
                        byte[] syncPkt = buildRtcpSyncPacket(firstSyncHdr, rtpNow, ntpNow, effTs & 0xFFFFFFFFL);
                        audioControlUdp.send(new DatagramPacket(syncPkt, syncPkt.length, targetAddr, remoteControlPort));
                        syncCount++;
                        if (log != null && (syncCount <= 3L || decision.forceFirstSync || (syncCount % 30L) == 0L)) {
                            log.event("AUDIO_RTCP_SYNC_SENT",
                                "controlPort=" + remoteControlPort + " first=" + firstSyncHdr
                                + " count=" + syncCount + " rtpNow=" + rtpNow + " rtpNext=" + (effTs & 0xFFFFFFFFL));
                        }
                    } catch (Exception ignored) {}
                }
                if (!isFirst && (decision.forceFirstSync || decision.advanceSamples > 0L)) {
                    resyncCount++;
                    source.requestRecoveryFadeIn();
                    if (log != null) {
                        log.event("AUDIO_CLOCK_RESYNC",
                            "reason=" + decision.reason
                            + " errMs=" + Math.round(decision.errMs)
                            + " advanceSamples=" + decision.advanceSamples
                            + " rtpTs=" + (effTs & 0xFFFFFFFFL)
                            + " resyncCount=" + resyncCount);
                    }
                }
                byte[] pkt = buildSealedRtpBody(
                    aac, RTP_PT_REALTIME_AUDIO, rtpMarker, seq, effTs & 0xFFFFFFFFL, ssrc, key, nonce, spec, cipher);
                if (retransmitCache != null) {
                    retransmitCache.put(seq, pkt);
                }
                audioUdp.send(new DatagramPacket(pkt, pkt.length, targetAddr, targetPort));
                return effTs;
            }
        };
        String host = targetAddr != null ? targetAddr.getHostAddress() : "none";
        String endpoint = "target=" + host + ":" + targetPort
            + " controlPort=" + (remoteControlPort > 0 ? remoteControlPort : 0)
            + " keySource=" + effKeyTag;
        return startPumpLoop(
            "udp", RTP_PT_REALTIME_AUDIO, endpoint,
            sender, sharedKey32, source, stopFlag, canceled, log);
    }

    private static Thread startPumpLoop(
            final String transportName,
            final int payloadType,
            final String endpointDetail,
            final PacketSender sender,
            final byte[] sharedKey32,
            final AudioFrameSource source,
            final AtomicBoolean stopFlag,
            final BooleanSupplier canceled,
            final ProbeSession.Log log) {
        final byte[] keyCopy = sharedKey32.clone();
        final boolean isMock = source.describe().startsWith("mock-");
        Thread t = new Thread(() -> {
            int seq = 1;
            long rtpTimestamp = isMock ? 0L : 65536L;
            long nonceCounter = 0L;
            long framesSent = 0L;
            long pausedFrames = 0L;
            final int ssrc = 0x43415250; // "CARP"
            final SecretKeySpec keySpec = new SecretKeySpec(keyCopy, "ChaCha20");
            final Cipher reusableCipher = createReusableCipherOrNull();
            final int streamType = source.streamType();
            final int spf = Math.max(1, source.samplesPerFrame());
            final String fmtLabel = source.codecLabel() + "/" + source.sampleRate() + "/" + source.channelCount();
            try {
                if (log != null) {
                    log.event("AUDIO_STREAM_STARTED",
                        "type=" + streamType + " transport=" + transportName + " pt=" + payloadType
                        + " format=" + fmtLabel + " spf=" + spf
                        + " source=" + source.describe()
                        + " " + endpointDetail);
                }
                final boolean paceUdp = "udp".equals(transportName) && !isMock;
                final long antiBurstMinNs = 8_000_000L;
                long lastUdpSendNs = 0L;
                long lastDropReanchorNs = 0L;
                long lastDropLogNs = 0L;
                long coalescedDropped = 0L;
                while (!stopFlag.get()
                        && (canceled == null || !canceled.getAsBoolean())
                        && sender.isOpen()) {
                    byte[] aac = source.nextAacFrame(40L);
                    if (aac == null || aac.length == 0) {
                        continue;
                    }
                    long dropped = source.drainDroppedFrameCount();
                    boolean discontinuity = false;
                    boolean droppedMarker = false;
                    if (dropped > 0L) {
                        rtpTimestamp += dropped * spf;
                        long dropNowNs = System.nanoTime();
                        discontinuity = shouldReanchorOnDrop(lastDropReanchorNs, dropNowNs, framesSent == 0L);
                        droppedMarker = !discontinuity;
                        if (discontinuity) {
                            lastDropReanchorNs = dropNowNs;
                            source.requestRecoveryFadeIn();
                        }
                        coalescedDropped += dropped;
                        if (log != null && (lastDropLogNs == 0L || dropNowNs - lastDropLogNs >= 500_000_000L)) {
                            log.event("AUDIO_QUEUE_DROPPED",
                                "type=" + streamType + " transport=" + transportName
                                + " dropped=" + coalescedDropped + " reanchor=" + discontinuity
                                + " rtpTs=" + (rtpTimestamp & 0xFFFFFFFFL)
                                + " frames=" + framesSent);
                            coalescedDropped = 0L;
                            lastDropLogNs = dropNowNs;
                        }
                    }
                    if (paceUdp) {
                        long nowNs = System.nanoTime();
                        if (lastUdpSendNs > 0L && (nowNs - lastUdpSendNs) < antiBurstMinNs) {
                            try {
                                Thread.sleep(4L);
                            } catch (InterruptedException ie) {
                                break;
                            }
                        }
                        lastUdpSendNs = System.nanoTime();
                    }
                    if (sender.isPaused()) {
                        pausedFrames++;
                        if (pausedFrames == 50L && log != null) {
                            log.event("AUDIO_STREAM_PAUSED_BY_CAR",
                                "type=" + streamType + " transport=" + transportName
                                + " frames=" + framesSent + " pausedFrames=" + pausedFrames);
                        }
                        if (!isMock) {
                            rtpTimestamp += spf;
                        }
                        continue;
                    }
                    long sentTs = sender.send(aac, seq & 0xFFFF, rtpTimestamp, ssrc, keyCopy, nonceCounter, keySpec, reusableCipher, framesSent, discontinuity, droppedMarker);
                    seq = (seq + 1) & 0xFFFF;
                    rtpTimestamp = sentTs + spf;
                    nonceCounter++;
                    framesSent++;
                    if ((framesSent == 1L || framesSent == 500L || framesSent % 3000L == 0L) && log != null) {
                        String levelSummary = source.drainLevelSummary();
                        log.event("AUDIO_STREAM_PUMPING",
                            "type=" + streamType + " transport=" + transportName + " frames=" + framesSent
                            + " lastFrameBytes=" + aac.length + " pt=" + payloadType
                            + (levelSummary != null ? " " + levelSummary : ""));
                    }
                }
                if (log != null) {
                    log.event("AUDIO_STREAM_STOPPED",
                        "type=" + streamType + " transport=" + transportName + " frames=" + framesSent
                        + (pausedFrames > 0L ? " pausedFrames=" + pausedFrames : ""));
                }
            } catch (Exception ex) {
                boolean stopping = (stopFlag != null && stopFlag.get())
                    || (canceled != null && canceled.getAsBoolean());
                if (log != null) {
                    if (isExpectedTeardownSocketError(stopping, ex)) {
                        log.event("AUDIO_STREAM_STOPPED",
                            "type=" + streamType + " transport=" + transportName + " frames=" + framesSent
                            + (pausedFrames > 0L ? " pausedFrames=" + pausedFrames : "")
                            + " teardownClose=true");
                    } else {
                        log.event("AUDIO_STREAM_WARN",
                            "type=" + streamType + " transport=" + transportName + " class=" + ex.getClass().getSimpleName()
                            + " frames=" + framesSent);
                    }
                }
            }
        }, "CarPlay-Audio-Pump");
        t.setPriority(Math.min(Thread.MAX_PRIORITY, Thread.NORM_PRIORITY + 2));
        t.setDaemon(true);
        t.start();
        return t;
    }

    /** Returns true when a socket error occurs strictly after stream stop/cancellation has begun. */
    public static boolean isExpectedTeardownSocketError(boolean stopping, Throwable ex) {
        return stopping && ex instanceof java.net.SocketException;
    }
}
