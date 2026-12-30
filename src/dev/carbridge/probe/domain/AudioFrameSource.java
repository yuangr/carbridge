// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

/**
 * Pure Java abstraction for an encoded AAC-LC CarPlay audio source (for example Android
 * {@code AudioPlaybackCapture} + hardware AAC {@code MediaCodec}). Zero {@code android.*} imports.
 */
public interface AudioFrameSource {

    int sampleRate();

    int channelCount();

    int samplesPerFrame();

    /** CarPlay audio stream type ({@code 102} MainHighAudio by default, {@code 101} AltAudio for nav). */
    default int streamType() {
        return CarPlayAudioStreamer.STREAM_TYPE_MAIN_HIGH_AUDIO;
    }

    /** Human-readable codec tag for non-PII stream telemetry ({@code AAC-LC} or {@code OPUS}). */
    default String codecLabel() {
        return "AAC-LC";
    }

    /**
     * Returns and clears the count of encoded frames dropped by the producer queue since the last
     * call, so callers can keep RTP timestamps and NTP clocks synchronized across buffer overflows.
     */
    default long drainDroppedFrameCount() {
        return 0L;
    }

    /**
     * Blocks up to {@code timeoutMs} and returns one raw AAC-LC access unit (without ADTS header),
     * or {@code null} when no frame is ready yet.
     */
    byte[] nextAacFrame(long timeoutMs);

    String describe();

    /** Requests a short smooth fade-in on the next captured PCM chunk (e.g. after stall recovery). */
    default void requestRecoveryFadeIn() {}

    /**
     * Monotonic capture timestamp ({@link System#nanoTime()} base) of the frame most recently
     * returned by {@link #nextAacFrame(long)}, or {@code 0} when unavailable.
     */
    default long lastFrameCaptureNanoTime() {
        return 0L;
    }

    /** Optional windowed PCM level summary (non-PII telemetry only) drained on pump log ticks. */
    default String drainLevelSummary() {
        return null;
    }

    void release();

    /** Releases capture/codec resources for an in-session telephony handoff without sending disconnect media pause. */
    default void releaseForTelephonyHandoff() {
        release();
    }

    /** Releases local codec/pipe for a 102 <-> 100 hot-swap while keeping daemon REMOTE_SUBMIX alive. */
    default void releaseForHotSwap() {
        releaseForTelephonyHandoff();
    }

    /** Factory creating per-session audio capture sources after CarPlay video/audio negotiation. */
    interface Factory {
        AudioFrameSource create(ProbeSession.Log log);

        /** Optional format-aware factory overload (e.g. {@code type=101} Opus 48kHz vs AAC-LC). */
        default AudioFrameSource create(ProbeSession.Log log, long audioFormatMask) {
            return create(log);
        }
    }
}
