// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure-Java AirPlay 2 / CarPlay microphone uplink protocol ({@code type=107} independent speech
 * input and shared {@code type=100 speechRecognition}), HKDF-SHA512 input key derivation,
 * ChaCha20-Poly1305 RTP packet decryptor, VAD speech-end detector, and voice intent parser.
 * Zero {@code android.*} dependencies.
 */
public final class CarPlayMicProtocol {

    public static final int STREAM_TYPE_SHARED_MAIN_AUDIO = 100;
    public static final int STREAM_TYPE_INDEPENDENT_MIC = 107;
    public static final long MAX_CAPTURE_MS = 20_000L;
    public static final long STARTUP_NO_PACKET_TIMEOUT_MS = 5_000L;
    public static final long MID_STREAM_IDLE_TIMEOUT_MS = 3_000L;
    public static final double ACTIVE_SPEECH_RMS_THRESHOLD = 350.0;
    public static final long MIN_ACTIVE_SPEECH_MS = 240L;
    public static final long END_SILENCE_MS = 1_400L;

    private CarPlayMicProtocol() {}

    /** Supported CarPlay speechRecognition audio formats ordered consistently with AirPlay bitmasks. */
    public enum MicFormat {
        OPUS_16(1L << 28, 16_000, 320, true),
        PCM_16(1L << 4, 16_000, 320, false),
        OPUS_24(1L << 29, 24_000, 480, true),
        PCM_24(1L << 6, 24_000, 480, false);

        public final long formatMask;
        public final int sampleRateHz;
        public final int samplesPerFrame;
        public final boolean opus;

        MicFormat(long formatMask, int sampleRateHz, int samplesPerFrame, boolean opus) {
            this.formatMask = formatMask;
            this.sampleRateHz = sampleRateHz;
            this.samplesPerFrame = samplesPerFrame;
            this.opus = opus;
        }
    }

    /** Normalized {@code /info.audioFormats} row for pure-Java negotiation tests. */
    public static final class AudioFormatRow {
        public final int type;
        public final String audioType;
        public final long inputFormats;
        public final long outputFormats;

        public AudioFormatRow(int type, String audioType, long inputFormats, long outputFormats) {
            this.type = type;
            this.audioType = audioType != null ? audioType.trim() : "";
            this.inputFormats = inputFormats;
            this.outputFormats = outputFormats;
        }
    }

    /** Negotiated head-unit microphone capture configuration. */
    public static final class MicStreamSpec {
        public final int streamType;
        public final MicFormat format;

        public MicStreamSpec(int streamType, MicFormat format) {
            this.streamType = streamType;
            this.format = format;
        }

        public String summary() {
            return "type=" + streamType
                + " format=" + format.name()
                + " mask=0x" + Long.toHexString(format.formatMask)
                + " rate=" + format.sampleRateHz
                + " spf=" + format.samplesPerFrame;
        }
    }

    private static int rolePriority(int streamType, String audioType) {
        if ("speechRecognition".equals(audioType)) return 0;
        if ("default".equals(audioType)) return 1;
        if (audioType == null || audioType.isEmpty() || "compatibility".equals(audioType)) return 2;
        return 99;
    }

    private static boolean supportsInputFormat(
            List<AudioFormatRow> rows,
            int targetType,
            MicFormat format,
            boolean requireOutput) {
        if (rows == null || rows.isEmpty() || format == null) return false;
        int bestPriority = 99;
        for (AudioFormatRow row : rows) {
            if (row == null || row.type != targetType) continue;
            int p = rolePriority(targetType, row.audioType);
            if (p < bestPriority) bestPriority = p;
        }
        if (bestPriority >= 99) return false;
        for (AudioFormatRow row : rows) {
            if (row == null || row.type != targetType) continue;
            if (rolePriority(targetType, row.audioType) != bestPriority) continue;
            boolean inOk = row.inputFormats > 0L && (row.inputFormats & format.formatMask) != 0L;
            boolean outOk = !requireOutput || (row.outputFormats > 0L && (row.outputFormats & format.formatMask) != 0L);
            if (inOk && outOk) {
                return true;
            }
        }
        return false;
    }

    /**
     * Selects the best compatible CarPlay car microphone configuration from {@code /info.audioFormats}:
     * independent {@code type=107} (Opus 16/24k) first, then shared duplex {@code type=100}
     * (Opus/PCM16 at 16/24k requiring symmetric input+output support).
     */
    public static MicStreamSpec selectMicStreamSpec(List<AudioFormatRow> rows) {
        if (rows == null || rows.isEmpty()) return null;
        MicFormat[] independentOrder = new MicFormat[] { MicFormat.OPUS_16, MicFormat.OPUS_24 };
        for (MicFormat fmt : independentOrder) {
            if (supportsInputFormat(rows, STREAM_TYPE_INDEPENDENT_MIC, fmt, false)) {
                return new MicStreamSpec(STREAM_TYPE_INDEPENDENT_MIC, fmt);
            }
        }
        MicFormat[] sharedOrder = new MicFormat[] {
            MicFormat.OPUS_16, MicFormat.PCM_16, MicFormat.OPUS_24, MicFormat.PCM_24
        };
        for (MicFormat fmt : sharedOrder) {
            if (supportsInputFormat(rows, STREAM_TYPE_SHARED_MAIN_AUDIO, fmt, true)) {
                return new MicStreamSpec(STREAM_TYPE_SHARED_MAIN_AUDIO, fmt);
            }
        }
        return null;
    }

    /** Builds an AirPlay 2 {@code SETUP /1} binary plist requesting a car microphone input stream. */
    public static byte[] buildMicSetupPlist(
            MicStreamSpec spec,
            long streamConnectionId,
            int localDataPort,
            int localControlPort) {
        if (spec == null || spec.format == null) {
            throw new IllegalArgumentException("MicStreamSpec must not be null");
        }
        long connId = streamConnectionId != 0L ? streamConnectionId : 401L;
        Map<String, Object> stream = new LinkedHashMap<>();
        stream.put("type", spec.streamType);
        stream.put("streamConnectionID", connId);
        stream.put("audioFormat", spec.format.formatMask);
        stream.put("audioType", "speechRecognition");
        stream.put("input", Boolean.TRUE);
        stream.put("audioLatencyMs", 0);
        stream.put("dataPort", Math.max(0, localDataPort));
        stream.put("spf", spec.format.samplesPerFrame);
        stream.put("supportsRTPPacketRedundancy", Boolean.FALSE);
        if (localControlPort > 0) {
            stream.put("controlPort", localControlPort);
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("streams", Collections.singletonList(stream));
        return BinaryPlistWriter.write(root);
    }

    /** Builds a stream-scoped {@code TEARDOWN} binary plist for {@code type=107} or {@code type=100}. */
    public static byte[] buildMicTeardownPlist(int streamType, long streamConnectionId) {
        Map<String, Object> stream = new LinkedHashMap<>();
        stream.put("type", streamType > 0 ? streamType : STREAM_TYPE_SHARED_MAIN_AUDIO);
        if (streamConnectionId > 0L) {
            stream.put("streamConnectionID", streamConnectionId);
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("streams", Collections.singletonList(stream));
        return BinaryPlistWriter.write(root);
    }

    /** Derives the 32-byte ChaCha20-Poly1305 uplink key from HAP {@code sharedKey}. */
    public static byte[] deriveInputKey(byte[] hapSharedKey, long streamConnectionId) {
        if (hapSharedKey == null || hapSharedKey.length < 32) {
            throw new IllegalArgumentException("HAP sharedKey >= 32B required");
        }
        long connId = streamConnectionId != 0L ? streamConnectionId : 1L;
        byte[] salt = ("DataStream-Salt" + connId).getBytes(StandardCharsets.US_ASCII);
        byte[] info = "DataStream-Input-Encryption-Key".getBytes(StandardCharsets.US_ASCII);
        try {
            return HapCrypto.hkdfSha512(hapSharedKey, salt, info, 32);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HKDF-SHA512 unavailable", ex);
        }
    }

    /** ChaCha20-Poly1305 CarPlay microphone RTP decryptor with strict monotonic nonce replay defense. */
    public static final class RtpDecryptor {
        private final SecretKeySpec keySpec;
        private Cipher reusableCipher;
        private boolean hasLastNonce = false;
        private long lastNonce = 0L;
        private int lastSeq = -1;

        public long packets;
        public long authenticated;
        public long rejected;
        public long duplicates;
        public long reordered;
        public long lost;

        public RtpDecryptor(byte[] key32) {
            if (key32 == null || key32.length != 32) {
                throw new IllegalArgumentException("Input key must be 32 bytes");
            }
            this.keySpec = new SecretKeySpec(key32.clone(), "ChaCha20");
            this.reusableCipher = CarPlayAudioStreamer.createReusableCipherOrNull();
        }

        /** Parses RTP v2 header length including CSRC entries and optional extension header. Returns -1 when invalid. */
        public static int parseRtpHeaderLength(byte[] wire, int len) {
            if (wire == null || len < 12 + 16 + 8 || len > wire.length) return -1;
            int vpxcc = wire[0] & 0xFF;
            if ((vpxcc & 0xC0) != 0x80) return -1;
            int cc = vpxcc & 0x0F;
            boolean hasExt = (vpxcc & 0x10) != 0;
            int hdrLen = 12 + cc * 4;
            if (hdrLen + (hasExt ? 4 : 0) + 16 + 8 > len) return -1;
            if (hasExt) {
                int extWords = ((wire[hdrLen + 2] & 0xFF) << 8) | (wire[hdrLen + 3] & 0xFF);
                hdrLen += 4 + extWords * 4;
            }
            if (hdrLen + 16 + 8 > len) return -1;
            return hdrLen;
        }

        /** Authenticates and decrypts one incoming CarPlay mic RTP packet, or returns null on error/replay. */
        public byte[] decryptPacket(byte[] wire, int len) {
            packets++;
            int hdrLen = parseRtpHeaderLength(wire, len);
            if (hdrLen < 0) {
                rejected++;
                return null;
            }
            int cipherLen = len - hdrLen - 8;
            if (cipherLen <= 16) {
                rejected++;
                return null;
            }
            byte[] nonce12 = new byte[12];
            System.arraycopy(wire, len - 8, nonce12, 4, 8);
            long nonce = readUint64Le(wire, len - 8);

            final byte[] plain;
            try {
                IvParameterSpec iv = new IvParameterSpec(nonce12);
                Cipher cipher = reusableCipher;
                boolean usingCached = (cipher != null);
                if (cipher == null) {
                    cipher = Cipher.getInstance("ChaCha20-Poly1305");
                }
                try {
                    cipher.init(Cipher.DECRYPT_MODE, keySpec, iv);
                } catch (GeneralSecurityException | RuntimeException initErr) {
                    if (!usingCached) {
                        throw initErr;
                    }
                    reusableCipher = null;
                    usingCached = false;
                    cipher = Cipher.getInstance("ChaCha20-Poly1305");
                    cipher.init(Cipher.DECRYPT_MODE, keySpec, iv);
                }
                cipher.updateAAD(wire, 4, 8);
                plain = cipher.doFinal(wire, hdrLen, cipherLen);
            } catch (GeneralSecurityException ex) {
                reusableCipher = null;
                rejected++;
                return null;
            }
            authenticated++;
            if (hasLastNonce && Long.compareUnsigned(nonce, lastNonce) <= 0) {
                duplicates++;
                return null;
            }
            int seq = ((wire[2] & 0xFF) << 8) | (wire[3] & 0xFF);
            if (lastSeq >= 0) {
                int delta = (seq - lastSeq) & 0xFFFF;
                if (delta == 0 || delta >= 32768) {
                    reordered++;
                    return null;
                }
                if (delta > 1) {
                    lost += (delta - 1);
                }
            }
            hasLastNonce = true;
            lastNonce = nonce;
            lastSeq = seq;
            return plain;
        }

        /** Builds a valid encrypted CarPlay mic RTP packet for deterministic unit/simulator tests. */
        public static byte[] encryptPacketForTest(
                byte[] key32,
                long nonce,
                int seq,
                long rtpTs,
                int payloadType,
                byte[] payload) {
            byte[] safePayload = payload != null ? payload : new byte[0];
            byte[] wirePrefix = new byte[12];
            wirePrefix[0] = (byte) 0x80;
            wirePrefix[1] = (byte) (payloadType & 0x7F);
            wirePrefix[2] = (byte) ((seq >>> 8) & 0xFF);
            wirePrefix[3] = (byte) (seq & 0xFF);
            wirePrefix[4] = (byte) ((rtpTs >>> 24) & 0xFF);
            wirePrefix[5] = (byte) ((rtpTs >>> 16) & 0xFF);
            wirePrefix[6] = (byte) ((rtpTs >>> 8) & 0xFF);
            wirePrefix[7] = (byte) (rtpTs & 0xFF);
            // SSRC = 0x4D494301 ("MIC\x01")
            wirePrefix[8] = 0x4D;
            wirePrefix[9] = 0x49;
            wirePrefix[10] = 0x43;
            wirePrefix[11] = 0x01;

            byte[] nonce8 = new byte[8];
            writeUint64Le(nonce8, 0, nonce);
            byte[] nonce12 = new byte[12];
            System.arraycopy(nonce8, 0, nonce12, 4, 8);
            try {
                Cipher cipher = Cipher.getInstance("ChaCha20-Poly1305");
                cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key32, "ChaCha20"), new IvParameterSpec(nonce12));
                cipher.updateAAD(wirePrefix, 4, 8);
                byte[] cipherAndTag = cipher.doFinal(safePayload);
                byte[] out = new byte[12 + cipherAndTag.length + 8];
                System.arraycopy(wirePrefix, 0, out, 0, 12);
                System.arraycopy(cipherAndTag, 0, out, 12, cipherAndTag.length);
                System.arraycopy(nonce8, 0, out, 12 + cipherAndTag.length, 8);
                return out;
            } catch (GeneralSecurityException ex) {
                throw new IllegalStateException("ChaCha20-Poly1305 unavailable", ex);
            }
        }
    }

    /** Energy-based VAD end-of-speech detector and sanitized PCM telemetry accumulator. */
    public static final class SpeechEndDetector {
        public long totalSamples;
        public int peak;
        public double sumSquares;
        public long activeMs;
        public long quietMs;
        public boolean speechStarted;

        /** Processes one mono PCM16-LE frame and returns true once trailing silence completes speech. */
        public boolean onPcm16Frame(byte[] pcmLe, int offset, int len, int sampleRateHz) {
            if (pcmLe == null || offset < 0 || len < 2 || offset + len > pcmLe.length || sampleRateHz <= 0) {
                return false;
            }
            int samples = len / 2;
            double frameSq = 0.0;
            for (int i = 0; i < samples; i++) {
                int lo = pcmLe[offset + i * 2] & 0xFF;
                int hi = pcmLe[offset + i * 2 + 1];
                short s = (short) ((hi << 8) | lo);
                int abs = Math.abs((int) s);
                if (abs > peak) peak = abs;
                double v = s;
                frameSq += v * v;
            }
            totalSamples += samples;
            sumSquares += frameSq;
            double frameRms = Math.sqrt(frameSq / samples);
            long frameMs = Math.max(1L, Math.round((samples * 1000.0) / sampleRateHz));
            if (frameRms >= ACTIVE_SPEECH_RMS_THRESHOLD) {
                activeMs += frameMs;
                quietMs = 0L;
                if (activeMs >= MIN_ACTIVE_SPEECH_MS) {
                    speechStarted = true;
                }
                return false;
            }
            if (speechStarted) {
                quietMs += frameMs;
                return quietMs >= END_SILENCE_MS;
            }
            return false;
        }

        public double overallRms() {
            return totalSamples > 0 ? Math.sqrt(sumSquares / totalSamples) : 0.0;
        }

        public String sanitizedSummary(int rateHz) {
            return String.format(Locale.ROOT,
                "samples=%d rate=%d activeMs=%d quietMs=%d peak=%d rms=%.1f; pcmNotSaved=true",
                totalSamples, rateHz, activeMs, quietMs, peak, overallRms());
        }
    }

    /** Intent extracted from car-microphone speech recognition without persisting transcripts. */
    public static final class VoiceCommandIntent {
        public enum Kind { NAVIGATE, MEDIA_PLAY, MEDIA_PAUSE, MEDIA_NEXT, MEDIA_PREV, ASSISTANT }

        public final Kind kind;
        public final String targetQuery;

        public VoiceCommandIntent(Kind kind, String targetQuery) {
            this.kind = kind;
            this.targetQuery = targetQuery != null ? targetQuery : "";
        }

        public static VoiceCommandIntent parse(String transcript) {
            if (transcript == null) {
                return new VoiceCommandIntent(Kind.ASSISTANT, "");
            }
            String text = transcript.trim();
            if (text.isEmpty()) {
                return new VoiceCommandIntent(Kind.ASSISTANT, "");
            }
            if (text.contains("下一首") || text.contains("下首歌") || text.contains("切歌")) {
                return new VoiceCommandIntent(Kind.MEDIA_NEXT, "");
            }
            if (text.contains("上一首") || text.contains("上首歌")) {
                return new VoiceCommandIntent(Kind.MEDIA_PREV, "");
            }
            if (text.contains("暂停") || text.contains("停止播放") || text.contains("别放了")) {
                return new VoiceCommandIntent(Kind.MEDIA_PAUSE, "");
            }
            if (text.contains("继续播放") || text.contains("播放音乐") || text.contains("放首歌")) {
                return new VoiceCommandIntent(Kind.MEDIA_PLAY, "");
            }
            String[] prefixes = new String[] { "导航到", "导航去", "带我去", "我要去", "去一下", "导航" };
            for (String prefix : prefixes) {
                int idx = text.indexOf(prefix);
                if (idx >= 0) {
                    String dest = text.substring(idx + prefix.length()).replaceAll("^[到去:：,，\\s]+", "").trim();
                    if (!dest.isEmpty()) {
                        return new VoiceCommandIntent(Kind.NAVIGATE, dest);
                    }
                }
            }
            return new VoiceCommandIntent(Kind.ASSISTANT, "");
        }
    }

    private static long readUint64Le(byte[] buf, int off) {
        long v = 0L;
        for (int i = 7; i >= 0; i--) {
            v = (v << 8) | (buf[off + i] & 0xFFL);
        }
        return v;
    }

    private static void writeUint64Le(byte[] buf, int off, long v) {
        for (int i = 0; i < 8; i++) {
            buf[off + i] = (byte) ((v >>> (i * 8)) & 0xFFL);
        }
    }
}
