// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.AudioManager;

import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import dev.carbridge.probe.domain.CarPlayTelephonyProtocol;
import dev.carbridge.probe.domain.ProbeSession;
import dev.carbridge.probe.domain.StreamSetupProbe;

/**
 * Android-layer duplex telephony audio bridge ({@code type=100 audioType=telephony}).
 *
 * <p>Uses Android 12+ {@link AudioManager.OnModeChangedListener} (zero {@code READ_PHONE_STATE}
 * permission required) to detect {@link AudioManager#MODE_IN_CALL}, requests AirPlay
 * {@code type=100 telephony} stream setup, opens UID 2000 PSTN downlink/uplink PCM pipes via
 * {@link CarDisplayController#startPstnCallAudio}, and bridges Opus/PCM frames over
 * ChaCha20-Poly1305 encrypted UDP RTP. If either PSTN pipe fails to open on this OEM build,
 * immediately aborts and leaves native Bluetooth HFP untouched.
 */
public final class CarPlayTelephonyBridge {

    private static final Object MONITOR_LOCK = new Object();
    private static AudioManager monitoredAudioManager;
    private static AudioManager.OnModeChangedListener modeListener;
    private static ExecutorService modeExecutor;
    private static volatile ProbeSession.Log monitorLog;

    private CarPlayTelephonyBridge() {}

    /** Starts monitoring {@link AudioManager#MODE_IN_CALL} for the active CarPlay session. */
    public static void startCallMonitor(Context context, ProbeSession.Log log) {
        if (context == null) return;
        synchronized (MONITOR_LOCK) {
            stopCallMonitorLocked();
            monitorLog = log;
            try {
                AudioManager am = (AudioManager) context.getApplicationContext()
                    .getSystemService(Context.AUDIO_SERVICE);
                if (am == null) return;
                ExecutorService exec = Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "CarBridge-CallModeMonitor");
                    t.setDaemon(true);
                    return t;
                });
                AudioManager.OnModeChangedListener listener = mode -> handleAudioModeChanged(mode);
                am.addOnModeChangedListener(exec, listener);
                monitoredAudioManager = am;
                modeListener = listener;
                modeExecutor = exec;
                int curMode = am.getMode();
                if (curMode == AudioManager.MODE_IN_CALL) {
                    handleAudioModeChanged(curMode);
                }
            } catch (Throwable t) {
                if (log != null) {
                    log.event("TELEPHONY_MONITOR_WARN", "exception=" + t.getClass().getSimpleName());
                }
            }
        }
    }

    /** Stops call-mode monitoring and tears down any active telephony bridge. */
    public static void stopCallMonitor() {
        synchronized (MONITOR_LOCK) {
            stopCallMonitorLocked();
        }
        StreamSetupProbe.requestTelephonyCallEnd();
        CarDisplayController.stopPstnCallAudio();
    }

    private static void stopCallMonitorLocked() {
        if (monitoredAudioManager != null && modeListener != null) {
            try {
                monitoredAudioManager.removeOnModeChangedListener(modeListener);
            } catch (Throwable ignored) {}
        }
        if (modeExecutor != null) {
            try { modeExecutor.shutdownNow(); } catch (Throwable ignored) {}
        }
        monitoredAudioManager = null;
        modeListener = null;
        modeExecutor = null;
        monitorLog = null;
    }

    private static void handleAudioModeChanged(int mode) {
        ProbeSession.Log log = monitorLog;
        if (mode == AudioManager.MODE_IN_CALL) {
            boolean queued = StreamSetupProbe.requestTelephonyCallStart();
            if (log != null) {
                log.event("TELEPHONY_CALL_MODE_DETECTED", "mode=MODE_IN_CALL queued=" + queued);
            }
        } else if (mode == AudioManager.MODE_NORMAL) {
            StreamSetupProbe.requestTelephonyCallEnd();
            CarDisplayController.stopPstnCallAudio();
            if (log != null) {
                log.event("TELEPHONY_CALL_MODE_ENDED", "mode=MODE_NORMAL");
            }
        }
    }

    /**
     * {@link StreamSetupProbe.CarTelephonyHandler} entry point invoked after RTSP
     * {@code SETUP /1 type=100 audioType=telephony} returns {@code 200 OK}.
     */
    public static boolean startBridge(
            DatagramSocket udpSocket,
            CarPlayTelephonyProtocol.TelephonyStreamSpec spec,
            byte[] downlinkOutputKey,
            byte[] uplinkInputKey,
            String peerHost,
            int peerDataPort,
            AtomicBoolean activeFlag,
            BooleanSupplier canceled,
            Runnable onStopped,
            ProbeSession.Log log) {
        if (udpSocket == null || spec == null || spec.format == null
                || downlinkOutputKey == null || uplinkInputKey == null
                || peerHost == null || peerDataPort <= 0) {
            return false;
        }
        final int rate = spec.format.sampleRateHz;
        final int spf = spec.format.samplesPerFrame;
        final boolean isOpus = spec.format.opus;
        final CarDisplayController.PstnCallAudioSession pstn =
            CarDisplayController.startPstnCallAudio(rate, log);
        if (pstn == null || (!pstn.dlOk && !pstn.ulOk)) {
            if (log != null) {
                log.event("TELEPHONY_PSTN_UNAVAILABLE",
                    "detail=" + (pstn != null ? pstn.detail : "daemon_unavailable") + " fallback=hfp");
            }
            if (pstn != null) pstn.close();
            return false;
        }
        if (log != null) {
            log.event("TELEPHONY_BRIDGE_STARTED",
                spec.summary() + " peer=" + peerHost + ":" + peerDataPort
                    + " dlOk=" + pstn.dlOk + " ulOk=" + pstn.ulOk + " " + pstn.detail);
        }

        final AtomicBoolean bridgeStopped = new AtomicBoolean(false);
        Runnable stopAll = () -> {
            if (bridgeStopped.compareAndSet(false, true)) {
                activeFlag.set(false);
                try { udpSocket.close(); } catch (Throwable ignored) {}
                pstn.close();
                CarDisplayController.stopPstnCallAudio();
                if (onStopped != null) onStopped.run();
            }
        };

        // Downlink pump: daemon PSTN AudioRecord -> (Opus encode / raw PCM) -> ChaCha20 RTP -> head unit
        if (pstn.dlOk && pstn.dlReadPfd != null) {
            Thread dlThread = new Thread(() -> runDownlinkLoop(
                pstn, udpSocket, peerHost, peerDataPort, downlinkOutputKey,
                rate, spf, isOpus, activeFlag, canceled, stopAll, log),
                "CarBridge-Tel-DL");
            dlThread.setDaemon(true);
            dlThread.start();
        }

        // Uplink pump: head unit mic RTP -> ChaCha20 decrypt -> (Opus decode / raw PCM) -> daemon PSTN AudioTrack
        if (pstn.ulOk && pstn.ulWritePfd != null) {
            Thread ulThread = new Thread(() -> runUplinkLoop(
                pstn, udpSocket, uplinkInputKey,
                rate, spf, isOpus, activeFlag, canceled, stopAll, log),
                "CarBridge-Tel-UL");
            ulThread.setDaemon(true);
            ulThread.start();
        }
        return true;
    }

    private static void runDownlinkLoop(
            CarDisplayController.PstnCallAudioSession pstn,
            DatagramSocket udpSocket,
            String peerHost,
            int peerDataPort,
            byte[] outputKey,
            int rate,
            int spf,
            boolean isOpus,
            AtomicBoolean activeFlag,
            BooleanSupplier canceled,
            Runnable stopAll,
            ProbeSession.Log log) {
        MediaCodec encoder = null;
        long txPackets = 0L;
        try {
            InetAddress peerAddr = InetAddress.getByName(peerHost);
            if (isOpus) {
                encoder = createOpusEncoder(rate);
            }
            int frameBytes = spf * 2; // 16-bit mono PCM
            byte[] pcmBuf = new byte[frameBytes];
            MediaCodec.BufferInfo outInfo = new MediaCodec.BufferInfo();
            int seq = 0;
            long rtpTs = 0L;
            long nonce = 0L;
            long ssrc = 0x4342544CL;
            long ptsUs = 0L;
            long frameUs = (spf * 1_000_000L) / rate;

            try (FileInputStream fis = new FileInputStream(pstn.dlReadPfd.getFileDescriptor())) {
                while (activeFlag.get() && (canceled == null || !canceled.getAsBoolean())) {
                    int off = 0;
                    while (off < frameBytes && activeFlag.get()) {
                        int n = fis.read(pcmBuf, off, frameBytes - off);
                        if (n <= 0) {
                            off = -1;
                            break;
                        }
                        off += n;
                    }
                    if (off < frameBytes) break;

                    if (encoder != null) {
                        int inIdx = encoder.dequeueInputBuffer(20_000L);
                        if (inIdx >= 0) {
                            ByteBuffer inBuf = encoder.getInputBuffer(inIdx);
                            if (inBuf != null) {
                                inBuf.clear();
                                inBuf.put(pcmBuf, 0, frameBytes);
                            }
                            encoder.queueInputBuffer(inIdx, 0, frameBytes, ptsUs, 0);
                            ptsUs += frameUs;
                        }
                        int outIdx = encoder.dequeueOutputBuffer(outInfo, 20_000L);
                        while (outIdx >= 0) {
                            ByteBuffer outBuf = encoder.getOutputBuffer(outIdx);
                            if (outBuf != null && outInfo.size > 0
                                    && (outInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                byte[] encoded = new byte[outInfo.size];
                                outBuf.position(outInfo.offset);
                                outBuf.limit(outInfo.offset + outInfo.size);
                                outBuf.get(encoded);
                                byte[] wire = CarPlayTelephonyProtocol.encryptRtpPacket(
                                    outputKey, seq++ & 0xFFFF, rtpTs, ssrc, txPackets == 0L, encoded, nonce++);
                                udpSocket.send(new DatagramPacket(wire, wire.length, peerAddr, peerDataPort));
                                rtpTs += spf;
                                txPackets++;
                            }
                            encoder.releaseOutputBuffer(outIdx, false);
                            outIdx = encoder.dequeueOutputBuffer(outInfo, 0L);
                        }
                    } else {
                        byte[] wire = CarPlayTelephonyProtocol.encryptRtpPacket(
                            outputKey, seq++ & 0xFFFF, rtpTs, ssrc, txPackets == 0L, pcmBuf, nonce++);
                        udpSocket.send(new DatagramPacket(wire, wire.length, peerAddr, peerDataPort));
                        rtpTs += spf;
                        txPackets++;
                    }
                }
            }
        } catch (Throwable t) {
            if (log != null && activeFlag.get()) {
                log.event("TELEPHONY_DL_WARN", "exception=" + t.getClass().getSimpleName() + " tx=" + txPackets);
            }
        } finally {
            if (encoder != null) {
                try { encoder.stop(); } catch (Throwable ignored) {}
                try { encoder.release(); } catch (Throwable ignored) {}
            }
            if (log != null) {
                log.event("TELEPHONY_DL_STOPPED", "txPackets=" + txPackets);
            }
            stopAll.run();
        }
    }

    private static void runUplinkLoop(
            CarDisplayController.PstnCallAudioSession pstn,
            DatagramSocket udpSocket,
            byte[] inputKey,
            int rate,
            int spf,
            boolean isOpus,
            AtomicBoolean activeFlag,
            BooleanSupplier canceled,
            Runnable stopAll,
            ProbeSession.Log log) {
        MediaCodec decoder = null;
        long rxPackets = 0L;
        try {
            udpSocket.setSoTimeout(500);
            if (isOpus) {
                decoder = createOpusDecoder(rate);
            }
            byte[] rxBuf = new byte[2048];
            DatagramPacket pkt = new DatagramPacket(rxBuf, rxBuf.length);
            MediaCodec.BufferInfo outInfo = new MediaCodec.BufferInfo();
            long ptsUs = 0L;
            long frameUs = (spf * 1_000_000L) / rate;

            try (FileOutputStream fos = new FileOutputStream(pstn.ulWritePfd.getFileDescriptor())) {
                while (activeFlag.get() && (canceled == null || !canceled.getAsBoolean())) {
                    try {
                        udpSocket.receive(pkt);
                    } catch (java.net.SocketTimeoutException ste) {
                        continue;
                    }
                    byte[] payload = CarPlayTelephonyProtocol.decryptRtpPacket(
                        inputKey, pkt.getData(), pkt.getLength());
                    if (payload == null || payload.length == 0) continue;
                    rxPackets++;
                    if (decoder != null) {
                        int inIdx = decoder.dequeueInputBuffer(20_000L);
                        if (inIdx >= 0) {
                            ByteBuffer inBuf = decoder.getInputBuffer(inIdx);
                            if (inBuf != null) {
                                inBuf.clear();
                                inBuf.put(payload);
                            }
                            decoder.queueInputBuffer(inIdx, 0, payload.length, ptsUs, 0);
                            ptsUs += frameUs;
                        }
                        int outIdx = decoder.dequeueOutputBuffer(outInfo, 20_000L);
                        while (outIdx >= 0) {
                            ByteBuffer outBuf = decoder.getOutputBuffer(outIdx);
                            if (outBuf != null && outInfo.size > 0) {
                                byte[] pcm = new byte[outInfo.size];
                                outBuf.position(outInfo.offset);
                                outBuf.limit(outInfo.offset + outInfo.size);
                                outBuf.get(pcm);
                                fos.write(pcm);
                            }
                            decoder.releaseOutputBuffer(outIdx, false);
                            outIdx = decoder.dequeueOutputBuffer(outInfo, 0L);
                        }
                    } else {
                        fos.write(payload);
                    }
                }
            }
        } catch (Throwable t) {
            if (log != null && activeFlag.get()) {
                log.event("TELEPHONY_UL_WARN", "exception=" + t.getClass().getSimpleName() + " rx=" + rxPackets);
            }
        } finally {
            if (decoder != null) {
                try { decoder.stop(); } catch (Throwable ignored) {}
                try { decoder.release(); } catch (Throwable ignored) {}
            }
            if (log != null) {
                log.event("TELEPHONY_UL_STOPPED", "rxPackets=" + rxPackets);
            }
            stopAll.run();
        }
    }

    private static MediaCodec createOpusEncoder(int sampleRate) throws Exception {
        MediaCodec codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS);
        MediaFormat fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, sampleRate, 1);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, sampleRate >= 24000 ? 32000 : 24000);
        fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4096);
        codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        codec.start();
        return codec;
    }

    private static MediaCodec createOpusDecoder(int sampleRate) throws Exception {
        MediaCodec codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS);
        MediaFormat fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, sampleRate, 1);
        // Standard 19-byte RFC 7845 OpusHead CSD-0 (mono, 0 pre-skip, input sample rate)
        byte[] opusHead = new byte[] {
            'O', 'p', 'u', 's', 'H', 'e', 'a', 'd',
            1, 1, 0, 0,
            (byte) (sampleRate & 0xFF),
            (byte) ((sampleRate >>> 8) & 0xFF),
            (byte) ((sampleRate >>> 16) & 0xFF),
            (byte) ((sampleRate >>> 24) & 0xFF),
            0, 0, 0
        };
        fmt.setByteBuffer("csd-0", ByteBuffer.wrap(opusHead));
        fmt.setByteBuffer("csd-1", ByteBuffer.wrap(new byte[8]));
        fmt.setByteBuffer("csd-2", ByteBuffer.wrap(new byte[8]));
        codec.configure(fmt, null, null, 0);
        codec.start();
        return codec;
    }
}
