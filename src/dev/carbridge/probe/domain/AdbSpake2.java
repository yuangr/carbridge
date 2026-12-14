// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure Java, dependency-free implementation of BoringSSL's Curve25519 SPAKE2 PAKE
 * and AOSP {@code pairing_auth} (HKDF-SHA256 + AES-128-GCM) used by Android 11–17
 * Wireless ADB Pairing ({@code _adb-tls-pairing._tcp}).
 */
public final class AdbSpake2 {

    public enum Role {
        ALICE,
        BOB
    }

    public static final int MSG_SIZE = 32;
    public static final int KEY_SIZE = 64;

    public static final byte[] ADB_CLIENT_NAME = "adb pair client\0".getBytes(StandardCharsets.US_ASCII);
    public static final byte[] ADB_SERVER_NAME = "adb pair server\0".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] HKDF_INFO_GCM = "adb pairing_auth aes-128-gcm key".getBytes(StandardCharsets.US_ASCII);

    // Edwards25519 prime P = 2^255 - 19 and subgroup order L = 2^252 + 27742317777372353535851937790883648493
    private static final BigInteger P = BigInteger.valueOf(2).pow(255).subtract(BigInteger.valueOf(19));
    private static final BigInteger L = BigInteger.valueOf(2).pow(252)
        .add(new BigInteger("27742317777372353535851937790883648493"));
    private static final BigInteger D = BigInteger.valueOf(-121665)
        .multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P);
    private static final BigInteger TWO_D = D.multiply(BigInteger.TWO).mod(P);
    private static final BigInteger I = BigInteger.TWO
        .modPow(P.subtract(BigInteger.ONE).divide(BigInteger.valueOf(4)), P);

    private static final BigInteger Y_B = BigInteger.valueOf(4)
        .multiply(BigInteger.valueOf(5).modInverse(P)).mod(P);
    private static final BigInteger X_B = recoverX(Y_B, 0);

    // BoringSSL kSpakeM & kSpakeN compressed points on edwards25519
    private static final byte[] M_ENCODED = hexToBytes("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e");
    private static final byte[] N_ENCODED = hexToBytes("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778");

    private static final ExtPoint POINT_B = ExtPoint.fromAffine(X_B, Y_B);
    private static final ExtPoint POINT_M = decodePoint(M_ENCODED);
    private static final ExtPoint POINT_N = decodePoint(N_ENCODED);
    private static final ExtPoint IDENTITY = new ExtPoint(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO);

    private static final SecureRandom RNG = new SecureRandom();

    private enum State {
        INIT,
        MSG_GENERATED,
        KEY_GENERATED,
        DESTROYED
    }

    private final Role role;
    private final byte[] myName;
    private final byte[] theirName;
    private BigInteger privateScalar;
    private byte[] myMsg;
    private byte[] passwordHash;
    private State state = State.INIT;

    public AdbSpake2(Role role, byte[] myName, byte[] theirName) {
        if (role == null || myName == null || theirName == null) {
            throw new IllegalArgumentException("role and peer names must not be null");
        }
        this.role = role;
        this.myName = myName.clone();
        this.theirName = theirName.clone();
    }

    public static AdbSpake2 forAdbClient() {
        return new AdbSpake2(Role.ALICE, ADB_CLIENT_NAME, ADB_SERVER_NAME);
    }

    public static AdbSpake2 forAdbServer() {
        return new AdbSpake2(Role.BOB, ADB_SERVER_NAME, ADB_CLIENT_NAME);
    }

    public byte[] generateMessage(byte[] password) {
        byte[] rnd = new byte[64];
        RNG.nextBytes(rnd);
        try {
            return generateMessage(password, rnd, false);
        } finally {
            Arrays.fill(rnd, (byte) 0);
        }
    }

    /** Deterministic variant for unit testing against BoringSSL test vectors. */
    public byte[] generateMessage(byte[] password, byte[] raw64Random, boolean disablePasswordScalarHack) {
        if (state != State.INIT) {
            throw new IllegalStateException("Invalid SPAKE2 state: " + state);
        }
        if (password == null || raw64Random == null || raw64Random.length < 64) {
            throw new IllegalArgumentException("password and 64-byte random seed required");
        }

        // Ephemeral scalar = (rand512 mod L) * 8 so cofactor cancels when multiplying peer point
        this.privateScalar = fromLittleEndian(raw64Random, 0, 64).mod(L).shiftLeft(3);
        ExtPoint p = scalarMult(this.privateScalar, POINT_B);

        // Password hash & scalar reduction mod L + optional small-order subgroup hack (low 3 bits = 0)
        this.passwordHash = sha512(password);
        BigInteger pwScalar = fromLittleEndian(this.passwordHash, 0, 64).mod(L);
        if (!disablePasswordScalarHack) {
            if (pwScalar.testBit(0)) pwScalar = pwScalar.add(L);
            if (pwScalar.testBit(1)) pwScalar = pwScalar.add(L.shiftLeft(1));
            if (pwScalar.testBit(2)) pwScalar = pwScalar.add(L.shiftLeft(2));
        }

        ExtPoint blindBase = (role == Role.ALICE) ? POINT_M : POINT_N;
        ExtPoint mask = scalarMult(pwScalar, blindBase);
        ExtPoint pStar = add(p, mask);

        this.myMsg = encodePoint(pStar);
        this.state = State.MSG_GENERATED;
        return this.myMsg.clone();
    }

    public byte[] processMessage(byte[] theirMsg) {
        if (state != State.MSG_GENERATED) {
            throw new IllegalStateException("Invalid SPAKE2 state: " + state);
        }
        if (theirMsg == null || theirMsg.length != MSG_SIZE) {
            throw new IllegalArgumentException("Peer SPAKE2 message must be 32 bytes");
        }

        ExtPoint qStar = decodePoint(theirMsg);
        if (qStar == null) {
            throw new IllegalArgumentException("Peer SPAKE2 point is not on edwards25519");
        }

        BigInteger pwScalar = fromLittleEndian(this.passwordHash, 0, 64).mod(L);
        if (pwScalar.testBit(0)) pwScalar = pwScalar.add(L);
        if (pwScalar.testBit(1)) pwScalar = pwScalar.add(L.shiftLeft(1));
        if (pwScalar.testBit(2)) pwScalar = pwScalar.add(L.shiftLeft(2));

        ExtPoint peersBlind = (role == Role.ALICE) ? POINT_N : POINT_M;
        ExtPoint peersMask = scalarMult(pwScalar, peersBlind);
        ExtPoint qExt = add(qStar, negate(peersMask));
        ExtPoint dhShared = scalarMult(this.privateScalar, qExt);
        byte[] dhEncoded = encodePoint(dhShared);

        MessageDigest sha = sha512Digest();
        if (role == Role.ALICE) {
            updateLenPrefixed(sha, myName);
            updateLenPrefixed(sha, theirName);
            updateLenPrefixed(sha, myMsg);
            updateLenPrefixed(sha, theirMsg);
        } else {
            updateLenPrefixed(sha, theirName);
            updateLenPrefixed(sha, myName);
            updateLenPrefixed(sha, theirMsg);
            updateLenPrefixed(sha, myMsg);
        }
        updateLenPrefixed(sha, dhEncoded);
        updateLenPrefixed(sha, passwordHash);

        this.state = State.KEY_GENERATED;
        return sha.digest();
    }

    public void destroy() {
        state = State.DESTROYED;
        privateScalar = BigInteger.ZERO;
        if (myMsg != null) Arrays.fill(myMsg, (byte) 0);
        if (passwordHash != null) Arrays.fill(passwordHash, (byte) 0);
    }

    /** Derives the 16-byte AES-128-GCM key from the 64-byte SPAKE2 shared key using HKDF-SHA256. */
    public static byte[] derivePairingGcmKey(byte[] spake2KeyMaterial) throws GeneralSecurityException {
        if (spake2KeyMaterial == null || spake2KeyMaterial.length == 0) {
            throw new IllegalArgumentException("SPAKE2 key material must not be empty");
        }
        return hkdfSha256(spake2KeyMaterial, null, HKDF_INFO_GCM, 16);
    }

    /** RFC 5869 HKDF-SHA256 extract + expand. */
    public static byte[] hkdfSha256(byte[] ikm, byte[] salt, byte[] info, int length) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        byte[] actualSalt = (salt == null || salt.length == 0) ? new byte[32] : salt;
        mac.init(new SecretKeySpec(actualSalt, "HmacSHA256"));
        byte[] prk = mac.doFinal(ikm);

        byte[] infoBytes = info != null ? info : new byte[0];
        SecretKeySpec prkSpec = new SecretKeySpec(prk, "HmacSHA256");
        byte[] out = new byte[length];
        byte[] t = new byte[0];
        int offset = 0;
        int counter = 1;
        while (offset < length) {
            mac.init(prkSpec);
            if (t.length > 0) mac.update(t);
            if (infoBytes.length > 0) mac.update(infoBytes);
            mac.update((byte) counter);
            t = mac.doFinal();
            int n = Math.min(t.length, length - offset);
            System.arraycopy(t, 0, out, offset, n);
            offset += n;
            counter++;
        }
        Arrays.fill(prk, (byte) 0);
        return out;
    }

    /**
     * Stateful AOSP {@code PairingAuthCtx} wrapping SPAKE2 exchange + sequenced AES-128-GCM payloads.
     */
    public static final class PairingAuth {
        private final AdbSpake2 spake2;
        private final byte[] myMsg;
        private byte[] gcmKey;
        private long encSequence = 0L;
        private long decSequence = 0L;
        private boolean destroyed = false;

        private PairingAuth(AdbSpake2 spake2, byte[] password) {
            this.spake2 = spake2;
            this.myMsg = spake2.generateMessage(password);
        }

        public static PairingAuth createClient(byte[] password) {
            return new PairingAuth(AdbSpake2.forAdbClient(), password);
        }

        public static PairingAuth createServer(byte[] password) {
            return new PairingAuth(AdbSpake2.forAdbServer(), password);
        }

        public byte[] getMessage() {
            return myMsg.clone();
        }

        public boolean initCipher(byte[] theirMsg) throws GeneralSecurityException {
            if (destroyed) return false;
            byte[] spakeKey = spake2.processMessage(theirMsg);
            this.gcmKey = derivePairingGcmKey(spakeKey);
            Arrays.fill(spakeKey, (byte) 0);
            return true;
        }

        public byte[] encrypt(byte[] plaintext) throws GeneralSecurityException {
            if (destroyed || gcmKey == null || plaintext == null) {
                throw new IllegalStateException("PairingAuth cipher not initialized");
            }
            byte[] iv = sequenceToNonce(encSequence++);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(gcmKey, "AES"), new GCMParameterSpec(128, iv));
            return cipher.doFinal(plaintext);
        }

        public byte[] decrypt(byte[] ciphertextAndTag) throws GeneralSecurityException {
            if (destroyed || gcmKey == null || ciphertextAndTag == null) {
                throw new IllegalStateException("PairingAuth cipher not initialized");
            }
            byte[] iv = sequenceToNonce(decSequence++);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(gcmKey, "AES"), new GCMParameterSpec(128, iv));
            return cipher.doFinal(ciphertextAndTag);
        }

        public void destroy() {
            destroyed = true;
            spake2.destroy();
            if (gcmKey != null) Arrays.fill(gcmKey, (byte) 0);
        }

        private static byte[] sequenceToNonce(long seq) {
            ByteBuffer bb = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
            bb.putLong(seq);
            return bb.array();
        }
    }

    // --- Edwards25519 extended homogeneous coordinates ---

    private static final class ExtPoint {
        final BigInteger x, y, z, t;

        ExtPoint(BigInteger x, BigInteger y, BigInteger z, BigInteger t) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.t = t;
        }

        static ExtPoint fromAffine(BigInteger x, BigInteger y) {
            return new ExtPoint(x, y, BigInteger.ONE, x.multiply(y).mod(P));
        }
    }

    private static ExtPoint negate(ExtPoint p) {
        return new ExtPoint(P.subtract(p.x).mod(P), p.y, p.z, P.subtract(p.t).mod(P));
    }

    private static ExtPoint add(ExtPoint p1, ExtPoint p2) {
        BigInteger a = p1.y.subtract(p1.x).multiply(p2.y.subtract(p2.x)).mod(P);
        BigInteger b = p1.y.add(p1.x).multiply(p2.y.add(p2.x)).mod(P);
        BigInteger c = TWO_D.multiply(p1.t).multiply(p2.t).mod(P);
        BigInteger d = BigInteger.TWO.multiply(p1.z).multiply(p2.z).mod(P);
        BigInteger e = b.subtract(a).mod(P);
        BigInteger f = d.subtract(c).mod(P);
        BigInteger g = d.add(c).mod(P);
        BigInteger h = b.add(a).mod(P);
        return new ExtPoint(
            e.multiply(f).mod(P),
            g.multiply(h).mod(P),
            f.multiply(g).mod(P),
            e.multiply(h).mod(P)
        );
    }

    private static ExtPoint scalarMult(BigInteger s, ExtPoint base) {
        ExtPoint acc = IDENTITY;
        ExtPoint cur = base;
        int bits = s.bitLength();
        for (int i = 0; i < bits; i++) {
            if (s.testBit(i)) {
                acc = add(acc, cur);
            }
            cur = add(cur, cur);
        }
        return acc;
    }

    private static byte[] encodePoint(ExtPoint q) {
        BigInteger zInv = q.z.modInverse(P);
        BigInteger x = q.x.multiply(zInv).mod(P);
        BigInteger y = q.y.multiply(zInv).mod(P);
        byte[] out = toLittleEndian(y, 32);
        if (x.testBit(0)) {
            out[31] |= (byte) 0x80;
        }
        return out;
    }

    private static ExtPoint decodePoint(byte[] encoded) {
        if (encoded == null || encoded.length != 32) return null;
        byte[] copy = encoded.clone();
        int sign = ((copy[31] & 0xFF) >> 7) & 1;
        copy[31] &= (byte) 0x7F;
        BigInteger y = fromLittleEndian(copy, 0, 32);
        if (y.compareTo(P) >= 0) return null;
        BigInteger x = recoverX(y, sign);
        if (x == null) return null;
        return ExtPoint.fromAffine(x, y);
    }

    private static BigInteger recoverX(BigInteger y, int sign) {
        BigInteger u = y.multiply(y).subtract(BigInteger.ONE).mod(P);
        BigInteger v = D.multiply(y).multiply(y).add(BigInteger.ONE).mod(P);
        BigInteger v3 = v.modPow(BigInteger.valueOf(3), P);
        BigInteger v7 = v.modPow(BigInteger.valueOf(7), P);
        BigInteger uv7 = u.multiply(v7).mod(P);
        BigInteger exp = P.subtract(BigInteger.valueOf(5)).divide(BigInteger.valueOf(8));
        BigInteger x = u.multiply(v3).multiply(uv7.modPow(exp, P)).mod(P);
        BigInteger vx2 = v.multiply(x).multiply(x).mod(P);
        if (!vx2.equals(u)) {
            x = x.multiply(I).mod(P);
            vx2 = v.multiply(x).multiply(x).mod(P);
            if (!vx2.equals(u)) return null;
        }
        if (x.equals(BigInteger.ZERO) && sign == 1) return null;
        if ((x.testBit(0) ? 1 : 0) != sign) {
            x = P.subtract(x);
        }
        return x;
    }

    // Expose BoringSSL decoded M/N coordinates for unit assertions
    public static BigInteger[] debugPointM() {
        return new BigInteger[] { POINT_M.x, POINT_M.y };
    }

    public static BigInteger[] debugPointN() {
        return new BigInteger[] { POINT_N.x, POINT_N.y };
    }

    private static void updateLenPrefixed(MessageDigest sha, byte[] data) {
        byte[] leLen = new byte[8];
        long len = data.length & 0xFFFFFFFFL;
        for (int i = 0; i < 8; i++) {
            leLen[i] = (byte) (len & 0xFF);
            len >>>= 8;
        }
        sha.update(leLen);
        sha.update(data);
    }

    private static MessageDigest sha512Digest() {
        try {
            return MessageDigest.getInstance("SHA-512");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-512 missing", e);
        }
    }

    private static byte[] sha512(byte[] data) {
        return sha512Digest().digest(data);
    }

    private static BigInteger fromLittleEndian(byte[] b, int offset, int len) {
        byte[] be = new byte[len];
        for (int i = 0; i < len; i++) {
            be[i] = b[offset + len - 1 - i];
        }
        return new BigInteger(1, be);
    }

    private static byte[] toLittleEndian(BigInteger n, int len) {
        byte[] be = n.toByteArray();
        byte[] out = new byte[len];
        for (int i = 0; i < len && i < be.length; i++) {
            out[i] = be[be.length - 1 - i];
        }
        return out;
    }

    private static byte[] hexToBytes(String hex) {
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }
}
