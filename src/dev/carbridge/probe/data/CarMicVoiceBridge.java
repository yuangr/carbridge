// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.content.Context;
import android.content.Intent;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.view.KeyEvent;

import java.io.IOException;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import dev.carbridge.probe.domain.CarPlayMicProtocol;
import dev.carbridge.probe.domain.ProbeSession;

/**
 * Receives CarPlay encrypted head-unit microphone RTP packets ({@code type=107} or shared
 * {@code type=100 speechRecognition}), decodes PCM16/Opus audio in-memory, feeds Android 13+
 * {@link SpeechRecognizer} over a pipe when available, and dispatches voice intents or falls
 * back cleanly to {@code KEYCODE_VOICE_ASSIST}. Never writes PCM or raw speech text to disk/logs.
 */
public final class CarMicVoiceBridge {

    private static final AtomicInteger CAPTURE_GENERATION = new AtomicInteger(0);

    private CarMicVoiceBridge() {}

    /** Entry point matching {@link dev.carbridge.probe.domain.StreamSetupProbe.CarMicCaptureHandler}. */
    public static boolean startCapture(
            DatagramSocket udpSock,
            CarPlayMicProtocol.MicStreamSpec spec,
            byte[] inputKey32,
            String peerHost,
            int peerPort,
            AtomicBoolean activeFlag,
            BooleanSupplier canceled,
            Runnable onFinished,
            ProbeSession.Log log) {
        if (udpSock == null || spec == null || spec.format == null
                || inputKey32 == null || inputKey32.length != 32) {
            return false;
        }
        final int myGen = CAPTURE_GENERATION.incrementAndGet();
        Thread worker = new Thread(() -> runCaptureSession(
            myGen, udpSock, spec, inputKey32, peerHost, peerPort, activeFlag, canceled, onFinished, log),
            "CarPlay-Mic-Uplink");
        worker.setDaemon(true);
        worker.start();
        return true;
    }

    private static void runCaptureSession(
            int myGen,
            DatagramSocket udpSock,
            CarPlayMicProtocol.MicStreamSpec spec,
            byte[] inputKey32,
            String peerHost,
            int peerPort,
            AtomicBoolean activeFlag,
            BooleanSupplier canceled,
            Runnable onFinished,
            ProbeSession.Log log) {
        CarPlayMicProtocol.RtpDecryptor decryptor = new CarPlayMicProtocol.RtpDecryptor(inputKey32);
        CarPlayMicProtocol.SpeechEndDetector vad = new CarPlayMicProtocol.SpeechEndDetector();
        MediaCodec opusDecoder = null;
        MediaCodec.BufferInfo codecInfo = new MediaCodec.BufferInfo();
        ParcelFileDescriptor readEnd = null;
        OutputStream pipeOut = null;
        final SpeechRecognizer[] recognizerHolder = new SpeechRecognizer[1];
        final AtomicBoolean recognizerDone = new AtomicBoolean(false);
        final CountDownLatch asrResultLatch = new CountDownLatch(1);
        final AtomicBoolean intentDispatched = new AtomicBoolean(false);

        try {
            udpSock.setSoTimeout(150);
            InetAddress expectedAddr = null;
            try {
                if (peerHost != null && !peerHost.trim().isEmpty()) {
                    expectedAddr = InetAddress.getByName(peerHost.trim());
                }
            } catch (Exception ignored) {}

            if (spec.format.opus) {
                opusDecoder = createOpusDecoder(spec.format.sampleRateHz);
            }

            Context ctx = CarDisplayController.getAppContext();
            if (Build.VERSION.SDK_INT >= 33 && ctx != null) {
                try {
                    ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
                    readEnd = pipe[0];
                    pipeOut = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]);
                    startSpeechRecognizerOnMain(
                        ctx,
                        readEnd,
                        spec.format.sampleRateHz,
                        recognizerHolder,
                        recognizerDone,
                        asrResultLatch,
                        intentDispatched,
                        log);
                } catch (Throwable asrInitErr) {
                    if (log != null) {
                        log.event("MIC_ASR_PIPE_UNAVAILABLE", "class=" + asrInitErr.getClass().getSimpleName());
                    }
                    closeQuietly(pipeOut);
                    pipeOut = null;
                    closeQuietly(readEnd);
                    readEnd = null;
                }
            }

            if (log != null) {
                log.event("MIC_CAPTURE_STARTED",
                    spec.summary() + " peerPort=" + peerPort + " asrPipe=" + (pipeOut != null));
            }

            byte[] rxBuf = new byte[4096];
            DatagramPacket pkt = new DatagramPacket(rxBuf, rxBuf.length);
            long startMs = System.currentTimeMillis();
            long lastAuthMs = startMs;
            int learnedSenderPort = peerPort > 0 ? peerPort : 0;
            String endReason = "stopped";

            while (CAPTURE_GENERATION.get() == myGen
                    && (activeFlag == null || activeFlag.get())
                    && (canceled == null || !canceled.getAsBoolean())) {
                long nowMs = System.currentTimeMillis();
                if (nowMs - startMs >= CarPlayMicProtocol.MAX_CAPTURE_MS) {
                    endReason = "max_duration_20s";
                    break;
                }
                if (decryptor.authenticated == 0L && (nowMs - startMs) >= CarPlayMicProtocol.STARTUP_NO_PACKET_TIMEOUT_MS) {
                    endReason = "startup_timeout_5s";
                    break;
                }
                if (decryptor.authenticated > 0L && (nowMs - lastAuthMs) >= CarPlayMicProtocol.MID_STREAM_IDLE_TIMEOUT_MS) {
                    endReason = "idle_timeout_3s";
                    break;
                }
                try {
                    pkt.setData(rxBuf, 0, rxBuf.length);
                    udpSock.receive(pkt);
                } catch (SocketTimeoutException timeoutEx) {
                    continue;
                }

                if (expectedAddr != null && pkt.getAddress() != null
                        && !expectedAddr.equals(pkt.getAddress())
                        && !(expectedAddr.isLoopbackAddress() && pkt.getAddress().isLoopbackAddress())) {
                    continue;
                }
                if (learnedSenderPort > 0 && pkt.getPort() != learnedSenderPort) {
                    continue;
                }
                byte[] plain = decryptor.decryptPacket(pkt.getData(), pkt.getLength());
                if (plain == null) {
                    continue;
                }
                if (learnedSenderPort == 0 && pkt.getPort() > 0) {
                    learnedSenderPort = pkt.getPort();
                }
                lastAuthMs = System.currentTimeMillis();

                byte[] pcm16 = spec.format.opus
                    ? decodeOpusFrame(opusDecoder, codecInfo, plain)
                    : plain;
                if (pcm16 != null && pcm16.length >= 2) {
                    if (pipeOut != null && !recognizerDone.get()) {
                        try {
                            pipeOut.write(pcm16);
                        } catch (IOException pipeClosed) {
                            closeQuietly(pipeOut);
                            pipeOut = null;
                        }
                    }
                    if (vad.onPcm16Frame(pcm16, 0, pcm16.length, spec.format.sampleRateHz)) {
                        endReason = "vad_end_of_speech";
                        break;
                    }
                }
            }

            closeQuietly(pipeOut);
            pipeOut = null;

            if (recognizerHolder[0] != null && vad.totalSamples > 0 && !intentDispatched.get()) {
                try {
                    asrResultLatch.await(1500L, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }

            if (log != null) {
                log.event("MIC_CAPTURE_FINISHED",
                    "reason=" + endReason
                        + " auth=" + decryptor.authenticated
                        + " rej=" + decryptor.rejected
                        + " dup=" + decryptor.duplicates
                        + " lost=" + decryptor.lost
                        + " " + vad.sanitizedSummary(spec.format.sampleRateHz));
            }

            if (!intentDispatched.get() && (canceled == null || !canceled.getAsBoolean())) {
                if (log != null) {
                    log.event("MIC_VOICE_FALLBACK_ASSIST",
                        "reason=" + (vad.totalSamples == 0 ? "no_audio" : "asr_no_intent"));
                }
                CarDisplayController.dispatchVoiceAssist(2);
            }
        } catch (Throwable ex) {
            if (log != null) {
                log.event("MIC_CAPTURE_ERR", "class=" + ex.getClass().getSimpleName());
            }
        } finally {
            closeQuietly(pipeOut);
            closeQuietly(readEnd);
            if (opusDecoder != null) {
                try { opusDecoder.stop(); } catch (Throwable ignored) {}
                try { opusDecoder.release(); } catch (Throwable ignored) {}
            }
            if (recognizerHolder[0] != null) {
                final SpeechRecognizer sr = recognizerHolder[0];
                new Handler(Looper.getMainLooper()).post(() -> {
                    try { sr.destroy(); } catch (Throwable ignored) {}
                });
            }
            try { udpSock.close(); } catch (Throwable ignored) {}
            if (activeFlag != null) activeFlag.set(false);
            if (onFinished != null) {
                try { onFinished.run(); } catch (Throwable ignored) {}
            }
        }
    }

    private static void startSpeechRecognizerOnMain(
            Context ctx,
            ParcelFileDescriptor audioReadEnd,
            int sampleRateHz,
            SpeechRecognizer[] holder,
            AtomicBoolean doneFlag,
            CountDownLatch resultLatch,
            AtomicBoolean dispatchedFlag,
            ProbeSession.Log log) {
        if (Build.VERSION.SDK_INT < 33 || ctx == null || audioReadEnd == null) return;
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                if (!SpeechRecognizer.isRecognitionAvailable(ctx)) {
                    if (log != null) {
                        log.event("MIC_ASR_UNAVAILABLE", "recognition_service_absent");
                    }
                    doneFlag.set(true);
                    resultLatch.countDown();
                    return;
                }
                SpeechRecognizer sr = SpeechRecognizer.createSpeechRecognizer(ctx);
                holder[0] = sr;
                sr.setRecognitionListener(new RecognitionListener() {
                    @Override public void onReadyForSpeech(Bundle params) {}
                    @Override public void onBeginningOfSpeech() {}
                    @Override public void onRmsChanged(float rmsdB) {}
                    @Override public void onBufferReceived(byte[] buffer) {}
                    @Override public void onEndOfSpeech() {}
                    @Override public void onPartialResults(Bundle partialResults) {}
                    @Override public void onEvent(int eventType, Bundle params) {}

                    @Override public void onError(int error) {
                        doneFlag.set(true);
                        if (log != null) {
                            log.event("MIC_ASR_ERROR", "code=" + error);
                        }
                        resultLatch.countDown();
                    }

                    @Override public void onResults(Bundle results) {
                        doneFlag.set(true);
                        ArrayList<String> list = results != null
                            ? results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            : null;
                        String top = (list != null && !list.isEmpty()) ? list.get(0) : "";
                        CarPlayMicProtocol.VoiceCommandIntent intent =
                            CarPlayMicProtocol.VoiceCommandIntent.parse(top);
                        if (log != null) {
                            log.event("MIC_ASR_DISPATCHED",
                                "intent=" + intent.kind.name() + " queryLen=" + intent.targetQuery.length());
                        }
                        dispatchVoiceIntent(intent, dispatchedFlag, log);
                        resultLatch.countDown();
                    }
                });
                Intent recogIntent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
                recogIntent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
                recogIntent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN");
                recogIntent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, audioReadEnd);
                recogIntent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1);
                recogIntent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT);
                recogIntent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, sampleRateHz);
                sr.startListening(recogIntent);
            } catch (Throwable ex) {
                doneFlag.set(true);
                if (log != null) {
                    log.event("MIC_ASR_START_FAILED", "class=" + ex.getClass().getSimpleName());
                }
                resultLatch.countDown();
            }
        });
    }

    private static void dispatchVoiceIntent(
            CarPlayMicProtocol.VoiceCommandIntent intent,
            AtomicBoolean dispatchedFlag,
            ProbeSession.Log log) {
        if (intent == null) return;
        switch (intent.kind) {
            case NAVIGATE:
                if (CarDisplayController.launchAmapVoiceNavigation(intent.targetQuery, log)) {
                    dispatchedFlag.set(true);
                }
                break;
            case MEDIA_NEXT:
                CarDisplayController.dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT);
                dispatchedFlag.set(true);
                break;
            case MEDIA_PREV:
                CarDisplayController.dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS);
                dispatchedFlag.set(true);
                break;
            case MEDIA_PAUSE:
                CarDisplayController.dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE);
                dispatchedFlag.set(true);
                break;
            case MEDIA_PLAY:
                CarDisplayController.dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY);
                dispatchedFlag.set(true);
                break;
            case ASSISTANT:
            default:
                CarDisplayController.dispatchVoiceAssist(2);
                dispatchedFlag.set(true);
                break;
        }
    }

    private static MediaCodec createOpusDecoder(int sampleRateHz) {
        try {
            MediaCodec dec = MediaCodec.createDecoderByType("audio/opus");
            MediaFormat fmt = MediaFormat.createAudioFormat("audio/opus", sampleRateHz, 1);
            byte[] opusHead = new byte[19];
            opusHead[0] = 'O'; opusHead[1] = 'p'; opusHead[2] = 'u'; opusHead[3] = 's';
            opusHead[4] = 'H'; opusHead[5] = 'e'; opusHead[6] = 'a'; opusHead[7] = 'd';
            opusHead[8] = 1; // version
            opusHead[9] = 1; // mono channel
            opusHead[10] = 0x38; opusHead[11] = 0x01; // 312 samples pre-skip
            ByteBuffer.wrap(opusHead, 12, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(sampleRateHz);
            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(opusHead));
            byte[] zero8 = new byte[8];
            byte[] preRoll8 = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(80_000_000L).array();
            fmt.setByteBuffer("csd-1", ByteBuffer.wrap(zero8));
            fmt.setByteBuffer("csd-2", ByteBuffer.wrap(preRoll8));
            dec.configure(fmt, null, null, 0);
            dec.start();
            return dec;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static byte[] decodeOpusFrame(MediaCodec dec, MediaCodec.BufferInfo info, byte[] opusPayload) {
        if (dec == null || opusPayload == null || opusPayload.length == 0) return null;
        try {
            int inIdx = dec.dequeueInputBuffer(5_000L);
            if (inIdx >= 0) {
                ByteBuffer inBuf = dec.getInputBuffer(inIdx);
                if (inBuf != null && inBuf.remaining() >= opusPayload.length) {
                    inBuf.clear();
                    inBuf.put(opusPayload);
                    dec.queueInputBuffer(inIdx, 0, opusPayload.length, 0L, 0);
                }
            }
            int outIdx = dec.dequeueOutputBuffer(info, 5_000L);
            if (outIdx >= 0) {
                try {
                    ByteBuffer outBuf = dec.getOutputBuffer(outIdx);
                    if (outBuf != null && info.size > 0) {
                        outBuf.position(info.offset);
                        outBuf.limit(info.offset + info.size);
                        byte[] pcm = new byte[info.size];
                        outBuf.get(pcm);
                        return pcm;
                    }
                } finally {
                    dec.releaseOutputBuffer(outIdx, false);
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try { c.close(); } catch (Throwable ignored) {}
        }
    }
}
