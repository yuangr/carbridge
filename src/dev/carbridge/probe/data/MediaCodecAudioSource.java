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
    private static final int FRAME_PCM_BYTES = SAMPLES_PER_FRAME * CHANNEL_COUNT * 2;
    private static final int ENCODED_QUEUE_CAPACITY = 24;
    private static final String MIME = "audio/mp4a-latm";

    private final AudioRecord audioRecord;
    private volatile ParcelFileDescriptor daemonAudioPfd;
    private volatile InputStream daemonAudioStream;
    private final boolean exclusiveDaemonMode;
    private final boolean navAudioMode;
    private final AudioPcmProcessor.NavAudioSilenceGate navSilenceGate;
    private final MediaCodec codec;
    private final ProbeSession.Log log;
    private final MediaCodec.BufferInfo outInfo = new MediaCodec.BufferInfo();
    private final ArrayBlockingQueue<byte[]> encodedQueue = new ArrayBlockingQueue<>(ENCODED_QUEUE_CAPACITY);
    private final AtomicBoolean codecReleased = new AtomicBoolean(false);
    private final AtomicLong droppedFrames = new AtomicLong(0L);
    private final AudioPcmProcessor.LevelWindow levelWindow = new AudioPcmProcessor.LevelWindow();
    private final AtomicBoolean pendingFadeIn = new AtomicBoolean(false);
    private final int boundSessionGeneration;
    private volatile boolean released;
    private Thread feederThread;

    private MediaCodecAudioSource(
            AudioRecord audioRecord,
            ParcelFileDescriptor daemonAudioPfd,
            InputStream daemonAudioStream,
            MediaCodec codec,
            ProbeSession.Log log,
            boolean navAudioMode) {
        this.audioRecord = audioRecord;
        this.daemonAudioPfd = daemonAudioPfd;
        this.daemonAudioStream = daemonAudioStream;
        this.exclusiveDaemonMode = (daemonAudioStream != null) && !navAudioMode;
        this.navAudioMode = navAudioMode;
        this.navSilenceGate = navAudioMode ? new AudioPcmProcessor.NavAudioSilenceGate() : null;
        this.codec = codec;
        this.log = log;
        this.boundSessionGeneration = CarDisplayController.currentSessionGeneration();
    }

    /**
     * Best-effort factory for experimental independent navigation audio ({@code type=101}).
     * Returns {@code null} cleanly when the ROM denies UID-filtered {@code AudioPolicy} capture.
     */
    public static AudioFrameSource createNavAudioSource(ProbeSession.Log log) {
        if (!CarDisplayController.isDaemonConnected()) {
            return null;
        }
        ParcelFileDescriptor pfd = CarDisplayController.startNavAudioCapture(
            SAMPLE_RATE, CHANNEL_COUNT, log);
        if (pfd == null) {
            return null;
        }
        MediaCodec encoder = null;
        FileInputStream fis = null;
        try {
            encoder = createConfiguredAacEncoder();
            fis = new FileInputStream(pfd.getFileDescriptor());
            MediaCodecAudioSource source = new MediaCodecAudioSource(
                null, pfd, fis, encoder, log, true);
            source.startFeeder();
            if (log != null) {
                log.event("AUDIO_NAV_CAPTURE_READY",
                    "mode=daemon_audiopolicy_nav rate=48000 ch=2 codec=aac-lc bitrate=" + BIT_RATE);
            }
            return source;
        } catch (Throwable t) {
            if (fis != null) { try { fis.close(); } catch (Throwable ignored) {} }
            try { pfd.close(); } catch (Throwable ignored) {}
            CarDisplayController.stopNavAudioCapture();
            if (encoder != null) {
                try { encoder.stop(); } catch (Throwable ignored) {}
                try { encoder.release(); } catch (Throwable ignored) {}
            }
            return null;
        }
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
                    encoder = createConfiguredAacEncoder();
                    fis = new FileInputStream(pfd.getFileDescriptor());
                    MediaCodecAudioSource source = new MediaCodecAudioSource(
                        null, pfd, fis, encoder, log, false);
                    CarDisplayController.lockFullScaleCarPlayVolume(log);
                    source.startFeeder();
                    if (log != null) {
                        log.event("AUDIO_CAPTURE_READY",
                            "mode=daemon_remote_submix_exclusive rate=48000 ch=2 codec=aac-lc bitrate=" + BIT_RATE);
                    }
                    return source;
                } catch (Throwable t) {
                    if (log != null) {
                        log.event("AUDIO_DAEMON_ENCODER_FAILED", "class=" + t.getClass().getSimpleName());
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
            int bufSize = Math.max(Math.max(minBuf, 8192), FRAME_PCM_BYTES * 8);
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

            encoder = createConfiguredAacEncoder();
            record.startRecording();

            MediaCodecAudioSource source = new MediaCodecAudioSource(record, null, null, encoder, log, false);
            source.startFeeder();
            if (log != null) {
                log.event("AUDIO_CAPTURE_READY",
                    "mode=media_projection_playback_capture rate=48000 ch=2 codec=aac-lc bitrate=" + BIT_RATE);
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

    private int readPcmFrame(byte[] pcm) throws Exception {
        int readTotal = 0;
        if (exclusiveDaemonMode) {
            InputStream in = daemonAudioStream;
            if (in == null) {
                return -1;
            }
            while (readTotal < FRAME_PCM_BYTES && !released) {
                int n = in.read(pcm, readTotal, FRAME_PCM_BYTES - readTotal);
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
        while (readTotal < FRAME_PCM_BYTES && !released) {
            int n = audioRecord.read(pcm, readTotal, FRAME_PCM_BYTES - readTotal, AudioRecord.READ_BLOCKING);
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
        ParcelFileDescriptor pfd = CarDisplayController.startExclusiveAudioCapture(
            SAMPLE_RATE, CHANNEL_COUNT, log);
        if (pfd == null) {
            return false;
        }
        try {
            FileInputStream fis = new FileInputStream(pfd.getFileDescriptor());
            daemonAudioPfd = pfd;
            daemonAudioStream = fis;
            CarDisplayController.lockFullScaleCarPlayVolume(log);
            if (log != null) {
                log.event("AUDIO_DAEMON_HOT_RECOVERED",
                    "mode=daemon_remote_submix_exclusive rate=48000 ch=2");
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
            byte[] pcm = new byte[FRAME_PCM_BYTES];
            long sampleCount = 0L;
            boolean daemonPipeDown = false;
            long lastReconnectAttemptMs = 0L;
            try {
                while (!released) {
                    int readTotal;
                    if (exclusiveDaemonMode && daemonPipeDown) {
                        if (!CarDisplayController.isSessionMounted()
                                || boundSessionGeneration != CarDisplayController.currentSessionGeneration()) {
                            break;
                        }
                        long nowMs = System.currentTimeMillis();
                        if ((nowMs - lastReconnectAttemptMs) >= DaemonRecoveryPolicy.AUDIO_RECONNECT_POLL_MS) {
                            lastReconnectAttemptMs = nowMs;
                            if (tryReconnectDaemonPipe()) {
                                daemonPipeDown = false;
                                pendingFadeIn.set(true);
                                continue;
                            }
                        }
                        java.util.Arrays.fill(pcm, (byte) 0);
                        readTotal = FRAME_PCM_BYTES;
                        try {
                            Thread.sleep(DaemonRecoveryPolicy.AUDIO_SILENCE_FRAME_MS);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    } else {
                        long readStartNs = System.nanoTime();
                        try {
                            readTotal = readPcmFrame(pcm);
                        } catch (Throwable ioErr) {
                            if (!CarDisplayController.isSessionMounted()
                                    || boundSessionGeneration != CarDisplayController.currentSessionGeneration()) {
                                break;
                            }
                            if (exclusiveDaemonMode && !released) {
                                closeDaemonPipeQuietly();
                                daemonPipeDown = true;
                                lastReconnectAttemptMs = 0L;
                                if (log != null) {
                                    log.event("AUDIO_DAEMON_PIPE_LOST",
                                        "class=" + ioErr.getClass().getSimpleName() + " action=silence_wait_reconnect");
                                }
                                continue;
                            }
                            throw ioErr;
                        }
                        long readElapsedMs = (System.nanoTime() - readStartNs) / 1_000_000L;
                        if (readTotal >= FRAME_PCM_BYTES && readElapsedMs >= 120L) {
                            pendingFadeIn.set(true);
                        }
                        if (readTotal < 0) {
                            if (!CarDisplayController.isSessionMounted()
                                    || boundSessionGeneration != CarDisplayController.currentSessionGeneration()) {
                                break;
                            }
                            if (exclusiveDaemonMode && !released) {
                                closeDaemonPipeQuietly();
                                daemonPipeDown = true;
                                lastReconnectAttemptMs = 0L;
                                if (log != null) {
                                    log.event("AUDIO_DAEMON_PIPE_LOST", "reason=eof action=silence_wait_reconnect");
                                }
                                continue;
                            }
                            break;
                        }
                    }
                    if (released || readTotal < FRAME_PCM_BYTES) {
                        if (released) break;
                        continue;
                    }
                    if (navAudioMode && navSilenceGate != null && !daemonPipeDown) {
                        boolean navActive = navSilenceGate.onPcmFrame(
                            pcm, 0, readTotal, System.currentTimeMillis());
                        if (!navActive) {
                            java.util.Arrays.fill(pcm, 0, readTotal, (byte) 0);
                        }
                    }
                    if (!daemonPipeDown) {
                        levelWindow.recordPcm16Le(pcm, 0, readTotal);
                    }
                    if (pendingFadeIn.compareAndSet(true, false)) {
                        AudioPcmProcessor.applyLinearFadeInStereo16Le(
                            pcm, 0, readTotal, SAMPLE_RATE, CHANNEL_COUNT);
                    }
                    int inIdx = codec.dequeueInputBuffer(20_000L);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                        if (inBuf != null) {
                            inBuf.clear();
                            int copyLen = Math.min(readTotal, inBuf.remaining());
                            inBuf.put(pcm, 0, copyLen);
                            long ptsUs = (sampleCount * 1_000_000L) / SAMPLE_RATE;
                            codec.queueInputBuffer(inIdx, 0, copyLen, ptsUs, 0);
                            sampleCount += copyLen / (CHANNEL_COUNT * 2L);
                        } else {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, 0);
                        }
                    }
                    drainEncodedOutputsLockedOnCaptureThread();
                }
            } catch (Throwable t) {
                if (!released && log != null) {
                    log.event("AUDIO_FEEDER_WARN", "class=" + t.getClass().getSimpleName());
                }
            } finally {
                releaseCodecOnce();
            }
        }, "CarPlay-Audio-Capture");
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
                byte[] frame = stripAdtsIfPresent(raw);
                if (!encodedQueue.offer(frame)) {
                    encodedQueue.poll();
                    droppedFrames.incrementAndGet();
                    pendingFadeIn.set(true);
                    encodedQueue.offer(frame);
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
        return SAMPLE_RATE;
    }

    @Override
    public int channelCount() {
        return CHANNEL_COUNT;
    }

    @Override
    public int samplesPerFrame() {
        return SAMPLES_PER_FRAME;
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
            return encodedQueue.poll(Math.max(1L, timeoutMs), TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return null;
        }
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
        if (navAudioMode) return "daemon-audiopolicy-nav:aac-lc-48k-stereo";
        return exclusiveDaemonMode ? "daemon-remote-submix:aac-lc-48k-stereo" : "playback-capture:aac-lc-48k-stereo";
    }

    @Override
    public void release() {
        released = true;
        if (navAudioMode) {
            CarDisplayController.stopNavAudioCapture();
            closeDaemonPipeQuietly();
        } else {
            CarDisplayController.pauseActiveMediaForDisconnect(log);
            if (exclusiveDaemonMode) {
                CarDisplayController.stopExclusiveAudioCapture();
                CarDisplayController.restoreCarPlayVolume(log);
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
