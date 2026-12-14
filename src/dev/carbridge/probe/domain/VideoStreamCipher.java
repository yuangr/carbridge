// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Stateful ChaCha20-Poly1305 AEAD framer and serialized TCP writer for CarPlay screen streams
 * ({@code type=110}) on HAP {@code Pair-Verify} sessions.
 *
 * <p>Matches the CarPlay/AirPlay screen cipher wire specification:
 * <ul>
 *   <li>Stream key: {@code HKDF-SHA512(hapSharedKey, "DataStream-Salt" + streamConnectionID, "DataStream-Output-Encryption-Key")}</li>
 *   <li>{@code VideoConfig (opcode=1)} &amp; keep-alives ({@code opcode=2/5}): unencrypted payload, do not advance frame nonce</li>
 *   <li>{@code VideoFrame (opcode=0)}: header {@code body_size = plainLen + 16}, {@code small_param = 0},
 *       12-byte nonce {@code 0x00000000 || uint64_le(frameCounter++)}, full 128-byte header passed as AAD</li>
 * </ul>
 *
 * <p>All writes to the bound TCP socket share one lock so concurrent threads (pump loop and event
 * burst handler) never interleave frame bytes or reorder monotonic frame nonces.
 */
public final class VideoStreamCipher {

    public static final int TAG_BYTES = 16;

    private final Socket boundSocket;
    private final byte[] streamKey;
    private final long streamConnectionId;
    private final SecretKeySpec reusableKeySpec;
    private final Cipher reusableCipher;
    private final Object sendLock = new Object();
    private final byte[] txNonce = new byte[12];
    private byte[] txPacketBuf = new byte[H264VideoStreamer.AIRPLAY_HEADER_SIZE + 131072 + TAG_BYTES];
    private long frameCounter = 0L;
    private boolean codecConfigSent = false;
    private boolean firstEncryptedFrameLogged = false;
    private volatile ProbeSession.Log defaultLog;
    private volatile long lastWriteMs = 0L;
    private long bytesSinceKeepalive = 0L;
    private int framesSinceKeepalive = 0;
    private long lastKeepaliveNanos = System.nanoTime();

    private VideoStreamCipher(Socket boundSocket, byte[] streamKey, long streamConnectionId) {
        if (streamKey == null || streamKey.length != 32) {
            throw new IllegalArgumentException("Stream key must be 32 bytes");
        }
        this.boundSocket = boundSocket;
        this.streamKey = streamKey.clone();
        this.streamConnectionId = streamConnectionId;
        this.reusableKeySpec = new SecretKeySpec(this.streamKey, "ChaCha20");
        Cipher cached = null;
        try {
            cached = Cipher.getInstance("ChaCha20-Poly1305");
        } catch (Throwable t) {
            try {
                cached = Cipher.getInstance("ChaCha20/Poly1305/NoPadding");
            } catch (Throwable ignored) {}
        }
        this.reusableCipher = cached;
    }

    private static void writeScreenFrameHeaderInto(byte[] buf, int wireBodySize, long ntpTimestamp) {
        Arrays.fill(buf, 0, H264VideoStreamer.AIRPLAY_HEADER_SIZE, (byte) 0);
        buf[0] = (byte) (wireBodySize & 0xFF);
        buf[1] = (byte) ((wireBodySize >> 8) & 0xFF);
        buf[2] = (byte) ((wireBodySize >> 16) & 0xFF);
        buf[3] = (byte) ((wireBodySize >> 24) & 0xFF);
        buf[4] = H264VideoStreamer.TYPE_VIDEO_BITSTREAM;
        for (int i = 0; i < 8; i++) {
            buf[8 + i] = (byte) ((ntpTimestamp >> (i * 8)) & 0xFF);
        }
    }

    private static void writeCounterNonceInto(byte[] nonce12, long seq) {
        nonce12[0] = 0;
        nonce12[1] = 0;
        nonce12[2] = 0;
        nonce12[3] = 0;
        for (int i = 0; i < 8; i++) {
            nonce12[4 + i] = (byte) ((seq >>> (i * 8)) & 0xFFL);
        }
    }
    private byte[] encryptLocked(byte[] nonce, byte[] plainPayload, byte[] header128)
            throws GeneralSecurityException {
        if (reusableCipher != null) {
            reusableCipher.init(Cipher.ENCRYPT_MODE, reusableKeySpec, new IvParameterSpec(nonce));
            if (header128 != null && header128.length > 0) {
                reusableCipher.updateAAD(header128);
            }
            return reusableCipher.doFinal(plainPayload);
        }
        return HapCrypto.chacha20Poly1305Encrypt(streamKey, nonce, plainPayload, header128);
    }

    /**
     * Derives the 32-byte ChaCha20-Poly1305 screen output key for a paired HAP session.
     */
    public static byte[] deriveDataStreamOutputKey(byte[] hapSharedKey, long streamConnectionId)
            throws GeneralSecurityException {
        if (hapSharedKey == null || hapSharedKey.length < 32) {
            throw new IllegalArgumentException("hapSharedKey must be at least 32 bytes");
        }
        String salt = "DataStream-Salt" + streamConnectionId;
        return HapCrypto.deriveHapKey(hapSharedKey, salt, "DataStream-Output-Encryption-Key");
    }

    /**
     * Creates a stateful screen stream cipher bound to {@code tcpSocket} using keys derived from
     * {@code hapSharedKey} and {@code streamConnectionId}.
     */
    public static VideoStreamCipher forPairVerify(Socket tcpSocket, byte[] hapSharedKey, long streamConnectionId)
            throws GeneralSecurityException {
        if (tcpSocket == null) {
            throw new IllegalArgumentException("tcpSocket cannot be null");
        }
        long connId = streamConnectionId != 0L ? streamConnectionId : 1L;
        return new VideoStreamCipher(tcpSocket, deriveDataStreamOutputKey(hapSharedKey, connId), connId);
    }

    /**
     * Creates a standalone in-memory cipher instance without a live socket (primarily for tests).
     */
    public static VideoStreamCipher forTestKey(byte[] hapSharedKey, long streamConnectionId)
            throws GeneralSecurityException {
        long connId = streamConnectionId != 0L ? streamConnectionId : 1L;
        return new VideoStreamCipher(null, deriveDataStreamOutputKey(hapSharedKey, connId), connId);
    }

    public boolean matchesSocket(Socket sock) {
        return sock != null && sock == boundSocket && sock.isConnected() && !sock.isClosed();
    }

    public boolean hasSentCodecConfig() {
        synchronized (sendLock) {
            return codecConfigSent;
        }
    }

    public void markCodecConfigSent() {
        synchronized (sendLock) {
            codecConfigSent = true;
        }
    }

    public long getStreamConnectionId() {
        return streamConnectionId;
    }

    public long getFrameCounter() {
        synchronized (sendLock) {
            return frameCounter;
        }
    }

    public long getLastWriteMs() {
        return lastWriteMs;
    }

    public void setDefaultLog(ProbeSession.Log log) {
        this.defaultLog = log;
    }

    /**
     * Builds the 128-byte header and seals {@code plainPayload} with the next monotonic counter
     * nonce using ChaCha20-Poly1305 AEAD (with the exact 128-byte header as AAD).
     */
    public byte[] sealVideoFramePacket(byte[] plainPayload, long ntpTimestamp) throws GeneralSecurityException {
        if (plainPayload == null || plainPayload.length == 0) {
            throw new IllegalArgumentException("plainPayload cannot be empty");
        }
        synchronized (sendLock) {
            long seq = frameCounter++;
            int wireBodyLen = plainPayload.length + TAG_BYTES;
            byte[] header128 = H264VideoStreamer.buildScreenFrameHeader(wireBodyLen, ntpTimestamp);
            byte[] nonce = HapStreamCipher.encodeCounterNonce(seq);
            byte[] ciphertextAndTag = encryptLocked(nonce, plainPayload, header128);
            byte[] packet = new byte[header128.length + ciphertextAndTag.length];
            System.arraycopy(header128, 0, packet, 0, header128.length);
            System.arraycopy(ciphertextAndTag, 0, packet, header128.length, ciphertextAndTag.length);
            return packet;
        }
    }

    /**
     * Encrypts and atomically writes one {@code VideoFrame (opcode=0)} packet over TCP.
     *
     * @return true when the encrypted frame was written to the socket
     */
    public boolean sendEncryptedVideoFrame(Socket tcpSock, byte[] plainPayload, long ntpTimestamp,
                                           int width, int height, ProbeSession.Log log) {
        if (tcpSock == null || !tcpSock.isConnected() || tcpSock.isClosed()) {
            VideoSendStats.onTcpUnavailable();
            return false;
        }
        if (plainPayload == null || plainPayload.length == 0) {
            return false;
        }
        synchronized (sendLock) {
            if (!codecConfigSent) {
                return false;
            }
            ProbeSession.Log effLog = (log != null) ? log : defaultLog;
            long seq = frameCounter;
            final int hdrLen = H264VideoStreamer.AIRPLAY_HEADER_SIZE;
            final int wireBodyLen;
            final int totalLen;
            try {
                int expectedWireBody = plainPayload.length + TAG_BYTES;
                int needed = hdrLen + expectedWireBody;
                if (txPacketBuf.length < needed) {
                    txPacketBuf = new byte[needed + 32768];
                }
                writeScreenFrameHeaderInto(txPacketBuf, expectedWireBody, ntpTimestamp);
                writeCounterNonceInto(txNonce, seq);
                if (reusableCipher != null) {
                    reusableCipher.init(Cipher.ENCRYPT_MODE, reusableKeySpec, new IvParameterSpec(txNonce));
                    reusableCipher.updateAAD(txPacketBuf, 0, hdrLen);
                    wireBodyLen = reusableCipher.doFinal(plainPayload, 0, plainPayload.length, txPacketBuf, hdrLen);
                } else {
                    byte[] aadCopy = Arrays.copyOf(txPacketBuf, hdrLen);
                    byte[] ct = HapCrypto.chacha20Poly1305Encrypt(streamKey, txNonce, plainPayload, aadCopy);
                    if (txPacketBuf.length < hdrLen + ct.length) {
                        txPacketBuf = new byte[hdrLen + ct.length + 32768];
                        System.arraycopy(aadCopy, 0, txPacketBuf, 0, hdrLen);
                    }
                    System.arraycopy(ct, 0, txPacketBuf, hdrLen, ct.length);
                    wireBodyLen = ct.length;
                }
                totalLen = hdrLen + wireBodyLen;
                frameCounter = seq + 1L;
            } catch (Exception cryptoEx) {
                VideoSendStats.onTcpFailed(cryptoEx.getClass().getSimpleName());
                if (effLog != null) {
                    effLog.event("VIDEO_CIPHER_WARN", "ChaCha20-Poly1305 视频帧加密失败: " + cryptoEx.getClass().getSimpleName());
                }
                return false;
            }

            try {
                long writeStartNs = System.nanoTime();
                OutputStream out = tcpSock.getOutputStream();
                out.write(txPacketBuf, 0, totalLen);
                out.flush();
                long writeMs = Math.max(0L, (System.nanoTime() - writeStartNs) / 1_000_000L);
                lastWriteMs = writeMs;
                framesSinceKeepalive++;
                bytesSinceKeepalive += plainPayload.length;
                VideoSendStats.onTcpSent(totalLen, writeMs);
                if (!firstEncryptedFrameLogged && effLog != null) {
                    firstEncryptedFrameLogged = true;
                    effLog.event("VIDEO_ENCRYPTED_FRAME_SENT",
                        "已发送 ChaCha20-Poly1305 加密 VideoFrame (seq=" + seq
                        + ", streamConnId=" + streamConnectionId
                        + ", plainLen=" + plainPayload.length
                        + ", wireBodyLen=" + wireBodyLen
                        + ", size=" + width + "x" + height + ")");
                }
                return true;
            } catch (IOException tcpEx) {
                VideoSendStats.onTcpFailed(tcpEx.getClass().getSimpleName());
                try { tcpSock.close(); } catch (Exception ignored) {}
                return false;
            }
        }
    }

    /**
     * Atomically writes the initial unencrypted {@code VideoConfig} (plus optional leading heartbeat
     * header) at most once per cipher instance so concurrent burst/pump threads never reset the
     * receiver decoder or reorder {@code seq=0} ahead of {@code VideoConfig}.
     */
    public boolean sendConfigPacketOnce(Socket tcpSock, byte[] optHeartbeatHdr, byte[] configHdr, byte[] configPayload) {
        if (tcpSock == null || !tcpSock.isConnected() || tcpSock.isClosed() || configHdr == null) {
            VideoSendStats.onTcpUnavailable();
            return false;
        }
        int payloadLen = (configPayload != null) ? configPayload.length : 0;
        int hbLen = (optHeartbeatHdr != null) ? optHeartbeatHdr.length : 0;
        byte[] fullPacket = new byte[hbLen + configHdr.length + payloadLen];
        if (hbLen > 0) {
            System.arraycopy(optHeartbeatHdr, 0, fullPacket, 0, hbLen);
        }
        System.arraycopy(configHdr, 0, fullPacket, hbLen, configHdr.length);
        if (payloadLen > 0) {
            System.arraycopy(configPayload, 0, fullPacket, hbLen + configHdr.length, payloadLen);
        }
        synchronized (sendLock) {
            if (codecConfigSent) {
                return false;
            }
            try {
                OutputStream out = tcpSock.getOutputStream();
                out.write(fullPacket);
                out.flush();
                codecConfigSent = true;
                VideoSendStats.onTcpSent();
                return true;
            } catch (Exception tcpEx) {
                VideoSendStats.onTcpFailed(tcpEx.getClass().getSimpleName());
                try { tcpSock.close(); } catch (Exception ignored) {}
                return false;
            }
        }
    }

    /**
     * Snapshots and resets per-interval frame/byte counters and encodes a {@code ScreenSenderStats}
     * binary plist for AirPlay {@code KeepAliveWithBody (opcode=5)}.
     */
    public byte[] drainKeepAliveStatsBody() {
        synchronized (sendLock) {
            long nowNanos = System.nanoTime();
            double elapsedSec = Math.max(1e-6d, (nowNanos - lastKeepaliveNanos) / 1_000_000_000.0d);
            lastKeepaliveNanos = nowNanos;
            int frames = framesSinceKeepalive;
            long bytes = bytesSinceKeepalive;
            framesSinceKeepalive = 0;
            bytesSinceKeepalive = 0L;
            double txUsageAvg = bytes / elapsedSec;
            int encoderFps = (int) Math.round(frames / elapsedSec);
            return H264VideoStreamer.buildKeepAliveStatsBody(txUsageAvg, encoderFps, frames, 0, 0.0d);
        }
    }

    /**
     * Writes an unencrypted message ({@code VideoConfig} or {@code KeepAlive}) to the TCP stream
     * under the cipher's send lock so it never interleaves with an encrypted frame or reorders writes.
     */
    public void sendPlaintextPacket(Socket tcpSock, byte[] header128, byte[] payload) {
        int payloadLen = (payload != null) ? payload.length : 0;
        byte[] fullPacket = new byte[header128.length + payloadLen];
        System.arraycopy(header128, 0, fullPacket, 0, header128.length);
        if (payloadLen > 0) {
            System.arraycopy(payload, 0, fullPacket, header128.length, payloadLen);
        }

        if (tcpSock == null || !tcpSock.isConnected() || tcpSock.isClosed()) {
            VideoSendStats.onTcpUnavailable();
            return;
        }
        synchronized (sendLock) {
            try {
                OutputStream out = tcpSock.getOutputStream();
                out.write(fullPacket);
                out.flush();
                VideoSendStats.onTcpSent();
            } catch (Exception tcpEx) {
                VideoSendStats.onTcpFailed(tcpEx.getClass().getSimpleName());
                try { tcpSock.close(); } catch (Exception ignored) {}
            }
        }
    }
}
