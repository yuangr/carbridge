// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

/**
 * Supplies the H.264 bitstream that {@link H264VideoStreamer} injects to the head unit.
 *
 * <p>The domain layer only knows this interface, so protocol parsing stays Android-independent.
 * A pure-Java synthetic implementation (the built-in {@link H264VideoStreamer} generator) remains
 * the default fallback; an Android {@code MediaCodec}-backed implementation may be supplied by the
 * application layer when a hardware encoder is available.
 *
 * <p>All byte arrays use the AVCC (length-prefixed) NALU layout expected by the AirPlay video
 * bitstream payload, not Annex-B start codes.
 */
public interface VideoFrameSource {

    /** Human-readable identity for diagnostics, for example "synthetic" or "mediacodec:<name>". */
    String describe();

    /** Configured frame width in pixels, or -1 when unspecified. */
    default int width() { return -1; }

    /** Configured frame height in pixels, or -1 when unspecified. */
    default int height() { return -1; }

    /** Platform-independent factory used to recreate an encoder when GET /info negotiates a new display size. */
    interface Factory {
        VideoFrameSource create(int width, int height);

        default VideoFrameSource create(int width, int height, boolean preferHevc) {
            return create(width, height);
        }
    }

    /**
     * avcC configuration record (ISO/IEC 14496-15) carrying SPS and PPS for the negotiated size.
     * Returns null when the source cannot currently produce a configuration record.
     */
    byte[] codecConfig();

    /** Called after this configuration has been sent to the receiver. */
    default void onCodecConfigSent(byte[] config) {}

    /**
     * One keyframe (IDR) access unit as an ordered list of AVCC length-prefixed NAL units.
     * Returns an empty list when the source cannot currently produce a keyframe.
     */
    java.util.List<byte[]> keyFrameNalUnits();

    /**
     * Non-blocking poll for any additional queued access unit already finished by the encoder
     * (used to drain burst backlogs without incurring another polling wait timeout).
     */
    default java.util.List<byte[]> pollQueuedNalUnits() {
        return java.util.Collections.emptyList();
    }

    /**
     * Silently dequeues and releases finished encoder output buffers while the head unit has
     * temporarily borrowed the main screen (prevents encoder BufferQueue backpressure without
     * allocating payloads or requesting IDR frames).
     */
    default int drainAndDiscardWhilePaused() {
        return 0;
    }

    /**
     * Asks the encoder to emit an IDR for the next access unit.
     *
     * <p>Hardware encoders normally emit IDRs only at their configured interval; when the head unit
     * sends {@code forceKeyFrame} the sender has to request one explicitly. The request is
     * asynchronous, so the next {@link #keyFrameNalUnits()} result may still be a P-frame.
     * The default implementation does nothing (the synthetic generator always produces IDRs).
     */
    default void requestKeyFrame() {}

    /** Requests an encoder sync frame without extending cluster high-FPS boost or triggering GPU readback. */
    default void requestKeyFrameQuiet() {
        requestKeyFrame();
    }

    default boolean reattachClusterOutput() { return false; }

    /** Prepares the source so the very next {@link #keyFrameNalUnits()} call enforces a real IDR without invoking {@link #onStreamReset()}. */
    default void prepareKeyFrameRefresh() {
        requestKeyFrame();
    }

    /** Notifies the source that the active stream is tearing down and a subsequent stream starts fresh. */
    default void onStreamReset() {}

    /** Nominal target video bitrate configured on this source in bps, or {@code <= 0} if unmanaged. */
    default int configuredBitrateBps() { return 0; }

    /** Dynamically adjusts encoder target bitrate in bps during active streaming. */
    default void updateBitrateBps(int bitRateBps) {}

    /** True when the active bitstream/codec config carries HEVC (H.265 / {@code hvc1}) instead of H.264. */
    default boolean isHevc() { return false; }

    /** Releases encoder or native resources. Safe to call more than once. */
    void release();
}
