// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import static dev.carbridge.probe.domain.RtspMessage.ACTIVE_REMOTE;
import static dev.carbridge.probe.domain.RtspMessage.CLIENT_INSTANCE;
import static dev.carbridge.probe.domain.RtspMessage.DACP_ID;
import static dev.carbridge.probe.domain.RtspMessage.MAX_BODY_BYTES;
import static dev.carbridge.probe.domain.RtspMessage.MAX_HEADER_BYTES;
import static dev.carbridge.probe.domain.RtspMessage.QUALIFIER_PLIST;
import static dev.carbridge.probe.domain.RtspMessage.RTSP_VERSION;
import static dev.carbridge.probe.domain.RtspMessage.USER_AGENT;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Pairing / authentication request builders split from {@link RtspMessage}
 * (Curve25519 key generation, HomeKit pairing, fpSetup, authSetup).
 * Bodies are verbatim copies; output bytes are unchanged.
 */
final class PairingRequestBuilders {
    public static byte[] generateCurve25519PublicKey() {
        try {
            java.security.KeyPairGenerator kpg = java.security.KeyPairGenerator.getInstance("X25519");
            java.security.KeyPair kp = kpg.generateKeyPair();
            byte[] encoded = kp.getPublic().getEncoded();
            if (encoded.length >= 32) {
                byte[] raw = new byte[32];
                System.arraycopy(encoded, encoded.length - 32, raw, 0, 32);
                return raw;
            }
        } catch (Throwable ignored) {
            try {
                java.security.KeyPairGenerator kpg = java.security.KeyPairGenerator.getInstance("XDH");
                java.security.KeyPair kp = kpg.generateKeyPair();
                byte[] encoded = kp.getPublic().getEncoded();
                if (encoded.length >= 32) {
                    byte[] raw = new byte[32];
                    System.arraycopy(encoded, encoded.length - 32, raw, 0, 32);
                    return raw;
                }
            } catch (Throwable ignored2) {}
        }
        byte[] fallback = new byte[32];
        new java.security.SecureRandom().nextBytes(fallback);
        fallback[0] &= (byte) 248;
        fallback[31] &= 127;
        fallback[31] |= 64;
        return fallback;
    }

    /**
     * Constructs an Apple HomeKit Pairing (HKP) request (/pair-pin-start, /pair-setup, /pair-verify)
     * with exact headers matching upstream AirPlay 2 / CarPlay specifications.
     * Supports both RTSP/1.0 and HTTP/1.1 protocol lines.
     */
    public static byte[] buildPairingRequest(String target, int cseq, String proto, int hkpVersion, String contentType, byte[] body) {
        if (cseq < 1) throw new IllegalArgumentException("cseq must be >= 1");
        if (target == null || target.isEmpty()) target = "/pair-verify";
        if (proto == null || proto.isEmpty()) proto = RTSP_VERSION;
        if (contentType == null || contentType.isEmpty()) contentType = "application/octet-stream";
        if (body == null) body = new byte[0];
        StringBuilder sb = new StringBuilder();
        sb.append("POST ").append(target).append(" ").append(proto).append("\r\n");
        if (proto.startsWith("RTSP")) {
            sb.append("CSeq: ").append(cseq).append("\r\n");
        }
        sb.append("User-Agent: ").append(USER_AGENT).append("\r\n");
        sb.append("DACP-ID: ").append(DACP_ID).append("\r\n");
        sb.append("Active-Remote: ").append(ACTIVE_REMOTE).append("\r\n");
        sb.append("Client-Instance: ").append(CLIENT_INSTANCE).append("\r\n");
        if (hkpVersion > 0) {
            sb.append("X-Apple-HKP: ").append(hkpVersion).append("\r\n");
        }
        sb.append("Content-Type: ").append(contentType).append("\r\n");
        sb.append("Content-Length: ").append(body.length).append("\r\n\r\n");
        byte[] headers = sb.toString().getBytes(StandardCharsets.US_ASCII);
        byte[] out = new byte[headers.length + body.length];
        System.arraycopy(headers, 0, out, 0, headers.length);
        System.arraycopy(body, 0, out, headers.length, body.length);
        return out;
    }

    public static byte[] pairPinStart(int cseq, String proto, int hkpVersion) {
        return buildPairingRequest("/pair-pin-start", cseq, proto, hkpVersion, "application/octet-stream", new byte[0]);
    }

    public static byte[] pairSetupHap(int cseq, String proto, int hkpVersion, byte[] body) {
        if (body == null) body = Tlv8.encodePairSetupSrpM1();
        return buildPairingRequest("/pair-setup", cseq, proto, hkpVersion, "application/octet-stream", body);
    }

    public static byte[] pairVerifyHap(int cseq, String proto, int hkpVersion, byte[] body) {
        if (body == null) body = Tlv8.encodePairVerifyM1(generateCurve25519PublicKey());
        return buildPairingRequest("/pair-verify", cseq, proto, hkpVersion, "application/octet-stream", body);
    }

    public static byte[] pairVerifyTlv8(int cseq, byte[] tlvBody) {
        if (cseq < 1) throw new IllegalArgumentException("cseq must be >= 1");
        if (tlvBody == null) {
            tlvBody = Tlv8.encodePairVerifyM1(generateCurve25519PublicKey());
        }
        return buildPairingRequest("/pair-verify", cseq, RTSP_VERSION, 3, "application/octet-stream", tlvBody);
    }

    public static byte[] pairSetupTlv8(int cseq, byte[] tlvBody) {
        if (cseq < 1) throw new IllegalArgumentException("cseq must be >= 1");
        if (tlvBody == null) {
            tlvBody = Tlv8.encodePairSetupSrpM1();
        }
        return buildPairingRequest("/pair-setup", cseq, RTSP_VERSION, 3, "application/octet-stream", tlvBody);
    }

    public static byte[] pairSetup(int cseq, byte[] body) {
        if (cseq < 1) throw new IllegalArgumentException("cseq must be >= 1");
        if (body == null) {
            body = new byte[32];
            body[0] = 0x01;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("POST /pair-setup ").append(RTSP_VERSION).append("\r\n");
        sb.append("CSeq: ").append(cseq).append("\r\n");
        sb.append("DACP-ID: ").append(DACP_ID).append("\r\n");
        sb.append("Active-Remote: ").append(ACTIVE_REMOTE).append("\r\n");
        sb.append("User-Agent: ").append(USER_AGENT).append("\r\n");
        sb.append("Client-Instance: ").append(CLIENT_INSTANCE).append("\r\n");
        sb.append("X-Apple-ProtocolVersion: 1\r\n");
        sb.append("Content-Length: ").append(body.length).append("\r\n");
        sb.append("Content-Type: application/octet-stream\r\n\r\n");
        byte[] headers = sb.toString().getBytes(StandardCharsets.US_ASCII);
        byte[] out = new byte[headers.length + body.length];
        System.arraycopy(headers, 0, out, 0, headers.length);
        System.arraycopy(body, 0, out, headers.length, body.length);
        return out;
    }

    public static byte[] pairVerify(int cseq, byte[] body) {
        if (cseq < 1) throw new IllegalArgumentException("cseq must be >= 1");
        if (body == null) {
            body = new byte[68];
            body[0] = 0x01;
            body[4] = 0x09;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("POST /pair-verify ").append(RTSP_VERSION).append("\r\n");
        sb.append("X-Apple-PD: 1\r\n");
        sb.append("X-Apple-AbsoluteTime: 566789538\r\n");
        sb.append("CSeq: ").append(cseq).append("\r\n");
        sb.append("DACP-ID: ").append(DACP_ID).append("\r\n");
        sb.append("Active-Remote: ").append(ACTIVE_REMOTE).append("\r\n");
        sb.append("User-Agent: ").append(USER_AGENT).append("\r\n");
        sb.append("Client-Instance: ").append(CLIENT_INSTANCE).append("\r\n");
        sb.append("X-Apple-ProtocolVersion: 1\r\n");
        sb.append("Content-Length: ").append(body.length).append("\r\n");
        sb.append("Content-Type: application/octet-stream\r\n\r\n");
        byte[] headers = sb.toString().getBytes(StandardCharsets.US_ASCII);
        byte[] out = new byte[headers.length + body.length];
        System.arraycopy(headers, 0, out, 0, headers.length);
        System.arraycopy(body, 0, out, headers.length, body.length);
        return out;
    }

    public static byte[] fpSetup(int cseq, byte[] body) {
        if (cseq < 1) throw new IllegalArgumentException("cseq must be >= 1");
        if (body == null) {
            body = new byte[16];
            body[0] = 'F'; body[1] = 'P'; body[2] = 'L'; body[3] = 'Y';
            body[4] = 0x01; body[5] = 0x01;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("POST /fp-setup ").append(RTSP_VERSION).append("\r\n");
        sb.append("X-Apple-ET: 32\r\n");
        sb.append("CSeq: ").append(cseq).append("\r\n");
        sb.append("DACP-ID: ").append(DACP_ID).append("\r\n");
        sb.append("Active-Remote: ").append(ACTIVE_REMOTE).append("\r\n");
        sb.append("User-Agent: ").append(USER_AGENT).append("\r\n");
        sb.append("Content-Length: ").append(body.length).append("\r\n");
        sb.append("Content-Type: application/octet-stream\r\n\r\n");
        byte[] headers = sb.toString().getBytes(StandardCharsets.US_ASCII);
        byte[] out = new byte[headers.length + body.length];
        System.arraycopy(headers, 0, out, 0, headers.length);
        System.arraycopy(body, 0, out, headers.length, body.length);
        return out;
    }

    /**
     * Standard Apple AirPlay 2 MFi hardware auth challenge: POST /auth-setup
     * Body: 1-byte encryption mode (0x01 = unencrypted) + 32-byte client Curve25519 public key.
     */
    public static byte[] authSetup(int cseq, byte[] clientCurve25519PubKey) {
        if (cseq < 1) throw new IllegalArgumentException("cseq must be >= 1");
        if (clientCurve25519PubKey == null || clientCurve25519PubKey.length != 32) {
            throw new IllegalArgumentException("clientCurve25519PubKey must be 32 bytes");
        }
        byte[] body = new byte[33];
        body[0] = 0x01;
        System.arraycopy(clientCurve25519PubKey, 0, body, 1, 32);

        StringBuilder sb = new StringBuilder();
        sb.append("POST /auth-setup ").append(RTSP_VERSION).append("\r\n");
        sb.append("CSeq: ").append(cseq).append("\r\n");
        sb.append("DACP-ID: ").append(DACP_ID).append("\r\n");
        sb.append("Active-Remote: ").append(ACTIVE_REMOTE).append("\r\n");
        sb.append("Client-Instance: ").append(CLIENT_INSTANCE).append("\r\n");
        sb.append("User-Agent: ").append(USER_AGENT).append("\r\n");
        sb.append("Content-Length: ").append(body.length).append("\r\n");
        sb.append("Content-Type: application/octet-stream\r\n\r\n");

        byte[] headers = sb.toString().getBytes(StandardCharsets.US_ASCII);
        byte[] out = new byte[headers.length + body.length];
        System.arraycopy(headers, 0, out, 0, headers.length);
        System.arraycopy(body, 0, out, headers.length, body.length);
        return out;
    }

    public static byte[] authSetupHttp(int cseq, String host, int port, byte[] clientCurve25519PubKey) {
        if (clientCurve25519PubKey == null || clientCurve25519PubKey.length != 32) {
            throw new IllegalArgumentException("clientCurve25519PubKey must be 32 bytes");
        }
        byte[] body = new byte[33];
        body[0] = 0x01;
        System.arraycopy(clientCurve25519PubKey, 0, body, 1, 32);

        StringBuilder sb = new StringBuilder();
        sb.append("POST /auth-setup HTTP/1.1\r\n");
        sb.append("Host: ").append(host).append(":").append(port).append("\r\n");
        sb.append("CSeq: ").append(cseq).append("\r\n");
        sb.append("DACP-ID: ").append(DACP_ID).append("\r\n");
        sb.append("Active-Remote: ").append(ACTIVE_REMOTE).append("\r\n");
        sb.append("Client-Instance: ").append(CLIENT_INSTANCE).append("\r\n");
        sb.append("User-Agent: ").append(USER_AGENT).append("\r\n");
        sb.append("Content-Length: ").append(body.length).append("\r\n");
        sb.append("Content-Type: application/octet-stream\r\n\r\n");

        byte[] headers = sb.toString().getBytes(StandardCharsets.US_ASCII);
        byte[] out = new byte[headers.length + body.length];
        System.arraycopy(headers, 0, out, 0, headers.length);
        System.arraycopy(body, 0, out, headers.length, body.length);
        return out;
    }

}
