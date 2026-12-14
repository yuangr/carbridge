// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.util.Base64;
import javax.crypto.Cipher;

/**
 * Pure Java, dependency-free wire framing and key/certificate codecs for Android Wireless ADB
 * pairing ({@code PairingPacketHeader}, {@code PeerInfo}, {@code android_pubkey_encode}, X.509 DER)
 * and ADB transport packets ({@code CNXN}, {@code STLS}, {@code AUTH}, {@code OPEN}, {@code WRTE}, {@code CLSE}).
 */
public final class AdbProtocol {

    // Pairing wire constants
    public static final byte PAIR_HEADER_VERSION = 1;
    public static final int PAIR_HEADER_SIZE = 6;
    public static final byte PAIR_TYPE_SPAKE2 = 0;
    public static final byte PAIR_TYPE_PEER_INFO = 1;
    public static final int MAX_PEER_INFO_SIZE = 8192;
    public static final int MAX_PAIR_PAYLOAD_SIZE = MAX_PEER_INFO_SIZE * 2;
    public static final byte PEER_INFO_ADB_RSA_PUB_KEY = 0;
    public static final String EXPORTED_KEY_LABEL = "adb-label\0";
    public static final int EXPORTED_KEY_SIZE = 64;

    // ADB transport packet constants (Little-Endian)
    public static final int ADB_HEADER_LENGTH = 24;
    public static final int A_SYNC = 0x434e5953;
    public static final int A_CNXN = 0x4e584e43;
    public static final int A_AUTH = 0x48545541;
    public static final int A_OPEN = 0x4e45504f;
    public static final int A_OKAY = 0x59414b4f;
    public static final int A_CLSE = 0x45534c43;
    public static final int A_WRTE = 0x45545257;
    public static final int A_STLS = 0x534c5453;

    public static final int A_VERSION_MIN = 0x01000000;
    public static final int A_VERSION_SKIP_CHECKSUM = 0x01000001;
    public static final int A_MAXDATA = 1024 * 1024;
    public static final int A_STLS_VERSION = 0x01000000;

    public static final int ADB_AUTH_TOKEN = 1;
    public static final int ADB_AUTH_SIGNATURE = 2;
    public static final int ADB_AUTH_RSAPUBLICKEY = 3;

    public static final int RSA_MODULUS_BYTES = 256; // RSA-2048
    public static final int RSA_MODULUS_WORDS = RSA_MODULUS_BYTES / 4;
    public static final int ANDROID_PUBKEY_ENCODED_SIZE = 3 * 4 + 2 * RSA_MODULUS_BYTES; // 524 bytes

    private static final byte[] RSA_SHA1_PADDING = new byte[] {
        (byte) 0x00, (byte) 0x01,
        (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff,
        (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff,
        (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff,
        (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff,
        (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff,
        (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff,
        (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff,
        (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff,
        (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff,
        (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff,
        (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff,
        (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff,
        (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff,
        (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff,
        (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff,
        (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff,
        (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff,
        (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff,
        (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff,
        (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff,
        (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff,
        (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff,
        (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff,
        (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff,
        (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff,
        (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff,
        (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff,
        0x00, 0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14
    };

    private AdbProtocol() {}

    // --- Wireless Pairing Framing ---

    public static final class PairingHeader {
        public final byte version;
        public final byte type;
        public final int payloadSize;

        public PairingHeader(byte version, byte type, int payloadSize) {
            this.version = version;
            this.type = type;
            this.payloadSize = payloadSize;
        }
    }

    public static byte[] encodePairingHeader(byte type, int payloadSize) {
        return ByteBuffer.allocate(PAIR_HEADER_SIZE)
            .order(ByteOrder.BIG_ENDIAN)
            .put(PAIR_HEADER_VERSION)
            .put(type)
            .putInt(payloadSize)
            .array();
    }

    public static PairingHeader decodePairingHeader(byte[] sixBytes) throws IOException {
        if (sixBytes == null || sixBytes.length != PAIR_HEADER_SIZE) {
            throw new IOException("Invalid pairing header size");
        }
        ByteBuffer bb = ByteBuffer.wrap(sixBytes).order(ByteOrder.BIG_ENDIAN);
        byte version = bb.get();
        byte type = bb.get();
        int payload = bb.getInt();
        if (version != PAIR_HEADER_VERSION) {
            throw new IOException("Unsupported pairing header version=" + (version & 0xFF));
        }
        if (type != PAIR_TYPE_SPAKE2 && type != PAIR_TYPE_PEER_INFO) {
            throw new IOException("Unknown pairing packet type=" + (type & 0xFF));
        }
        if (payload <= 0 || payload > MAX_PAIR_PAYLOAD_SIZE) {
            throw new IOException("Unsafe pairing payload size=" + payload);
        }
        return new PairingHeader(version, type, payload);
    }

    public static byte[] encodePeerInfo(byte type, byte[] data) {
        byte[] buf = new byte[MAX_PEER_INFO_SIZE];
        buf[0] = type;
        if (data != null && data.length > 0) {
            System.arraycopy(data, 0, buf, 1, Math.min(data.length, MAX_PEER_INFO_SIZE - 1));
        }
        return buf;
    }

    public static byte decodePeerInfoType(byte[] peerInfo) throws IOException {
        if (peerInfo == null || peerInfo.length != MAX_PEER_INFO_SIZE) {
            throw new IOException("Invalid PeerInfo length=" + (peerInfo == null ? -1 : peerInfo.length));
        }
        return peerInfo[0];
    }

    // --- ADB Wire Framing ---

    public static final class AdbMessage {
        public final int command;
        public final int arg0;
        public final int arg1;
        public final int dataLength;
        public final int dataChecksum;
        public final int magic;
        public final byte[] data;

        public AdbMessage(int command, int arg0, int arg1, byte[] data) {
            this(command, arg0, arg1,
                data == null ? 0 : data.length,
                payloadSum(data),
                command ^ 0xFFFFFFFF,
                data);
        }

        public AdbMessage(int command, int arg0, int arg1, String nulFreeData) {
            this(command, arg0, arg1, (nulFreeData + "\0").getBytes(StandardCharsets.UTF_8));
        }

        public AdbMessage(int command, int arg0, int arg1, int dataLength, int dataChecksum, int magic, byte[] data) {
            this.command = command;
            this.arg0 = arg0;
            this.arg1 = arg1;
            this.dataLength = dataLength;
            this.dataChecksum = dataChecksum;
            this.magic = magic;
            this.data = data;
        }

        public boolean isValid(boolean checkSum) {
            if (magic != (command ^ 0xFFFFFFFF)) return false;
            return !checkSum || payloadSum(data) == dataChecksum;
        }

        public byte[] toBytes() {
            int len = ADB_HEADER_LENGTH + (data == null ? 0 : data.length);
            ByteBuffer bb = ByteBuffer.allocate(len).order(ByteOrder.LITTLE_ENDIAN);
            bb.putInt(command);
            bb.putInt(arg0);
            bb.putInt(arg1);
            bb.putInt(dataLength);
            bb.putInt(dataChecksum);
            bb.putInt(magic);
            if (data != null && data.length > 0) {
                bb.put(data);
            }
            return bb.array();
        }

        public static AdbMessage readFrom(DataInputStream in, int maxDataBytes) throws IOException {
            byte[] hdr = new byte[ADB_HEADER_LENGTH];
            in.readFully(hdr);
            ByteBuffer bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN);
            int cmd = bb.getInt();
            int a0 = bb.getInt();
            int a1 = bb.getInt();
            int dlen = bb.getInt();
            int csum = bb.getInt();
            int mag = bb.getInt();
            if (mag != (cmd ^ 0xFFFFFFFF)) {
                throw new IOException("ADB header magic mismatch");
            }
            if (dlen < 0 || dlen > Math.max(A_MAXDATA, maxDataBytes)) {
                throw new IOException("ADB payload out of range: " + dlen);
            }
            byte[] payload = null;
            if (dlen > 0) {
                payload = new byte[dlen];
                in.readFully(payload);
            }
            return new AdbMessage(cmd, a0, a1, dlen, csum, mag, payload);
        }
    }

    public static int payloadSum(byte[] data) {
        if (data == null) return 0;
        int sum = 0;
        for (byte b : data) {
            sum += (b & 0xFF);
        }
        return sum;
    }

    // --- Android RSA Public Key Encoding & Self-Signed X.509 Certificate DER ---

    public static byte[] encodeAndroidPubkey(RSAPublicKey pubKey) {
        if (pubKey == null || pubKey.getModulus().bitLength() != RSA_MODULUS_BYTES * 8) {
            throw new IllegalArgumentException("ADB requires a 2048-bit RSA public key");
        }
        BigInteger n = pubKey.getModulus();
        BigInteger e = pubKey.getPublicExponent();
        BigInteger r32 = BigInteger.ONE.shiftLeft(32);
        BigInteger n0Inv = n.remainder(r32).modInverse(r32).negate().and(r32.subtract(BigInteger.ONE));
        BigInteger rr = BigInteger.ONE.shiftLeft(RSA_MODULUS_BYTES * 8).modPow(BigInteger.TWO, n);

        ByteBuffer bb = ByteBuffer.allocate(ANDROID_PUBKEY_ENCODED_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(RSA_MODULUS_WORDS);
        bb.putInt(n0Inv.intValue());
        bb.put(toLittleEndianPadded(n, RSA_MODULUS_BYTES));
        bb.put(toLittleEndianPadded(rr, RSA_MODULUS_BYTES));
        bb.putInt(e.intValue());
        return bb.array();
    }

    public static byte[] encodeAdbUserPubkey(RSAPublicKey pubKey, String userHost) {
        String label = (userHost == null || userHost.trim().isEmpty()) ? "CarBridge@android" : userHost.trim();
        byte[] raw = encodeAndroidPubkey(pubKey);
        byte[] b64 = Base64.getEncoder().encode(raw);
        byte[] suffix = (" " + label + "\0").getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[b64.length + suffix.length];
        System.arraycopy(b64, 0, out, 0, b64.length);
        System.arraycopy(suffix, 0, out, b64.length, suffix.length);
        return out;
    }

    public static byte[] adbAuthSignToken(PrivateKey privateKey, byte[] sha1Token) throws GeneralSecurityException {
        Cipher c = Cipher.getInstance("RSA/ECB/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, privateKey);
        c.update(RSA_SHA1_PADDING);
        return c.doFinal(sha1Token);
    }

    /**
     * Generates a standard self-signed X.509 v3 DER certificate signed with {@code SHA256withRSA},
     * using zero third-party libraries (accepted by Android Conscrypt TLS 1.3 and JSSE).
     */
    public static byte[] buildSelfSignedX509Der(KeyPair keyPair, String commonName) throws GeneralSecurityException {
        String cn = (commonName == null || commonName.trim().isEmpty()) ? "CarBridge" : commonName.trim();
        // OID 1.2.840.113549.1.1.11 (sha256WithRSAEncryption) + NULL
        byte[] sha256RsaAlgId = derSeq(
            derOid(new byte[] { 0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01, 0x0b }),
            new byte[] { 0x05, 0x00 }
        );
        // RDN: CN=<cn> (OID 2.5.4.3)
        byte[] name = derSeq(
            derSet(
                derSeq(
                    derOid(new byte[] { 0x55, 0x04, 0x03 }),
                    derUtf8(cn)
                )
            )
        );
        // Validity: 2024-01-01 to 2049-12-31 in UTCTime
        byte[] validity = derSeq(
            derUtcTime("240101000000Z"),
            derUtcTime("491231235959Z")
        );
        byte[] versionExt = derTag(0xA0, derInt(BigInteger.TWO)); // v3 = 2
        byte[] serial = derInt(BigInteger.ONE);
        byte[] spki = keyPair.getPublic().getEncoded(); // already valid X.509 SubjectPublicKeyInfo DER

        byte[] tbs = derSeq(versionExt, serial, sha256RsaAlgId, name, validity, name, spki);
        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(keyPair.getPrivate());
        sig.update(tbs);
        byte[] sigBytes = sig.sign();

        return derSeq(tbs, sha256RsaAlgId, derBitString(sigBytes));
    }

    private static byte[] toLittleEndianPadded(BigInteger val, int len) {
        byte[] be = val.toByteArray();
        int start = (be.length > len && be[0] == 0) ? 1 : 0;
        int copyLen = Math.min(len, be.length - start);
        byte[] out = new byte[len];
        for (int i = 0; i < copyLen; i++) {
            out[i] = be[be.length - 1 - i];
        }
        return out;
    }

    private static byte[] derSeq(byte[]... items) {
        return derTag(0x30, concat(items));
    }

    private static byte[] derSet(byte[]... items) {
        return derTag(0x31, concat(items));
    }

    private static byte[] derOid(byte[] oidBytes) {
        return derTag(0x06, oidBytes);
    }

    private static byte[] derUtf8(String text) {
        return derTag(0x0C, text.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] derUtcTime(String time) {
        return derTag(0x17, time.getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] derInt(BigInteger v) {
        return derTag(0x02, v.toByteArray());
    }

    private static byte[] derBitString(byte[] bytes) {
        byte[] out = new byte[bytes.length + 1];
        out[0] = 0x00; // unused bits
        System.arraycopy(bytes, 0, out, 1, bytes.length);
        return derTag(0x03, out);
    }

    private static byte[] derTag(int tag, byte[] content) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(content.length + 6);
        bos.write(tag);
        int len = content.length;
        if (len < 128) {
            bos.write(len);
        } else if (len <= 0xFF) {
            bos.write(0x81);
            bos.write(len);
        } else if (len <= 0xFFFF) {
            bos.write(0x82);
            bos.write((len >> 8) & 0xFF);
            bos.write(len & 0xFF);
        } else {
            bos.write(0x83);
            bos.write((len >> 16) & 0xFF);
            bos.write((len >> 8) & 0xFF);
            bos.write(len & 0xFF);
        }
        bos.write(content, 0, content.length);
        return bos.toByteArray();
    }

    private static byte[] concat(byte[]... parts) {
        int total = 0;
        for (byte[] p : parts) total += p.length;
        byte[] out = new byte[total];
        int off = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, off, p.length);
            off += p.length;
        }
        return out;
    }
}
