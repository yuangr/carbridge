// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure Java, dependency-free cryptographic primitives for Apple HomeKit Accessory Protocol (HAP)
 * and AirPlay 2 / CarPlay Pairing and Verification.
 * Implements Curve25519 (RFC 7748 X25519 ECDH), Ed25519 (RFC 8032 digital signatures & verify),
 * HKDF-SHA512 (RFC 5869), ChaCha20-Poly1305 (RFC 7539 / RFC 8439), and SRP-6a 3072-bit group (RFC 5054 / RFC 3526).
 * Zero reliance on platform JCA Curve25519/Ed25519 KeyPairGenerator providers, ensuring deterministic
 * execution across all Android runtime environments (including Conscrypt / Dalvik / ART).
 */
public final class HapCrypto {

    // RFC 3526 section 5 / RFC 5054 section 4: 3072-bit MODP Group prime (384 bytes, 768 hex chars)
    public static final String N_3072_HEX =
        "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74" +
        "020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B302B0A6DF25F1437" +
        "4FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED" +
        "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3DC2007CB8A163BF05" +
        "98DA48361C55D39A69163FA8FD24CF5F83655D23DCA3AD961C62F356208552BB" +
        "9ED529077096966D670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B" +
        "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF695581718" +
        "3995497CEA956AE515D2261898FA051015728E5A8AAAC42DAD33170D04507A33" +
        "A85521ABDF1CBA64ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7" +
        "ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6BF12FFA06D98A0864" +
        "D87602733EC86A64521F2B18177B200CBBE117577A615D6C770988C0BAD946E2" +
        "08E24FA074E5AB3143DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF";

    public static final BigInteger N3072 = new BigInteger(N_3072_HEX, 16);
    public static final BigInteger G = BigInteger.valueOf(5);

    // 固定的客户端长期身份密钥种子 (32 字节)，确保多次重连时设备公钥稳定恒定
    public static final byte[] FIXED_CLIENT_ED_SEED = new byte[] {
        (byte)0x43, (byte)0x61, (byte)0x72, (byte)0x42, (byte)0x72, (byte)0x69, (byte)0x64, (byte)0x67,
        (byte)0x65, (byte)0x2D, (byte)0x69, (byte)0x50, (byte)0x68, (byte)0x6F, (byte)0x6E, (byte)0x65,
        (byte)0x5F, (byte)0x4C, (byte)0x6F, (byte)0x6E, (byte)0x67, (byte)0x54, (byte)0x65, (byte)0x72,
        (byte)0x6D, (byte)0x5F, (byte)0x53, (byte)0x65, (byte)0x65, (byte)0x64, (byte)0x30, (byte)0x31
    };

    /**
     * Standard Apple HAP / AirPlay 2 Pair-Verify signature message buffer:
     * ControllerCurve25519PublicKey (32B) || ControllerIdentifier || AccessoryCurve25519PublicKey (32B)
     */
    public static byte[] buildPairVerifySignatureMessage(byte[] controllerXPub, byte[] controllerId, byte[] accessoryXPub) {
        if (controllerXPub == null || controllerXPub.length != 32 || accessoryXPub == null || accessoryXPub.length != 32) {
            throw new IllegalArgumentException("Curve25519 public keys must be 32 bytes");
        }
        int idLen = controllerId != null ? controllerId.length : 0;
        byte[] msg = new byte[32 + idLen + 32];
        System.arraycopy(controllerXPub, 0, msg, 0, 32);
        if (idLen > 0) {
            System.arraycopy(controllerId, 0, msg, 32, idLen);
        }
        System.arraycopy(accessoryXPub, 0, msg, 32 + idLen, 32);
        return msg;
    }

    /**
     * Apple HAP Section 5.6 Pair-Setup M5/M6 signed message buffer:
     * DerivedSignKey (32B) || PairingID || Ed25519LTPK (32B)
     */
    public static byte[] buildPairSetupSignMessage(byte[] derivedX, byte[] pairingId, byte[] ltpk) {
        if (derivedX == null || derivedX.length != 32 || ltpk == null || ltpk.length != 32) {
            throw new IllegalArgumentException("Derived key and Ed25519 LTPK must be 32 bytes");
        }
        if (pairingId == null || pairingId.length == 0) {
            throw new IllegalArgumentException("pairingId must be non-empty");
        }
        byte[] msg = new byte[32 + pairingId.length + 32];
        System.arraycopy(derivedX, 0, msg, 0, 32);
        System.arraycopy(pairingId, 0, msg, 32, pairingId.length);
        System.arraycopy(ltpk, 0, msg, 32 + pairingId.length, 32);
        return msg;
    }

    /** Decrypted and verified outcome of Apple HAP Pair-Setup M6 response. */
    public static final class PairSetupM6Result {
        public final byte[] accessoryId;
        public final byte[] accessoryLtpk;
        public final boolean signatureValid;

        public PairSetupM6Result(byte[] accessoryId, byte[] accessoryLtpk, boolean signatureValid) {
            this.accessoryId = accessoryId != null ? accessoryId.clone() : new byte[0];
            this.accessoryLtpk = accessoryLtpk != null ? accessoryLtpk.clone() : new byte[0];
            this.signatureValid = signatureValid;
        }

        public String accessoryIdString() {
            return new String(accessoryId, StandardCharsets.UTF_8);
        }
    }

    /**
     * Encrypts Apple HAP Pair-Setup M5 exchange payload (Identifier + LTPK + Ed25519 Signature)
     * with PS-Msg05 ChaCha20-Poly1305 AEAD using keys derived from the 64-byte SRP shared key K.
     */
    public static byte[] buildPairSetupM5Encrypted(byte[] srpSharedK, byte[] clientEdSeed, byte[] clientPairingId)
            throws GeneralSecurityException {
        if (srpSharedK == null || srpSharedK.length == 0) {
            throw new IllegalArgumentException("srpSharedK must be non-empty");
        }
        if (clientEdSeed == null || clientEdSeed.length != 32) {
            throw new IllegalArgumentException("clientEdSeed must be 32 bytes");
        }
        if (clientPairingId == null || clientPairingId.length == 0) {
            throw new IllegalArgumentException("clientPairingId must be non-empty");
        }
        byte[] sessionKey = deriveHapKey(srpSharedK, "Pair-Setup-Encrypt-Salt", "Pair-Setup-Encrypt-Info");
        byte[] controllerX = deriveHapKey(srpSharedK, "Pair-Setup-Controller-Sign-Salt", "Pair-Setup-Controller-Sign-Info");
        byte[] clientLtpk = ed25519GetPublicKey(clientEdSeed);
        byte[] info = buildPairSetupSignMessage(controllerX, clientPairingId, clientLtpk);
        byte[] signature = ed25519Sign(clientEdSeed, info);
        byte[] innerTlv = Tlv8.encodePairExchangeInner(clientPairingId, clientLtpk, signature);
        byte[] nonce = "\0\0\0\0PS-Msg05".getBytes(StandardCharsets.US_ASCII);
        return chacha20Poly1305Encrypt(sessionKey, nonce, innerTlv);
    }

    /**
     * Decrypts Apple HAP Pair-Setup M6 EncryptedData with PS-Msg06 and verifies the accessory signature
     * over (AccessoryX || AccessoryPairingID || AccessoryLTPK). Returns null on decryption or format failure.
     */
    public static PairSetupM6Result decryptAndVerifyPairSetupM6(byte[] srpSharedK, byte[] encryptedData) {
        if (srpSharedK == null || srpSharedK.length == 0 || encryptedData == null || encryptedData.length < 16) {
            return null;
        }
        try {
            byte[] sessionKey = deriveHapKey(srpSharedK, "Pair-Setup-Encrypt-Salt", "Pair-Setup-Encrypt-Info");
            byte[] nonce = "\0\0\0\0PS-Msg06".getBytes(StandardCharsets.US_ASCII);
            byte[] plain = chacha20Poly1305Decrypt(sessionKey, nonce, encryptedData);
            if (plain == null) {
                return null;
            }
            java.util.Map<Integer, byte[]> inner = Tlv8.parse(plain);
            byte[] accId = inner.get(Tlv8.TAG_IDENTIFIER);
            byte[] accLtpk = inner.get(Tlv8.TAG_PUBLIC_KEY);
            byte[] accSig = inner.get(Tlv8.TAG_SIGNATURE);
            if (accId == null || accId.length == 0 || accLtpk == null || accLtpk.length != 32
                    || accSig == null || accSig.length != 64) {
                return null;
            }
            byte[] accX = deriveHapKey(srpSharedK, "Pair-Setup-Accessory-Sign-Salt", "Pair-Setup-Accessory-Sign-Info");
            byte[] accInfo = buildPairSetupSignMessage(accX, accId, accLtpk);
            boolean sigValid = ed25519Verify(accLtpk, accInfo, accSig);
            return new PairSetupM6Result(accId, accLtpk, sigValid);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Verifies Apple HAP Section 5.7 Pair-Verify M2 accessory signature against stored AccessoryLTPK:
     * AccessoryCurve25519PK (32B) || AccessoryPairingID || ControllerCurve25519PK (32B).
     */
    public static boolean verifyPairVerifyServerM2(
            byte[] serverCurvePub, byte[] serverId, byte[] clientCurvePub,
            byte[] accessoryLtpk, byte[] serverSignature) {
        if (serverCurvePub == null || serverCurvePub.length != 32
                || clientCurvePub == null || clientCurvePub.length != 32
                || accessoryLtpk == null || accessoryLtpk.length != 32
                || serverSignature == null || serverSignature.length != 64
                || serverId == null || serverId.length == 0) {
            return false;
        }
        try {
            byte[] msg = buildPairVerifySignatureMessage(serverCurvePub, serverId, clientCurvePub);
            return ed25519Verify(accessoryLtpk, msg, serverSignature);
        } catch (Throwable ignored) {
            return false;
        }
    }

    // Curve25519 & Ed25519 prime P = 2^255 - 19
    private static final BigInteger P = BigInteger.valueOf(2).pow(255).subtract(BigInteger.valueOf(19));
    private static final BigInteger A24 = BigInteger.valueOf(121665);
    // Ed25519 group order L = 2^252 + 27742317777372353535851937790883648493
    private static final BigInteger L = BigInteger.valueOf(2).pow(252).add(new BigInteger("27742317777372353535851937790883648493"));
    private static final BigInteger D = BigInteger.valueOf(-121665).multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P);
    private static final BigInteger I = BigInteger.valueOf(2).modPow(P.subtract(BigInteger.ONE).divide(BigInteger.valueOf(4)), P);
    private static final BigInteger Y_B = BigInteger.valueOf(4).multiply(BigInteger.valueOf(5).modInverse(P)).mod(P);
    private static final BigInteger X_B = recoverX(Y_B);

    private static BigInteger recoverX(BigInteger y) {
        BigInteger u = y.multiply(y).subtract(BigInteger.ONE).mod(P);
        BigInteger v = D.multiply(y).multiply(y).add(BigInteger.ONE).mod(P);
        BigInteger v3 = v.modPow(BigInteger.valueOf(3), P);
        BigInteger v7 = v.modPow(BigInteger.valueOf(7), P);
        BigInteger uv7 = u.multiply(v7).mod(P);
        BigInteger exp = P.subtract(BigInteger.valueOf(5)).divide(BigInteger.valueOf(8));
        BigInteger x = u.multiply(v3).multiply(uv7.modPow(exp, P)).mod(P);
        if (!v.multiply(x).multiply(x).mod(P).equals(u)) {
            x = x.multiply(I).mod(P);
        }
        if (x.testBit(0)) {
            x = P.subtract(x);
        }
        return x;
    }

    private static BigInteger fromLittleEndian(byte[] b, int offset, int len) {
        byte[] rev = new byte[len];
        for (int i = 0; i < len; i++) {
            rev[i] = b[offset + len - 1 - i];
        }
        return new BigInteger(1, rev);
    }

    private static byte[] toLittleEndian(BigInteger n, int len) {
        byte[] raw = n.toByteArray();
        byte[] out = new byte[len];
        for (int i = 0; i < len && i < raw.length; i++) {
            out[i] = raw[raw.length - 1 - i];
        }
        return out;
    }

    // --- RFC 7748 X25519 ECDH ---

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    public static byte[] generateX25519PrivateKey() {
        byte[] priv = new byte[32];
        SECURE_RANDOM.nextBytes(priv);
        return priv;
    }

    public static byte[] x25519(byte[] scalar, byte[] uCoord) {
        byte[] kBytes = scalar.clone();
        kBytes[0] &= (byte) 248;
        kBytes[31] &= (byte) 127;
        kBytes[31] |= (byte) 64;
        BigInteger k = fromLittleEndian(kBytes, 0, 32);

        byte[] uBytes = uCoord.clone();
        uBytes[31] &= (byte) 127;
        BigInteger u = fromLittleEndian(uBytes, 0, 32);

        BigInteger x1 = u;
        BigInteger x2 = BigInteger.ONE;
        BigInteger z2 = BigInteger.ZERO;
        BigInteger x3 = u;
        BigInteger z3 = BigInteger.ONE;
        int swap = 0;

        for (int t = 254; t >= 0; t--) {
            int kt = k.testBit(t) ? 1 : 0;
            swap ^= kt;
            if (swap == 1) {
                BigInteger tmp = x2; x2 = x3; x3 = tmp;
                tmp = z2; z2 = z3; z3 = tmp;
            }
            swap = kt;
            BigInteger A = x2.add(z2).mod(P);
            BigInteger AA = A.multiply(A).mod(P);
            BigInteger B = x2.subtract(z2).mod(P);
            BigInteger BB = B.multiply(B).mod(P);
            BigInteger E = AA.subtract(BB).mod(P);
            BigInteger C = x3.add(z3).mod(P);
            BigInteger D_ = x3.subtract(z3).mod(P);
            BigInteger DA = D_.multiply(A).mod(P);
            BigInteger CB = C.multiply(B).mod(P);
            x3 = DA.add(CB).modPow(BigInteger.valueOf(2), P);
            z3 = x1.multiply(DA.subtract(CB).modPow(BigInteger.valueOf(2), P)).mod(P);
            x2 = AA.multiply(BB).mod(P);
            z2 = E.multiply(AA.add(A24.multiply(E))).mod(P);
        }
        if (swap == 1) {
            BigInteger tmp = x2; x2 = x3; x3 = tmp;
            tmp = z2; z2 = z3; z3 = tmp;
        }
        BigInteger z2Mod = z2.mod(P);
        BigInteger result = z2Mod.signum() == 0 ? BigInteger.ZERO : x2.multiply(z2Mod.modInverse(P)).mod(P);
        return toLittleEndian(result, 32);
    }

    public static byte[] generateX25519PublicKey(byte[] priv) {
        byte[] u9 = new byte[32];
        u9[0] = 9;
        return x25519(priv, u9);
    }

    public static byte[] computeX25519SharedSecret(byte[] clientPriv, byte[] serverRawPub) {
        if (clientPriv == null || clientPriv.length != 32 || serverRawPub == null || serverRawPub.length != 32) {
            throw new IllegalArgumentException("X25519 private key and server public key must be exactly 32 bytes");
        }
        byte[] shared = x25519(clientPriv, serverRawPub);
        int nonZero = 0;
        for (byte b : shared) {
            nonZero |= (b & 0xFF);
        }
        if (nonZero == 0) {
            throw new IllegalArgumentException("X25519 shared secret is all-zero (low-order peer point)");
        }
        return shared;
    }

    public static byte[] computeSharedSecret(byte[] clientPriv, byte[] serverRawPub) {
        return computeX25519SharedSecret(clientPriv, serverRawPub);
    }

    // --- RFC 8032 Ed25519 Digital Signatures ---

    private static class Point {
        final BigInteger x, y;
        Point(BigInteger x, BigInteger y) { this.x = x; this.y = y; }
    }

    private static Point edwardsAdd(Point p1, Point p2) {
        BigInteger x1 = p1.x, y1 = p1.y, x2 = p2.x, y2 = p2.y;
        BigInteger dX1X2Y1Y2 = D.multiply(x1).multiply(x2).multiply(y1).multiply(y2).mod(P);
        BigInteger x3Num = x1.multiply(y2).add(y1.multiply(x2)).mod(P);
        BigInteger x3Den = BigInteger.ONE.add(dX1X2Y1Y2).mod(P);
        BigInteger y3Num = y1.multiply(y2).add(x1.multiply(x2)).mod(P);
        BigInteger y3Den = BigInteger.ONE.subtract(dX1X2Y1Y2).mod(P);
        return new Point(x3Num.multiply(x3Den.modInverse(P)).mod(P), y3Num.multiply(y3Den.modInverse(P)).mod(P));
    }

    private static Point scalarMult(BigInteger s, Point p) {
        Point q = new Point(BigInteger.ZERO, BigInteger.ONE);
        Point base = p;
        for (int i = 0; i < s.bitLength(); i++) {
            if (s.testBit(i)) {
                q = edwardsAdd(q, base);
            }
            base = edwardsAdd(base, base);
        }
        return q;
    }

    private static byte[] pointToBytes(Point p) {
        byte[] s = toLittleEndian(p.y, 32);
        if (p.x.testBit(0)) {
            s[31] |= (byte) 0x80;
        }
        return s;
    }

    private static Point bytesToPoint(byte[] s) {
        if (s == null || s.length != 32) return null;
        byte[] copy = s.clone();
        int sign = ((copy[31] & 0xFF) >> 7) & 1;
        copy[31] &= (byte) 0x7F;
        BigInteger y = fromLittleEndian(copy, 0, 32);
        if (y.compareTo(P) >= 0) return null;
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
        return new Point(x, y);
    }

    public static byte[] generateEd25519Seed() {
        byte[] seed = new byte[32];
        SECURE_RANDOM.nextBytes(seed);
        return seed;
    }

    public static byte[] ed25519GetPublicKey(byte[] seed) {
        try {
            MessageDigest sha512 = MessageDigest.getInstance("SHA-512");
            byte[] h = sha512.digest(seed);
            h[0] &= (byte) 248;
            h[31] &= (byte) 127;
            h[31] |= (byte) 64;
            BigInteger a = fromLittleEndian(h, 0, 32);
            Point A = scalarMult(a, new Point(X_B, Y_B));
            return pointToBytes(A);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-512 must be present", e);
        }
    }

    public static byte[] ed25519Sign(byte[] seed, byte[] message) {
        try {
            MessageDigest sha512 = MessageDigest.getInstance("SHA-512");
            byte[] h = sha512.digest(seed);
            byte[] aBytes = Arrays.copyOfRange(h, 0, 32);
            aBytes[0] &= (byte) 248;
            aBytes[31] &= (byte) 127;
            aBytes[31] |= (byte) 64;
            BigInteger a = fromLittleEndian(aBytes, 0, 32);
            Point A = scalarMult(a, new Point(X_B, Y_B));
            byte[] A_bytes = pointToBytes(A);

            sha512.reset();
            sha512.update(h, 32, 32);
            sha512.update(message);
            byte[] rBytes = sha512.digest();
            BigInteger r = fromLittleEndian(rBytes, 0, 64).mod(L);
            Point R = scalarMult(r, new Point(X_B, Y_B));
            byte[] R_bytes = pointToBytes(R);

            sha512.reset();
            sha512.update(R_bytes);
            sha512.update(A_bytes);
            sha512.update(message);
            byte[] kBytes = sha512.digest();
            BigInteger k = fromLittleEndian(kBytes, 0, 64).mod(L);

            BigInteger S = r.add(k.multiply(a)).mod(L);
            byte[] S_bytes = toLittleEndian(S, 32);

            byte[] sig = new byte[64];
            System.arraycopy(R_bytes, 0, sig, 0, 32);
            System.arraycopy(S_bytes, 0, sig, 32, 32);
            return sig;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-512 must be present", e);
        }
    }

    public static boolean ed25519Verify(byte[] pubKey, byte[] message, byte[] signature) {
        if (pubKey == null || pubKey.length != 32 || signature == null || signature.length != 64) {
            return false;
        }
        try {
            Point A = bytesToPoint(pubKey);
            if (A == null) return false;

            byte[] rBytes = Arrays.copyOfRange(signature, 0, 32);
            Point R = bytesToPoint(rBytes);
            if (R == null) return false;

            byte[] sBytes = Arrays.copyOfRange(signature, 32, 64);
            BigInteger S = fromLittleEndian(sBytes, 0, 32);
            if (S.compareTo(L) >= 0) return false;

            MessageDigest sha512 = MessageDigest.getInstance("SHA-512");
            sha512.update(rBytes);
            sha512.update(pubKey);
            sha512.update(message);
            byte[] kBytes = sha512.digest();
            BigInteger k = fromLittleEndian(kBytes, 0, 64).mod(L);

            Point sB = scalarMult(S, new Point(X_B, Y_B));
            Point kA = scalarMult(k, A);
            Point rPlusKa = edwardsAdd(R, kA);

            return sB.x.equals(rPlusKa.x) && sB.y.equals(rPlusKa.y);
        } catch (Throwable e) {
            return false;
        }
    }

    // --- HKDF-SHA512 ---

    public static byte[] hkdfSha512(byte[] ikm, byte[] salt, byte[] info, int length) throws GeneralSecurityException {
        if (ikm == null) {
            throw new IllegalArgumentException("HKDF-SHA512 ikm cannot be null");
        }
        if (length < 1 || length > 255 * 64) {
            throw new IllegalArgumentException("HKDF-SHA512 length must be 1.." + (255 * 64));
        }
        Mac mac = Mac.getInstance("HmacSHA512");
        if (salt == null || salt.length == 0) {
            salt = new byte[64];
        }
        mac.init(new SecretKeySpec(salt, "HmacSHA512"));
        byte[] prk = mac.doFinal(ikm);

        byte[] infoBytes = info != null ? info : new byte[0];
        SecretKeySpec prkKey = new SecretKeySpec(prk, "HmacSHA512");
        byte[] result = new byte[length];
        byte[] prevBlock = new byte[0];
        int offset = 0;
        int counter = 1;
        while (offset < length) {
            mac.init(prkKey);
            if (prevBlock.length > 0) {
                mac.update(prevBlock);
            }
            if (infoBytes.length > 0) {
                mac.update(infoBytes);
            }
            mac.update((byte) counter);
            prevBlock = mac.doFinal();
            int toCopy = Math.min(prevBlock.length, length - offset);
            System.arraycopy(prevBlock, 0, result, offset, toCopy);
            offset += toCopy;
            counter++;
        }
        return result;
    }

    public static byte[] deriveHapKey(byte[] sharedSecret, String saltAscii, String infoAscii) throws GeneralSecurityException {
        return hkdfSha512(
            sharedSecret,
            saltAscii.getBytes(StandardCharsets.US_ASCII),
            infoAscii.getBytes(StandardCharsets.US_ASCII),
            32);
    }

    // --- ChaCha20-Poly1305 ---

    public static byte[] chacha20Poly1305Encrypt(byte[] key, byte[] nonce, byte[] plaintext) throws GeneralSecurityException {
        return chacha20Poly1305Encrypt(key, nonce, plaintext, null);
    }

    public static byte[] chacha20Poly1305Encrypt(byte[] key, byte[] nonce, byte[] plaintext, byte[] aad) throws GeneralSecurityException {
        Cipher cipher;
        try {
            cipher = Cipher.getInstance("ChaCha20-Poly1305");
        } catch (Throwable t) {
            cipher = Cipher.getInstance("ChaCha20/Poly1305/NoPadding");
        }
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "ChaCha20"), new IvParameterSpec(nonce));
        if (aad != null && aad.length > 0) {
            cipher.updateAAD(aad);
        }
        return cipher.doFinal(plaintext);
    }

    public static byte[] chacha20Poly1305Decrypt(byte[] key, byte[] nonce, byte[] ciphertextAndTag) {
        return chacha20Poly1305Decrypt(key, nonce, ciphertextAndTag, null);
    }

    public static byte[] chacha20Poly1305Decrypt(byte[] key, byte[] nonce, byte[] ciphertextAndTag, byte[] aad) {
        try {
            Cipher cipher;
            try {
                cipher = Cipher.getInstance("ChaCha20-Poly1305");
            } catch (Throwable t) {
                cipher = Cipher.getInstance("ChaCha20/Poly1305/NoPadding");
            }
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "ChaCha20"), new IvParameterSpec(nonce));
            if (aad != null && aad.length > 0) {
                cipher.updateAAD(aad);
            }
            return cipher.doFinal(ciphertextAndTag);
        } catch (Throwable e) {
            return null;
        }
    }

    // --- SRP-6a 3072-bit MODP Group (RFC 5054 / RFC 3526) ---

    public static final class SrpM3Result {
        public final byte[] aPub;
        public final byte[] proofM1;
        public final byte[] sharedK;

        public SrpM3Result(byte[] aPub, byte[] proofM1, byte[] sharedK) {
            this.aPub = aPub;
            this.proofM1 = proofM1;
            this.sharedK = sharedK;
        }
    }

    public static SrpM3Result computeSrpClientM3(byte[] salt, byte[] serverB, String username, String pin) throws GeneralSecurityException {
        BigInteger a = null;
        for (int attempt = 0; attempt < 32; attempt++) {
            byte[] aBytes = new byte[32];
            SECURE_RANDOM.nextBytes(aBytes);
            BigInteger cand = new BigInteger(1, aBytes);
            if (cand.signum() <= 0) continue;
            byte[] candPub = toPadded(G.modPow(cand, N3072), 384);
            a = cand;
            if ((candPub[0] & 0xFF) != 0) break;
        }
        return computeSrpClientM3WithPrivate(salt, serverB, username, pin, a);
    }

    static SrpM3Result computeSrpClientM3WithPrivate(byte[] salt, byte[] serverB, String username, String pin, BigInteger aPrivate) throws GeneralSecurityException {
        if (salt == null || salt.length == 0) throw new IllegalArgumentException("salt cannot be empty");
        if (serverB == null || serverB.length != 384) throw new IllegalArgumentException("serverB must be 384 bytes");
        if (aPrivate == null || aPrivate.signum() <= 0) throw new IllegalArgumentException("aPrivate must be positive");
        if (username == null) username = "Pair-Setup";
        if (pin == null) pin = "3939";

        BigInteger a = aPrivate;
        BigInteger A = G.modPow(a, N3072);
        byte[] aPub = toPadded(A, 384);

        BigInteger B = new BigInteger(1, serverB);
        if (B.mod(N3072).equals(BigInteger.ZERO)) {
            throw new GeneralSecurityException("Invalid server SRP public key B (B mod N == 0)");
        }

        byte[] nPadded = toPadded(N3072, 384);
        byte[] gPadded = toPadded(G, 384);

        MessageDigest sha512 = MessageDigest.getInstance("SHA-512");
        sha512.update(nPadded);
        sha512.update(gPadded);
        BigInteger k = new BigInteger(1, sha512.digest());

        sha512.reset();
        sha512.update(aPub);
        sha512.update(toPadded(B, 384));
        BigInteger u = new BigInteger(1, sha512.digest());

        sha512.reset();
        sha512.update((username + ":" + pin).getBytes(StandardCharsets.UTF_8));
        byte[] innerHash = sha512.digest();
        sha512.reset();
        sha512.update(salt);
        sha512.update(innerHash);
        BigInteger x = new BigInteger(1, sha512.digest());

        BigInteger gx = G.modPow(x, N3072);
        BigInteger kgx = k.multiply(gx).mod(N3072);
        BigInteger base = B.subtract(kgx).mod(N3072);
        if (base.signum() < 0) base = base.add(N3072);
        BigInteger exp = a.add(u.multiply(x));
        BigInteger S = base.modPow(exp, N3072);
        byte[] sBytes = toPadded(S, 384);

        sha512.reset();
        byte[] K = sha512.digest(sBytes);

        // RFC 5054 / Apple HAP §5.6: H(N) ^ H(g) uses minimal big-endian representation of g = 5 ({0x05}).
        sha512.reset();
        byte[] hn = sha512.digest(nPadded);
        sha512.reset();
        byte[] hg = sha512.digest(new byte[] { 0x05 });
        byte[] hxor = new byte[64];
        for (int i = 0; i < 64; i++) hxor[i] = (byte)(hn[i] ^ hg[i]);

        sha512.reset();
        byte[] hu = sha512.digest(username.getBytes(StandardCharsets.UTF_8));

        sha512.reset();
        sha512.update(hxor);
        sha512.update(hu);
        sha512.update(salt);
        sha512.update(aPub);
        sha512.update(toPadded(B, 384));
        sha512.update(K);
        byte[] M1 = sha512.digest();

        return new SrpM3Result(aPub, M1, K);
    }

    public static byte[] computeSrpServerM2(byte[] aPub, byte[] proofM1, byte[] sharedK) throws GeneralSecurityException {
        if (aPub == null || proofM1 == null || sharedK == null) {
            throw new IllegalArgumentException("SRP M2 inputs must be non-null");
        }
        MessageDigest sha512 = MessageDigest.getInstance("SHA-512");
        sha512.update(aPub);
        sha512.update(proofM1);
        sha512.update(sharedK);
        return sha512.digest();
    }

    public static boolean verifySrpServerM2(byte[] aPub, byte[] proofM1, byte[] sharedK, byte[] serverProofM2) {
        if (aPub == null || proofM1 == null || sharedK == null || serverProofM2 == null || serverProofM2.length != 64) {
            return false;
        }
        try {
            byte[] expected = computeSrpServerM2(aPub, proofM1, sharedK);
            return MessageDigest.isEqual(expected, serverProofM2);
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    public static byte[] toPadded(BigInteger bi, int len) {
        byte[] raw = bi.toByteArray();
        if (raw.length == len) return raw;
        byte[] padded = new byte[len];
        if (raw.length > len) {
            System.arraycopy(raw, raw.length - len, padded, 0, len);
        } else {
            System.arraycopy(raw, 0, padded, len - raw.length, raw.length);
        }
        return padded;
    }

    private HapCrypto() {}
}
