// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

/**
 * Keeps one session on exactly one H.264 bitstream.
 *
 * <p>The stream probes previously fell back to the synthetic generator per frame. When a platform
 * encoder was attached but briefly produced nothing, synthetic slices (with their own SPS/PPS) were
 * interleaved into the same stream. A decoder cannot follow two SPS/PPS sets inside one session, so
 * that per-frame mixing is a real defect rather than a safety net.
 *
 * <p>This selector makes the choice sticky: it starts on the supplied primary source and only
 * switches once, permanently, after {@link #STALL_LIMIT} consecutive keyframe requests produced
 * nothing. The switch is logged so a device log shows which bitstream the head unit actually saw.
 *
 * <p>Instances are called from the event-channel thread and the video pump thread at the same time,
 * so state is held in atomics and the switch is guarded by a compare-and-set (exactly one log line).
 *
 * <p>Ownership of the primary source stays with the caller; {@link #release()} does not close it.
 */
public final class VideoStreamSelector implements VideoFrameSource {

    /** Consecutive empty keyframe results tolerated before switching to the synthetic stream. */
    public static final int STALL_LIMIT = 20;

    private final VideoFrameSource primary;
    private final VideoFrameSource synthetic;
    private final ProbeSession.Log log;

    private final java.util.concurrent.atomic.AtomicInteger consecutiveEmpty =
        new java.util.concurrent.atomic.AtomicInteger(0);
    private final java.util.concurrent.atomic.AtomicBoolean usingSynthetic =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    private volatile byte[] transmittedCodecConfig;
    private final java.util.concurrent.atomic.AtomicBoolean fallbackBlockedLogged =
        new java.util.concurrent.atomic.AtomicBoolean(false);

    /**
     * @param primary platform source, or null to use the synthetic stream from the start
     */
    public VideoStreamSelector(VideoFrameSource primary, int width, int height, ProbeSession.Log log) {
        this.primary = primary;
        this.synthetic = H264VideoStreamer.syntheticSource(width, height);
        this.log = log;
        this.usingSynthetic.set(primary == null);
    }

    /** True once this selector serves the synthetic generator instead of the primary source. */
    public boolean usingSynthetic() {
        return usingSynthetic.get();
    }

    /** Number of consecutive empty keyframe results seen so far. */
    public int consecutiveEmptyResults() {
        return consecutiveEmpty.get();
    }

    @Override
    public String describe() {
        return usingSynthetic.get() ? synthetic.describe() + "(fallback)" : primary.describe();
    }

    @Override
    public byte[] codecConfig() {
        return usingSynthetic.get() ? synthetic.codecConfig() : primary.codecConfig();
    }

    @Override
    public void onCodecConfigSent(byte[] config) {
        if (config != null) transmittedCodecConfig = config.clone();
    }

    @Override
    public java.util.List<byte[]> keyFrameNalUnits() {
        if (usingSynthetic.get()) return synthetic.keyFrameNalUnits();

        java.util.List<byte[]> nals = primary.keyFrameNalUnits();
        if (nals != null && !nals.isEmpty()) {
            consecutiveEmpty.set(0);
            return nals;
        }

        int empty = consecutiveEmpty.incrementAndGet();
        if (empty >= STALL_LIMIT && !usingSynthetic.get()) {
            byte[] activeConfig = transmittedCodecConfig;
            byte[] fallbackConfig = synthetic.codecConfig();
            if (activeConfig != null && !java.util.Arrays.equals(activeConfig, fallbackConfig)) {
                if (fallbackBlockedLogged.compareAndSet(false, true) && log != null) {
                    log.event("VIDEO_SOURCE_FALLBACK_BLOCKED", "合成帧源的 codec config 与已发送配置不同；保持当前码流，避免在同一视频连接混用参数集");
                }
                return java.util.Collections.emptyList();
            }
        }
        if (empty >= STALL_LIMIT && usingSynthetic.compareAndSet(false, true)) {
            String previous = primary.describe();
            if (log != null) {
                log.event("VIDEO_SOURCE_FALLBACK", "主帧源连续 " + empty + " 次未产出关键帧 (source=" + previous
                    + ")，本会话切换为纯 Java 合成 H.264；同一会话不混用两种码流");
            }
            return synthetic.keyFrameNalUnits();
        }
        return java.util.Collections.emptyList();
    }

    @Override
    public java.util.List<byte[]> pollQueuedNalUnits() {
        if (usingSynthetic.get() || primary == null) {
            return java.util.Collections.emptyList();
        }
        return primary.pollQueuedNalUnits();
    }

    @Override
    public boolean isHevc() {
        return !usingSynthetic.get() && primary != null && primary.isHevc();
    }

    @Override
    public int configuredBitrateBps() {
        return (!usingSynthetic.get() && primary != null) ? primary.configuredBitrateBps() : 0;
    }

    @Override
    public void updateBitrateBps(int bitRateBps) {
        if (!usingSynthetic.get() && primary != null) {
            primary.updateBitrateBps(bitRateBps);
        }
    }

    /** No-op: the primary source is released by whoever created it. */
    @Override
    public void release() {}

    /** Forwards a keyframe request to whichever source currently serves this session. */
    @Override
    public void requestKeyFrame() {
        (usingSynthetic.get() ? synthetic : primary).requestKeyFrame();
    }

    /** Notifies the active platform source that the stream is resetting for a subsequent re-entry. */
    @Override
    public void onStreamReset() {
        if (!usingSynthetic.get() && primary != null) {
            primary.onStreamReset();
        }
    }
}
