// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.io.ByteArrayOutputStream;
import java.util.*;

/**
 * Type-Length-Value 8 (TLV8) encoder and decoder for Apple HAP (HomeKit Accessory Protocol)
 * and Wireless CarPlay pairing/verification.
 * Pure native Java with bounded memory limits and zero framework dependencies.
 */
public final class Tlv8 {
    public static final int TAG_METHOD = 0x00;
    public static final int TAG_IDENTIFIER = 0x01;
    public static final int TAG_SALT = 0x02;
    public static final int TAG_PUBLIC_KEY = 0x03;
    public static final int TAG_PROOF = 0x04;
    public static final int TAG_ENCRYPTED_DATA = 0x05;
    public static final int TAG_STATE = 0x06;
    public static final int TAG_ERROR = 0x07;
    public static final int TAG_RETRY_DELAY = 0x08;
    public static final int TAG_SIGNATURE = 0x0A;
    public static final int TAG_FLAGS = 0x13; // 19

    public static final int METHOD_PAIR_SETUP = 0x00; // Standard HAP Pair-Setup (Method 0)
    public static final int METHOD_PAIR_SETUP_AUTH = 0x01; // Pair-Setup with Auth (MFi, Method 1)
    public static final int METHOD_PAIR_VERIFY = 0x02; // Pair-Verify (Method 2)

    public static final int FLAGS_TRANSIENT = 0x10; // PairingFlagsTransient

    public static final byte STATE_M1 = 0x01;
    public static final byte STATE_M2 = 0x02;
    public static final byte STATE_M3 = 0x03;
    public static final byte STATE_M4 = 0x04;
    public static final byte STATE_M5 = 0x05;
    public static final byte STATE_M6 = 0x06;

    public static byte[] encodeItem(int tag, byte[] value) {
        if (tag < 0 || tag > 255) throw new IllegalArgumentException("tag out of bounds: " + tag);
        if (value == null || value.length == 0) {
            return new byte[] {(byte) tag, 0};
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int offset = 0;
        while (offset < value.length) {
            int chunkLen = Math.min(255, value.length - offset);
            baos.write(tag);
            baos.write(chunkLen);
            baos.write(value, offset, chunkLen);
            offset += chunkLen;
        }
        return baos.toByteArray();
    }

    /**
     * Standard 9-byte Apple HomeKit / AirPlay 2 Transient Pair-Setup SRP-6a M1 payload:
     * Tag 6 (State) = 1 (M1)
     * Tag 0 (Method) = 0 (Pair-Setup)
     * Tag 19 (Flags) = 0x10 (Transient)
     */
    public static byte[] encodePairSetupTransientM1() {
        return new byte[] {
            (byte) TAG_STATE, 0x01, STATE_M1,
            (byte) TAG_METHOD, 0x01, (byte) METHOD_PAIR_SETUP,
            (byte) TAG_FLAGS, 0x01, (byte) FLAGS_TRANSIENT
        };
    }

    /**
     * Apple MFi Pair-Setup with Auth Transient M1 payload:
     * Tag 6 (State) = 1 (M1)
     * Tag 0 (Method) = 1 (Pair-Setup with Auth)
     * Tag 19 (Flags) = 0x10 (Transient)
     */
    public static byte[] encodePairSetupTransientAuthM1() {
        return new byte[] {
            (byte) TAG_STATE, 0x01, STATE_M1,
            (byte) TAG_METHOD, 0x01, (byte) METHOD_PAIR_SETUP_AUTH,
            (byte) TAG_FLAGS, 0x01, (byte) FLAGS_TRANSIENT
        };
    }

    /**
     * Standard 6-byte Apple HomeKit / AirPlay 2 Pair-Setup SRP-6a M1 payload:
     * Tag 6 (State) = 1 (M1)
     * Tag 0 (Method) = 0 (Pair-Setup)
     */
    public static byte[] encodePairSetupSrpM1() {
        return new byte[] {
            (byte) TAG_STATE, 0x01, STATE_M1,
            (byte) TAG_METHOD, 0x01, (byte) METHOD_PAIR_SETUP
        };
    }

    public static byte[] encodePairSetupM1(byte[] curve25519PublicKey) {
        if (curve25519PublicKey == null || curve25519PublicKey.length == 0) {
            return encodePairSetupSrpM1();
        }
        if (curve25519PublicKey.length != 32) {
            throw new IllegalArgumentException("Curve25519 public key must be 32 bytes");
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        baos.write(TAG_STATE);
        baos.write(1);
        baos.write(STATE_M1);
        baos.write(TAG_METHOD);
        baos.write(1);
        baos.write(METHOD_PAIR_SETUP);
        baos.write(TAG_PUBLIC_KEY);
        baos.write(32);
        baos.write(curve25519PublicKey, 0, 32);
        return baos.toByteArray();
    }

    /**
     * Standard Apple HAP Section 5.8 Table 5-13 Inner plaintext TLV8 for Pair-Verify M3:
     * Tag 1 (Identifier): client device identifier
     * Tag 10 (Signature): Ed25519 signature (64 bytes)
     */
    public static byte[] encodePairVerifyInner(byte[] identifier, byte[] signature) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        if (identifier != null && identifier.length > 0) {
            byte[] idItem = encodeItem(TAG_IDENTIFIER, identifier);
            baos.write(idItem, 0, idItem.length);
        }
        if (signature != null && signature.length > 0) {
            byte[] sigItem = encodeItem(TAG_SIGNATURE, signature);
            baos.write(sigItem, 0, sigItem.length);
        }
        return baos.toByteArray();
    }

    /**
     * Legacy / Experimental 3-tag Inner TLV including Client Ed25519 Public Key:
     * Tag 1 (Identifier) + Tag 3 (PublicKey) + Tag 10 (Signature)
     */
    public static byte[] encodePairVerifyInnerWithPubKey(byte[] identifier, byte[] publicKey, byte[] signature) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        if (identifier != null && identifier.length > 0) {
            byte[] idItem = encodeItem(TAG_IDENTIFIER, identifier);
            baos.write(idItem, 0, idItem.length);
        }
        if (publicKey != null && publicKey.length > 0) {
            byte[] pkItem = encodeItem(TAG_PUBLIC_KEY, publicKey);
            baos.write(pkItem, 0, pkItem.length);
        }
        if (signature != null && signature.length > 0) {
            byte[] sigItem = encodeItem(TAG_SIGNATURE, signature);
            baos.write(sigItem, 0, sigItem.length);
        }
        return baos.toByteArray();
    }

    /**
     * Empty body for /pair-pin-start (0 bytes).
     */
    public static byte[] encodePairPinStart() {
        return new byte[0];
    }

    public static byte[] encodePairVerifyM1(byte[] curve25519PublicKey) {
        if (curve25519PublicKey == null || curve25519PublicKey.length != 32) {
            throw new IllegalArgumentException("Curve25519 public key must be exactly 32 bytes");
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        // State = M1 (0x01)
        baos.write(TAG_STATE);
        baos.write(1);
        baos.write(STATE_M1);
        // PublicKey = 32 bytes
        baos.write(TAG_PUBLIC_KEY);
        baos.write(32);
        baos.write(curve25519PublicKey, 0, 32);
        return baos.toByteArray();
    }

    public static byte[] encodePairVerifyM3(byte[] encryptedData) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        baos.write(TAG_STATE);
        baos.write(1);
        baos.write(STATE_M3);
        byte[] encItem = encodeItem(TAG_ENCRYPTED_DATA, encryptedData);
        baos.write(encItem, 0, encItem.length);
        return baos.toByteArray();
    }

    public static byte[] encodePairSetupM3(byte[] aPub, byte[] clientProofM1) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        baos.write(TAG_STATE);
        baos.write(1);
        baos.write(STATE_M3);
        byte[] aItem = encodeItem(TAG_PUBLIC_KEY, aPub);
        baos.write(aItem, 0, aItem.length);
        byte[] proofItem = encodeItem(TAG_PROOF, clientProofM1);
        baos.write(proofItem, 0, proofItem.length);
        return baos.toByteArray();
    }

    /**
     * Standard Apple HAP Section 5.6 Pair-Setup Exchange inner sub-TLV8 for M5/M6:
     * Tag 1 (Identifier) + Tag 3 (Ed25519 LTPK) + Tag 10 (Ed25519 Signature).
     */
    public static byte[] encodePairExchangeInner(byte[] identifier, byte[] publicKey, byte[] signature) {
        return encodePairVerifyInnerWithPubKey(identifier, publicKey, signature);
    }

    /**
     * Standard Apple HAP Section 5.6 Pair-Setup M5 payload:
     * Tag 6 (State = M5) + Tag 5 (EncryptedData, chunked to 255-byte TLV8 items).
     */
    public static byte[] encodePairSetupM5(byte[] encryptedData) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        baos.write(TAG_STATE);
        baos.write(1);
        baos.write(STATE_M5);
        byte[] encItem = encodeItem(TAG_ENCRYPTED_DATA, encryptedData);
        baos.write(encItem, 0, encItem.length);
        return baos.toByteArray();
    }

    public static Map<Integer, byte[]> parse(byte[] data) {
        Map<Integer, byte[]> map = new LinkedHashMap<>();
        if (data == null || data.length < 2) return map;
        int i = 0;
        while (i + 2 <= data.length) {
            int tag = data[i] & 255;
            int len = data[i + 1] & 255;
            i += 2;
            if (i + len > data.length) break;
            byte[] existing = map.get(tag);
            if (existing == null) {
                byte[] val = new byte[len];
                System.arraycopy(data, i, val, 0, len);
                map.put(tag, val);
            } else {
                byte[] merged = new byte[existing.length + len];
                System.arraycopy(existing, 0, merged, 0, existing.length);
                System.arraycopy(data, i, merged, existing.length, len);
                map.put(tag, merged);
            }
            i += len;
        }
        return map;
    }

    private Tlv8() {}
}
