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

    /** Optional windowed PCM level summary (non-PII telemetry only) drained on pump log ticks. */
    default String drainLevelSummary() {
        return null;
    }

    void release();

    /** Factory creating per-session audio capture sources after CarPlay video/audio negotiation. */
    interface Factory {
        AudioFrameSource create(ProbeSession.Log log);
    }
}
