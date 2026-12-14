// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/**
 * Bounded outbound TCP client for AirPlay Data Stream {@code type=130} (tunneled WLAN iAP2).
 *
 * <p>Auto-detects whether the accessory head unit sends plaintext iAP2 ({@code FF 55 / FF 5A}) or
 * HAP 2-byte little-endian AEAD framing keyed via {@code HKDF-SHA512(hapSharedKey,
 * "DataStream-Salt" + seed, "DataStream-Input/Output-Encryption-Key")}, then delegates the
 * protocol loop to {@link WlanIap2Server#runIap2Session}.
 */
public final class AirPlayIap2TunnelClient {

    private static final int CONNECT_TIMEOUT_MS = 4000;
    private static final int INITIAL_READ_DEADLINE_MS = 3500;
    private static final int SOCKET_TIMEOUT_MS = 1500;

    private AirPlayIap2TunnelClient() {}

    /**
     * Spawns a daemon thread to connect to {@code targetHost:dataPort}, auto-detect framing on the
     * first chunk, and run the tunneled WLAN iAP2 handshake until closed or canceled.
     */
    public static Thread startAsync(
            final String targetHost,
            final int dataPort,
            final RtspRunState st,
            final long seed,
            final BooleanSupplier canceled,
            final ProbeSession.Log log) {
        final BooleanSupplier effCanceled = canceled != null ? canceled : () -> false;
        final ProbeSession.Log effLog = log != null ? log : (stage, detail) -> {};
        final long effSeed = seed > 0L ? seed : 130L;
        Thread thread = new Thread(() -> runClient(targetHost, dataPort, st, effSeed, effCanceled, effLog),
            "CarPlay-iAP2-Tunnel-130");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void runClient(
            String targetHost,
            int dataPort,
            RtspRunState st,
            long seed,
            BooleanSupplier canceled,
            ProbeSession.Log log) {
        if (targetHost == null || targetHost.trim().isEmpty() || dataPort < 1 || dataPort > 65535) {
            return;
        }
        Socket sock = null;
        try {
            sock = new Socket();
            InetAddress bindAddr = st != null ? RtspRunState.parseNonLoopbackIpv4(st.localIp) : null;
            if (bindAddr != null) {
                try {
                    sock.bind(new InetSocketAddress(bindAddr, 0));
                } catch (Exception bindErr) {
                    try { sock.close(); } catch (Exception ignored) {}
                    sock = new Socket();
                }
            }
            sock.connect(new InetSocketAddress(targetHost.trim(), dataPort), CONNECT_TIMEOUT_MS);
            sock.setTcpNoDelay(true);
            sock.setSoTimeout(SOCKET_TIMEOUT_MS);
            if (st != null) {
                Socket prev = st.activeIap2TunnelTcp.getAndSet(sock);
                if (prev != null && prev != sock) {
                    try { prev.close(); } catch (Exception ignored) {}
                }
            }
            log.event("TUNNEL_130_TCP_CONNECTED", "target=" + targetHost + ":" + dataPort
                + " localPort=" + sock.getLocalPort() + " seed=" + seed);

            InputStream rawIn = sock.getInputStream();
            OutputStream rawOut = sock.getOutputStream();
            long deadline = System.currentTimeMillis() + INITIAL_READ_DEADLINE_MS;
            int b0 = readByteUntilDeadline(rawIn, canceled, deadline);
            if (b0 < 0) {
                log.event("TUNNEL_130_EOF", "reason=no_initial_bytes");
                return;
            }
            int b1 = readByteUntilDeadline(rawIn, canceled, deadline);
            if (b1 < 0) {
                log.event("TUNNEL_130_EOF", "reason=truncated_header");
                return;
            }

            String clientId = PairingProbe.DEFAULT_PERSISTENT_PAIRING_ID;
            AtomicBoolean closedFlag = new AtomicBoolean(false);
            AtomicBoolean doneFlag = st != null ? st.iap2TunnelHandshakeDone : new AtomicBoolean(false);

            if (b0 == 0xFF && (b1 == 0x55 || b1 == 0x5A)) {
                log.event("TUNNEL_130_MODE", "mode=plaintext");
                byte[] initBuf = new byte[] { (byte) b0, (byte) b1 };
                WlanIap2Server.runIap2Session(sock, initBuf, initBuf.length, rawIn, rawOut, 1,
                    clientId, closedFlag, canceled, doneFlag, log, "TUNNEL_130_IAP2");
                return;
            }

            int blockLen = (b0 & 0xFF) | ((b1 & 0xFF) << 8);
            byte[] sharedKey = st != null ? st.hapSharedKey : null;
            if (blockLen >= 1 && blockLen <= HapStreamCipher.MAX_BLOCK_PLAINTEXT
                    && sharedKey != null && sharedKey.length >= 32) {
                byte[] cipherAndTag = new byte[blockLen + HapStreamCipher.TAG_BYTES];
                if (!readFullyUntilDeadline(rawIn, cipherAndTag, canceled, deadline)) {
                    log.event("TUNNEL_130_EOF", "reason=truncated_aead_block blockLen=" + blockLen);
                    return;
                }
                String salt = "DataStream-Salt" + seed;
                byte[] outKey = HapCrypto.deriveHapKey(sharedKey, salt, "DataStream-Output-Encryption-Key");
                byte[] inKey = HapCrypto.deriveHapKey(sharedKey, salt, "DataStream-Input-Encryption-Key");
                byte[] nonce0 = HapStreamCipher.encodeCounterNonce(0L);
                byte[] aad = new byte[] { (byte) b0, (byte) b1 };

                byte[] firstPlain = HapCrypto.chacha20Poly1305Decrypt(inKey, nonce0, cipherAndTag, aad);
                byte[] activeReadKey = inKey;
                byte[] activeWriteKey = outKey;
                String keyDir = "standard";
                if (firstPlain == null || firstPlain.length != blockLen) {
                    firstPlain = HapCrypto.chacha20Poly1305Decrypt(outKey, nonce0, cipherAndTag, aad);
                    activeReadKey = outKey;
                    activeWriteKey = inKey;
                    keyDir = "swapped";
                }
                if (firstPlain != null && firstPlain.length == blockLen) {
                    log.event("TUNNEL_130_MODE", "mode=hap_aead key_dir=" + keyDir
                        + " first_plain_len=" + firstPlain.length);
                    HapStreamCipher.HapInputStream hapIn = new HapStreamCipher.HapInputStream(rawIn, activeReadKey, 1L);
                    HapStreamCipher.HapOutputStream hapOut = new HapStreamCipher.HapOutputStream(rawOut, activeWriteKey);
                    WlanIap2Server.runIap2Session(sock, firstPlain, firstPlain.length, hapIn, hapOut, 1,
                        clientId, closedFlag, canceled, doneFlag, log, "TUNNEL_130_IAP2");
                    return;
                }
                logUnknownHeader(log, b0, b1, cipherAndTag, cipherAndTag.length);
                return;
            }

            byte[] extra = new byte[6];
            int extraRead = 0;
            try {
                int avail = rawIn.available();
                if (avail > 0) {
                    int n = rawIn.read(extra, 0, Math.min(avail, extra.length));
                    if (n > 0) {
                        extraRead = n;
                    }
                }
            } catch (Exception ignored) {}
            logUnknownHeader(log, b0, b1, extra, extraRead);
        } catch (Exception ex) {
            if (!canceled.getAsBoolean() && (st == null || !st.controlClosed.get())) {
                log.event("TUNNEL_130_WARN", "exception=" + ex.getClass().getSimpleName());
            }
        } finally {
            if (sock != null) {
                if (st != null) {
                    st.activeIap2TunnelTcp.compareAndSet(sock, null);
                }
                try { sock.close(); } catch (Exception ignored) {}
            }
        }
    }

    private static int readByteUntilDeadline(InputStream in, BooleanSupplier canceled, long deadline) throws IOException {
        while (!canceled.getAsBoolean() && System.currentTimeMillis() < deadline) {
            try {
                return in.read();
            } catch (SocketTimeoutException idle) {
                // Retry within initial handshake deadline
            }
        }
        return -1;
    }

    private static boolean readFullyUntilDeadline(
            InputStream in, byte[] dst, BooleanSupplier canceled, long deadline) throws IOException {
        int off = 0;
        while (off < dst.length && !canceled.getAsBoolean() && System.currentTimeMillis() < deadline) {
            try {
                int n = in.read(dst, off, dst.length - off);
                if (n < 0) {
                    return false;
                }
                off += n;
            } catch (SocketTimeoutException idle) {
                // Retry within deadline
            }
        }
        return off == dst.length;
    }

    private static void logUnknownHeader(ProbeSession.Log log, int b0, int b1, byte[] tail, int tailLen) {
        int total = 2 + Math.max(0, tailLen);
        int hexLen = Math.min(8, total);
        StringBuilder hex = new StringBuilder(hexLen * 2);
        hex.append(String.format(Locale.ROOT, "%02x%02x", b0 & 0xFF, b1 & 0xFF));
        for (int i = 0; i < Math.min(6, tailLen); i++) {
            hex.append(String.format(Locale.ROOT, "%02x", tail[i] & 0xFF));
        }
        log.event("TUNNEL_130_UNKNOWN_HEADER", "len=" + total + " prefix8=" + hex);
    }
}
