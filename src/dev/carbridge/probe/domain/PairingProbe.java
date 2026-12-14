// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * Apple HomeKit pairing matrix, persistent Pair-Setup M1-M6 + Pair-Verify M1-M4,
 * and MFi /auth-setup hardware trust channel.
 */
public final class PairingProbe {

    private static final String DEFAULT_PAIRING_ID = RtspRunState.DEFAULT_CONTROLLER_DEVICE_ID;
    public static final String DEFAULT_PERSISTENT_PAIRING_ID = "73F2B678-908E-4D8D-9DED-94B1696E9193";
    private static final String DEFAULT_PAIRING_PIN = "3939";
    private static final int DEFAULT_HKP = 3;

    /** Result of the pairing + MFi auth stage, carrying optional HAP encrypted control streams. */
    static final class Result {
        final int cseq;
        final boolean canceled;
        final boolean pairSetupSucceeded;
        final boolean pairVerifySucceeded;
        final boolean hapControlActive;
        final boolean hapControlFailed;
        final boolean plainAuthFailedAfterPairSetup;
        final boolean transportClosedDuringPair;
        final byte[] hapSharedKey;
        final InputStream controlIn;
        final OutputStream controlOut;

        Result(int cseq, boolean canceled, boolean pairSetupSucceeded, boolean pairVerifySucceeded,
               boolean hapControlActive, boolean hapControlFailed, boolean plainAuthFailedAfterPairSetup,
               boolean transportClosedDuringPair, byte[] hapSharedKey,
               InputStream controlIn, OutputStream controlOut) {
            this.cseq = cseq;
            this.canceled = canceled;
            this.pairSetupSucceeded = pairSetupSucceeded;
            this.pairVerifySucceeded = pairVerifySucceeded;
            this.hapControlActive = hapControlActive;
            this.hapControlFailed = hapControlFailed;
            this.plainAuthFailedAfterPairSetup = plainAuthFailedAfterPairSetup;
            this.transportClosedDuringPair = transportClosedDuringPair;
            this.hapSharedKey = hapSharedKey;
            this.controlIn = controlIn;
            this.controlOut = controlOut;
        }
    }

    private static final class PairVerifyStepResult {
        final int nextCSeq;
        final boolean succeeded;
        final boolean peerRejected;
        final boolean transportClosed;
        final byte[] sharedSecret;
        final int m4State;
        final int m4Err;

        PairVerifyStepResult(int nextCSeq, boolean succeeded, boolean peerRejected, boolean transportClosed,
                             byte[] sharedSecret, int m4State, int m4Err) {
            this.nextCSeq = nextCSeq;
            this.succeeded = succeeded;
            this.peerRejected = peerRejected;
            this.transportClosed = transportClosed;
            this.sharedSecret = sharedSecret;
            this.m4State = m4State;
            this.m4Err = m4Err;
        }
    }

    /** Runs the legacy pairing matrix. Returns the next cseq, or -1 when the run was canceled. */
    static int execute(InputStream in, OutputStream out, BooleanSupplier canceled, ProbeSession.Log log,
                       String targetHost, int port, int startCSeq) throws IOException {
        Result res = executeWithResult(in, out, canceled, log, targetHost, port, startCSeq, false, false, null, null);
        return res.canceled ? -1 : res.cseq;
    }

    static Result executeWithResult(InputStream in, OutputStream out, BooleanSupplier canceled, ProbeSession.Log log,
                                    String targetHost, int port, int startCSeq,
                                    boolean allowHapEncryption, boolean skipPairSetup) throws IOException {
        return executeWithResult(in, out, canceled, log, targetHost, port, startCSeq, allowHapEncryption, skipPairSetup, null, null);
    }

    static Result executeWithResult(InputStream in, OutputStream out, BooleanSupplier canceled, ProbeSession.Log log,
                                    String targetHost, int port, int startCSeq,
                                    boolean allowHapEncryption, boolean skipPairSetup,
                                    java.util.function.IntConsumer soTimeoutSetter) throws IOException {
        return executeWithResult(in, out, canceled, log, targetHost, port, startCSeq,
            allowHapEncryption, skipPairSetup, soTimeoutSetter, null);
    }

    /**
     * Runs either the persistent HAP Pair-Setup M1-M6 + Pair-Verify flow (when {@code pairingStore != null})
     * or the legacy probing matrix (when {@code pairingStore == null}), followed by MFi /auth-setup.
     */
    static Result executeWithResult(InputStream in, OutputStream out, BooleanSupplier canceled, ProbeSession.Log log,
                                    String targetHost, int port, int startCSeq,
                                    boolean allowHapEncryption, boolean skipPairSetup,
                                    java.util.function.IntConsumer soTimeoutSetter,
                                    HapPairingStore pairingStore) throws IOException {
        int cseq = startCSeq;
        boolean authUnlocked = false;
        InputStream activeIn = in;
        OutputStream activeOut = out;
        byte[] hapSharedKey = null;
        boolean pairSetupSucceeded = false;
        boolean pairVerifySucceeded = false;
        boolean hapControlActive = false;
        boolean hapControlFailed = false;
        boolean plainAuthFailedAfterPairSetup = false;
        boolean transportClosedDuringPair = false;

        byte[] clientXPriv = HapCrypto.generateX25519PrivateKey();
        byte[] clientXRawPub = HapCrypto.generateX25519PublicKey(clientXPriv);

        if (pairingStore != null) {
            HapPairingStore.Credential stored = pairingStore.load();
            if (stored != null && stored.accessoryLtpk != null) {
                log.event("RTSP_PAIR_STORE_LOADED", "已加载持久化 HAP 配对凭据: " + stored.safeSummary());
                PairVerifyStepResult pv = performPairVerifyStep(
                    in, out, canceled, log, cseq,
                    "RTSP/1.0", stored.preferredHkp, "application/octet-stream",
                    "Stored Key Pair-Verify (" + stored.clientPairingId + ")",
                    stored.clientPairingId, stored.getClientEdSeedCopy(),
                    stored.getAccessoryLtpkCopy(), clientXPriv, clientXRawPub);
                cseq = pv.nextCSeq;
                transportClosedDuringPair = pv.transportClosed;
                if (pv.succeeded && pv.sharedSecret != null) {
                    pairVerifySucceeded = true;
                    authUnlocked = true;
                    hapSharedKey = pv.sharedSecret;
                    if (allowHapEncryption) {
                        try {
                            byte[] ctrlWriteKey = HapCrypto.deriveHapKey(hapSharedKey, "Control-Salt", "Control-Write-Encryption-Key");
                            byte[] ctrlReadKey = HapCrypto.deriveHapKey(hapSharedKey, "Control-Salt", "Control-Read-Encryption-Key");
                            activeIn = new HapStreamCipher.HapInputStream(in, ctrlReadKey);
                            activeOut = new HapStreamCipher.HapOutputStream(out, ctrlWriteKey);
                            hapControlActive = true;
                            log.event("RTSP_HAP_CONTROL_WRAPPED", "Pair-Verify M4 鉴权通过！Control 通道已切换为 HAP ChaCha20-Poly1305 AEAD (Control-Salt)");
                        } catch (Exception e) {
                            log.event("RTSP_HAP_WRAP_ERROR", "exception=" + e.getClass().getSimpleName());
                        }
                    } else {
                        log.event("RTSP_HAP_CONTROL_BYPASSED", "Pair-Verify M4 鉴权通过；按明文对照策略保持 Control 通道明文发送 /auth-setup");
                    }
                } else if (pv.peerRejected && !skipPairSetup && !transportClosedDuringPair) {
                    log.event("RTSP_PAIR_STORE_REJECTED", "车机拒绝持久化凭据 (state=" + pv.m4State + " err=" + pv.m4Err + ")；清理旧记录并重新执行 M1-M6");
                    pairingStore.clear();
                    stored = null;
                }
            } else {
                log.event("RTSP_PAIR_STORE_EMPTY", "暂无持久化 HAP 配对凭据，跳过假公钥 /pair-verify，直接执行非 Transient Pair-Setup (M1-M6)");
                stored = null;
            }

            if (stored == null && !pairVerifySucceeded && !skipPairSetup && !transportClosedDuringPair && !canceled.getAsBoolean()) {
                byte[] freshSeed = HapCrypto.generateEd25519Seed();
                int[] cseqRef = new int[] { cseq };
                boolean[] closedRef = new boolean[] { false };
                boolean paired = runNonTransientPairSetupM1ToM6(
                    in, out, canceled, log, cseqRef, closedRef, pairingStore, DEFAULT_PERSISTENT_PAIRING_ID, freshSeed, DEFAULT_HKP);
                cseq = cseqRef[0];
                transportClosedDuringPair = closedRef[0];
                if (paired) {
                    pairSetupSucceeded = true;
                    HapPairingStore.Credential newlySaved = pairingStore.load();
                    if (newlySaved != null && !transportClosedDuringPair && !canceled.getAsBoolean()) {
                        PairVerifyStepResult pv = performPairVerifyStep(
                            in, out, canceled, log, cseq,
                            "RTSP/1.0", newlySaved.preferredHkp, "application/octet-stream",
                            "Post-M6 Pair-Verify (" + newlySaved.clientPairingId + ")",
                            newlySaved.clientPairingId, newlySaved.getClientEdSeedCopy(),
                            newlySaved.getAccessoryLtpkCopy(), clientXPriv, clientXRawPub);
                        cseq = pv.nextCSeq;
                        transportClosedDuringPair = pv.transportClosed;
                        if (pv.succeeded && pv.sharedSecret != null) {
                            pairVerifySucceeded = true;
                            authUnlocked = true;
                            hapSharedKey = pv.sharedSecret;
                            if (allowHapEncryption) {
                                try {
                                    byte[] ctrlWriteKey = HapCrypto.deriveHapKey(hapSharedKey, "Control-Salt", "Control-Write-Encryption-Key");
                                    byte[] ctrlReadKey = HapCrypto.deriveHapKey(hapSharedKey, "Control-Salt", "Control-Read-Encryption-Key");
                                    activeIn = new HapStreamCipher.HapInputStream(in, ctrlReadKey);
                                    activeOut = new HapStreamCipher.HapOutputStream(out, ctrlWriteKey);
                                    hapControlActive = true;
                                    log.event("RTSP_HAP_CONTROL_WRAPPED", "Pair-Setup M1-M6 后 Pair-Verify M4 通过！Control 通道已切换为 HAP ChaCha20-Poly1305 AEAD (Control-Salt)");
                                } catch (Exception e) {
                                    log.event("RTSP_HAP_WRAP_ERROR", "exception=" + e.getClass().getSimpleName());
                                }
                            } else {
                                log.event("RTSP_HAP_CONTROL_BYPASSED", "Pair-Verify M4 通过；按明文对照策略保持 Control 通道明文发送 /auth-setup");
                            }
                        }
                    }
                }
            } else if (skipPairSetup && stored == null) {
                log.event("RTSP_PAIR_SETUP_SKIPPED", "回退模式跳过 /pair-setup，保持明文控制通道验证 CarPlay SETUP /");
            }

            if (canceled.getAsBoolean() || transportClosedDuringPair) {
                return new Result(cseq, canceled.getAsBoolean(), pairSetupSucceeded, pairVerifySucceeded,
                    hapControlActive, hapControlFailed, plainAuthFailedAfterPairSetup, transportClosedDuringPair,
                    hapSharedKey, activeIn, activeOut);
            }
        } else {
            // Legacy probing matrix (unchanged for baseline tests and non-persistent probes)
            if (skipPairSetup) {
                log.event("RTSP_PAIR_SETUP_SKIPPED", "回退模式跳过 /pair-setup，保持明文控制通道验证 CarPlay SETUP /");
            } else if (!allowHapEncryption) {
                log.event("RTSP_PAIR_SETUP_PLAINTEXT_MODE", "执行 SRP-6a 鉴权但保持控制通道明文，验证宝马 M4 后是否接受明文 /auth-setup 与 CarPlay SETUP /");
            }
            byte[] clientEdSeed = HapCrypto.FIXED_CLIENT_ED_SEED;
            byte[] srpTransientM1 = Tlv8.encodePairSetupTransientM1();
            byte[] srpTransientAuthM1 = Tlv8.encodePairSetupTransientAuthM1();
            byte[] srpM1 = Tlv8.encodePairSetupSrpM1();
            byte[] curveM1 = Tlv8.encodePairVerifyM1(clientXRawPub);

            PairingCandidate[] pairingCandidates = new PairingCandidate[] {
                new PairingCandidate("/pair-verify", "RTSP/1.0", 3, "application/octet-stream", curveM1, "Curve25519 M1 (RTSP HKP=3, Dongle-MAC)", DEFAULT_PAIRING_ID, null),
                new PairingCandidate("/pair-verify", "HTTP/1.1", 3, "application/octet-stream", curveM1, "Curve25519 M1 (HTTP HKP=3, Phone-BT-MAC)", "E0:42:6D:B0:13:AE", null),
                new PairingCandidate("/pair-verify", "RTSP/1.0", 6, "application/octet-stream", curveM1, "Curve25519 M1 (RTSP HKP=6, UUID)", "73F2B678-908E-4D8D-9DED-94B1696E9193", null),
                new PairingCandidate("/pair-verify", "HTTP/1.1", 6, "application/octet-stream", curveM1, "Curve25519 M1 (HTTP HKP=6, Dongle-lower)", "f8:f6:b7:45:6e:92", null),
                new PairingCandidate("/pair-verify", "RTSP/1.0", 3, "application/pairing+tlv8", curveM1, "Curve25519 TLV8-MIME (RTSP HKP=3, Phone-lower)", "e0:42:6d:b0:13:ae", null),
                new PairingCandidate("/pair-verify", "RTSP/1.0", 3, "application/octet-stream", curveM1, "Curve25519 M1 (RTSP HKP=3, iPhone)", "iPhone", null),
                new PairingCandidate("/pair-verify", "RTSP/1.0", 3, "application/octet-stream", curveM1, "Curve25519 M1 (RTSP HKP=3, DACP-ID)", "D18733453E686899", null),
                new PairingCandidate("/pair-verify", "RTSP/1.0", 3, "application/octet-stream", curveM1, "Curve25519 M1 (RTSP HKP=3, CarBridge)", "CarBridge-iPhone", null),

                allowHapEncryption
                    ? new PairingCandidate("/pair-setup", "RTSP/1.0", 4, "application/octet-stream", srpTransientM1, "Transient SRP-6a M1 (RTSP HKP=4, default PIN)", null, DEFAULT_PAIRING_PIN)
                    : new PairingCandidate("/pair-setup", "RTSP/1.0", 3, "application/octet-stream", srpTransientM1, "Transient SRP-6a M1 (RTSP HKP=3, default PIN)", null, DEFAULT_PAIRING_PIN),
                allowHapEncryption
                    ? new PairingCandidate("/pair-setup", "RTSP/1.0", 3, "application/octet-stream", srpTransientM1, "Transient SRP-6a M1 (RTSP HKP=3, default PIN)", null, DEFAULT_PAIRING_PIN)
                    : new PairingCandidate("/pair-setup", "RTSP/1.0", 4, "application/octet-stream", srpTransientM1, "Transient SRP-6a M1 (RTSP HKP=4, default PIN)", null, DEFAULT_PAIRING_PIN),
                    new PairingCandidate("/pair-setup", "HTTP/1.1", 4, "application/octet-stream", srpTransientM1, "Transient SRP-6a M1 (HTTP HKP=4, empty PIN)", null, ""),
                new PairingCandidate("/pair-setup", "RTSP/1.0", 3, "application/octet-stream", srpTransientM1, "Transient SRP-6a M1 (RTSP HKP=3, empty PIN)", null, ""),
                new PairingCandidate("/pair-setup", "HTTP/1.1", 4, "application/octet-stream", srpTransientM1, "Transient SRP-6a M1 (HTTP HKP=4, default PIN)", null, DEFAULT_PAIRING_PIN),
                new PairingCandidate("/pair-setup", "RTSP/1.0", 3, "application/octet-stream", srpTransientM1, "Transient SRP-6a M1 (RTSP HKP=3, unit PIN)", null, "95989"),
                new PairingCandidate("/pair-setup", "HTTP/1.1", 4, "application/octet-stream", srpTransientM1, "Transient SRP-6a M1 (HTTP HKP=4, fallback PIN)", null, "0000"),
                new PairingCandidate("/pair-setup", "RTSP/1.0", 3, "application/octet-stream", srpM1, "HAP SRP-6a M1 (RTSP HKP=3, default PIN)", null, DEFAULT_PAIRING_PIN),
                new PairingCandidate("/pair-setup", "HTTP/1.1", 3, "application/octet-stream", srpM1, "HAP SRP-6a M1 (HTTP HKP=3, fallback PIN)", null, "1234"),
                new PairingCandidate("/pair-setup", "RTSP/1.0", 3, "application/octet-stream", srpTransientAuthM1, "Transient Auth M1 (RTSP HKP=3, Method 1 MFi)", null, null),
                new PairingCandidate("/pair-setup", "HTTP/1.1", 4, "application/octet-stream", srpTransientAuthM1, "Transient Auth M1 (HTTP HKP=4, Method 1 MFi)", null, null),

                new PairingCandidate("/pair-pin-start", "RTSP/1.0", 3, "application/octet-stream", new byte[0], "PIN-start (RTSP HKP=3)"),
                new PairingCandidate("/pair-pin-start", "HTTP/1.1", 3, "application/octet-stream", new byte[0], "PIN-start (HTTP HKP=3)"),

                new PairingCandidate("/pair-verify", "RTSP/1.0", 0, "application/octet-stream", null, "Legacy 68-byte binary")
            };

            for (PairingCandidate pc : pairingCandidates) {
                if (canceled.getAsBoolean()) {
                    return new Result(cseq, true, pairSetupSucceeded, pairVerifySucceeded,
                        hapControlActive, hapControlFailed, plainAuthFailedAfterPairSetup, transportClosedDuringPair,
                        hapSharedKey, activeIn, activeOut);
                }
                if (skipPairSetup && ("/pair-setup".equals(pc.target) || "/pair-pin-start".equals(pc.target))) {
                    continue;
                }
                if (pc.target.equals("/pair-verify") && pc.hkp > 0) {
                    String clientIdStr = pc.clientId != null ? pc.clientId : DEFAULT_PAIRING_ID;
                    PairVerifyStepResult pv = performPairVerifyStep(
                        in, out, canceled, log, cseq,
                        pc.proto, pc.hkp, pc.contentType, pc.desc,
                        clientIdStr, clientEdSeed, null, clientXPriv, clientXRawPub);
                    cseq = pv.nextCSeq;
                    if (pv.succeeded) {
                        pairVerifySucceeded = true;
                        authUnlocked = true;
                        break;
                    }
                    continue;
                }
                try {
                    byte[] req = pc.target.equals("/pair-verify") && pc.hkp == 0
                        ? RtspMessage.pairVerify(cseq, null)
                        : RtspMessage.buildPairingRequest(pc.target, cseq, pc.proto, pc.hkp, pc.contentType, pc.body);
                    out.write(req);
                    out.flush();
                    log.event("RTSP_PAIR_PROBE_SENT", "cseq=" + cseq + " target=" + pc.target + " proto=" + pc.proto
                        + " hkp=" + pc.hkp + " desc=" + pc.desc + " len=" + req.length);

                    RtspMessage.Response rsp = RtspMessage.readResponse(in);
                    log.event("RTSP_PAIR_PROBE_RESPONSE", "status=" + rsp.statusCode + " " + rsp.statusMessage
                        + " cseq=" + rsp.getCSeq() + " body_len=" + rsp.body.length + " desc=" + pc.desc);
                    cseq++;

                    if (rsp.statusCode == 200 && rsp.body.length > 0) {
                        Map<Integer, byte[]> tlvMap = Tlv8.parse(rsp.body);
                        byte[] stateVal = tlvMap.get(Tlv8.TAG_STATE);
                        int state = stateVal != null && stateVal.length > 0 ? (stateVal[0] & 255) : -1;
                        byte[] serverPk = tlvMap.get(Tlv8.TAG_PUBLIC_KEY);
                        byte[] salt = tlvMap.get(Tlv8.TAG_SALT);
                        byte[] errVal = tlvMap.get(Tlv8.TAG_ERROR);
                        log.event("RTSP_PAIR_PROBE_ACCEPTED", "车机已响应配对候选: " + pc.desc + "！返回状态=" + state
                            + " 车机公钥=" + (serverPk != null ? serverPk.length + "字节" : "无")
                            + " Salt=" + (salt != null ? salt.length + "字节" : "无")
                            + " 错误=" + (errVal != null && errVal.length > 0 ? (errVal[0] & 255) : "无")
                            + " 总解析项数=" + tlvMap.size());

                        if (pc.target.equals("/pair-setup") && state == 2 && salt != null && serverPk != null && serverPk.length == 384) {
                            try {
                                String pinToUse = pc.pin != null ? pc.pin : DEFAULT_PAIRING_PIN;
                                log.event("RTSP_PAIR_SETUP_M2_RECEIVED", "salt_len=16 public_key_len=384 pin_supplied=" + !pinToUse.isEmpty());
                                HapCrypto.SrpM3Result srp = HapCrypto.computeSrpClientM3(salt, serverPk, "Pair-Setup", pinToUse);
                                byte[] m3Body = Tlv8.encodePairSetupM3(srp.aPub, srp.proofM1);

                                byte[] m3Req = RtspMessage.buildPairingRequest(pc.target, cseq, pc.proto, pc.hkp, pc.contentType, m3Body);
                                out.write(m3Req);
                                out.flush();
                                log.event("RTSP_PAIR_SETUP_M3_SENT", "cseq=" + cseq + " proto=" + pc.proto + " hkp=" + pc.hkp
                                    + " pin_supplied=" + !pinToUse.isEmpty() + " aPub=384字节 proofM1=64字节 len=" + m3Req.length);

                                RtspMessage.Response m4Rsp = RtspMessage.readResponse(in);
                                log.event("RTSP_PAIR_SETUP_M4_RESPONSE", "status=" + m4Rsp.statusCode + " " + m4Rsp.statusMessage
                                    + " cseq=" + m4Rsp.getCSeq() + " body_len=" + m4Rsp.body.length);
                                cseq++;

                                if (m4Rsp.statusCode == 200) {
                                    Map<Integer, byte[]> m4Tlv = Tlv8.parse(m4Rsp.body);
                                    byte[] m4State = m4Tlv.get(Tlv8.TAG_STATE);
                                    byte[] m4Error = m4Tlv.get(Tlv8.TAG_ERROR);
                                    byte[] m4Proof = m4Tlv.get(Tlv8.TAG_PROOF);
                                    int m4St = m4State != null && m4State.length > 0 ? (m4State[0] & 255) : -1;
                                    if (m4Error == null && (m4St == 4 || m4St == -1)) {
                                        boolean serverProofVerified = HapCrypto.verifySrpServerM2(srp.aPub, srp.proofM1, srp.sharedK, m4Proof);
                                        if (!serverProofVerified) {
                                            log.event("RTSP_PAIR_SETUP_M4_PROOF_INVALID", "Pair-Setup SRP-6a 服务端 M4 校验失败，拒绝启用会话密钥！state="
                                                + m4St + " serverProof=" + (m4Proof != null ? m4Proof.length + "字节" : "无") + " serverProofVerified=false");
                                            continue;
                                        }
                                        authUnlocked = true;
                                        pairSetupSucceeded = true;
                                        boolean isTransient = (pc.body == srpTransientM1 || pc.body == srpTransientAuthM1);
                                        log.event("RTSP_PAIR_SETUP_SUCCESS", "Pair-Setup SRP-6a 阶段认证成功！pin_supplied=" + !pinToUse.isEmpty()
                                            + " M4 state=" + m4St
                                            + " serverProof=" + (m4Proof != null ? m4Proof.length + "字节" : "无")
                                            + " serverProofVerified=true"
                                            + " transient=" + isTransient);
                                        hapSharedKey = srp.sharedK;
                                        if (allowHapEncryption && isTransient && hapSharedKey != null && hapSharedKey.length == 64) {
                                            byte[] ctrlWriteKey = HapCrypto.deriveHapKey(hapSharedKey, "Control-Salt", "Control-Write-Encryption-Key");
                                            byte[] ctrlReadKey = HapCrypto.deriveHapKey(hapSharedKey, "Control-Salt", "Control-Read-Encryption-Key");
                                            activeIn = new HapStreamCipher.HapInputStream(in, ctrlReadKey);
                                            activeOut = new HapStreamCipher.HapOutputStream(out, ctrlWriteKey);
                                            hapControlActive = true;
                                            log.event("RTSP_HAP_CONTROL_WRAPPED", "Transient SRP-6a M4 鉴权通过！Control 通道已切换为 HAP ChaCha20-Poly1305 AEAD (Control-Salt)");
                                        } else if (!allowHapEncryption && isTransient) {
                                            log.event("RTSP_HAP_CONTROL_BYPASSED", "Transient SRP-6a M4 鉴权成功；按明文对比策略保持 Control 通道明文发送 /auth-setup");
                                        }
                                        break;
                                    } else {
                                        int errCode = m4Error != null && m4Error.length > 0 ? (m4Error[0] & 255) : -1;
                                        log.event("RTSP_PAIR_SETUP_M4_ERROR", "state=" + m4St + " err=" + errCode);
                                    }
                                }
                            } catch (Exception e) {
                                log.event("RTSP_PAIR_SETUP_M3_EXCEPTION", "exception=" + e.getClass().getSimpleName());
                            }
                        } else if (pc.target.equals("/pair-pin-start") && rsp.statusCode == 200) {
                            log.event("RTSP_PIN_START_ACCEPTED", "车机已响应 PIN-start 触发指令");
                        } else if (state == 4 && (errVal == null || errVal.length == 0)) {
                            authUnlocked = true;
                            break;
                        }
                    }
                } catch (Exception e) {
                    log.event("RTSP_PAIR_PROBE_EXCEPTION", "desc=" + pc.desc + " exception=" + e.getClass().getSimpleName());
                }
            }
        }

        if (canceled.getAsBoolean()) {
            return new Result(cseq, true, pairSetupSucceeded, pairVerifySucceeded,
                hapControlActive, hapControlFailed, plainAuthFailedAfterPairSetup, transportClosedDuringPair,
                hapSharedKey, activeIn, activeOut);
        }

        // Phase C: Apple MFi Coprocessor Hardware Auth Gateway (/auth-setup)
        boolean authPreconditionPassed = pairVerifySucceeded || pairSetupSucceeded;
        boolean shortProbeApplied = false;
        int lastAuthStatus = -1;
        try {
            if ((hapControlActive || authPreconditionPassed) && soTimeoutSetter != null) {
                try {
                    soTimeoutSetter.accept(1800);
                    shortProbeApplied = true;
                } catch (Exception ignored) {}
            }
            byte[] authReq = RtspMessage.authSetup(cseq, clientXRawPub);
            activeOut.write(authReq);
            activeOut.flush();
            log.event("RTSP_AUTH_SETUP_SENT", "cseq=" + cseq + " target=/auth-setup proto=RTSP/1.0 client_pk=32字节 hap=" + hapControlActive + " len=" + authReq.length);
            RtspMessage.Response authRsp = RtspMessage.readResponse(activeIn);
            lastAuthStatus = authRsp.statusCode;
            log.event("RTSP_AUTH_SETUP_RESPONSE", "status=" + authRsp.statusCode + " " + authRsp.statusMessage
                + " cseq=" + authRsp.getCSeq() + " body_len=" + authRsp.body.length);
            cseq++;
            if (hapControlActive) {
                log.event("RTSP_HAP_CONTROL_VERIFIED", "HAP ChaCha20-Poly1305 控制通道加密收发实测通过 (/auth-setup status=" + authRsp.statusCode + ")");
            } else if (authPreconditionPassed && authRsp.statusCode == 200) {
                log.event("RTSP_PLAIN_AUTH_AFTER_SRP_VERIFIED",
                    (pairVerifySucceeded ? "Pair-Verify" : "SRP-6a") + " M4 通过后宝马车机仍接受明文 /auth-setup 200 OK；证实该通道在 M4 后保持明文RTSP");
            }
            if (authRsp.statusCode == 200 && authRsp.body.length >= 32) {
                int certLen = -1;
                int sigLen = -1;
                if (authRsp.body.length >= 36) {
                    certLen = ((authRsp.body[32] & 255) << 24) | ((authRsp.body[33] & 255) << 16)
                            | ((authRsp.body[34] & 255) << 8) | (authRsp.body[35] & 255);
                    if (certLen > 0 && 36 + certLen + 4 <= authRsp.body.length) {
                        int sigOffset = 36 + certLen;
                        sigLen = ((authRsp.body[sigOffset] & 255) << 24) | ((authRsp.body[sigOffset + 1] & 255) << 16)
                               | ((authRsp.body[sigOffset + 2] & 255) << 8) | (authRsp.body[sigOffset + 3] & 255);
                    }
                }
                log.event("RTSP_AUTH_SETUP_SUCCESS", "宝马车机 Apple MFi 硬件鉴权网关已响应！服务端公钥=32字节 证书长度="
                    + (certLen > 0 ? certLen + "字节" : "未知")
                    + " 签名长度=" + (sigLen > 0 ? sigLen + "字节" : "未知")
                    + "；MFi 硬件信任通道已贯通！");
            } else if (authRsp.statusCode != 200) {
                byte[] httpAuthReq = RtspMessage.authSetupHttp(cseq, targetHost, port, clientXRawPub);
                activeOut.write(httpAuthReq);
                activeOut.flush();
                log.event("HTTP_AUTH_SETUP_SENT", "cseq=" + cseq + " target=/auth-setup proto=HTTP/1.1 hap=" + hapControlActive);
                RtspMessage.Response httpAuthRsp = RtspMessage.readResponse(activeIn);
                lastAuthStatus = httpAuthRsp.statusCode;
                log.event("HTTP_AUTH_SETUP_RESPONSE", "status=" + httpAuthRsp.statusCode + " " + httpAuthRsp.statusMessage
                    + " body_len=" + httpAuthRsp.body.length);
                cseq++;
                if (httpAuthRsp.statusCode == 200 && httpAuthRsp.body.length >= 32) {
                    log.event("RTSP_AUTH_SETUP_SUCCESS", "宝马车机已确认 HTTP/1.1 /auth-setup 硬件鉴权！body_len=" + httpAuthRsp.body.length);
                }
            }
            if (authPreconditionPassed && !hapControlActive && lastAuthStatus != 200) {
                plainAuthFailedAfterPairSetup = true;
                log.event("RTSP_PLAIN_AUTH_AFTER_SRP_FAILED",
                    (pairVerifySucceeded ? "Pair-Verify" : "SRP-6a") + " M4 后明文 /auth-setup 返回非200且未解锁 MFi: status=" + lastAuthStatus);
            }
        } catch (Exception e) {
            if (hapControlActive) {
                hapControlFailed = true;
                hapControlActive = false;
                log.event("RTSP_HAP_CONTROL_FAILED", "HAP 加密切换后 /auth-setup 异常，将切换至独立回退轮: exception="
                    + e.getClass().getSimpleName());
            } else if (authPreconditionPassed) {
                plainAuthFailedAfterPairSetup = true;
                log.event("RTSP_PLAIN_AUTH_AFTER_SRP_FAILED",
                    (pairVerifySucceeded ? "Pair-Verify" : "SRP-6a") + " M4 后明文 /auth-setup 异常 (车机可能已要求 HAP 分帧): exception="
                    + e.getClass().getSimpleName());
            } else {
                log.event("RTSP_AUTH_SETUP_EXCEPTION", "exception=" + e.getClass().getSimpleName());
            }
        } finally {
            if (shortProbeApplied && soTimeoutSetter != null) {
                try {
                    soTimeoutSetter.accept(6000);
                } catch (Exception ignored) {}
            }
        }

        return new Result(cseq, false, pairSetupSucceeded, pairVerifySucceeded, hapControlActive,
            hapControlFailed, plainAuthFailedAfterPairSetup, transportClosedDuringPair,
            hapSharedKey, activeIn, activeOut);
    }

    private static PairVerifyStepResult performPairVerifyStep(
            InputStream in, OutputStream out, BooleanSupplier canceled, ProbeSession.Log log,
            int cseq, String proto, int hkp, String contentType, String desc,
            String clientIdStr, byte[] clientEdSeed, byte[] expectedAccessoryLtpk,
            byte[] clientXPriv, byte[] clientXRawPub) {
        if (canceled.getAsBoolean()) {
            return new PairVerifyStepResult(cseq, false, false, false, null, -1, -1);
        }
        try {
            byte[] m1Body = Tlv8.encodePairVerifyM1(clientXRawPub);
            byte[] req = RtspMessage.buildPairingRequest("/pair-verify", cseq, proto, hkp, contentType, m1Body);
            out.write(req);
            out.flush();
            log.event("RTSP_PAIR_PROBE_SENT", "cseq=" + cseq + " target=/pair-verify proto=" + proto
                + " hkp=" + hkp + " desc=" + desc + " len=" + req.length);

            RtspMessage.Response rsp = RtspMessage.readResponse(in);
            log.event("RTSP_PAIR_PROBE_RESPONSE", "status=" + rsp.statusCode + " " + rsp.statusMessage
                + " cseq=" + rsp.getCSeq() + " body_len=" + rsp.body.length + " desc=" + desc);
            cseq++;

            if (rsp.statusCode != 200 || rsp.body.length == 0) {
                return new PairVerifyStepResult(cseq, false, false, false, null, -1, -1);
            }

            Map<Integer, byte[]> tlvMap = Tlv8.parse(rsp.body);
            byte[] stateVal = tlvMap.get(Tlv8.TAG_STATE);
            int state = stateVal != null && stateVal.length > 0 ? (stateVal[0] & 255) : -1;
            byte[] serverPk = tlvMap.get(Tlv8.TAG_PUBLIC_KEY);
            byte[] errVal = tlvMap.get(Tlv8.TAG_ERROR);
            int m2Err = (errVal != null && errVal.length > 0) ? (errVal[0] & 255) : -1;
            log.event("RTSP_PAIR_PROBE_ACCEPTED", "车机已响应配对候选: " + desc + "！返回状态=" + state
                + " 车机公钥=" + (serverPk != null ? serverPk.length + "字节" : "无")
                + " Salt=无 错误=" + (m2Err >= 0 ? m2Err : "无")
                + " 总解析项数=" + tlvMap.size());

            if (state == 2 && m2Err < 0 && serverPk != null && serverPk.length == 32) {
                byte[] sharedSecret = HapCrypto.computeX25519SharedSecret(clientXPriv, serverPk);
                byte[] sessionKey = HapCrypto.hkdfSha512(sharedSecret,
                    "Pair-Verify-Encrypt-Salt".getBytes(StandardCharsets.UTF_8),
                    "Pair-Verify-Encrypt-Info".getBytes(StandardCharsets.UTF_8), 32);

                byte[] m2EncData = tlvMap.get(Tlv8.TAG_ENCRYPTED_DATA);
                boolean m2SigValid = false;
                if (m2EncData != null) {
                    byte[] m2Nonce = "\0\0\0\0PV-Msg02".getBytes(StandardCharsets.US_ASCII);
                    byte[] m2Plaintext = HapCrypto.chacha20Poly1305Decrypt(sessionKey, m2Nonce, m2EncData);
                    if (m2Plaintext != null) {
                        Map<Integer, byte[]> serverInner = Tlv8.parse(m2Plaintext);
                        byte[] serverId = serverInner.get(Tlv8.TAG_IDENTIFIER);
                        byte[] serverSig = serverInner.get(Tlv8.TAG_SIGNATURE);
                        String sigCheck = "";
                        if (expectedAccessoryLtpk != null && serverSig != null && serverId != null) {
                            m2SigValid = HapCrypto.verifyPairVerifyServerM2(
                                serverPk, serverId, clientXRawPub, expectedAccessoryLtpk, serverSig);
                            sigCheck = " serverM2Verified=" + m2SigValid;
                        }
                        log.event("RTSP_M2_DECRYPTED", "成功解密车机 M2 认证包！车机标识="
                            + (serverId != null ? InfoDescriptorParser.maskDeviceId(new String(serverId, StandardCharsets.UTF_8)) : "无")
                            + " 签名长度=" + (serverSig != null ? serverSig.length : 0) + sigCheck);
                    } else {
                        log.event("RTSP_M2_DECRYPT_NOTICE", "M2 ChaCha20-Poly1305 解密未命中"
                            + (expectedAccessoryLtpk != null ? "（拒绝继续 M3）" : "，继续发送 M3 验证"));
                    }
                }
                if (expectedAccessoryLtpk != null && !m2SigValid) {
                    log.event("RTSP_M2_VERIFY_FAILED", "车机 M2 认证签名校验未通过，中止发送客户端签名 M3 (desc=" + desc + ")");
                    return new PairVerifyStepResult(cseq, false, true, false, null, state, -2);
                }

                byte[] clientId = clientIdStr.getBytes(StandardCharsets.UTF_8);
                byte[] msgToSign = HapCrypto.buildPairVerifySignatureMessage(clientXRawPub, clientId, serverPk);
                byte[] signature = HapCrypto.ed25519Sign(clientEdSeed, msgToSign);
                byte[] innerTlv = Tlv8.encodePairVerifyInner(clientId, signature);
                byte[] m3Nonce = "\0\0\0\0PV-Msg03".getBytes(StandardCharsets.US_ASCII);
                byte[] ciphertext = HapCrypto.chacha20Poly1305Encrypt(sessionKey, m3Nonce, innerTlv);
                byte[] m3Body = Tlv8.encodePairVerifyM3(ciphertext);

                byte[] m3Req = RtspMessage.buildPairingRequest("/pair-verify", cseq, proto, hkp, contentType, m3Body);
                out.write(m3Req);
                out.flush();
                log.event("RTSP_PAIR_VERIFY_M3_SENT", "cseq=" + cseq + " proto=" + proto + " hkp=" + hkp
                    + " id=" + clientIdStr + " msg_len=" + msgToSign.length + " len=" + m3Req.length);

                RtspMessage.Response m4Rsp = RtspMessage.readResponse(in);
                log.event("RTSP_PAIR_VERIFY_M4_RESPONSE", "status=" + m4Rsp.statusCode + " " + m4Rsp.statusMessage
                    + " cseq=" + m4Rsp.getCSeq() + " body_len=" + m4Rsp.body.length);
                cseq++;

                if (m4Rsp.statusCode == 200) {
                    Map<Integer, byte[]> m4Tlv = Tlv8.parse(m4Rsp.body);
                    byte[] m4State = m4Tlv.get(Tlv8.TAG_STATE);
                    byte[] m4Error = m4Tlv.get(Tlv8.TAG_ERROR);
                    int m4St = m4State != null && m4State.length > 0 ? (m4State[0] & 255) : -1;
                    int m4Err = (m4Error != null && m4Error.length > 0) ? (m4Error[0] & 255) : -1;
                    if (m4Error == null && (m4St == 4 || m4St == -1)) {
                        log.event("RTSP_PAIR_VERIFY_SUCCESS", "Pair-Verify 鉴权全流程握手成功！车机已授权会话！id=" + clientIdStr);
                        return new PairVerifyStepResult(cseq, true, false, false, sharedSecret, m4St, -1);
                    }
                    log.event("RTSP_PAIR_VERIFY_M4_ERROR", "车机返回鉴权错误: id=" + clientIdStr + " state=" + m4St + " err=" + m4Err + "；单次握手结束，避免状态机污染");
                    return new PairVerifyStepResult(cseq, false, true, false, null, m4St, m4Err);
                }
                return new PairVerifyStepResult(cseq, false, true, false, null, -1, -1);
            }
            return new PairVerifyStepResult(cseq, false, m2Err == 2, false, null, state, m2Err);
        } catch (Exception e) {
            boolean closed = RtspMessage.isConnectionClosed(e);
            log.event("RTSP_PAIR_VERIFY_EXCEPTION", "desc=" + desc + " closed=" + closed + " class=" + e.getClass().getSimpleName());
            return new PairVerifyStepResult(cseq, false, false, closed, null, -1, -1);
        }
    }

    private static boolean runNonTransientPairSetupM1ToM6(
            InputStream in, OutputStream out, BooleanSupplier canceled, ProbeSession.Log log,
            int[] cseqRef, boolean[] closedRef, HapPairingStore pairingStore,
            String clientPairingId, byte[] clientEdSeed, int hkp) {
        try {
            byte[] m1Body = Tlv8.encodePairSetupSrpM1();
            int cseq = cseqRef[0];
            byte[] m1Req = RtspMessage.buildPairingRequest("/pair-setup", cseq, "RTSP/1.0", hkp, "application/octet-stream", m1Body);
            out.write(m1Req);
            out.flush();
            log.event("RTSP_PAIR_PROBE_SENT", "cseq=" + cseq + " target=/pair-setup proto=RTSP/1.0 hkp=" + hkp
                + " desc=Persistent Non-Transient HAP SRP-6a M1 (Method=0, default PIN) len=" + m1Req.length);

            RtspMessage.Response m2Rsp = RtspMessage.readResponse(in);
            log.event("RTSP_PAIR_PROBE_RESPONSE", "status=" + m2Rsp.statusCode + " " + m2Rsp.statusMessage
                + " cseq=" + m2Rsp.getCSeq() + " body_len=" + m2Rsp.body.length + " desc=Persistent HAP SRP-6a M1");
            cseq++;
            cseqRef[0] = cseq;

            if (m2Rsp.statusCode != 200 || m2Rsp.body.length == 0) {
                log.event("RTSP_PAIR_SETUP_M2_ERROR", "status=" + m2Rsp.statusCode + " body_len=" + m2Rsp.body.length);
                return false;
            }
            Map<Integer, byte[]> m2Tlv = Tlv8.parse(m2Rsp.body);
            int m2State = firstTlvByte(m2Tlv, Tlv8.TAG_STATE);
            int m2Err = firstTlvByte(m2Tlv, Tlv8.TAG_ERROR);
            int m2Retry = tlvUnsignedInt(m2Tlv, Tlv8.TAG_RETRY_DELAY);
            byte[] salt = m2Tlv.get(Tlv8.TAG_SALT);
            byte[] serverPk = m2Tlv.get(Tlv8.TAG_PUBLIC_KEY);
            log.event("RTSP_PAIR_PROBE_ACCEPTED", "车机响应 Persistent HAP SRP-6a M2: state=" + m2State
                + " pk=" + (serverPk != null ? serverPk.length + "B" : "无")
                + " salt=" + (salt != null ? salt.length + "B" : "无")
                + " err=" + (m2Err >= 0 ? m2Err : "无")
                + (m2Retry >= 0 ? " retryDelay=" + m2Retry + "s" : "")
                + " tags=" + m2Tlv.keySet());

            if (m2Err >= 0 || m2State != 2 || salt == null || serverPk == null || serverPk.length != 384) {
                if (m2Err == 3) {
                    log.event("RTSP_PAIR_BACKOFF_ACTIVE",
                        "车机处于 HAP Pair-Setup Backoff 退避锁定期 (err=3): retryDelay="
                        + (m2Retry >= 0 ? m2Retry + "s" : "unknown") + " tags=" + m2Tlv.keySet()
                        + "；本轮不重试 /pair-setup");
                }
                log.event("RTSP_PAIR_SETUP_M2_REJECTED", "非 Transient Pair-Setup M1 未进入 SRP 挑战: state=" + m2State
                    + " err=" + m2Err + (m2Retry >= 0 ? " retryDelay=" + m2Retry + "s" : "") + " tags=" + m2Tlv.keySet());
                return false;
            }
            if (canceled.getAsBoolean()) return false;

            HapCrypto.SrpM3Result srp = HapCrypto.computeSrpClientM3(salt, serverPk, "Pair-Setup", DEFAULT_PAIRING_PIN);
            byte[] m3Body = Tlv8.encodePairSetupM3(srp.aPub, srp.proofM1);
            byte[] m3Req = RtspMessage.buildPairingRequest("/pair-setup", cseq, "RTSP/1.0", hkp, "application/octet-stream", m3Body);
            out.write(m3Req);
            out.flush();
            log.event("RTSP_PAIR_SETUP_M3_SENT", "cseq=" + cseq + " proto=RTSP/1.0 hkp=" + hkp
                + " pin_supplied=true transient=false aPub=384字节 proofM1=64字节 len=" + m3Req.length);

            RtspMessage.Response m4Rsp = RtspMessage.readResponse(in);
            log.event("RTSP_PAIR_SETUP_M4_RESPONSE", "status=" + m4Rsp.statusCode + " " + m4Rsp.statusMessage
                + " cseq=" + m4Rsp.getCSeq() + " body_len=" + m4Rsp.body.length);
            cseq++;
            cseqRef[0] = cseq;

            if (m4Rsp.statusCode != 200 || m4Rsp.body.length == 0) {
                log.event("RTSP_PAIR_SETUP_M4_ERROR", "transient=false status=" + m4Rsp.statusCode);
                return false;
            }
            Map<Integer, byte[]> m4Tlv = Tlv8.parse(m4Rsp.body);
            int m4State = firstTlvByte(m4Tlv, Tlv8.TAG_STATE);
            int m4Err = firstTlvByte(m4Tlv, Tlv8.TAG_ERROR);
            byte[] m4Proof = m4Tlv.get(Tlv8.TAG_PROOF);
            if (m4Err >= 0 || (m4State != 4 && m4State != -1)) {
                log.event("RTSP_PAIR_SETUP_M4_ERROR", "transient=false state=" + m4State + " err=" + m4Err + " tags=" + m4Tlv.keySet());
                return false;
            }
            boolean serverProofVerified = HapCrypto.verifySrpServerM2(srp.aPub, srp.proofM1, srp.sharedK, m4Proof);
            if (!serverProofVerified) {
                log.event("RTSP_PAIR_SETUP_M4_PROOF_INVALID", "Pair-Setup SRP-6a 服务端 M4 校验失败，中止发送 M5！transient=false state="
                    + m4State + " serverProof=" + (m4Proof != null ? m4Proof.length + "字节" : "无") + " serverProofVerified=false");
                return false;
            }
            log.event("RTSP_PAIR_SETUP_SUCCESS", "Pair-Setup SRP-6a 阶段认证成功！pin_supplied=true"
                + " M4 state=" + m4State + " serverProof=" + (m4Proof != null ? m4Proof.length + "字节" : "无")
                + " serverProofVerified=true transient=false");
            if (canceled.getAsBoolean()) return false;

            // Step M5 -> M6: Register controller persistent Ed25519 LTPK and receive accessory LTPK
            byte[] m5Encrypted = HapCrypto.buildPairSetupM5Encrypted(
                srp.sharedK, clientEdSeed, clientPairingId.getBytes(StandardCharsets.UTF_8));
            byte[] m5Body = Tlv8.encodePairSetupM5(m5Encrypted);
            byte[] m5Req = RtspMessage.buildPairingRequest("/pair-setup", cseq, "RTSP/1.0", hkp, "application/octet-stream", m5Body);
            out.write(m5Req);
            out.flush();
            log.event("RTSP_PAIR_SETUP_M5_SENT", "cseq=" + cseq + " hkp=" + hkp + " clientId=" + clientPairingId
                + " enc_len=" + m5Encrypted.length + " req_len=" + m5Req.length);

            RtspMessage.Response m6Rsp = RtspMessage.readResponse(in);
            cseq++;
            cseqRef[0] = cseq;
            if (m6Rsp.statusCode != 200 || m6Rsp.body.length == 0) {
                log.event("RTSP_PAIR_SETUP_M6_RESPONSE", "status=" + m6Rsp.statusCode + " " + m6Rsp.statusMessage
                    + " cseq=" + m6Rsp.getCSeq() + " body_len=" + m6Rsp.body.length);
                return false;
            }
            Map<Integer, byte[]> m6Tlv = Tlv8.parse(m6Rsp.body);
            int m6State = firstTlvByte(m6Tlv, Tlv8.TAG_STATE);
            int m6Err = firstTlvByte(m6Tlv, Tlv8.TAG_ERROR);
            int m6Retry = tlvUnsignedInt(m6Tlv, Tlv8.TAG_RETRY_DELAY);
            byte[] m6Enc = m6Tlv.get(Tlv8.TAG_ENCRYPTED_DATA);
            log.event("RTSP_PAIR_SETUP_M6_RESPONSE", "status=" + m6Rsp.statusCode + " " + m6Rsp.statusMessage
                + " cseq=" + m6Rsp.getCSeq() + " body_len=" + m6Rsp.body.length
                + " state=" + m6State + " err=" + (m6Err >= 0 ? m6Err : "无")
                + (m6Retry >= 0 ? " retryDelay=" + m6Retry + "s" : "")
                + " enc_len=" + (m6Enc != null ? m6Enc.length : 0) + " tags=" + m6Tlv.keySet());

            if (m6Err >= 0 || (m6State != 6 && m6State != -1) || m6Enc == null) {
                log.event("RTSP_PAIR_SETUP_M6_ERROR", "车机 M6 拒绝密钥交换: state=" + m6State + " err=" + m6Err);
                return false;
            }

            HapCrypto.PairSetupM6Result m6Res = HapCrypto.decryptAndVerifyPairSetupM6(srp.sharedK, m6Enc);
            if (m6Res == null) {
                log.event("RTSP_PAIR_SETUP_M6_ERROR", "M6 EncryptedData PS-Msg06 解密或子 TLV 结构校验失败");
                return false;
            }
            String accId = m6Res.accessoryIdString();
            log.event("RTSP_PAIR_SETUP_M6_VERIFIED", "Pair-Setup M6 交换成功！accessoryId=" + InfoDescriptorParser.maskDeviceId(accId)
                + " ltpkLen=" + m6Res.accessoryLtpk.length + " signatureValid=" + m6Res.signatureValid);
            if (!m6Res.signatureValid) {
                log.event("RTSP_PAIR_SETUP_M6_ERROR", "M6 车机 Ed25519 签名验证未通过，拒绝保存不可信凭据");
                return false;
            }

            HapPairingStore.Credential saved = new HapPairingStore.Credential(
                clientPairingId, clientEdSeed, accId, m6Res.accessoryLtpk, hkp);
            pairingStore.save(saved);
            log.event("RTSP_PAIR_STORE_SAVED", "已持久化 HAP 长效配对凭据: " + saved.safeSummary());
            return true;
        } catch (Exception e) {
            boolean closed = RtspMessage.isConnectionClosed(e);
            closedRef[0] = closed;
            log.event("RTSP_PAIR_SETUP_IO_ERROR", "closed=" + closed + " class=" + e.getClass().getSimpleName());
            return false;
        }
    }

    private static int firstTlvByte(Map<Integer, byte[]> map, int tag) {
        byte[] v = map.get(tag);
        return (v != null && v.length > 0) ? (v[0] & 255) : -1;
    }

    private static int tlvUnsignedInt(Map<Integer, byte[]> map, int tag) {
        byte[] v = map.get(tag);
        if (v == null || v.length == 0) return -1;
        int val = 0;
        for (int i = Math.min(v.length, 4) - 1; i >= 0; i--) {
            val = (val << 8) | (v[i] & 255);
        }
        return val;
    }

    private PairingProbe() {}

    static final class PairingCandidate {
        final String target;
        final String proto;
        final int hkp;
        final String contentType;
        final byte[] body;
        final String desc;
        final String clientId;
        final String pin;

        PairingCandidate(String target, String proto, int hkp, String contentType, byte[] body, String desc) {
            this(target, proto, hkp, contentType, body, desc, null, null);
        }

        PairingCandidate(String target, String proto, int hkp, String contentType, byte[] body, String desc, String clientId, String pin) {
            this.target = target;
            this.proto = proto;
            this.hkp = hkp;
            this.contentType = contentType;
            this.body = body;
            this.desc = desc;
            this.clientId = clientId;
            this.pin = pin;
        }
    }
}
