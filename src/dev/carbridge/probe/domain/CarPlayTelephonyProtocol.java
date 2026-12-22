// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure-Java AirPlay 2 / CarPlay duplex telephony audio protocol ({@code type=100},
 * {@code audioType="telephony"}, Opus 16k/24k or PCM 16k), HKDF-SHA512 output/input key
 * derivation, ChaCha20-Poly1305 RTP packet encryption/decryption, and call-bridge state machine.
 * Zero {@code android.*} dependencies.
 */
public final class CarPlayTelephonyProtocol {

    public static final int STREAM_TYPE_TELEPHONY = 100;
    public static final String AUDIO_TYPE_TELEPHONY = "telephony";
    public static final int RTP_PT_TELEPHONY = 96;
    public static final int RTP_HEADER_BYTES = 12;
    public static final int TAG_BYTES = 16;
    public static final int NONCE_TRAILER_BYTES = 8;
    public static final int COMPRESSION_TYPE_PCM = 1;
    public static final int COMPRESSION_TYPE_OPUS = 8;
    public static final long DEFAULT_CONN_ID_OFFSET = 500L;
    public static final int DEFAULT_TELEPHONY_LATENCY_MS = 100;
    public static final int TELEPHONY_SETUP_AUDIO_LATENCY_MS = 60;

    /** Computes target RTCP Sync playout latency in audio samples for the given sample rate. */
    public static int computeLatencySamples(int sampleRateHz) {
        int rate = sampleRateHz >= 8000 ? sampleRateHz : 16_000;
        return (rate * DEFAULT_TELEPHONY_LATENCY_MS) / 1000;
    }

    /** Builds a 20-byte AirPlay RTCP Sync packet ({@code PT=84}) for telephony downlink clock lock. */
    public static byte[] buildTelephonyRtcpSyncPacket(
            boolean firstSync,
            long rtpTimestampNow,
            long ntpTimestamp64,
            long rtpTimestampNext) {
        return CarPlayAudioStreamer.buildRtcpSyncPacket(
            firstSync, rtpTimestampNow, ntpTimestamp64, rtpTimestampNext);
    }

    private CarPlayTelephonyProtocol() {}

    /** Negotiated duplex telephony stream specification from {@code /info.audioFormats}. */
    public static final class TelephonyStreamSpec {
        public final int streamType;
        public final CarPlayMicProtocol.MicFormat format;

        public TelephonyStreamSpec(int streamType, CarPlayMicProtocol.MicFormat format) {
            this.streamType = streamType;
            this.format = format;
        }

        public int compressionType() {
            return format.opus ? COMPRESSION_TYPE_OPUS : COMPRESSION_TYPE_PCM;
        }

        public String summary() {
            return "type=" + streamType
                + " audioType=" + AUDIO_TYPE_TELEPHONY
                + " format=" + format.name()
                + " mask=0x" + Long.toHexString(format.formatMask)
                + " rate=" + format.sampleRateHz
                + " spf=" + format.samplesPerFrame;
        }
    }

    /**
     * Selects the best symmetric duplex telephony stream format from {@code /info.audioFormats}.
     * Prefers {@code OPUS_16} (16kHz / 320spf — native match to Android PSTN 16kHz), then
     * {@code OPUS_24}, then {@code PCM_16}, then {@code PCM_24}.
     */
    public static TelephonyStreamSpec selectTelephonySpec(List<CarPlayMicProtocol.AudioFormatRow> rows) {
        if (rows == null || rows.isEmpty()) return null;
        CarPlayMicProtocol.MicFormat[] order = new CarPlayMicProtocol.MicFormat[] {
            CarPlayMicProtocol.MicFormat.OPUS_16,
            CarPlayMicProtocol.MicFormat.OPUS_24,
            CarPlayMicProtocol.MicFormat.PCM_16,
            CarPlayMicProtocol.MicFormat.PCM_24
        };
        for (CarPlayMicProtocol.MicFormat fmt : order) {
            for (CarPlayMicProtocol.AudioFormatRow row : rows) {
                if (row == null || row.type != STREAM_TYPE_TELEPHONY) continue;
                if (!AUDIO_TYPE_TELEPHONY.equals(row.audioType)) continue;
                boolean inOk = row.inputFormats > 0L && (row.inputFormats & fmt.formatMask) != 0L;
                boolean outOk = row.outputFormats > 0L && (row.outputFormats & fmt.formatMask) != 0L;
                if (inOk && outOk) {
                    return new TelephonyStreamSpec(STREAM_TYPE_TELEPHONY, fmt);
                }
            }
        }
        return null;
    }

    /** Builds an AirPlay 2 {@code SETUP /1} binary plist requesting a duplex telephony stream. */
    public static byte[] buildTelephonySetupPlist(
            TelephonyStreamSpec spec,
            long streamConnectionId,
            int localDataPort,
            int localControlPort) {
        if (spec == null || spec.format == null) {
            throw new IllegalArgumentException("TelephonyStreamSpec must not be null");
        }
        long connId = streamConnectionId != 0L ? streamConnectionId : 501L;
        Map<String, Object> stream = new LinkedHashMap<>();
        stream.put("type", spec.streamType);
        stream.put("streamConnectionID", connId);
        stream.put("audioFormat", spec.format.formatMask);
        stream.put("audioType", AUDIO_TYPE_TELEPHONY);
        stream.put("ct", spec.compressionType());
        stream.put("spf", spec.format.samplesPerFrame);
        stream.put("sr", spec.format.sampleRateHz);
        stream.put("input", Boolean.TRUE);
        stream.put("audioLatencyMs", TELEPHONY_SETUP_AUDIO_LATENCY_MS);
        stream.put("dataPort", Math.max(0, localDataPort));
        if (localControlPort > 0) {
            stream.put("controlPort", localControlPort);
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("streams", Collections.singletonList(stream));
        return BinaryPlistWriter.write(root);
    }

    /** Builds an AirPlay 2 {@code TEARDOWN /1} binary plist for an active telephony stream. */
    public static byte[] buildTelephonyTeardownPlist(long streamConnectionId) {
        Map<String, Object> stream = new LinkedHashMap<>();
        stream.put("type", STREAM_TYPE_TELEPHONY);
        stream.put("streamConnectionID", streamConnectionId);
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("streams", Collections.singletonList(stream));
        return BinaryPlistWriter.write(root);
    }

    /** Derives the 32-byte ChaCha20-Poly1305 downlink output key (phone -> head unit speaker). */
    public static byte[] deriveDownlinkOutputKey(byte[] hapSharedKey, long streamConnectionId)
            throws GeneralSecurityException {
        if (hapSharedKey == null || hapSharedKey.length < 32) {
            throw new IllegalArgumentException("hapSharedKey must be at least 32 bytes");
        }
        long connId = streamConnectionId != 0L ? streamConnectionId : 1L;
        byte[] salt = ("DataStream-Salt" + connId).getBytes(StandardCharsets.US_ASCII);
        byte[] info = "DataStream-Output-Encryption-Key".getBytes(StandardCharsets.US_ASCII);
        return HapCrypto.hkdfSha512(hapSharedKey, salt, info, 32);
    }

    /** Derives the 32-byte ChaCha20-Poly1305 uplink input key (head unit mic -> phone). */
    public static byte[] deriveUplinkInputKey(byte[] hapSharedKey, long streamConnectionId)
            throws GeneralSecurityException {
        return CarPlayMicProtocol.deriveInputKey(hapSharedKey, streamConnectionId);
    }

    /**
     * Encrypts a single downlink telephony RTP packet with ChaCha20-Poly1305 AEAD:
     * {@code [12B RTP header (AAD)][ciphertext][16B Poly1305 tag][8B LE nonce trailer]}.
     */
    public static byte[] encryptRtpPacket(
            byte[] outputKey,
            int seq,
            long rtpTimestamp,
            long ssrc,
            boolean marker,
            byte[] payload,
            long nonceCounter) throws GeneralSecurityException {
        if (outputKey == null || outputKey.length != 32) {
            throw new IllegalArgumentException("outputKey must be 32 bytes");
        }
        byte[] plain = payload != null ? payload : new byte[0];
        byte[] rtpHeader = new byte[RTP_HEADER_BYTES];
        rtpHeader[0] = (byte) 0x80; // V=2
        rtpHeader[1] = (byte) ((marker ? 0x80 : 0x00) | (RTP_PT_TELEPHONY & 0x7F));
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

        byte[] nonce12 = new byte[12];
        for (int i = 0; i < NONCE_TRAILER_BYTES; i++) {
            nonce12[4 + i] = (byte) ((nonceCounter >>> (8 * i)) & 0xFF);
        }

        Cipher cipher = Cipher.getInstance("ChaCha20-Poly1305");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(outputKey, "ChaCha20"), new IvParameterSpec(nonce12));
        cipher.updateAAD(rtpHeader, 4, 8);
        byte[] ctWithTag = cipher.doFinal(plain);

        byte[] wire = new byte[RTP_HEADER_BYTES + ctWithTag.length + NONCE_TRAILER_BYTES];
        System.arraycopy(rtpHeader, 0, wire, 0, RTP_HEADER_BYTES);
        System.arraycopy(ctWithTag, 0, wire, RTP_HEADER_BYTES, ctWithTag.length);
        System.arraycopy(nonce12, 4, wire, RTP_HEADER_BYTES + ctWithTag.length, NONCE_TRAILER_BYTES);
        return wire;
    }

    /**
     * Stateful ChaCha20-Poly1305 downlink telephony RTP encryptor reusing a single {@link Cipher}
     * instance to avoid per-packet JCA provider lookups on the 20 ms real-time audio loop.
     */
    public static final class RtpEncryptor {
        private final SecretKeySpec keySpec;
        private Cipher reusableCipher;

        public RtpEncryptor(byte[] outputKey) {
            if (outputKey == null || outputKey.length != 32) {
                throw new IllegalArgumentException("outputKey must be 32 bytes");
            }
            this.keySpec = new SecretKeySpec(outputKey.clone(), "ChaCha20");
            this.reusableCipher = CarPlayAudioStreamer.createReusableCipherOrNull();
        }

        public byte[] encryptPacket(
                int seq,
                long rtpTimestamp,
                long ssrc,
                boolean marker,
                byte[] payload,
                long nonceCounter) throws GeneralSecurityException {
            byte[] plain = payload != null ? payload : new byte[0];
            byte[] rtpHeader = new byte[RTP_HEADER_BYTES];
            rtpHeader[0] = (byte) 0x80; // V=2
            rtpHeader[1] = (byte) ((marker ? 0x80 : 0x00) | (RTP_PT_TELEPHONY & 0x7F));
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

            byte[] nonce12 = new byte[12];
            for (int i = 0; i < NONCE_TRAILER_BYTES; i++) {
                nonce12[4 + i] = (byte) ((nonceCounter >>> (8 * i)) & 0xFF);
            }
            IvParameterSpec iv = new IvParameterSpec(nonce12);
            Cipher cipher = reusableCipher;
            boolean usingCached = (cipher != null);
            if (cipher == null) {
                cipher = Cipher.getInstance("ChaCha20-Poly1305");
            }
            try {
                cipher.init(Cipher.ENCRYPT_MODE, keySpec, iv);
            } catch (GeneralSecurityException | RuntimeException ex) {
                if (!usingCached) {
                    throw ex;
                }
                reusableCipher = null;
                cipher = Cipher.getInstance("ChaCha20-Poly1305");
                cipher.init(Cipher.ENCRYPT_MODE, keySpec, iv);
            }
            final byte[] ctWithTag;
            try {
                cipher.updateAAD(rtpHeader, 4, 8);
                ctWithTag = cipher.doFinal(plain);
            } catch (GeneralSecurityException | RuntimeException ex) {
                if (usingCached) {
                    reusableCipher = null;
                }
                throw ex;
            }

            byte[] wire = new byte[RTP_HEADER_BYTES + ctWithTag.length + NONCE_TRAILER_BYTES];
            System.arraycopy(rtpHeader, 0, wire, 0, RTP_HEADER_BYTES);
            System.arraycopy(ctWithTag, 0, wire, RTP_HEADER_BYTES, ctWithTag.length);
            System.arraycopy(nonce12, 4, wire, RTP_HEADER_BYTES + ctWithTag.length, NONCE_TRAILER_BYTES);
            return wire;
        }
    }

    /** Decrypts an inbound uplink telephony RTP packet using ChaCha20-Poly1305 AEAD. */
    public static byte[] decryptRtpPacket(byte[] inputKey, byte[] packet, int length) {
        if (inputKey == null || inputKey.length != 32 || packet == null || length <= 0) {
            return null;
        }
        return new CarPlayMicProtocol.RtpDecryptor(inputKey).decryptPacket(packet, length);
    }

    /** Lifecycle state of a CarPlay duplex telephony bridge session. */
    public enum CallState {
        IDLE,
        SETTING_UP,
        ACTIVE,
        TEARING_DOWN
    }

    /**
     * Thread-safe state machine guarding telephony stream transitions so duplicate RTSP SETUPs
     * are prevented and any failed/ended call cleanly falls back to native Bluetooth HFP.
     */
    public static final class CallBridgeStateMachine {
        private CallState state = CallState.IDLE;

        public synchronized CallState state() {
            return state;
        }

        public synchronized boolean onCallActive() {
            if (state != CallState.IDLE) return false;
            state = CallState.SETTING_UP;
            return true;
        }

        public synchronized boolean onSetupSucceeded() {
            if (state != CallState.SETTING_UP) return false;
            state = CallState.ACTIVE;
            return true;
        }

        public synchronized boolean onSetupFailed() {
            if (state == CallState.IDLE) return false;
            state = CallState.IDLE;
            return true;
        }

        public synchronized boolean onCallEnded() {
            if (state == CallState.IDLE || state == CallState.TEARING_DOWN) return false;
            state = CallState.TEARING_DOWN;
            return true;
        }

        public synchronized void onTeardownComplete() {
            state = CallState.IDLE;
        }
    }

    /**
     * Returns whether UID 2000 PSTN call bridging should force {@code AudioManager.MODE_CALL_REDIRECT}
     * (mode 5) to mute both local earpiece and local microphone.
     *
     * <p>Samsung Galaxy S-series Qualcomm Audio HAL firmware accepts {@code TYPE_TELEPHONY}
     * uplink {@code AudioTrack} writes at 16 kHz but silently drops them before the cellular modem
     * TX mixer; forcing {@code MODE_CALL_REDIRECT} on Samsung therefore silences the phone's own
     * microphone while dropping car-mic uplink, breaking two-way conversation. Keeping
     * {@code MODE_IN_CALL} and minimizing earpiece volume preserves full two-way voice while
     * streaming caller downlink through the head unit speakers.
     */
    public static boolean shouldUseCallRedirectMode(String manufacturer) {
        if (manufacturer == null) {
            return true;
        }
        String norm = manufacturer.trim().toLowerCase(java.util.Locale.ROOT);
        return !norm.contains("samsung");
    }

    /**
     * Returns whether PSTN bridging should enter {@code AudioManager.MODE_CALL_REDIRECT} (mode 5)
     * given both OEM manufacturer and Android API level.
     *
     * <p>On Android 14+ (API 34+), Samsung and AOSP devices support building PSTN uplink/downlink
     * endpoints with explicit {@code USAGE_CALL_ASSISTANT} + {@code CALL_REDIRECT_PSTN} +
     * {@code TYPE_TELEPHONY} + start-threshold prefill, where {@code MODE_CALL_REDIRECT} isolates
     * the phone's physical mic via AudioPolicy without triggering {@code setMicrophoneMute(true)}.
     */
    public static boolean shouldUseCallRedirectModeForApi(String manufacturer, int sdkInt) {
        if (sdkInt >= 34) {
            return true;
        }
        return shouldUseCallRedirectMode(manufacturer);
    }

    /**
     * Computes uplink start-threshold silence prefill length (in audio frames) bounded to buffer
     * capacity and a 300ms startup budget so streaming {@code TYPE_TELEPHONY} tracks begin draining.
     */
    public static int computeUplinkPrimeFrames(
            int sampleRateHz,
            int startThresholdFrames,
            int bufferFrames) {
        int rate = Math.max(8000, sampleRateHz);
        int minFrame = rate / 50;
        int budget = (rate * 300) / 1000;
        int minPrime = Math.max(minFrame, startThresholdFrames);
        int cap = bufferFrames > 0 ? Math.min(bufferFrames, budget) : budget;
        return Math.max(minFrame, Math.min(minPrime, cap));
    }

    /**
     * Computes uplink {@code AudioTrack} buffer size in bytes (~240 ms PCM16 mono headroom) to
     * absorb Wi-Fi jitter bursts and reduce {@code AudioOut_4D} underruns without altering route
     * selection or {@link #computeUplinkPrimeFrames}.
     */
    public static int computeUplinkBufferBytes(int sampleRateHz, int minAudioTrackBufferBytes) {
        int rate = Math.max(8000, sampleRateHz);
        int targetBytes = (rate / 50) * 2 * 12;
        return Math.max(Math.max(0, minAudioTrackBufferBytes), targetBytes);
    }
}
