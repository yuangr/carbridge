// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.GeneralSecurityException;
import java.util.Arrays;

/**
 * AirPlay 2 / HomeKit Accessory Protocol (HAP) ChaCha20-Poly1305 AEAD transport framing.
 *
 * <p>Each encrypted record consists of:
 * <ul>
 *   <li>2-byte little-endian plaintext byte length {@code len} (1..1024), also authenticated as AAD</li>
 *   <li>{@code len} bytes of ciphertext + 16-byte Poly1305 tag</li>
 *   <li>12-byte nonce {@code 0x00000000 || uint64_le(counter++)}</li>
 * </ul>
 */
public final class HapStreamCipher {

    public static final int MAX_BLOCK_PLAINTEXT = 1024;
    public static final int TAG_BYTES = 16;

    public static final class HapProtocolException extends IOException {
        public final boolean peerSentPlaintext;

        public HapProtocolException(boolean peerSentPlaintext, String message) {
            super(message);
            this.peerSentPlaintext = peerSentPlaintext;
        }
    }

    public static byte[] encodeCounterNonce(long counter) {
        byte[] nonce = new byte[12];
        nonce[4] = (byte) (counter & 0xFFL);
        nonce[5] = (byte) ((counter >>> 8) & 0xFFL);
        nonce[6] = (byte) ((counter >>> 16) & 0xFFL);
        nonce[7] = (byte) ((counter >>> 24) & 0xFFL);
        nonce[8] = (byte) ((counter >>> 32) & 0xFFL);
        nonce[9] = (byte) ((counter >>> 40) & 0xFFL);
        nonce[10] = (byte) ((counter >>> 48) & 0xFFL);
        nonce[11] = (byte) ((counter >>> 56) & 0xFFL);
        return nonce;
    }

    static boolean isPlaintextRtspOrHttpPrefix(int b0, int b1) {
        return (b0 == 'R' && b1 == 'T')
            || (b0 == 'H' && b1 == 'T')
            || (b0 == 'P' && b1 == 'O')
            || (b0 == 'G' && b1 == 'E')
            || (b0 == 'O' && b1 == 'P');
    }

    static void readFully(InputStream in, byte[] dst) throws IOException {
        int offset = 0;
        while (offset < dst.length) {
            int n = in.read(dst, offset, dst.length - offset);
            if (n < 0) {
                throw new EOFException("HAP encrypted frame truncated (" + offset + "/" + dst.length + " bytes)");
            }
            offset += n;
        }
    }

    public static final class HapOutputStream extends OutputStream {
        private final OutputStream rawOut;
        private final byte[] writeKey;
        private long writeCounter;

        public HapOutputStream(OutputStream rawOut, byte[] writeKey) {
            if (rawOut == null || writeKey == null || writeKey.length != 32) {
                throw new IllegalArgumentException("Invalid HAP output stream arguments");
            }
            this.rawOut = rawOut;
            this.writeKey = writeKey.clone();
        }

        @Override
        public void write(int b) throws IOException {
            byte[] single = new byte[] { (byte) b };
            write(single, 0, 1);
        }

        @Override
        public synchronized void write(byte[] b, int off, int len) throws IOException {
            if (b == null) throw new NullPointerException("buffer is null");
            if (off < 0 || len < 0 || off + len > b.length) {
                throw new IndexOutOfBoundsException("off=" + off + " len=" + len + " cap=" + b.length);
            }
            if (len == 0) return;

            int pos = off;
            int remaining = len;
            while (remaining > 0) {
                int chunkLen = Math.min(MAX_BLOCK_PLAINTEXT, remaining);
                byte[] chunk = Arrays.copyOfRange(b, pos, pos + chunkLen);
                byte[] aad = new byte[] {
                    (byte) (chunkLen & 0xFF),
                    (byte) ((chunkLen >>> 8) & 0xFF)
                };
                long curCounter = writeCounter++;
                byte[] nonce = encodeCounterNonce(curCounter);
                byte[] ctAndTag;
                try {
                    ctAndTag = HapCrypto.chacha20Poly1305Encrypt(writeKey, nonce, chunk, aad);
                } catch (GeneralSecurityException e) {
                    throw new IOException("HAP ChaCha20-Poly1305 encrypt failed", e);
                }
                byte[] frame = new byte[2 + ctAndTag.length];
                frame[0] = aad[0];
                frame[1] = aad[1];
                System.arraycopy(ctAndTag, 0, frame, 2, ctAndTag.length);
                rawOut.write(frame);
                pos += chunkLen;
                remaining -= chunkLen;
            }
        }

        @Override
        public synchronized void flush() throws IOException {
            rawOut.flush();
        }

        @Override
        public void close() throws IOException {
            rawOut.close();
        }
    }

    public static final class HapInputStream extends InputStream {
        private final InputStream rawIn;
        private final byte[] readKey;
        private long readCounter;
        private byte[] plainBuf = new byte[0];
        private int pos;
        private int count;
        private boolean eof;

        public HapInputStream(InputStream rawIn, byte[] readKey) {
            this(rawIn, readKey, 0L);
        }

        public HapInputStream(InputStream rawIn, byte[] readKey, long initialCounter) {
            if (rawIn == null || readKey == null || readKey.length != 32) {
                throw new IllegalArgumentException("Invalid HAP input stream arguments");
            }
            this.rawIn = rawIn;
            this.readKey = readKey.clone();
            this.readCounter = initialCounter;
        }

        @Override
        public synchronized int available() {
            return Math.max(0, count - pos);
        }

        @Override
        public synchronized int read() throws IOException {
            if (pos >= count) {
                if (!fillNextBlock()) return -1;
            }
            return plainBuf[pos++] & 0xFF;
        }

        @Override
        public synchronized int read(byte[] b, int off, int len) throws IOException {
            if (b == null) throw new NullPointerException("buffer is null");
            if (off < 0 || len < 0 || off + len > b.length) {
                throw new IndexOutOfBoundsException("off=" + off + " len=" + len + " cap=" + b.length);
            }
            if (len == 0) return 0;
            if (pos >= count) {
                if (!fillNextBlock()) return -1;
            }
            int avail = count - pos;
            int toCopy = Math.min(len, avail);
            System.arraycopy(plainBuf, pos, b, off, toCopy);
            pos += toCopy;
            return toCopy;
        }

        private boolean fillNextBlock() throws IOException {
            if (eof) return false;
            int b0 = rawIn.read();
            if (b0 < 0) {
                eof = true;
                return false;
            }
            return fillNextBlockFromFirstByte(b0);
        }

        private boolean fillNextBlockFromFirstByte(int b0) throws IOException {
            int b1 = rawIn.read();
            if (b1 < 0) {
                throw new EOFException("HAP block length header truncated after 1 byte");
            }
            if (readCounter == 0L && isPlaintextRtspOrHttpPrefix(b0, b1)) {
                throw new HapProtocolException(true,
                    "Expected HAP 2-byte length frame, peer sent plaintext prefix: " + (char) b0 + (char) b1);
            }
            int blockLen = (b0 & 0xFF) | ((b1 & 0xFF) << 8);
            if (blockLen < 1 || blockLen > MAX_BLOCK_PLAINTEXT) {
                throw new HapProtocolException(false,
                    "Invalid HAP block length=" + blockLen + " at blockCounter=" + readCounter);
            }
            byte[] cipherAndTag = new byte[blockLen + TAG_BYTES];
            readFully(rawIn, cipherAndTag);
            byte[] aad = new byte[] { (byte) b0, (byte) b1 };
            long curCounter = readCounter++;
            byte[] plain = HapCrypto.chacha20Poly1305Decrypt(
                readKey, encodeCounterNonce(curCounter), cipherAndTag, aad);
            if (plain == null || plain.length != blockLen) {
                throw new HapProtocolException(false,
                    "HAP ChaCha20-Poly1305 decrypt/auth failed at blockCounter=" + curCounter + " blockLen=" + blockLen);
            }
            plainBuf = plain;
            pos = 0;
            count = plain.length;
            return true;
        }

        /**
         * Non-destructively probes whether decrypted plaintext or EOF is present on the underlying stream.
         * Temporarily sets {@code pollTimeoutMs} ONLY while probing the first byte of the next HAP frame,
         * restoring {@code normalTimeoutMs} before reading the rest of the block so {@code readCounter}
         * never desynchronizes on a partial frame timeout.
         *
         * @return {@code 1} when plaintext bytes are buffered/ready, {@code 0} when idle, or {@code -1} on EOF
         */
        public synchronized int pollReadable(
                java.util.function.IntConsumer soTimeoutSetter,
                int pollTimeoutMs,
                int normalTimeoutMs) throws IOException {
            if (pos < count) return 1;
            if (eof) return -1;
            if (soTimeoutSetter == null) {
                if (rawIn.available() <= 0) return 0;
                int b0 = rawIn.read();
                if (b0 < 0) {
                    eof = true;
                    return -1;
                }
                return fillNextBlockFromFirstByte(b0) ? 1 : -1;
            }
            int b0;
            try {
                soTimeoutSetter.accept(pollTimeoutMs);
            } catch (Exception ignored) {
                return 0;
            }
            try {
                b0 = rawIn.read();
            } catch (java.net.SocketTimeoutException timeout) {
                return 0;
            } finally {
                try { soTimeoutSetter.accept(normalTimeoutMs); } catch (Exception ignored) {}
            }
            if (b0 < 0) {
                eof = true;
                return -1;
            }
            return fillNextBlockFromFirstByte(b0) ? 1 : -1;
        }

        @Override
        public void close() throws IOException {
            rawIn.close();
        }
    }

    private HapStreamCipher() {}
}
