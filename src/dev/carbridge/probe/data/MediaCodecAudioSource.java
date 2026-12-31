// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.os.ParcelFileDescriptor;

import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import dev.carbridge.probe.domain.AudioFrameSource;
import dev.carbridge.probe.domain.AudioPcmProcessor;
import dev.carbridge.probe.domain.CarPlayAudioStreamer;
import dev.carbridge.probe.domain.DaemonRecoveryPolicy;
import dev.carbridge.probe.domain.ProbeSession;
import dev.carbridge.probe.domain.RtspRunState;
import dev.carbridge.probe.domain.StreamSetupProbe;

/**
 * Captures internal app playback audio (music, navigation prompts) from the active
 * {@link MediaProjection} via {@link AudioPlaybackCaptureConfiguration} and encodes raw 48kHz
 * stereo AAC-LC access units using Android's platform {@link MediaCodec}.
 *
 * <p>A single dedicated capture thread owns all {@link MediaCodec} input/output operations and
 * publishes encoded access units into a lock-free bounded queue so network backpressure or
 * consumer polling never stalls {@link AudioRecord} reads.
 */
public final class MediaCodecAudioSource implements AudioFrameSource {

    public static final int SAMPLE_RATE = 48_000;
    public static final int CHANNEL_COUNT = 2;
    public static final int SAMPLES_PER_FRAME = CarPlayAudioStreamer.SAMPLES_PER_FRAME;
    private static final int BIT_RATE = 192_000;
    private static final int OPUS_NAV_BIT_RATE = 64_000;
    private static final int FRAME_PCM_BYTES = SAMPLES_PER_FRAME * CHANNEL_COUNT * 2;
    private static final int ENCODED_QUEUE_CAPACITY = 8;
    private static final String MIME = "audio/mp4a-latm";

    private final AudioRecord audioRecord;
    private volatile ParcelFileDescriptor daemonAudioPfd;
    private volatile InputStream daemonAudioStream;
    private final boolean daemonPipeMode;
    private final boolean exclusiveDaemonMode;
    private final boolean navAudioMode;
    private final boolean opusMode;
    private final int streamType;
    private final int encodeSampleRate;
    private final int encodeChannels;
    private final int encodeSamplesPerFrame;
    private final int captureFramePcmBytes;
    private final AudioPcmProcessor.NavAudioSilenceGate navSilenceGate;
    private final MediaCodec codec;
    private static final long STALE_ENCODED_FRAME_AGE_NS = 130_000_000L;

    private static final class EncodedFrame {
        final byte[] payload;
        final long captureNanoTime;

        EncodedFrame(byte[] payload, long captureNanoTime) {
            this.payload = payload;
            this.captureNanoTime = captureNanoTime;
        }
    }

    private final ProbeSession.Log log;
    private final MediaCodec.BufferInfo outInfo = new MediaCodec.BufferInfo();
    private final ArrayBlockingQueue<EncodedFrame> encodedQueue = new ArrayBlockingQueue<>(ENCODED_QUEUE_CAPACITY);
    private final AtomicBoolean codecReleased = new AtomicBoolean(false);
    private final AtomicLong droppedFrames = new AtomicLong(0L);
    private final AudioPcmProcessor.LevelWindow levelWindow = new AudioPcmProcessor.LevelWindow();
    private final AtomicBoolean pendingFadeIn = new AtomicBoolean(false);
    private final int boundSessionGeneration;
    private volatile boolean released;
    private volatile long lastInputCaptureNanoTime = 0L;
    private volatile long lastFrameCaptureNanoTime = 0L;
    private Thread feederThread;

    private MediaCodecAudioSource(
            AudioRecord audioRecord,
            ParcelFileDescriptor daemonAudioPfd,
            InputStream daemonAudioStream,
            MediaCodec codec,
            ProbeSession.Log log,
            boolean navAudioMode,
            boolean opusMode,
            int streamType,
            int encodeSampleRate,
            int encodeChannels,
            int encodeSamplesPerFrame) {
        this.audioRecord = audioRecord;
        this.daemonAudioPfd = daemonAudioPfd;
        this.daemonAudioStream = daemonAudioStream;
        this.daemonPipeMode = (daemonAudioStream != null);
        this.exclusiveDaemonMode = this.daemonPipeMode && !navAudioMode;
        this.navAudioMode = navAudioMode;
        this.opusMode = opusMode;
        this.streamType = streamType;
        this.encodeSampleRate = Math.max(8000, encodeSampleRate);
        this.encodeChannels = Math.max(1, encodeChannels);
        this.encodeSamplesPerFrame = Math.max(1, encodeSamplesPerFrame);
        int captureSamples = (this.encodeSampleRate == SAMPLE_RATE)
            ? this.encodeSamplesPerFrame
            : (int) Math.max(1L, Math.round(((long) this.encodeSamplesPerFrame * SAMPLE_RATE) / (double) this.encodeSampleRate));
        this.captureFramePcmBytes = captureSamples * CHANNEL_COUNT * 2;
        this.navSilenceGate = navAudioMode
            ? new AudioPcmProcessor.NavAudioSilenceGate(
                AudioPcmProcessor.NavAudioSilenceGate.DEFAULT_RMS_THRESHOLD_DBFS, 600L)
            : null;
        this.codec = codec;
        this.log = log;
        this.boundSessionGeneration = CarDisplayController.currentSessionGeneration();
    }

    /**
     * Best-effort factory for experimental independent navigation audio ({@code type=101}).
     * Defaults to {@code OPUS/48000/1 (0x40000000)} matching BMW MGU.
     */
    public static AudioFrameSource createNavAudioSource(ProbeSession.Log log) {
        return createNavAudioSource(log, CarPlayAudioStreamer.AUDIO_FORMAT_OPUS_48K_MONO);
    }

    /**
     * Best-effort factory for experimental independent navigation audio ({@code type=101}) matching
     * the negotiated head-unit {@code audioOutputFormats} mask ({@code OPUS/48000/1} or
     * {@code AAC-LC/48000/2}). Returns {@code null} cleanly without registering {@code AudioPolicy}
     * when the format is unsupported, encoder creation fails, or the ROM denies capture.
     */
    public static AudioFrameSource createNavAudioSource(ProbeSession.Log log, long audioFormatMask) {
        if (!CarDisplayController.isDaemonConnected()) {
            return null;
        }
        CarPlayAudioStreamer.NavAudioFormatSpec spec =
            CarPlayAudioStreamer.resolveNavAudioSpec(audioFormatMask);
        if (spec == null) {
            if (log != null) {
                log.event("AUDIO_NAV_UNSUPPORTED_FORMAT", "mask=0x" + Long.toHexString(audioFormatMask));
            }
            return null;
        }
        MediaCodec encoder = null;
        ParcelFileDescriptor pfd = null;
        FileInputStream fis = null;
        try {
            encoder = spec.opus
                ? createConfiguredOpusEncoder(spec.sampleRateHz, spec.channelCount)
                : createConfiguredAacEncoder();
            pfd = CarDisplayController.startNavAudioCapture(SAMPLE_RATE, CHANNEL_COUNT, log);
            if (pfd == null) {
                try { encoder.stop(); } catch (Throwable ignored) {}
                try { encoder.release(); } catch (Throwable ignored) {}
                return null;
            }
            fis = new FileInputStream(pfd.getFileDescriptor());
            MediaCodecAudioSource source = new MediaCodecAudioSource(
                null, pfd, fis, encoder, log, true, spec.opus,
                CarPlayAudioStreamer.STREAM_TYPE_ALT_AUDIO,
                spec.sampleRateHz, spec.channelCount, spec.samplesPerFrame);
            source.startFeeder();
            if (log != null) {
                log.event("AUDIO_NAV_CAPTURE_READY",
                    "mode=daemon_audiopolicy_nav rate=" + spec.sampleRateHz
                        + " ch=" + spec.channelCount
                        + " codec=" + (spec.opus ? "opus" : "aac-lc")
                        + " spf=" + spec.samplesPerFrame
                        + " bitrate=" + (spec.opus ? OPUS_NAV_BIT_RATE : BIT_RATE));
            }
            return source;
        } catch (Throwable t) {
            if (log != null) {
                log.event("AUDIO_NAV_ENCODER_FAILED",
                    "codec=" + (spec.opus ? "opus" : "aac-lc") + " class=" + t.getClass().getSimpleName());
            }
            if (fis != null) { try { fis.close(); } catch (Throwable ignored) {} }
            if (pfd != null) {
                try { pfd.close(); } catch (Throwable ignored) {}
                CarDisplayController.stopNavAudioCapture();
            }
            if (encoder != null) {
                try { encoder.stop(); } catch (Throwable ignored) {}
                try { encoder.release(); } catch (Throwable ignored) {}
            }
            return null;
        }
    }

    /**
     * Creates a synthesized incoming-call ringtone {@link AudioFrameSource} encoded as
     * {@code OPUS/48000/1} for CarPlay {@code type=100 audioType=alert}. Does not capture mic or
     * phone speakers and works reliably even when {@code REMOTE_SUBMIX} excludes {@code STREAM_RING}.
     */
    public static AudioFrameSource createSynthesizedRingtoneOpusSource(ProbeSession.Log log) {
        final int rate = 48_000;
        final int spf = CarPlayAudioStreamer.OPUS_48K_SAMPLES_PER_FRAME;
        final int frameBytes = spf * 2;
        MediaCodec encoder = null;
        try {
            encoder = createConfiguredOpusEncoder(rate, 1);
            final MediaCodec fEncoder = encoder;
            final ArrayBlockingQueue<byte[]> q = new ArrayBlockingQueue<>(4);
            final AtomicBoolean stop = new AtomicBoolean(false);
            final AtomicBoolean codecClosed = new AtomicBoolean(false);
            final AtomicLong lastCapNs = new AtomicLong(0L);
            final Thread synth = new Thread(() -> {
                byte[] pcm = new byte[frameBytes];
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                long frameIdx = 0L;
                long ptsUs = 0L;
                final long startNs = System.nanoTime();
                long slot = 0L;
                try {
                    while (!stop.get()) {
                        long targetNs = startNs + (slot * spf * 1_000_000_000L) / rate;
                        long waitNs = targetNs - System.nanoTime();
                        if (waitNs > 1_000_000L) {
                            Thread.sleep(waitNs / 1_000_000L, (int) (waitNs % 1_000_000L));
                        }
                        if (stop.get()) break;
                        CarPlayAudioStreamer.generateAlertRingtonePcm16Le(pcm, frameIdx, rate);
                        frameIdx += spf;
                        slot++;
                        lastCapNs.set(System.nanoTime());
                        int inIdx = fEncoder.dequeueInputBuffer(10_000L);
                        if (inIdx >= 0) {
                            ByteBuffer inBuf = fEncoder.getInputBuffer(inIdx);
                            if (inBuf != null) {
                                inBuf.clear();
                                inBuf.put(pcm, 0, frameBytes);
                                fEncoder.queueInputBuffer(inIdx, 0, frameBytes, ptsUs, 0);
                                ptsUs += (spf * 1_000_000L) / rate;
                            } else {
                                fEncoder.queueInputBuffer(inIdx, 0, 0, 0L, 0);
                            }
                        }
                        while (!stop.get()) {
                            int outIdx = fEncoder.dequeueOutputBuffer(info, 0L);
                            if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) break;
                            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue;
                            if (outIdx < 0) break;
                            ByteBuffer outBuf = fEncoder.getOutputBuffer(outIdx);
                            byte[] raw = null;
                            if (outBuf != null && info.size > 0
                                    && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                raw = new byte[info.size];
                                outBuf.position(info.offset);
                                outBuf.limit(info.offset + info.size);
                                outBuf.get(raw);
                            }
                            fEncoder.releaseOutputBuffer(outIdx, false);
                            if (raw != null && raw.length > 0 && !q.offer(raw)) {
                                q.poll();
                                q.offer(raw);
                            }
                        }
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                } catch (Throwable t) {
                    if (log != null && !stop.get()) {
                        log.event("AUDIO_ALERT_SYNTH_WARN", "class=" + t.getClass().getSimpleName());
                    }
                } finally {
                    if (codecClosed.compareAndSet(false, true)) {
                        try { fEncoder.stop(); } catch (Throwable ignored) {}
                        try { fEncoder.release(); } catch (Throwable ignored) {}
                    }
                }
            }, "CarPlay-Alert-Ringtone");
            synth.setDaemon(true);
            synth.start();
            return new AudioFrameSource() {
                @Override public int sampleRate() { return rate; }
                @Override public int channelCount() { return 1; }
                @Override public int samplesPerFrame() { return spf; }
                @Override public int streamType() { return CarPlayAudioStreamer.STREAM_TYPE_MAIN_AUDIO; }
                @Override public String codecLabel() { return "OPUS"; }
                @Override public long lastFrameCaptureNanoTime() { return lastCapNs.get(); }
                @Override public String describe() { return "synthesized-alert:opus-48k-mono"; }
                @Override
                public byte[] nextAacFrame(long timeoutMs) {
                    if (stop.get()) return null;
                    try {
                        return q.poll(Math.max(1L, timeoutMs), TimeUnit.MILLISECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return null;
                    }
                }
                @Override
                public void release() {
                    if (stop.compareAndSet(false, true)) {
                        synth.interrupt();
                        q.clear();
                    }
                }
                @Override public void releaseForTelephonyHandoff() { release(); }
            };
        } catch (Throwable t) {
            if (encoder != null) {
                try { encoder.stop(); } catch (Throwable ignored) {}
                try { encoder.release(); } catch (Throwable ignored) {}
            }
            if (log != null) {
                log.event("AUDIO_ALERT_ENCODER_FAILED", "class=" + t.getClass().getSimpleName());
            }
            return null;
        }
    }

    private static MediaCodec createConfiguredOpusEncoder(int sampleRate, int channels) throws Exception {
        MediaCodec encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS);
        MediaFormat fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, sampleRate, channels);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, OPUS_NAV_BIT_RATE);
        fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, Math.max(4096, CarPlayAudioStreamer.OPUS_48K_SAMPLES_PER_FRAME * channels * 4));
        encoder.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        encoder.start();
        return encoder;
    }

    private static MediaCodec createConfiguredAacEncoder() throws Exception {
        MediaCodec encoder = MediaCodec.createEncoderByType(MIME);
        MediaFormat fmt = MediaFormat.createAudioFormat(MIME, SAMPLE_RATE, CHANNEL_COUNT);
        fmt.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE);
        fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, FRAME_PCM_BYTES * 2);
        encoder.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        encoder.start();
        return encoder;
    }

    /**
     * Best-effort factory: prefers exclusive UID 2000 {@code REMOTE_SUBMIX} capture via
     * {@link CarDisplayController} (muting phone speakers while routing audio solely to CarPlay),
     * falling back to {@link MediaProjection} playback capture when daemon is offline.
     */
    public static AudioFrameSource create(ProbeSession.Log log) {
        return createForFormat(log, CarPlayAudioStreamer.AUDIO_FORMAT_AAC_LC_48K_STEREO);
    }

    /**
     * Format-aware main audio factory supporting both {@code MainHighAudio (type=102, AAC-LC 48kHz stereo)}
     * and opt-in low-latency {@code MainAudio (type=100, Opus 24k/16k/48k mono)}.
     */
    public static AudioFrameSource createForFormat(ProbeSession.Log log, long audioFormatMask) {
        CarPlayAudioStreamer.NavAudioFormatSpec lowLatencySpec =
            (audioFormatMask != 0L && audioFormatMask != CarPlayAudioStreamer.AUDIO_FORMAT_AAC_LC_48K_STEREO)
                ? CarPlayAudioStreamer.resolveLowLatencyMainAudioSpec(audioFormatMask)
                : null;
        boolean useOpus = (lowLatencySpec != null);
        int targetStreamType = useOpus
            ? CarPlayAudioStreamer.STREAM_TYPE_MAIN_AUDIO
            : CarPlayAudioStreamer.STREAM_TYPE_MAIN_HIGH_AUDIO;
        int targetRate = useOpus ? lowLatencySpec.sampleRateHz : SAMPLE_RATE;
        int targetCh = useOpus ? lowLatencySpec.channelCount : CHANNEL_COUNT;
        int targetSpf = useOpus ? lowLatencySpec.samplesPerFrame : SAMPLES_PER_FRAME;
        String codecTag = useOpus ? "opus" : "aac-lc";
        int targetBitrate = useOpus ? OPUS_NAV_BIT_RATE : BIT_RATE;

        // Priority 1: Exclusive UID 2000 REMOTE_SUBMIX via CarDisplayDaemon (mutes phone speaker).
        if (CarDisplayController.isDaemonConnected()) {
            CarDisplayController.snapshotPreCarPlayVolume(log);
            ParcelFileDescriptor pfd = CarDisplayController.startExclusiveAudioCapture(
                SAMPLE_RATE, CHANNEL_COUNT, log);
            if (pfd == null) {
                CarDisplayController.clearPreCarPlayVolumeSnapshot();
            } else {
                MediaCodec encoder = null;
                FileInputStream fis = null;
                try {
                    encoder = useOpus
                        ? createConfiguredOpusEncoder(targetRate, targetCh)
                        : createConfiguredAacEncoder();
                    fis = new FileInputStream(pfd.getFileDescriptor());
                    MediaCodecAudioSource source = new MediaCodecAudioSource(
                        null, pfd, fis, encoder, log, false, useOpus,
                        targetStreamType, targetRate, targetCh, targetSpf);
                    CarDisplayController.lockFullScaleCarPlayVolume(log);
                    source.startFeeder();
                    if (log != null) {
                        log.event("AUDIO_CAPTURE_READY",
                            "mode=daemon_remote_submix_exclusive rate=" + targetRate
                                + " ch=" + targetCh + " codec=" + codecTag + " bitrate=" + targetBitrate
                                + " streamType=" + targetStreamType
                                + " commPolicy=" + CarDisplayController.getLastDaemonCommPolicyStatus());
                    }
                    return source;
                } catch (Throwable t) {
                    if (log != null) {
                        log.event("AUDIO_DAEMON_ENCODER_FAILED",
                            "codec=" + codecTag + " class=" + t.getClass().getSimpleName());
                    }
                    if (fis != null) { try { fis.close(); } catch (Throwable ignored) {} }
                    try { pfd.close(); } catch (Throwable ignored) {}
                    CarDisplayController.stopExclusiveAudioCapture();
                    CarDisplayController.restoreCarPlayVolume(log);
                    if (encoder != null) {
                        try { encoder.stop(); } catch (Throwable ignored) {}
                        try { encoder.release(); } catch (Throwable ignored) {}
                    }
                }
            }
        }

        // Priority 2: Public MediaProjection playback loopback capture fallback.
        MediaProjection projection = ScreenCaptureService.getActiveProjection();
        if (projection == null) {
            if (log != null) {
                log.event("AUDIO_CAPTURE_UNAVAILABLE", "reason=no_daemon_and_no_media_projection");
            }
            return null;
        }
        AudioRecord record = null;
        MediaCodec encoder = null;
        try {
            int minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
            int bufSize = Math.max(minBuf, FRAME_PCM_BYTES * 6);
            AudioFormat af = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build();
            AudioPlaybackCaptureConfiguration capCfg =
                new AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .addMatchingUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .build();
            record = new AudioRecord.Builder()
                .setAudioFormat(af)
                .setAudioPlaybackCaptureConfig(capCfg)
                .setBufferSizeInBytes(bufSize)
                .build();
            if (record.getState() != AudioRecord.STATE_INITIALIZED) {
                if (log != null) {
                    log.event("AUDIO_CAPTURE_UNAVAILABLE", "reason=audiorecord_uninitialized");
                }
                record.release();
                return null;
            }

            encoder = useOpus
                ? createConfiguredOpusEncoder(targetRate, targetCh)
                : createConfiguredAacEncoder();
            record.startRecording();

            MediaCodecAudioSource source = new MediaCodecAudioSource(
                record, null, null, encoder, log, false, useOpus,
                targetStreamType, targetRate, targetCh, targetSpf);
            source.startFeeder();
            if (log != null) {
                log.event("AUDIO_CAPTURE_READY",
                    "mode=media_projection_playback_capture rate=" + targetRate
                        + " ch=" + targetCh + " codec=" + codecTag + " bitrate=" + targetBitrate
                        + " streamType=" + targetStreamType);
            }
            return source;
        } catch (Throwable t) {
            if (log != null) {
                log.event("AUDIO_CAPTURE_UNAVAILABLE", "class=" + t.getClass().getSimpleName());
            }
            if (record != null) {
                try { record.release(); } catch (Throwable ignored) {}
            }
            if (encoder != null) {
                try { encoder.stop(); } catch (Throwable ignored) {}
                try { encoder.release(); } catch (Throwable ignored) {}
            }
            return null;
        }
    }

    private int readPcmFrame(byte[] pcm, int targetBytes) throws Exception {
        int readTotal = 0;
        if (daemonPipeMode) {
            InputStream in = daemonAudioStream;
            if (in == null) {
                return -1;
            }
            while (readTotal < targetBytes && !released) {
                int n = in.read(pcm, readTotal, targetBytes - readTotal);
                if (n < 0) {
                    return -1;
                }
                if (n == 0) {
                    continue;
                }
                readTotal += n;
            }
            return readTotal;
        }
        if (audioRecord == null) {
            return -1;
        }
        while (readTotal < targetBytes && !released) {
            int n = audioRecord.read(pcm, readTotal, targetBytes - readTotal, AudioRecord.READ_BLOCKING);
            if (n < 0) {
                return -1;
            }
            if (n == 0) {
                continue;
            }
            readTotal += n;
        }
        return readTotal;
    }

    private void closeDaemonPipeQuietly() {
        InputStream in = daemonAudioStream;
        daemonAudioStream = null;
        if (in != null) {
            try { in.close(); } catch (Throwable ignored) {}
        }
        ParcelFileDescriptor pfd = daemonAudioPfd;
        daemonAudioPfd = null;
        if (pfd != null) {
            try { pfd.close(); } catch (Throwable ignored) {}
        }
    }

    private boolean tryReconnectDaemonPipe() {
        if (!DaemonRecoveryPolicy.shouldAttemptDaemonAudioReconnect(
                released,
                CarDisplayController.isDaemonConnected(),
                CarDisplayController.isSessionMounted(),
                boundSessionGeneration,
                CarDisplayController.currentSessionGeneration())) {
            return false;
        }
        if (!StreamSetupProbe.canResumeCallMedia()) return false;
        ParcelFileDescriptor pfd = navAudioMode
            ? CarDisplayController.startNavAudioCapture(SAMPLE_RATE, CHANNEL_COUNT, log)
            : CarDisplayController.startExclusiveAudioCapture(SAMPLE_RATE, CHANNEL_COUNT, log);
        if (pfd == null) {
            return false;
        }
        try {
            FileInputStream fis = new FileInputStream(pfd.getFileDescriptor());
            if (released || boundSessionGeneration != CarDisplayController.currentSessionGeneration()) {
                fis.close();
                pfd.close();
                return false;
            }
            daemonAudioPfd = pfd;
            daemonAudioStream = fis;
            if (!navAudioMode) CarDisplayController.lockFullScaleCarPlayVolume(log);
            if (log != null) {
                log.event("AUDIO_DAEMON_HOT_RECOVERED", "type=" + streamType + " rate=48000 ch=2");
            }
            return true;
        } catch (Throwable t) {
            try { pfd.close(); } catch (Throwable ignored) {}
            return false;
        }
    }

    private void startFeeder() {
        feederThread = new Thread(() -> {
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
            } catch (Throwable ignored) {}
            byte[] pcm = new byte[captureFramePcmBytes];
            byte[] encodeBuf = (encodeChannels == 1)
                ? new byte[encodeSamplesPerFrame * 2]
                : pcm;
            long sampleCount = 0L;
            float localDuckGain = 1.0f;
            boolean daemonPipeDown = false;
            boolean signalLogged = false;
            long feederStartNs = System.nanoTime();
            boolean navWasActive = false;
            long lastReconnectAttemptMs = 0L;
            try {
                while (!released) {
                    int readTotal;
                    if (daemonPipeMode && daemonPipeDown) {
                        if (!CarDisplayController.isSessionMounted()
                                || boundSessionGeneration != CarDisplayController.currentSessionGeneration()) {
                            break;
                        }
                        long nowMs = System.currentTimeMillis();
                        if ((nowMs - lastReconnectAttemptMs) >= DaemonRecoveryPolicy.AUDIO_RECONNECT_POLL_MS) {
                            lastReconnectAttemptMs = nowMs;
                            if (tryReconnectDaemonPipe()) {
                                daemonPipeDown = false;
                                signalLogged = false;
                                feederStartNs = System.nanoTime();
                                pendingFadeIn.set(true);
                                continue;
                            }
                        }
                        java.util.Arrays.fill(pcm, (byte) 0);
                        readTotal = captureFramePcmBytes;
                        try {
                            Thread.sleep(DaemonRecoveryPolicy.AUDIO_SILENCE_FRAME_MS);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    } else {
                        long readStartNs = System.nanoTime();
                        try {
                            readTotal = readPcmFrame(pcm, captureFramePcmBytes);
                        } catch (Throwable ioErr) {
                            if (!CarDisplayController.isSessionMounted()
                                    || boundSessionGeneration != CarDisplayController.currentSessionGeneration()) {
                                break;
                            }
                            if (daemonPipeMode && !released) {
                                closeDaemonPipeQuietly();
                                daemonPipeDown = true;
                                lastReconnectAttemptMs = 0L;
                                if (log != null) {
                                    log.event("AUDIO_DAEMON_PIPE_LOST",
                                        "type=" + streamType + " class=" + ioErr.getClass().getSimpleName() + " action=silence_wait_reconnect");
                                }
                                continue;
                            }
                            throw ioErr;
                        }
                        long readElapsedMs = (System.nanoTime() - readStartNs) / 1_000_000L;
                        if (readTotal >= captureFramePcmBytes && readElapsedMs >= 120L) {
                            pendingFadeIn.set(true);
                        }
                        if (readTotal < 0) {
                            if (!CarDisplayController.isSessionMounted()
                                    || boundSessionGeneration != CarDisplayController.currentSessionGeneration()) {
                                break;
                            }
                            if (daemonPipeMode && !released) {
                                closeDaemonPipeQuietly();
                                daemonPipeDown = true;
                                lastReconnectAttemptMs = 0L;
                                if (log != null) {
                                    log.event("AUDIO_DAEMON_PIPE_LOST", "type=" + streamType + " reason=eof action=silence_wait_reconnect");
                                }
                                continue;
                            }
                            break;
                        }
                    }
                    if (released || readTotal < captureFramePcmBytes) {
                        if (released) break;
                        continue;
                    }
                    long frameDurationNs = (encodeSamplesPerFrame * 1_000_000_000L) / encodeSampleRate;
                    lastInputCaptureNanoTime = System.nanoTime() - frameDurationNs;
                    if (!signalLogged && log != null && !daemonPipeDown && !AudioPcmProcessor.isAllZeroPcm(pcm, readTotal)) {
                        signalLogged = true;
                        log.event("AUDIO_CAPTURE_FIRST_SIGNAL", "type=" + streamType
                            + " elapsedMs=" + (System.nanoTime() - feederStartNs) / 1_000_000L);
                    }
                    if (navAudioMode && navSilenceGate != null && !daemonPipeDown) {
                        boolean navActive = navSilenceGate.onPcmFrame(
                            pcm, 0, readTotal, System.currentTimeMillis());
                        if (navActive != navWasActive) {
                            navWasActive = navActive;
                            StreamSetupProbe.notifyNavAudioSpeakingChanged(navActive);
                        }
                        if (!navActive) {
                            java.util.Arrays.fill(pcm, 0, readTotal, (byte) 0);
                        }
                    }
                    if (!daemonPipeDown) {
                        if (!navAudioMode) {
                            float targetDuck = RtspRunState.navSpeechLocalDuckActive
                                ? AudioPcmProcessor.NAV_LOCAL_DUCK_GAIN : 1.0f;
                            localDuckGain = AudioPcmProcessor.applySmoothGainRampPcm16Le(
                                pcm, 0, readTotal, CHANNEL_COUNT, localDuckGain, targetDuck, SAMPLE_RATE);
                        }
                        AudioPcmProcessor.applySoftPeakLimiterPcm16Le(pcm, 0, readTotal);
                        levelWindow.recordPcm16Le(pcm, 0, readTotal, CHANNEL_COUNT);
                    }
                    if (pendingFadeIn.compareAndSet(true, false)) {
                        AudioPcmProcessor.applyLinearFadeInStereo16Le(
                            pcm, 0, readTotal, SAMPLE_RATE, CHANNEL_COUNT);
                    }
                    byte[] payloadPcm = pcm;
                    int payloadBytes = readTotal;
                    if (encodeChannels == 1) {
                        if (encodeSampleRate != SAMPLE_RATE) {
                            payloadPcm = AudioPcmProcessor.resamplePcm16LeToMono(
                                pcm, readTotal, SAMPLE_RATE, CHANNEL_COUNT, encodeSampleRate);
                            payloadBytes = payloadPcm.length;
                        } else {
                            payloadBytes = AudioPcmProcessor.downmixStereoToMonoPcm16Le(
                                pcm, 0, readTotal, encodeBuf);
                            payloadPcm = encodeBuf;
                        }
                    }
                    int inIdx = codec.dequeueInputBuffer(20_000L);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                        if (inBuf != null) {
                            inBuf.clear();
                            int copyLen = Math.min(payloadBytes, inBuf.remaining());
                            inBuf.put(payloadPcm, 0, copyLen);
                            long ptsUs = (sampleCount * 1_000_000L) / encodeSampleRate;
                            codec.queueInputBuffer(inIdx, 0, copyLen, ptsUs, 0);
                            sampleCount += copyLen / (encodeChannels * 2L);
                        } else {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, 0);
                        }
                    }
                    drainEncodedOutputsLockedOnCaptureThread();
                }
            } catch (Throwable t) {
                if (!released && log != null) {
                    log.event("AUDIO_FEEDER_WARN",
                        "mode=" + (navAudioMode ? "nav" : "main")
                            + " class=" + t.getClass().getSimpleName());
                }
            } finally {
                if (navAudioMode) {
                    RtspRunState.navSpeechLocalDuckActive = false;
                    if (navWasActive) {
                        StreamSetupProbe.notifyNavAudioSpeakingChanged(false);
                    }
                    // Never leave activeNavAudioPolicy registered if the nav feeder dies or hits EOF,
                    // otherwise navigation audio is black-holed instead of falling back to type=102.
                    CarDisplayController.stopNavAudioCapture();
                    closeDaemonPipeQuietly();
                }
                releaseCodecOnce();
            }
        }, navAudioMode ? "CarPlay-NavAudio-Capture" : "CarPlay-Audio-Capture");
        feederThread.setDaemon(true);
        feederThread.start();
    }

    private void drainEncodedOutputsLockedOnCaptureThread() {
        while (!released) {
            int outIdx = codec.dequeueOutputBuffer(outInfo, 0L);
            if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                break;
            }
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                continue;
            }
            if (outIdx < 0) {
                break;
            }
            ByteBuffer outBuf = codec.getOutputBuffer(outIdx);
            byte[] raw = null;
            if (outBuf != null && outInfo.size > 0
                    && (outInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                raw = new byte[outInfo.size];
                outBuf.position(outInfo.offset);
                outBuf.limit(outInfo.offset + outInfo.size);
                outBuf.get(raw);
            }
            codec.releaseOutputBuffer(outIdx, false);
            if (raw != null && raw.length > 0) {
                byte[] frame = opusMode ? raw : stripAdtsIfPresent(raw);
                long frameDurationNs = (encodeSamplesPerFrame * 1_000_000_000L) / encodeSampleRate;
                long captureNs = lastInputCaptureNanoTime;
                if (captureNs <= 0L) {
                    captureNs = System.nanoTime() - frameDurationNs;
                }
                EncodedFrame encodedFrame = new EncodedFrame(frame, captureNs);
                if (!encodedQueue.offer(encodedFrame)) {
                    encodedQueue.poll();
                    droppedFrames.incrementAndGet();
                    pendingFadeIn.set(true);
                    encodedQueue.offer(encodedFrame);
                }
            }
        }
    }

    private void releaseCodecOnce() {
        if (codecReleased.compareAndSet(false, true)) {
            try { codec.stop(); } catch (Throwable ignored) {}
            try { codec.release(); } catch (Throwable ignored) {}
        }
    }

    @Override
    public int sampleRate() {
        return encodeSampleRate;
    }

    @Override
    public int channelCount() {
        return encodeChannels;
    }

    @Override
    public int samplesPerFrame() {
        return encodeSamplesPerFrame;
    }

    @Override
    public int streamType() {
        return streamType;
    }

    @Override
    public String codecLabel() {
        return opusMode ? "OPUS" : "AAC-LC";
    }

    @Override
    public long drainDroppedFrameCount() {
        return droppedFrames.getAndSet(0L);
    }

    @Override
    public byte[] nextAacFrame(long timeoutMs) {
        if (released) {
            return null;
        }
        try {
            EncodedFrame ef = encodedQueue.poll(Math.max(1L, timeoutMs), TimeUnit.MILLISECONDS);
            if (ef == null) {
                return null;
            }
            long nowNs = System.nanoTime();
            while (!encodedQueue.isEmpty()
                    && ef.captureNanoTime > 0L
                    && (nowNs - ef.captureNanoTime) > STALE_ENCODED_FRAME_AGE_NS) {
                EncodedFrame newer = encodedQueue.poll();
                if (newer == null) {
                    break;
                }
                droppedFrames.incrementAndGet();
                pendingFadeIn.set(true);
                ef = newer;
            }
            lastFrameCaptureNanoTime = ef.captureNanoTime;
            return ef.payload;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    @Override
    public long lastFrameCaptureNanoTime() {
        return lastFrameCaptureNanoTime;
    }

    private static byte[] stripAdtsIfPresent(byte[] frame) {
        if (frame.length > 7 && (frame[0] & 0xFF) == 0xFF && (frame[1] & 0xF0) == 0xF0) {
            int headerLen = ((frame[1] & 0x01) == 0) ? 9 : 7;
            if (frame.length > headerLen) {
                byte[] out = new byte[frame.length - headerLen];
                System.arraycopy(frame, headerLen, out, 0, out.length);
                return out;
            }
        }
        return frame;
    }

    @Override
    public void requestRecoveryFadeIn() {
        pendingFadeIn.set(true);
    }

    @Override
    public String drainLevelSummary() {
        return levelWindow.drainSummary();
    }

    @Override
    public String describe() {
        if (navAudioMode) {
            return opusMode
                ? "daemon-audiopolicy-nav:opus-48k-mono"
                : "daemon-audiopolicy-nav:aac-lc-48k-stereo";
        }
        String fmt = opusMode
            ? ("opus-" + (encodeSampleRate / 1000) + "k-mono")
            : "aac-lc-48k-stereo";
        return (exclusiveDaemonMode ? "daemon-remote-submix:" : "playback-capture:") + fmt;
    }

    @Override
    public void release() {
        releaseInternal(true, false);
    }

    @Override
    public void releaseForTelephonyHandoff() {
        releaseInternal(false, false);
    }

    @Override
    public void releaseForHotSwap() {
        releaseInternal(false, true);
    }

    private void releaseInternal(boolean pauseActiveMedia, boolean preserveDaemonSubmix) {
        released = true;
        if (navAudioMode) {
            CarDisplayController.stopNavAudioCapture();
            closeDaemonPipeQuietly();
        } else {
            if (pauseActiveMedia) {
                CarDisplayController.prepareMediaForDisconnect(log);
            } else if (exclusiveDaemonMode && !preserveDaemonSubmix) {
                CarDisplayController.prepareVolumeForSubmixTeardown(true, log);
                try { Thread.sleep(60L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            }
            if (exclusiveDaemonMode) {
                if (!preserveDaemonSubmix) {
                    // Lower/mute STREAM_MUSIC BEFORE tearing down REMOTE_SUBMIX so AudioFlinger never
                    // leaks a full-scale 15/15 burst to the phone speaker on call end or disconnect.
                    CarDisplayController.stopExclusiveAudioCapture();
                    if (pauseActiveMedia && !CarDisplayController.isVirtualDisplaySessionMounted()) {
                        CarDisplayController.restoreCarPlayVolume(log);
                    }
                }
                closeDaemonPipeQuietly();
            } else if (audioRecord != null) {
                try {
                    if (audioRecord.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                        audioRecord.stop();
                    }
                } catch (Throwable ignored) {}
            }
        }
        Thread ft = feederThread;
        if (ft != null) {
            ft.interrupt();
            try {
                ft.join(400L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
        if (audioRecord != null) {
            try { audioRecord.release(); } catch (Throwable ignored) {}
        }
        encodedQueue.clear();
        releaseCodecOnce();
    }
}
