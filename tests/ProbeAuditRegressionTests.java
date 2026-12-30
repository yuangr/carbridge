import dev.carbridge.probe.domain.BinaryPlistReader;
import dev.carbridge.probe.domain.BinaryPlistWriter;
import dev.carbridge.probe.domain.H264VideoStreamer;
import dev.carbridge.probe.domain.HapCrypto;
import dev.carbridge.probe.domain.HapPairingStore;
import dev.carbridge.probe.domain.HapStreamCipher;
import dev.carbridge.probe.domain.Iap2Inspector;
import dev.carbridge.probe.domain.LinkProbeSession;
import dev.carbridge.probe.domain.MdnsCarPlayResponder;
import dev.carbridge.probe.domain.ProbeSession;
import dev.carbridge.probe.domain.RtspMessage;
import dev.carbridge.probe.domain.RtspRunState;
import dev.carbridge.probe.domain.RtspSession;
import dev.carbridge.probe.domain.SynParameters;
import dev.carbridge.probe.domain.Tlv8;
import dev.carbridge.probe.domain.VideoFrameSource;
import dev.carbridge.probe.domain.VideoSendStats;
import dev.carbridge.probe.domain.WlanIap2Server;
import java.io.*;
import java.math.BigInteger;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Round 90 (v0.1.113): Modular regression tests covering audit remediations:
 * - RFC 5869 multi-block HKDF-SHA512 and length bounds
 * - Strict SRP M4 & Pair-Verify M2 cryptographic verification gating before M3/M5
 * - Consistent negotiated User-Agent propagation across all RTSP session requests
 * - Quiescent TCP 7000 active RX monitoring (peer FIN EOF detection & inbound OPTIONS/TEARDOWN)
 * - Resolution-keyed buildIdrFrame cache & UDP-only oversized NALU chunking
 */
final class ProbeAuditRegressionTests {

    static void runAll() throws Exception {
        testHkdfMultiBlockAndBounds();
        testForgedPairVerifyM2RejectedBeforeM3();
        testForgedPairSetupM4ProofRejectedBeforeM5();
        testModernUserAgentConsistentAcrossSession();
        testQuiescentControlDetectsPeerFinEofQuickly();
        testQuiescentControlHandlesInboundOptionsAndTeardown();
        testIdrCacheResolutionKeyingAndUdpChunking();
        // Round 91 (v0.1.114): WLAN iAP2 server, zero-timer SYN, mDNS loop guard, event EOF & baseline fallback
        testZeroTimerSynParametersAndInspector();
        testWlanIap2ServerEndToEndHandshakeAndHttpProbe();
        testMdnsPacketBuilderAndCompressionLoopGuard();
        testEventChannelPreFirstFrameEofLoggedAndBaselineSessionFallback();
        // Round 92 (v0.1.115): Dual-stack + HTTP->iAP2 upgrade, mDNS self-filter & AAAA, event-driven SETUP /1, and audit bounds
        testWlanIap2HttpUpgradeAndDualStackBind();
        testMdnsSelfFilterIpv6AaaaAndUniquenessProbeIgnore();
        testDeferStreamSetupUntilEventAndForceKeyFrameTrigger();
        testAuditFixesBoundsAndSafety();
    }

    private static void testHkdfMultiBlockAndBounds() throws Exception {
        byte[] ikm = "audit-hkdf-ikm".getBytes(StandardCharsets.UTF_8);
        byte[] salt = "audit-salt".getBytes(StandardCharsets.UTF_8);
        byte[] info = "audit-info".getBytes(StandardCharsets.UTF_8);

        byte[] okm64 = HapCrypto.hkdfSha512(ikm, salt, info, 64);
        byte[] okm128 = HapCrypto.hkdfSha512(ikm, salt, info, 128);
        ProbeTests.ok(okm128.length == 128, "HKDF-SHA512 supports multi-block >64B output (128B)");
        ProbeTests.ok(Arrays.equals(okm64, Arrays.copyOf(okm128, 64)),
            "HKDF-SHA512 128B prefix matches 64B T(1)");
        boolean secondBlockNonZero = false;
        for (int i = 64; i < 128; i++) {
            if (okm128[i] != 0) {
                secondBlockNonZero = true;
                break;
            }
        }
        ProbeTests.ok(secondBlockNonZero && !Arrays.equals(okm64, Arrays.copyOfRange(okm128, 64, 128)),
            "HKDF-SHA512 second block T(2) is independently expanded");

        boolean rejectedZero = false;
        try {
            HapCrypto.hkdfSha512(ikm, salt, info, 0);
        } catch (IllegalArgumentException expected) {
            rejectedZero = true;
        }
        ProbeTests.ok(rejectedZero, "HKDF-SHA512 rejects length=0");

        boolean rejectedTooLong = false;
        try {
            HapCrypto.hkdfSha512(ikm, salt, info, 255 * 64 + 1);
        } catch (IllegalArgumentException expected) {
            rejectedTooLong = true;
        }
        ProbeTests.ok(rejectedTooLong, "HKDF-SHA512 rejects length > 255*64");

        boolean rejectedNullIkm = false;
        try {
            HapCrypto.hkdfSha512(null, salt, info, 32);
        } catch (IllegalArgumentException expected) {
            rejectedNullIkm = true;
        }
        ProbeTests.ok(rejectedNullIkm, "HKDF-SHA512 rejects null ikm");
    }

    private static void testForgedPairVerifyM2RejectedBeforeM3() throws Exception {
        byte[] realAccSeed = ProbeTests.hex("102030405060708090a0b0c0d0e0f00112233445566778899aabbccddeeff001");
        byte[] realAccLtpk = HapCrypto.ed25519GetPublicKey(realAccSeed);
        byte[] forgedAccSeed = ProbeTests.hex("202030405060708090a0b0c0d0e0f00112233445566778899aabbccddeeff002");
        String accId = "E0:42:6D:B0:13:AD";
        byte[] accIdBytes = accId.getBytes(StandardCharsets.UTF_8);

        byte[] cliSeed = HapCrypto.generateEd25519Seed();
        HapPairingStore store = HapPairingStore.inMemory();
        store.save(new HapPairingStore.Credential("R90-CLIENT-ID", cliSeed, accId, realAccLtpk, 3));

        AtomicInteger pvM3Count = new AtomicInteger(0);
        AtomicBoolean cancelFlag = new AtomicBoolean(false);
        List<String> logs = Collections.synchronizedList(new ArrayList<>());

        PipedOutputStream cOut = new PipedOutputStream();
        PipedInputStream sIn = new PipedInputStream(cOut, 8192);
        PipedOutputStream sOut = new PipedOutputStream();
        PipedInputStream cIn = new PipedInputStream(sOut, 8192);

        Thread srv = new Thread(() -> {
            try {
                StringBuilder hdr = new StringBuilder();
                byte[] body;
                while ((body = ProbeTests.readFullRequest(sIn, hdr)) != null) {
                    String firstLine = hdr.toString().split("\r\n")[0];
                    int cs = parseCSeq(hdr.toString());
                    if (firstLine.startsWith("OPTIONS ")) {
                        sOut.write(("RTSP/1.0 200 OK\r\nCSeq: " + cs + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        sOut.flush();
                    } else if (firstLine.startsWith("POST /pair-verify ")) {
                        Map<Integer, byte[]> tlv = Tlv8.parse(body);
                        int stVal = tlv.get(Tlv8.TAG_STATE)[0] & 0xFF;
                        if (stVal == 1) {
                            byte[] cliXPub = tlv.get(Tlv8.TAG_PUBLIC_KEY);
                            byte[] srvXPriv = HapCrypto.generateX25519PrivateKey();
                            byte[] srvXPub = HapCrypto.generateX25519PublicKey(srvXPriv);
                            byte[] shared = HapCrypto.computeX25519SharedSecret(srvXPriv, cliXPub);
                            byte[] pvKey = HapCrypto.deriveHapKey(shared, "Pair-Verify-Encrypt-Salt", "Pair-Verify-Encrypt-Info");
                            byte[] forgedSig = HapCrypto.ed25519Sign(
                                forgedAccSeed, HapCrypto.buildPairVerifySignatureMessage(srvXPub, accIdBytes, cliXPub));
                            byte[] encM2 = HapCrypto.chacha20Poly1305Encrypt(
                                pvKey, "\0\0\0\0PV-Msg02".getBytes(StandardCharsets.US_ASCII),
                                Tlv8.encodePairVerifyInner(accIdBytes, forgedSig));
                            ByteArrayOutputStream m2 = new ByteArrayOutputStream();
                            ProbeTests.writeTlvItem(m2, Tlv8.TAG_STATE, new byte[] { 2 });
                            ProbeTests.writeTlvItem(m2, Tlv8.TAG_PUBLIC_KEY, srvXPub);
                            ProbeTests.writeTlvItem(m2, Tlv8.TAG_ENCRYPTED_DATA, encM2);
                            byte[] m2b = m2.toByteArray();
                            sOut.write(("RTSP/1.0 200 OK\r\nCSeq: " + cs + "\r\nContent-Type: application/pairing+tlv8\r\nContent-Length: " + m2b.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                            sOut.write(m2b);
                            sOut.flush();
                        } else if (stVal == 3) {
                            pvM3Count.incrementAndGet();
                            sOut.write(("RTSP/1.0 403 Forbidden\r\nCSeq: " + cs + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                            sOut.flush();
                            break;
                        }
                    } else {
                        break;
                    }
                }
            } catch (Throwable ignored) {}
        });
        srv.setDaemon(true);
        srv.start();

        try {
            RtspSession.run(cIn, cOut, "127.0.0.1", 7000, "127.0.0.1", cancelFlag::get,
                (s, d) -> {
                    logs.add(s + " " + d);
                    if ("RTSP_M2_VERIFY_FAILED".equals(s)) cancelFlag.set(true);
                }, null, false, true, true, true, true, null, store, null);
        } finally {
            try { cOut.close(); } catch (Exception ignored) {}
            try { sOut.close(); } catch (Exception ignored) {}
            srv.join(3000);
        }

        ProbeTests.ok(logs.stream().anyMatch(l -> l.startsWith("RTSP_M2_VERIFY_FAILED")),
            "Forged M2 signature against stored LTPK logs RTSP_M2_VERIFY_FAILED");
        ProbeTests.ok(pvM3Count.get() == 0,
            "Client never sends M3 signature when Pair-Verify M2 fails verification");
    }

    private static void testForgedPairSetupM4ProofRejectedBeforeM5() throws Exception {
        byte[] salt = ProbeTests.hex("11223344556677889900aabbccddeeff");
        byte[] srvSrpPriv = ProbeTests.hex("192837465564738291a0b1c2d3e4f5061728394a5b6c7d8e9f00112233445566");
        MessageDigest md = MessageDigest.getInstance("SHA-512");
        BigInteger x = new BigInteger(1, md.digest(
            joinBytes(salt, md.digest("Pair-Setup:3939".getBytes(StandardCharsets.UTF_8)))));
        BigInteger v = HapCrypto.G.modPow(x, HapCrypto.N3072);
        md.reset();
        md.update(HapCrypto.toPadded(HapCrypto.N3072, 384));
        md.update(HapCrypto.toPadded(HapCrypto.G, 384));
        BigInteger k = new BigInteger(1, md.digest());
        BigInteger bInt = new BigInteger(1, srvSrpPriv);
        byte[] bBytes = HapCrypto.toPadded(
            k.multiply(v).add(HapCrypto.G.modPow(bInt, HapCrypto.N3072)).mod(HapCrypto.N3072), 384);

        HapPairingStore emptyStore = HapPairingStore.inMemory();
        AtomicInteger m5Count = new AtomicInteger(0);
        AtomicBoolean cancelFlag = new AtomicBoolean(false);
        List<String> logs = Collections.synchronizedList(new ArrayList<>());

        PipedOutputStream cOut = new PipedOutputStream();
        PipedInputStream sIn = new PipedInputStream(cOut, 8192);
        PipedOutputStream sOut = new PipedOutputStream();
        PipedInputStream cIn = new PipedInputStream(sOut, 8192);

        Thread srv = new Thread(() -> {
            try {
                StringBuilder hdr = new StringBuilder();
                byte[] body;
                while ((body = ProbeTests.readFullRequest(sIn, hdr)) != null) {
                    String firstLine = hdr.toString().split("\r\n")[0];
                    int cs = parseCSeq(hdr.toString());
                    if (firstLine.startsWith("OPTIONS ")) {
                        sOut.write(("RTSP/1.0 200 OK\r\nCSeq: " + cs + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        sOut.flush();
                    } else if (firstLine.startsWith("POST /pair-setup ")) {
                        Map<Integer, byte[]> tlv = Tlv8.parse(body);
                        int stVal = tlv.get(Tlv8.TAG_STATE)[0] & 0xFF;
                        if (stVal == 1) {
                            ByteArrayOutputStream m2 = new ByteArrayOutputStream();
                            ProbeTests.writeTlvItem(m2, Tlv8.TAG_STATE, new byte[] { 2 });
                            ProbeTests.writeTlvItem(m2, Tlv8.TAG_SALT, salt);
                            ProbeTests.writeTlvItem(m2, Tlv8.TAG_PUBLIC_KEY, bBytes);
                            byte[] m2b = m2.toByteArray();
                            sOut.write(("RTSP/1.0 200 OK\r\nCSeq: " + cs + "\r\nContent-Type: application/pairing+tlv8\r\nContent-Length: " + m2b.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                            sOut.write(m2b);
                            sOut.flush();
                        } else if (stVal == 3) {
                            byte[] aPub = tlv.get(Tlv8.TAG_PUBLIC_KEY);
                            MessageDigest srpMd = MessageDigest.getInstance("SHA-512");
                            srpMd.update(aPub);
                            srpMd.update(bBytes);
                            BigInteger u = new BigInteger(1, srpMd.digest());
                            BigInteger s = new BigInteger(1, aPub).multiply(v.modPow(u, HapCrypto.N3072)).modPow(bInt, HapCrypto.N3072);
                            srpMd.reset();
                            byte[] kSrv = srpMd.digest(HapCrypto.toPadded(s, 384));
                            srpMd.reset();
                            srpMd.update(aPub);
                            srpMd.update(tlv.get(Tlv8.TAG_PROOF));
                            srpMd.update(kSrv);
                            byte[] forgedProof = srpMd.digest();
                            forgedProof[0] ^= 0x5A; // corrupt server M2 proof
                            ByteArrayOutputStream m4 = new ByteArrayOutputStream();
                            ProbeTests.writeTlvItem(m4, Tlv8.TAG_STATE, new byte[] { 4 });
                            ProbeTests.writeTlvItem(m4, Tlv8.TAG_PROOF, forgedProof);
                            byte[] m4b = m4.toByteArray();
                            sOut.write(("RTSP/1.0 200 OK\r\nCSeq: " + cs + "\r\nContent-Type: application/pairing+tlv8\r\nContent-Length: " + m4b.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                            sOut.write(m4b);
                            sOut.flush();
                        } else if (stVal == 5) {
                            m5Count.incrementAndGet();
                            break;
                        }
                    } else {
                        break;
                    }
                }
            } catch (Throwable ignored) {}
        });
        srv.setDaemon(true);
        srv.start();

        try {
            RtspSession.run(cIn, cOut, "127.0.0.1", 7000, "127.0.0.1", cancelFlag::get,
                (s, d) -> {
                    logs.add(s + " " + d);
                    if ("RTSP_PAIR_SETUP_M4_PROOF_INVALID".equals(s)) cancelFlag.set(true);
                }, null, false, true, true, false, true, null, emptyStore, null);
        } finally {
            try { cOut.close(); } catch (Exception ignored) {}
            try { sOut.close(); } catch (Exception ignored) {}
            srv.join(3000);
        }

        ProbeTests.ok(logs.stream().anyMatch(l -> l.startsWith("RTSP_PAIR_SETUP_M4_PROOF_INVALID")),
            "Forged SRP M4 server proof logs RTSP_PAIR_SETUP_M4_PROOF_INVALID");
        ProbeTests.ok(m5Count.get() == 0,
            "Client never transmits M5 LTPK when SRP M4 server proof fails");
    }

    private static void testModernUserAgentConsistentAcrossSession() throws Exception {
        byte[] accSeed = ProbeTests.hex("102030405060708090a0b0c0d0e0f00112233445566778899aabbccddeeff001");
        byte[] accLtpk = HapCrypto.ed25519GetPublicKey(accSeed);
        String accId = "E0:42:6D:B0:13:AC";
        byte[] accIdBytes = accId.getBytes(StandardCharsets.UTF_8);
        byte[] cliSeed = HapCrypto.generateEd25519Seed();
        byte[] cliLtpk = HapCrypto.ed25519GetPublicKey(cliSeed);
        HapPairingStore store = HapPairingStore.inMemory();
        store.save(new HapPairingStore.Credential("R90-UA-CLIENT", cliSeed, accId, accLtpk, 3));

        AtomicBoolean cancelFlag = new AtomicBoolean(false);
        AtomicReference<byte[]> shared32Ref = new AtomicReference<>();
        CountDownLatch standbyLatch = new CountDownLatch(1);
        CountDownLatch modesAckLatch = new CountDownLatch(1);
        Map<String, String> methodToUserAgent = Collections.synchronizedMap(new LinkedHashMap<>());

        ServerSocket videoSrv = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        int videoPort = videoSrv.getLocalPort();
        Thread videoThread = new Thread(() -> {
            try (Socket vs = videoSrv.accept()) {
                while (!cancelFlag.get() && !vs.isClosed()) Thread.sleep(30);
            } catch (Throwable ignored) {}
        });
        videoThread.setDaemon(true);
        videoThread.start();

        ServerSocket evSrv = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        int evPort = evSrv.getLocalPort();
        Thread evThread = new Thread(() -> {
            try (Socket es = evSrv.accept()) {
                byte[] sk = shared32Ref.get();
                HapStreamCipher.HapOutputStream evOut = new HapStreamCipher.HapOutputStream(
                    es.getOutputStream(), HapCrypto.deriveHapKey(sk, "Events-Salt", "Events-Write-Encryption-Key"));
                HapStreamCipher.HapInputStream evIn = new HapStreamCipher.HapInputStream(
                    es.getInputStream(), HapCrypto.deriveHapKey(sk, "Events-Salt", "Events-Read-Encryption-Key"));
                standbyLatch.await(5, TimeUnit.SECONDS);
                Map<String, Object> reqUi = new LinkedHashMap<>();
                reqUi.put("type", "requestUI");
                reqUi.put("params", Collections.singletonMap("url", ""));
                byte[] evBody = BinaryPlistWriter.write(reqUi);
                evOut.write(("POST /command RTSP/1.0\r\nCSeq: 1\r\nContent-Type: application/x-apple-binary-plist\r\nContent-Length: "
                    + evBody.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                evOut.write(evBody);
                evOut.flush();
                RtspMessage.readResponse(evIn);
                modesAckLatch.await(5, TimeUnit.SECONDS);
                cancelFlag.set(true);
            } catch (Throwable ignored) {}
        });
        evThread.setDaemon(true);
        evThread.start();

        PipedOutputStream cOut = new PipedOutputStream();
        PipedInputStream sIn = new PipedInputStream(cOut, 16384);
        PipedOutputStream sOut = new PipedOutputStream();
        PipedInputStream cIn = new PipedInputStream(sOut, 16384);

        Thread srv = new Thread(() -> {
            try {
                InputStream srvIn = sIn;
                OutputStream srvOut = sOut;
                byte[] pvClientXPub = null, pvSrvXPub = null, pvShared32 = null, pvKey = null;
                boolean hapActive = false;
                StringBuilder hdr = new StringBuilder();
                byte[] body;
                while ((body = ProbeTests.readFullRequest(srvIn, hdr)) != null) {
                    String hdrStr = hdr.toString();
                    String firstLine = hdrStr.split("\r\n")[0];
                    int cs = parseCSeq(hdrStr);
                    String ua = extractHeader(hdrStr, "User-Agent");
                    if (hapActive && ua != null) {
                        methodToUserAgent.put(firstLine.split("\\s+")[0] + ":" + firstLine.split("\\s+")[1], ua);
                    }
                    if (firstLine.startsWith("OPTIONS ")) {
                        srvOut.write(("RTSP/1.0 200 OK\r\nCSeq: " + cs + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        srvOut.flush();
                    } else if (firstLine.startsWith("POST /pair-verify ")) {
                        Map<Integer, byte[]> tlv = Tlv8.parse(body);
                        int stVal = tlv.get(Tlv8.TAG_STATE)[0] & 0xFF;
                        if (stVal == 1) {
                            pvClientXPub = tlv.get(Tlv8.TAG_PUBLIC_KEY);
                            byte[] srvCurvePriv = HapCrypto.generateX25519PrivateKey();
                            pvSrvXPub = HapCrypto.generateX25519PublicKey(srvCurvePriv);
                            pvShared32 = HapCrypto.computeX25519SharedSecret(srvCurvePriv, pvClientXPub);
                            pvKey = HapCrypto.deriveHapKey(pvShared32, "Pair-Verify-Encrypt-Salt", "Pair-Verify-Encrypt-Info");
                            byte[] accSig = HapCrypto.ed25519Sign(
                                accSeed, HapCrypto.buildPairVerifySignatureMessage(pvSrvXPub, accIdBytes, pvClientXPub));
                            byte[] encM2 = HapCrypto.chacha20Poly1305Encrypt(
                                pvKey, "\0\0\0\0PV-Msg02".getBytes(StandardCharsets.US_ASCII),
                                Tlv8.encodePairVerifyInner(accIdBytes, accSig));
                            ByteArrayOutputStream m2 = new ByteArrayOutputStream();
                            ProbeTests.writeTlvItem(m2, Tlv8.TAG_STATE, new byte[] { 2 });
                            ProbeTests.writeTlvItem(m2, Tlv8.TAG_PUBLIC_KEY, pvSrvXPub);
                            ProbeTests.writeTlvItem(m2, Tlv8.TAG_ENCRYPTED_DATA, encM2);
                            byte[] m2b = m2.toByteArray();
                            srvOut.write(("RTSP/1.0 200 OK\r\nCSeq: " + cs + "\r\nContent-Type: application/pairing+tlv8\r\nContent-Length: " + m2b.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                            srvOut.write(m2b);
                            srvOut.flush();
                        } else if (stVal == 3) {
                            byte[] m3Plain = HapCrypto.chacha20Poly1305Decrypt(
                                pvKey, "\0\0\0\0PV-Msg03".getBytes(StandardCharsets.US_ASCII), tlv.get(Tlv8.TAG_ENCRYPTED_DATA));
                            Map<Integer, byte[]> inner = Tlv8.parse(m3Plain);
                            boolean sigOk = inner != null && HapCrypto.ed25519Verify(cliLtpk,
                                HapCrypto.buildPairVerifySignatureMessage(pvClientXPub, inner.get(Tlv8.TAG_IDENTIFIER), pvSrvXPub),
                                inner.get(Tlv8.TAG_SIGNATURE));
                            ByteArrayOutputStream m4 = new ByteArrayOutputStream();
                            ProbeTests.writeTlvItem(m4, Tlv8.TAG_STATE, new byte[] { 4 });
                            if (!sigOk) ProbeTests.writeTlvItem(m4, Tlv8.TAG_ERROR, new byte[] { 2 });
                            byte[] m4b = m4.toByteArray();
                            srvOut.write(("RTSP/1.0 200 OK\r\nCSeq: " + cs + "\r\nContent-Type: application/pairing+tlv8\r\nContent-Length: " + m4b.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                            srvOut.write(m4b);
                            srvOut.flush();
                            if (sigOk) {
                                shared32Ref.set(pvShared32);
                                srvIn = new HapStreamCipher.HapInputStream(
                                    sIn, HapCrypto.deriveHapKey(pvShared32, "Control-Salt", "Control-Write-Encryption-Key"));
                                srvOut = new HapStreamCipher.HapOutputStream(
                                    sOut, HapCrypto.deriveHapKey(pvShared32, "Control-Salt", "Control-Read-Encryption-Key"));
                                hapActive = true;
                            }
                        }
                    } else if (firstLine.startsWith("POST /auth-setup ")) {
                        byte[] ab = new byte[32 + 4 + 16 + 4 + 16];
                        ab[35] = 16;
                        ab[36 + 16 + 3] = 16;
                        srvOut.write(("RTSP/1.0 200 OK\r\nCSeq: " + cs + "\r\nContent-Type: application/octet-stream\r\nContent-Length: " + ab.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        srvOut.flush();
                        srvOut.write(ab);
                        srvOut.flush();
                    } else if (firstLine.startsWith("SETUP rtsp://127.0.0.1/ ")) {
                        Map<String, Object> sd = new LinkedHashMap<>();
                        sd.put("eventPort", (long) evPort);
                        sd.put("timingPort", 6020L);
                        sd.put("keepAlivePort", 5020L);
                        sd.put("enabledFeatures", Arrays.asList("viewAreas", "uiContext"));
                        byte[] sb = BinaryPlistWriter.write(sd);
                        srvOut.write(("RTSP/1.0 200 OK\r\nCSeq: " + cs + "\r\nContent-Type: application/x-apple-binary-plist\r\nContent-Length: " + sb.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        srvOut.write(sb);
                        srvOut.flush();
                    } else if (firstLine.startsWith("GET /info ")) {
                        byte[] ib = BinaryPlistWriter.write(Collections.singletonMap("model", "BMW_MGU48"));
                        srvOut.write(("RTSP/1.0 200 OK\r\nCSeq: " + cs + "\r\nContent-Type: application/x-apple-binary-plist\r\nContent-Length: " + ib.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        srvOut.write(ib);
                        srvOut.flush();
                    } else if (firstLine.startsWith("SETUP rtsp://127.0.0.1/1 ")) {
                        byte[] sb = BinaryPlistWriter.write(Collections.singletonMap("dataPort", (long) videoPort));
                        srvOut.write(("RTSP/1.0 200 OK\r\nCSeq: " + cs + "\r\nContent-Type: application/x-apple-binary-plist\r\nContent-Length: " + sb.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        srvOut.write(sb);
                        srvOut.flush();
                    } else if (firstLine.startsWith("RECORD ")) {
                        srvOut.write(("RTSP/1.0 200 OK\r\nCSeq: " + cs + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        srvOut.flush();
                    } else if (firstLine.startsWith("POST /command ")) {
                        srvOut.write(("RTSP/1.0 200 OK\r\nCSeq: " + cs + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        srvOut.flush();
                        modesAckLatch.countDown();
                    } else if (firstLine.startsWith("TEARDOWN ")) {
                        break;
                    }
                }
            } catch (Throwable ignored) {}
        });
        srv.setDaemon(true);
        srv.start();

        try {
            RtspSession.run(cIn, cOut, "127.0.0.1", 7000, "127.0.0.1", cancelFlag::get,
                (s, d) -> {
                    if ("RTSP_SESSION_ACTIVE_HOLD".equals(s)) standbyLatch.countDown();
                }, null, true, true, true, false, true, null, store, null);
        } finally {
            cancelFlag.set(true);
            standbyLatch.countDown();
            modesAckLatch.countDown();
            try { cOut.close(); } catch (Exception ignored) {}
            try { sOut.close(); } catch (Exception ignored) {}
            try { evSrv.close(); } catch (Exception ignored) {}
            try { videoSrv.close(); } catch (Exception ignored) {}
            srv.join(3000);
            evThread.join(3000);
            videoThread.join(3000);
        }

        String[] requiredKeys = new String[] {
            "SETUP:rtsp://127.0.0.1/",
            "GET:/info",
            "SETUP:rtsp://127.0.0.1/1",
            "RECORD:rtsp://127.0.0.1/",
            "POST:/command",
            "TEARDOWN:rtsp://127.0.0.1/"
        };
        for (String key : requiredKeys) {
            ProbeTests.ok("AirPlay/566.25.21".equals(methodToUserAgent.get(key)),
                "Modern CarPlay HAP session keeps User-Agent AirPlay/566.25.21 on " + key + " (saw=" + methodToUserAgent.get(key) + ")");
        }
    }

    private static void testQuiescentControlDetectsPeerFinEofQuickly() throws Exception {
        LoopbackHapResult res = runLoopbackQuiescentScenario(false);
        ProbeTests.ok("RTSP_CONTROL_CLOSED".equals(res.result),
            "Peer TCP FIN on quiescent port 7000 returns RTSP_CONTROL_CLOSED (got=" + res.result + ")");
        ProbeTests.ok(res.elapsedAfterActionMs < 3000L,
            "Quiescent 15ms RX probe detects peer FIN quickly (" + res.elapsedAfterActionMs + "ms < 3000ms)");
        ProbeTests.ok(res.unsolicitedTxDuringHold.get() == 0,
            "Zero unsolicited TX requests on quiescent TCP 7000 before peer FIN");
        ProbeTests.ok(res.logs.stream().anyMatch(l -> l.startsWith("RTSP_CONTROL_CHANNEL_CLOSED")),
            "Logs RTSP_CONTROL_CHANNEL_CLOSED on passive FIN detection");
    }

    private static void testQuiescentControlHandlesInboundOptionsAndTeardown() throws Exception {
        LoopbackHapResult res = runLoopbackQuiescentScenario(true);
        ProbeTests.ok("RTSP_CONTROL_CLOSED".equals(res.result),
            "Car-initiated TEARDOWN on TCP 7000 returns RTSP_CONTROL_CLOSED (got=" + res.result + ")");
        ProbeTests.ok(res.inboundOptionsAckStatus == 200 && res.inboundOptionsAckCSeq == 77,
            "Car-initiated HAP OPTIONS on TCP 7000 receives 200 OK with matching CSeq=77");
        ProbeTests.ok(res.inboundTeardownAckStatus == 200 && res.inboundTeardownAckCSeq == 78,
            "Car-initiated HAP TEARDOWN on TCP 7000 receives 200 OK with matching CSeq=78");
        ProbeTests.ok(res.logs.stream().anyMatch(l -> l.startsWith("RTSP_CONTROL_INBOUND_ACK_SENT") && l.contains("cseq=77")),
            "Logs RTSP_CONTROL_INBOUND_ACK_SENT for inbound OPTIONS cseq=77");
        ProbeTests.ok(res.logs.stream().anyMatch(l -> l.startsWith("RTSP_CONTROL_REMOTE_TEARDOWN")),
            "Logs RTSP_CONTROL_REMOTE_TEARDOWN on car-initiated TEARDOWN");
    }

    private static final class LoopbackHapResult {
        String result;
        long elapsedAfterActionMs;
        final AtomicInteger unsolicitedTxDuringHold = new AtomicInteger(0);
        final List<String> logs = Collections.synchronizedList(new ArrayList<>());
        volatile int inboundOptionsAckStatus;
        volatile int inboundOptionsAckCSeq;
        volatile int inboundTeardownAckStatus;
        volatile int inboundTeardownAckCSeq;
        volatile String firstSetupUserAgent;
        volatile int firstSetupBodyLen;
        volatile byte[] firstSetupBody;
    }

    private static LoopbackHapResult runLoopbackQuiescentScenario(boolean sendInboundCommandsInsteadOfFin) throws Exception {
        return runLoopbackScenario(sendInboundCommandsInsteadOfFin, false, false, null);
    }

    private static LoopbackHapResult runLoopbackScenario(
            boolean sendInboundCommandsInsteadOfFin,
            boolean closeEventImmediately,
            boolean forceBaselineSingleDisplay,
            Runnable onSessionSetupSuccess) throws Exception {
        LoopbackHapResult res = new LoopbackHapResult();
        byte[] accSeed = ProbeTests.hex("102030405060708090a0b0c0d0e0f00112233445566778899aabbccddeeff001");
        byte[] accLtpk = HapCrypto.ed25519GetPublicKey(accSeed);
        String accId = "E0:42:6D:B0:13:AC";
        byte[] accIdBytes = accId.getBytes(StandardCharsets.UTF_8);
        byte[] cliSeed = HapCrypto.generateEd25519Seed();
        byte[] cliLtpk = HapCrypto.ed25519GetPublicKey(cliSeed);
        HapPairingStore store = HapPairingStore.inMemory();
        store.save(new HapPairingStore.Credential("R90-LOOP-CLIENT", cliSeed, accId, accLtpk, 3));

        AtomicBoolean cancelFlag = new AtomicBoolean(false);
        CountDownLatch holdLatch = new CountDownLatch(1);
        CountDownLatch actionDoneLatch = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicLong actionTriggerMs = new java.util.concurrent.atomic.AtomicLong(0L);
        AtomicReference<byte[]> shared32Ref = new AtomicReference<>();
        AtomicReference<HapStreamCipher.HapOutputStream> srvHapOutRef = new AtomicReference<>();
        AtomicReference<Socket> srvCtrlSockRef = new AtomicReference<>();

        ServerSocket evSrv = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        int evPort = evSrv.getLocalPort();
        Thread evThread = new Thread(() -> {
            try (Socket es = evSrv.accept()) {
                if (closeEventImmediately) {
                    return;
                }
                // Keep eventSocket connected silently so only TCP 7000 closes/acts
                byte[] buf = new byte[64];
                while (!cancelFlag.get() && !es.isClosed()) {
                    try {
                        es.setSoTimeout(100);
                        if (es.getInputStream().read(buf) < 0) break;
                    } catch (java.net.SocketTimeoutException ignored) {}
                }
            } catch (Throwable ignored) {}
        });
        evThread.setDaemon(true);
        evThread.start();

        ServerSocket ctrlSrv = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        int ctrlPort = ctrlSrv.getLocalPort();
        Thread srvThread = new Thread(() -> {
            try (Socket ss = ctrlSrv.accept()) {
                srvCtrlSockRef.set(ss);
                ss.setSoTimeout(5000);
                InputStream srvIn = ss.getInputStream();
                OutputStream srvOut = ss.getOutputStream();
                byte[] pvClientXPub = null, pvSrvXPub = null, pvShared32 = null, pvKey = null;
                boolean inHold = false;
                StringBuilder hdr = new StringBuilder();
                byte[] body;
                while ((body = ProbeTests.readFullRequest(srvIn, hdr)) != null) {
                    String hdrStr = hdr.toString();
                    String firstLine = hdrStr.split("\r\n")[0];
                    int cs = parseCSeq(hdrStr);
                    if (inHold) {
                        res.unsolicitedTxDuringHold.incrementAndGet();
                    }
                    if (firstLine.startsWith("OPTIONS ")) {
                        srvOut.write(("RTSP/1.0 200 OK\r\nCSeq: " + cs + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        srvOut.flush();
                    } else if (firstLine.startsWith("POST /pair-verify ")) {
                        Map<Integer, byte[]> tlv = Tlv8.parse(body);
                        int stVal = tlv.get(Tlv8.TAG_STATE)[0] & 0xFF;
                        if (stVal == 1) {
                            pvClientXPub = tlv.get(Tlv8.TAG_PUBLIC_KEY);
                            byte[] srvCurvePriv = HapCrypto.generateX25519PrivateKey();
                            pvSrvXPub = HapCrypto.generateX25519PublicKey(srvCurvePriv);
                            pvShared32 = HapCrypto.computeX25519SharedSecret(srvCurvePriv, pvClientXPub);
                            pvKey = HapCrypto.deriveHapKey(pvShared32, "Pair-Verify-Encrypt-Salt", "Pair-Verify-Encrypt-Info");
                            byte[] accSig = HapCrypto.ed25519Sign(
                                accSeed, HapCrypto.buildPairVerifySignatureMessage(pvSrvXPub, accIdBytes, pvClientXPub));
                            byte[] encM2 = HapCrypto.chacha20Poly1305Encrypt(
                                pvKey, "\0\0\0\0PV-Msg02".getBytes(StandardCharsets.US_ASCII),
                                Tlv8.encodePairVerifyInner(accIdBytes, accSig));
                            ByteArrayOutputStream m2 = new ByteArrayOutputStream();
                            ProbeTests.writeTlvItem(m2, Tlv8.TAG_STATE, new byte[] { 2 });
                            ProbeTests.writeTlvItem(m2, Tlv8.TAG_PUBLIC_KEY, pvSrvXPub);
                            ProbeTests.writeTlvItem(m2, Tlv8.TAG_ENCRYPTED_DATA, encM2);
                            byte[] m2b = m2.toByteArray();
                            srvOut.write(("RTSP/1.0 200 OK\r\nCSeq: " + cs + "\r\nContent-Type: application/pairing+tlv8\r\nContent-Length: " + m2b.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                            srvOut.write(m2b);
                            srvOut.flush();
                        } else if (stVal == 3) {
                            byte[] m3Plain = HapCrypto.chacha20Poly1305Decrypt(
                                pvKey, "\0\0\0\0PV-Msg03".getBytes(StandardCharsets.US_ASCII), tlv.get(Tlv8.TAG_ENCRYPTED_DATA));
                            Map<Integer, byte[]> inner = Tlv8.parse(m3Plain);
                            boolean sigOk = inner != null && HapCrypto.ed25519Verify(cliLtpk,
                                HapCrypto.buildPairVerifySignatureMessage(pvClientXPub, inner.get(Tlv8.TAG_IDENTIFIER), pvSrvXPub),
                                inner.get(Tlv8.TAG_SIGNATURE));
                            ByteArrayOutputStream m4 = new ByteArrayOutputStream();
                            ProbeTests.writeTlvItem(m4, Tlv8.TAG_STATE, new byte[] { 4 });
                            byte[] m4b = m4.toByteArray();
                            srvOut.write(("RTSP/1.0 200 OK\r\nCSeq: " + cs + "\r\nContent-Type: application/pairing+tlv8\r\nContent-Length: " + m4b.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                            srvOut.write(m4b);
                            srvOut.flush();
                            if (sigOk) {
                                shared32Ref.set(pvShared32);
                                HapStreamCipher.HapInputStream hIn = new HapStreamCipher.HapInputStream(
                                    ss.getInputStream(), HapCrypto.deriveHapKey(pvShared32, "Control-Salt", "Control-Write-Encryption-Key"));
                                HapStreamCipher.HapOutputStream hOut = new HapStreamCipher.HapOutputStream(
                                    ss.getOutputStream(), HapCrypto.deriveHapKey(pvShared32, "Control-Salt", "Control-Read-Encryption-Key"));
                                srvIn = hIn;
                                srvOut = hOut;
                                srvHapOutRef.set(hOut);
                            }
                        }
                    } else if (firstLine.startsWith("POST /auth-setup ")) {
                        byte[] ab = new byte[32 + 4 + 16 + 4 + 16];
                        ab[35] = 16;
                        ab[36 + 16 + 3] = 16;
                        srvOut.write(("RTSP/1.0 200 OK\r\nCSeq: " + cs + "\r\nContent-Type: application/octet-stream\r\nContent-Length: " + ab.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        srvOut.write(ab);
                        srvOut.flush();
                    } else if (firstLine.startsWith("SETUP rtsp://127.0.0.1/ ")) {
                        if (res.firstSetupUserAgent == null) {
                            res.firstSetupUserAgent = extractHeader(hdrStr, "User-Agent");
                            res.firstSetupBodyLen = body.length;
                            res.firstSetupBody = body;
                        }
                        Map<String, Object> sd = new LinkedHashMap<>();
                        sd.put("eventPort", (long) evPort);
                        sd.put("timingPort", 6020L);
                        sd.put("keepAlivePort", 5020L);
                        byte[] sb = BinaryPlistWriter.write(sd);
                        srvOut.write(("RTSP/1.0 200 OK\r\nCSeq: " + cs + "\r\nContent-Type: application/x-apple-binary-plist\r\nContent-Length: " + sb.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        srvOut.write(sb);
                        srvOut.flush();
                    } else if (firstLine.startsWith("GET /info ")) {
                        byte[] ib = BinaryPlistWriter.write(Collections.singletonMap("model", "BMW_MGU48"));
                        srvOut.write(("RTSP/1.0 200 OK\r\nCSeq: " + cs + "\r\nContent-Type: application/x-apple-binary-plist\r\nContent-Length: " + ib.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        srvOut.write(ib);
                        srvOut.flush();
                    } else if (firstLine.startsWith("SETUP rtsp://127.0.0.1/1 ")) {
                        byte[] sb = BinaryPlistWriter.write(Collections.emptyMap());
                        srvOut.write(("RTSP/1.0 200 OK\r\nCSeq: " + cs + "\r\nContent-Type: application/x-apple-binary-plist\r\nContent-Length: " + sb.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        srvOut.write(sb);
                        srvOut.flush();
                    } else if (firstLine.startsWith("RECORD ")) {
                        inHold = true;
                        srvOut.write(("RTSP/1.0 200 OK\r\nCSeq: " + cs + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        srvOut.flush();
                        holdLatch.await(5, TimeUnit.SECONDS);
                        Thread.sleep(60);
                        if (closeEventImmediately) {
                            actionDoneLatch.await(2, TimeUnit.SECONDS);
                        } else if (sendInboundCommandsInsteadOfFin) {
                            srvOut.write("OPTIONS * RTSP/1.0\r\nCSeq: 77\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                            srvOut.flush();
                            RtspMessage.Response optAck = RtspMessage.readResponse(srvIn);
                            res.inboundOptionsAckStatus = optAck.statusCode;
                            res.inboundOptionsAckCSeq = optAck.getCSeq();

                            srvOut.write("TEARDOWN rtsp://127.0.0.1/ RTSP/1.0\r\nCSeq: 78\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                            srvOut.flush();
                            RtspMessage.Response tdAck = RtspMessage.readResponse(srvIn);
                            res.inboundTeardownAckStatus = tdAck.statusCode;
                            res.inboundTeardownAckCSeq = tdAck.getCSeq();
                            actionDoneLatch.await(5, TimeUnit.SECONDS);
                        } else {
                            actionTriggerMs.set(System.currentTimeMillis());
                            ss.shutdownOutput();
                            actionDoneLatch.await(5, TimeUnit.SECONDS);
                        }
                        break;
                    }
                }
            } catch (Throwable ignored) {}
        });
        srvThread.setDaemon(true);
        srvThread.start();

        long actionStartMs = 0L;
        try (Socket cliSock = new Socket("127.0.0.1", ctrlPort)) {
            cliSock.setSoTimeout(6000);
            res.result = RtspSession.run(
                cliSock.getInputStream(), cliSock.getOutputStream(),
                "127.0.0.1", ctrlPort, "127.0.0.1", cancelFlag::get,
                (s, d) -> {
                    res.logs.add(s + " " + d);
                    if ("RTSP_SESSION_ACTIVE_HOLD".equals(s)) holdLatch.countDown();
                },
                null, true, true, true, false, true,
                ms -> { try { cliSock.setSoTimeout(ms); } catch (Exception ignored) {} },
                store, null, forceBaselineSingleDisplay, onSessionSetupSuccess);
            actionStartMs = System.currentTimeMillis();
        } finally {
            cancelFlag.set(true);
            holdLatch.countDown();
            actionDoneLatch.countDown();
            try { evSrv.close(); } catch (Exception ignored) {}
            try { ctrlSrv.close(); } catch (Exception ignored) {}
            srvThread.join(3000);
            evThread.join(3000);
        }
        long trig = actionTriggerMs.get();
        res.elapsedAfterActionMs = (actionStartMs > 0L && trig > 0L) ? Math.max(0L, actionStartMs - trig) : 9999L;
        return res;
    }

    private static void testIdrCacheResolutionKeyingAndUdpChunking() throws Exception {
        H264VideoStreamer.resetCache();
        byte[] f2732 = H264VideoStreamer.buildIdrFrame(2732, 794);
        byte[] f2732Again = H264VideoStreamer.buildIdrFrame(2732, 794);
        byte[] f2736 = H264VideoStreamer.buildIdrFrame(2736, 800);
        byte[] f1920 = H264VideoStreamer.buildIdrFrame(1920, 720);

        ProbeTests.ok(f2732 == f2732Again, "buildIdrFrame reuses cached payload for identical dimensions");
        ProbeTests.ok(f2732 != f2736, "buildIdrFrame invalidates cache when dimensions change (2732x794 -> 2736x800)");
        ProbeTests.ok(f2732.length != f1920.length && !Arrays.equals(f2732, f1920),
            "buildIdrFrame produces distinct macroblock count payload for 1920x720 vs 2732x794");

        VideoSendStats.reset();
        byte[] bigNalu = new byte[3000];
        for (int i = 0; i < bigNalu.length; i++) {
            bigNalu[i] = (byte) ((i * 17 + 3) & 0xFF);
        }
        VideoFrameSource bigSource = new VideoFrameSource() {
            @Override public String describe() { return "r90-oversized-udp"; }
            @Override public byte[] codecConfig() { return H264VideoStreamer.buildAvcCRecord(2732, 794); }
            @Override public List<byte[]> keyFrameNalUnits() { return Collections.singletonList(bigNalu); }
            @Override public void release() {}
        };
        InetAddress loop = InetAddress.getByName("127.0.0.1");
        try (DatagramSocket rx = new DatagramSocket(0, loop);
             DatagramSocket tx = new DatagramSocket(0, loop)) {
            rx.setSoTimeout(500);
            int nals = H264VideoStreamer.injectKeyFrameFromSource(tx, null, loop, rx.getLocalPort(), bigSource, null);
            ProbeTests.ok(nals == 1, "Oversized NALU over UDP reports 1 NAL unit dispatched");
            byte[] reassembled = new byte[3000];
            int offset = 0;
            int[] chunkLens = new int[3];
            for (int c = 0; c < 3; c++) {
                DatagramPacket pkt = new DatagramPacket(new byte[2048], 2048);
                rx.receive(pkt);
                ProbeTests.ok(pkt.getLength() <= H264VideoStreamer.AIRPLAY_HEADER_SIZE + H264VideoStreamer.MAX_VIDEO_PAYLOAD,
                    "UDP chunk " + c + " wire length stays within 1335B limit (" + pkt.getLength() + ")");
                int payLen = pkt.getLength() - H264VideoStreamer.AIRPLAY_HEADER_SIZE;
                chunkLens[c] = payLen;
                System.arraycopy(pkt.getData(), H264VideoStreamer.AIRPLAY_HEADER_SIZE, reassembled, offset, payLen);
                offset += payLen;
            }
            ProbeTests.ok(chunkLens[0] == 1207 && chunkLens[1] == 1207 && chunkLens[2] == 586,
                "UDP oversized NALU split into 1207+1207+586 byte payloads");
            ProbeTests.ok(Arrays.equals(bigNalu, reassembled),
                "UDP chunks reassemble losslessly into original NALU");
            ProbeTests.ok(VideoSendStats.getUdpSent() == 3 && VideoSendStats.getUdpBytes() == 3000,
                "VideoSendStats records 3 UDP datagrams totaling 3000 payload bytes");
        }
        VideoSendStats.reset();
    }

    private static void testZeroTimerSynParametersAndInspector() throws Exception {
        byte[] wlanSyn = ProbeTests.hex(
            "FF5A001D80CE00003C0105FFFF00000000000001000202010203020100");
        int sum = 0;
        for (int i = 9; i < wlanSyn.length - 1; i++) {
            sum += wlanSyn[i] & 0xFF;
        }
        wlanSyn[wlanSyn.length - 1] = (byte) (-sum);

        Iap2Inspector strictBt = new Iap2Inspector();
        final List<Iap2Inspector.Frame> btFrames = new ArrayList<>();
        strictBt.feed(wlanSyn, wlanSyn.length, new Iap2Inspector.Sink() {
            @Override public void marker() {}
            @Override public void frame(Iap2Inspector.Frame f) { btFrames.add(f); }
        });
        ProbeTests.ok(btFrames.size() == 1 && btFrames.get(0).syn == null,
            "Default strict Iap2Inspector still rejects zero-timer SYN for Bluetooth channel safety");

        Iap2Inspector wlanParser = new Iap2Inspector(true);
        final List<Iap2Inspector.Frame> wlanFrames = new ArrayList<>();
        wlanParser.feed(wlanSyn, wlanSyn.length, new Iap2Inspector.Sink() {
            @Override public void marker() {}
            @Override public void frame(Iap2Inspector.Frame f) { wlanFrames.add(f); }
        });
        ProbeTests.ok(wlanFrames.size() == 1 && wlanFrames.get(0).syn != null,
            "Iap2Inspector(true) accepts BMW zero-timer WLAN iAP2 SYN frame");
        SynParameters syn = wlanFrames.get(0).syn;
        ProbeTests.ok(syn.maxOutstanding == 5 && syn.maxPacket == 65535
                && syn.retransmitMs == 0 && syn.ackMs == 0 && syn.maxRetries == 0 && syn.maxAck == 0,
            "Zero-timer SYN preserves maxOutstanding=5 maxPacket=65535 and zero timers");
        ProbeTests.ok(syn.controlVersionForProbe() == 2 && syn.controlSessionForProbe() == 1 && syn.hasMultipleSessions(),
            "Zero-timer SYN exposes controlSession=1 controlVersion=2 and 3 sessions");

        byte[] synAck = LinkProbeSession.wlanSynAckResponse(0xCE, syn, 2);
        ProbeTests.ok(synAck.length == 29 && (synAck[4] & 0xFF) == 0xC0
                && (synAck[5] & 0xFF) == 1 && (synAck[6] & 0xFF) == 0xCE,
            "wlanSynAckResponse produces 29B 0xC0 SYN+ACK for peer seq=0xCE");
        ProbeTests.ok(Iap2Inspector.checksum(synAck, 0, 9) && Iap2Inspector.checksum(synAck, 9, 20),
            "wlanSynAckResponse header and payload checksums validate cleanly");
    }

    private static void testWlanIap2ServerEndToEndHandshakeAndHttpProbe() throws Exception {
        List<String> logs = Collections.synchronizedList(new ArrayList<>());
        AtomicBoolean canceled = new AtomicBoolean(false);
        try (WlanIap2Server server = new WlanIap2Server(
                "127.0.0.1", "73F2B678-908E-4D8D-9DED-94B1696E9193", canceled::get,
                (s, d) -> logs.add(s + " " + d))) {
            server.start();
            ProbeTests.ok(server.getPort() > 0, "WlanIap2Server binds ephemeral TCP port on loopback");

            // 1. HTTP /ctrl-int/1/connect probe check
            try (Socket httpCli = new Socket("127.0.0.1", server.getPort())) {
                httpCli.setSoTimeout(3000);
                httpCli.getOutputStream().write(
                    "GET /ctrl-int/1/connect HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                httpCli.getOutputStream().flush();
                BufferedReader br = new BufferedReader(new InputStreamReader(httpCli.getInputStream(), StandardCharsets.US_ASCII));
                String statusLine = br.readLine();
                ProbeTests.ok("HTTP/1.1 200 OK".equals(statusLine),
                    "WlanIap2Server responds 200 OK to HTTP /ctrl-int/1/connect probe (" + statusLine + ")");
            }

            // 2. Full BMW WLAN iAP2 session handshake check
            try (Socket iapCli = new Socket("127.0.0.1", server.getPort())) {
                iapCli.setSoTimeout(3000);
                OutputStream out = iapCli.getOutputStream();
                InputStream in = iapCli.getInputStream();

                // Detection marker
                out.write(Iap2Inspector.DETECTION);
                out.flush();
                byte[] echoDet = readExactBytes(in, 6);
                ProbeTests.ok(Arrays.equals(Iap2Inspector.DETECTION, echoDet),
                    "WlanIap2Server echoes FF 55 02 00 EE 10 detection sequence");

                // BMW zero-timer SYN (085004.log L1414)
                byte[] wlanSyn = ProbeTests.hex(
                    "FF5A001D80CE00003C0105FFFF00000000000001000202010203020100");
                int sum = 0;
                for (int i = 9; i < wlanSyn.length - 1; i++) sum += wlanSyn[i] & 0xFF;
                wlanSyn[wlanSyn.length - 1] = (byte) (-sum);
                out.write(wlanSyn);
                out.flush();

                byte[] synAck = readNextIap2Packet(in);
                ProbeTests.ok(synAck.length == 29 && (synAck[4] & 0xFF) == 0xC0 && (synAck[6] & 0xFF) == 0xCE,
                    "WlanIap2Server sends 29B zero-timer SYN+ACK");

                // Pure ACK -> triggers 0x1D00 RequestAuthentication / StartIdentification
                out.write(ProbeTests.hex("FF5A000940CE01008F"));
                out.flush();
                byte[] req1d00 = readNextIap2Packet(in);
                ProbeTests.ok(readMsgId(req1d00) == 0x1D00 && (req1d00[5] & 0xFF) == 2,
                    "WlanIap2Server sends 0x1D00 StartIdentification after SYN link ACK");

                // Send valid 0x1D01 AccessoryIdentification (with Name="BMW 95989")
                byte[] idName = "BMW 95989\0".getBytes(StandardCharsets.US_ASCII);
                byte[] msg1d01 = new byte[6 + 4 + idName.length];
                msg1d01[0] = 0x40; msg1d01[1] = 0x40;
                msg1d01[2] = 0; msg1d01[3] = (byte) msg1d01.length;
                msg1d01[4] = 0x1D; msg1d01[5] = 0x01;
                msg1d01[6] = 0; msg1d01[7] = (byte) (4 + idName.length);
                msg1d01[8] = 0; msg1d01[9] = 0;
                System.arraycopy(idName, 0, msg1d01, 10, idName.length);
                out.write(buildIap2ControlPacket(0xCF, 2, 1, msg1d01));
                out.flush();

                byte[] pkt1d02 = readNextIap2Packet(in);
                byte[] pktaa00 = readNextIap2Packet(in);
                ProbeTests.ok(readMsgId(pkt1d02) == 0x1D02 && readMsgId(pktaa00) == 0xAA00,
                    "WlanIap2Server sends 0x1D02 Accept + 0xAA00 CertificateRequest after 0x1D01");

                // Optional 0xAA06 -> 0xAA00
                out.write(buildSimpleControlFrame(0xD0, 4, 1, 0xAA06, new byte[0]));
                out.flush();
                byte[] pktAa00Again = readNextIap2Packet(in);
                ProbeTests.ok(readMsgId(pktAa00Again) == 0xAA00,
                    "WlanIap2Server handles optional 0xAA06 by re-sending 0xAA00");

                // 0xAA01 -> 0xAA02
                out.write(buildSimpleControlFrame(0xD1, 5, 1, 0xAA01, new byte[] { 1, 2, 3, 4 }));
                out.flush();
                byte[] pktaa02 = readNextIap2Packet(in);
                ProbeTests.ok(readMsgId(pktaa02) == 0xAA02,
                    "WlanIap2Server sends 0xAA02 AuthChallenge after 0xAA01");

                // 0xAA03 -> 0xAA05 + 0x4E0C + 0x4E0A + 0x4E09 + 0x4E0B (never 0x4E0D!)
                out.write(buildSimpleControlFrame(0xD2, 6, 1, 0xAA03, new byte[] { 5, 6, 7, 8 }));
                out.flush();
                List<Integer> devMsgIds = new ArrayList<>();
                for (int i = 0; i < 5; i++) {
                    devMsgIds.add(readMsgId(readNextIap2Packet(in)));
                }
                ProbeTests.ok(devMsgIds.equals(Arrays.asList(0xAA05, 0x4E0C, 0x4E0A, 0x4E09, 0x4E0B)),
                    "WlanIap2Server sends 0xAA05 + 0x4E0C/0x4E0A/0x4E09/0x4E0B matching WLAN device declarations");
                ProbeTests.ok(!devMsgIds.contains(0x4E0D),
                    "Negative invariant: WLAN iAP2 does NOT send Bluetooth-only 0x4E0D");
                ProbeTests.ok(server.isHandshakeCompleted(),
                    "WlanIap2Server marks handshakeCompleted after 0xAA05/0x4E0* sequence");

                // 0xAE00 -> 3x 0xAE01 (never 0x5702!)
                out.write(buildSimpleControlFrame(0xD3, 11, 1, 0xAE00, new byte[0]));
                out.flush();
                List<Integer> aeIds = new ArrayList<>();
                for (int i = 0; i < 3; i++) {
                    aeIds.add(readMsgId(readNextIap2Packet(in)));
                }
                ProbeTests.ok(aeIds.equals(Arrays.asList(0xAE01, 0xAE01, 0xAE01)),
                    "WlanIap2Server sends 3x 0xAE01 VehicleInformation updates on 0xAE00");

                // StartCallStateUpdates (0x4154) & unhandled 0x5200 on zero-timer SYN link:
                // suppress standalone 9B pure link ACK and empty 0x4155/0x5702, then piggyback latest ack on 0xAE01
                out.write(buildSimpleControlFrame(0xD4, 14, 1, 0x4154, new byte[0]));
                out.flush();
                out.write(buildSimpleControlFrame(0xD5, 15, 1, 0x5200, new byte[0]));
                out.flush();
                out.write(buildSimpleControlFrame(0xD6, 16, 1, 0xAE00, new byte[0]));
                out.flush();
                for (int i = 0; i < 3; i++) {
                    byte[] ae01 = readNextIap2Packet(in);
                    ProbeTests.ok(ae01.length > 9 && (ae01[4] & 0xFF) == 0x40
                            && (ae01[6] & 0xFF) == 0xD6
                            && readMsgId(ae01) == 0xAE01,
                        "WlanIap2Server suppresses pure link ACKs on zero-timer link and piggybacks ack=0xD6 on 0xAE01 #" + (i + 1));
                }
            }
            ProbeTests.ok(logs.stream().anyMatch(l -> l.startsWith("WLAN_CTRL_HTTP_REQUEST")),
                "WlanIap2Server logs WLAN_CTRL_HTTP_REQUEST for /ctrl-int/1/connect");
        }
    }

    private static void testMdnsPacketBuilderAndCompressionLoopGuard() throws Exception {
        ProbeTests.ok(RtspRunState.parseNonLoopbackIpv4("127.0.0.1") == null,
            "parseNonLoopbackIpv4 returns null for 127.0.0.1 loopback");
        InetAddress lanIp = RtspRunState.parseNonLoopbackIpv4("172.16.222.106");
        ProbeTests.ok(lanIp != null && "172.16.222.106".equals(lanIp.getHostAddress()),
            "parseNonLoopbackIpv4 accepts literal 172.16.222.106 interface address");
        ProbeTests.ok(RtspRunState.parseLiteralIpv4("0.0.0.0") == null
                && RtspRunState.parseLiteralIpv4("not.an.ip") == null,
            "parseLiteralIpv4 rejects 0.0.0.0 and non-numeric hostnames");

        byte[] ann = MdnsCarPlayResponder.buildAnnouncementPacket(
            "iPhone", "iPhone", "172.16.222.106", 52102, "F8:F6:B7:45:6E:92", "73F2B678-908E-4D8D-9DED-94B1696E9193");
        ProbeTests.ok(ann.length > 100 && ann.length <= MdnsCarPlayResponder.MAX_DNS_PACKET_BYTES,
            "mDNS announcement packet fits within 1500B MTU (" + ann.length + "B)");
        MdnsCarPlayResponder.ParsedDns parsedAnn = MdnsCarPlayResponder.parseDnsPacket(ann, ann.length, "iPhone");
        ProbeTests.ok(parsedAnn != null && parsedAnn.isResponse && !parsedAnn.matchesCarPlayQuery,
            "mDNS announcement decodes as DNS response without triggering self-query match");

        // Build DNS query for _iap2._tcp.local.
        ByteArrayOutputStream q = new ByteArrayOutputStream();
        q.write(new byte[] { 0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0 });
        q.write(5); q.write("_iap2".getBytes(StandardCharsets.US_ASCII));
        q.write(4); q.write("_tcp".getBytes(StandardCharsets.US_ASCII));
        q.write(5); q.write("local".getBytes(StandardCharsets.US_ASCII));
        q.write(0);
        q.write(new byte[] { 0, 12, 0, 1 });
        byte[] qBytes = q.toByteArray();
        MdnsCarPlayResponder.ParsedDns parsedQ = MdnsCarPlayResponder.parseDnsPacket(qBytes, qBytes.length, "iPhone");
        ProbeTests.ok(parsedQ != null && !parsedQ.isResponse && parsedQ.matchesCarPlayQuery
                && parsedQ.questions.equals(Collections.singletonList("_iap2._tcp.local")),
            "mDNS query parser matches _iap2._tcp.local query");

        // Negative invariant: malicious self-referencing compression pointer loop (0xC0 0x0C at offset 12)
        byte[] loopPacket = new byte[] {
            0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0,
            (byte) 0xC0, 0x0C, 0, 12, 0, 1
        };
        ProbeTests.ok(MdnsCarPlayResponder.parseDnsPacket(loopPacket, loopPacket.length, "iPhone") == null,
            "Negative invariant: cyclic DNS compression pointer returns null without hanging");
    }

    private static void testEventChannelPreFirstFrameEofLoggedAndBaselineSessionFallback() throws Exception {
        AtomicInteger setupCallbackHits = new AtomicInteger(0);
        LoopbackHapResult res = runLoopbackScenario(false, true, true, setupCallbackHits::incrementAndGet);
        Map<String, Object> setupDict = BinaryPlistReader.parseRootDict(res.firstSetupBody);
        ProbeTests.ok("AirPlay/371.4.7".equals(res.firstSetupUserAgent)
                && res.firstSetupBodyLen == 395
                && setupDict != null
                && "371.4.7".equals(setupDict.get("sourceVersion"))
                && !setupDict.containsKey("features"),
            "forceBaselineSingleDisplay skips modern viewAreas SETUP and sends 395B AirPlay/371.4.7 baseline SETUP (ua="
                + res.firstSetupUserAgent + ", len=" + res.firstSetupBodyLen + ")");
        ProbeTests.ok(setupCallbackHits.get() == 1,
            "onSessionSetupSuccess callback invoked once upon SETUP / 200 OK");
        ProbeTests.ok(res.logs.stream().anyMatch(l -> l.startsWith("RTSP_EVENT_CHANNEL_EOF") && l.contains("pre_first_frame_eof=true")),
            "Pre-first-frame eventSocket EOF explicitly logs RTSP_EVENT_CHANNEL_EOF");
    }

    private static void testWlanIap2HttpUpgradeAndDualStackBind() throws Exception {
        List<String> logs = Collections.synchronizedList(new ArrayList<>());
        AtomicBoolean canceled = new AtomicBoolean(false);
        try (WlanIap2Server server = new WlanIap2Server(
                "172.16.222.105", "73F2B678-908E-4D8D-9DED-94B1696E9193", canceled::get,
                (s, d) -> logs.add(s + " " + d))) {
            server.start();
            ProbeTests.ok(server.getPort() > 0, "Dual-stack WlanIap2Server binds ephemeral TCP port");
            ProbeTests.ok(logs.stream().anyMatch(l -> l.startsWith("WLAN_IAP2_LISTENING")
                    && l.contains("bindIp=dual-stack(0.0.0.0/::)") && l.contains("advertisedIp=172.16.222.105")),
                "Non-loopback localIp uses dual-stack wildcard bind while logging advertisedIp");

            // Connect via loopback on wildcard-bound dual-stack socket and perform HTTP -> iAP2 in-place upgrade
            try (Socket sock = new Socket("127.0.0.1", server.getPort())) {
                sock.setSoTimeout(3000);
                OutputStream out = sock.getOutputStream();
                InputStream in = sock.getInputStream();

                out.write("GET /ctrl-int/1/connect HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: 0\r\n\r\n"
                    .getBytes(StandardCharsets.US_ASCII));
                out.flush();
                StringBuilder httpResp = new StringBuilder();
                int b;
                while ((b = in.read()) != -1) {
                    httpResp.append((char) b);
                    int rlen = httpResp.length();
                    if (rlen >= 4 && "\r\n\r\n".equals(httpResp.substring(rlen - 4))) {
                        break;
                    }
                }
                ProbeTests.ok(httpResp.toString().startsWith("HTTP/1.1 200 OK"),
                    "Same-socket HTTP /ctrl-int/1/connect answered 200 OK before upgrade");

                // Upgrade to raw iAP2 on the SAME TCP socket
                out.write(Iap2Inspector.DETECTION);
                out.flush();
                byte[] echoDet = readExactBytes(in, 6);
                ProbeTests.ok(Arrays.equals(Iap2Inspector.DETECTION, echoDet),
                    "Same socket echoes FF 55 02 00 EE 10 detection sequence after HTTP upgrade");

                byte[] wlanSyn = ProbeTests.hex("FF5A001D80CE00003C0105FFFF00000000000001000202010203020100");
                int sum = 0;
                for (int i = 9; i < wlanSyn.length - 1; i++) sum += wlanSyn[i] & 0xFF;
                wlanSyn[wlanSyn.length - 1] = (byte) (-sum);
                out.write(wlanSyn);
                out.flush();

                byte[] synAck = readNextIap2Packet(in);
                ProbeTests.ok(synAck.length == 29 && (synAck[4] & 0xFF) == 0xC0,
                    "Upgraded socket completes zero-timer SYN+ACK");

                out.write(ProbeTests.hex("FF5A000940CE01008F"));
                out.flush();
                byte[] req1d00 = readNextIap2Packet(in);
                ProbeTests.ok(readMsgId(req1d00) == 0x1D00,
                    "Upgraded socket receives 0x1D00 StartIdentification");

                byte[] idName = "BMW 95989\0".getBytes(StandardCharsets.US_ASCII);
                byte[] msg1d01 = new byte[6 + 4 + idName.length];
                msg1d01[0] = 0x40; msg1d01[1] = 0x40;
                msg1d01[2] = 0; msg1d01[3] = (byte) msg1d01.length;
                msg1d01[4] = 0x1D; msg1d01[5] = 0x01;
                msg1d01[6] = 0; msg1d01[7] = (byte) (4 + idName.length);
                msg1d01[8] = 0; msg1d01[9] = 0;
                System.arraycopy(idName, 0, msg1d01, 10, idName.length);
                out.write(buildIap2ControlPacket(0xCF, 2, 1, msg1d01));
                out.flush();
                ProbeTests.ok(readMsgId(readNextIap2Packet(in)) == 0x1D02
                        && readMsgId(readNextIap2Packet(in)) == 0xAA00,
                    "Upgraded socket receives 0x1D02 + 0xAA00");

                out.write(buildSimpleControlFrame(0xD0, 4, 1, 0xAA01, new byte[] { 1, 2, 3, 4 }));
                out.flush();
                ProbeTests.ok(readMsgId(readNextIap2Packet(in)) == 0xAA02,
                    "Upgraded socket receives 0xAA02 challenge");

                out.write(buildSimpleControlFrame(0xD1, 5, 1, 0xAA03, new byte[] { 5, 6, 7, 8 }));
                out.flush();
                for (int i = 0; i < 5; i++) {
                    readNextIap2Packet(in);
                }
                ProbeTests.ok(server.isHandshakeCompleted(),
                    "Same-socket HTTP -> iAP2 upgrade completes full WLAN iAP2 authentication");
            }
            ProbeTests.ok(logs.stream().anyMatch(l -> l.startsWith("WLAN_CTRL_UPGRADED_TO_IAP2")),
                "WlanIap2Server logs WLAN_CTRL_UPGRADED_TO_IAP2 on same-socket protocol upgrade");
            ProbeTests.ok(logs.stream().anyMatch(l -> l.startsWith("WLAN_IAP2_ACCEPT_AND_CERT_SENT")),
                "WlanIap2Server logs WLAN_IAP2_ACCEPT_AND_CERT_SENT on upgraded connection");
        }
    }

    private static byte[] buildDnsQuestionPacket(String qname, int qtype, int nsCount) throws IOException {
        ByteArrayOutputStream q = new ByteArrayOutputStream();
        q.write(new byte[] {
            0, 0, 0, 0, 0, 1, 0, 0,
            (byte) ((nsCount >> 8) & 0xFF), (byte) (nsCount & 0xFF), 0, 0
        });
        for (String label : qname.split("\\.")) {
            byte[] lb = label.getBytes(StandardCharsets.US_ASCII);
            q.write(lb.length);
            q.write(lb, 0, lb.length);
        }
        q.write(0);
        q.write(new byte[] { (byte) ((qtype >> 8) & 0xFF), (byte) (qtype & 0xFF), 0, 1 });
        return q.toByteArray();
    }

    private static void testMdnsSelfFilterIpv6AaaaAndUniquenessProbeIgnore() throws Exception {
        ProbeTests.ok(MdnsCarPlayResponder.isSelfAddress(InetAddress.getByName("127.0.0.1"), null),
            "isSelfAddress returns true for IPv4 loopback");
        ProbeTests.ok(MdnsCarPlayResponder.isSelfAddress(InetAddress.getByName("::1"), null),
            "isSelfAddress returns true for IPv6 loopback");
        ProbeTests.ok(!MdnsCarPlayResponder.isSelfAddress(
                InetAddress.getByName("192.0.2.97"), InetAddress.getByName("172.16.222.105")),
            "isSelfAddress returns false for remote non-local peer IP");

        byte[] ipv6LinkLocal = InetAddress.getByName("fe80::e4d6:ceff:fe36:15ec").getAddress();
        byte[] ann6 = MdnsCarPlayResponder.buildAnnouncementPacket(
            "iPhone", "iPhone", "172.16.222.105", ipv6LinkLocal, 52102,
            "F8:F6:B7:45:6E:92", "73F2B678-908E-4D8D-9DED-94B1696E9193");
        int anCount = ((ann6[6] & 0xFF) << 8) | (ann6[7] & 0xFF);
        ProbeTests.ok(anCount == 10, "mDNS announcement with link-local IPv6 includes 10 answer records (got " + anCount + ")");
        ProbeTests.ok(ann6.length <= MdnsCarPlayResponder.MAX_DNS_PACKET_BYTES,
            "mDNS announcement with AAAA stays within 1500B MTU (" + ann6.length + "B)");
        boolean foundAaaa = false;
        for (int i = 12; i <= ann6.length - (10 + 16); i++) {
            // Check TYPE=28 (0x001C), CLASS=0x8001, RDLEN=16 followed by ipv6LinkLocal
            if (ann6[i] == 0x00 && ann6[i + 1] == 0x1C
                    && (ann6[i + 2] & 0xFF) == 0x80 && ann6[i + 3] == 0x01
                    && ann6[i + 8] == 0x00 && ann6[i + 9] == 0x10) {
                boolean bytesMatch = true;
                for (int j = 0; j < 16; j++) {
                    if (ann6[i + 10 + j] != ipv6LinkLocal[j]) {
                        bytesMatch = false;
                        break;
                    }
                }
                if (bytesMatch) {
                    foundAaaa = true;
                    break;
                }
            }
        }
        ProbeTests.ok(foundAaaa, "mDNS announcement includes AAAA (type=28) record matching link-local IPv6 bytes");

        byte[] qPtr = buildDnsQuestionPacket("_carplay-ctrl._tcp.local", 12, 0);
        ProbeTests.ok(MdnsCarPlayResponder.parseDnsPacket(qPtr, qPtr.length, "iPhone").matchesCarPlayQuery,
            "parseDnsPacket matches PTR _carplay-ctrl._tcp.local query");

        byte[] qSrv = buildDnsQuestionPacket("iPhone._carplay-ctrl._tcp.local", 33, 0);
        ProbeTests.ok(MdnsCarPlayResponder.parseDnsPacket(qSrv, qSrv.length, "iPhone").matchesCarPlayQuery,
            "parseDnsPacket matches direct SRV query for iPhone._carplay-ctrl._tcp.local");

        byte[] qForeignProbe = buildDnsQuestionPacket("CarBridge-iPhone._carplay-ctrl._tcp.local", 255, 1);
        ProbeTests.ok(!MdnsCarPlayResponder.parseDnsPacket(qForeignProbe, qForeignProbe.length, "iPhone").matchesCarPlayQuery,
            "Negative invariant: parseDnsPacket ignores foreign host uniqueness probe");

        byte[] qSelfProbe = buildDnsQuestionPacket("iPhone._iap2._tcp.local", 255, 1);
        ProbeTests.ok(!MdnsCarPlayResponder.parseDnsPacket(qSelfProbe, qSelfProbe.length, "iPhone").matchesCarPlayQuery,
            "Negative invariant: parseDnsPacket ignores RFC 6762 uniqueness probe (nsCount>0, qtype=ANY)");
    }

    private static void testDeferStreamSetupUntilEventAndForceKeyFrameTrigger() throws Exception {
        byte[] accSeed = ProbeTests.hex("102030405060708090a0b0c0d0e0f00112233445566778899aabbccddeeff001");
        byte[] accLtpk = HapCrypto.ed25519GetPublicKey(accSeed);
        String accId = "E0:42:6D:B0:13:AC";
        byte[] accIdBytes = accId.getBytes(StandardCharsets.UTF_8);
        byte[] cliSeed = HapCrypto.generateEd25519Seed();
        byte[] cliLtpk = HapCrypto.ed25519GetPublicKey(cliSeed);
        HapPairingStore store = HapPairingStore.inMemory();
        store.save(new HapPairingStore.Credential("R92-DEFER-CLIENT", cliSeed, accId, accLtpk, 3));

        AtomicBoolean cancelFlag = new AtomicBoolean(false);
        AtomicBoolean forceKeyFrameSent = new AtomicBoolean(false);
        AtomicBoolean requestUiSent = new AtomicBoolean(false);
        CountDownLatch recordDoneLatch = new CountDownLatch(1);
        CountDownLatch videoDeliveredLatch = new CountDownLatch(1);
        CountDownLatch configRefreshedLatch = new CountDownLatch(1);
        AtomicInteger preEventSetup1Count = new AtomicInteger(0);
        AtomicInteger postEventSetup1Count = new AtomicInteger(0);
        AtomicInteger unsolicitedCmdCount = new AtomicInteger(0);
        AtomicInteger startupRequestUiCount = new AtomicInteger(0);
        AtomicInteger startupModesChangedCount = new AtomicInteger(0);
        AtomicInteger receivedVideoBytes = new AtomicInteger(0);
        AtomicReference<byte[]> shared32Ref = new AtomicReference<>();
        List<String> logs = Collections.synchronizedList(new ArrayList<>());

        ServerSocket videoSrv = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        int videoPort = videoSrv.getLocalPort();
        Thread videoThread = new Thread(() -> {
            try (Socket vs = videoSrv.accept()) {
                vs.setSoTimeout(3000);
                byte[] buf = new byte[4096];
                while (!cancelFlag.get() && !vs.isClosed()) {
                    int n = vs.getInputStream().read(buf);
                    if (n < 0) break;
                    if (n > 0) {
                        receivedVideoBytes.addAndGet(n);
                        videoDeliveredLatch.countDown();
                    }
                }
            } catch (Throwable ignored) {}
        });
        videoThread.setDaemon(true);
        videoThread.start();

        ServerSocket evSrv = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        int evPort = evSrv.getLocalPort();
        Thread evThread = new Thread(() -> {
            try (Socket es = evSrv.accept()) {
                es.setSoTimeout(5000);
                // Wait until client has finished RECORD 200 OK AND sat quietly through the 220ms post-RECORD window
                if (!recordDoneLatch.await(5, TimeUnit.SECONDS)) {
                    return;
                }
                Thread.sleep(220L);
                // Verify startup requests the head-unit UI but does not start Track 1 before its grant.
                byte[] shared32 = shared32Ref.get();
                byte[] evW = HapCrypto.deriveHapKey(shared32, "Events-Salt", "Events-Write-Encryption-Key");
                byte[] evR = HapCrypto.deriveHapKey(shared32, "Events-Salt", "Events-Read-Encryption-Key");
                OutputStream evOut = new HapStreamCipher.HapOutputStream(es.getOutputStream(), evW);
                InputStream evIn = new HapStreamCipher.HapInputStream(es.getInputStream(), evR);

                Map<String, Object> fk = new LinkedHashMap<>();
                fk.put("type", "forceKeyFrame");
                fk.put("params", Collections.singletonMap("uuid", "13997179-6b5c-4b0c-b182-4de0b4b3ff43"));
                byte[] fkBody = BinaryPlistWriter.write(fk);
                forceKeyFrameSent.set(true);
                evOut.write(("POST /command RTSP/1.0\r\nCSeq: 1\r\nContent-Type: application/x-apple-binary-plist\r\nContent-Length: "
                    + fkBody.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                evOut.write(fkBody);
                evOut.flush();

                RtspMessage.Response evAck = RtspMessage.readResponse(evIn);
                ProbeTests.ok(evAck.statusCode == 200, "EventChannel ACKed HAP forceKeyFrame");
                Thread.sleep(120L);

                Map<String, Object> reqUi = new LinkedHashMap<>();
                reqUi.put("type", "requestUI");
                byte[] uiBody = BinaryPlistWriter.write(reqUi);
                requestUiSent.set(true);
                evOut.write(("POST /command RTSP/1.0\r\nCSeq: 2\r\nContent-Type: application/x-apple-binary-plist\r\nContent-Length: "
                    + uiBody.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                evOut.write(uiBody);
                evOut.flush();

                RtspMessage.Response uiAck = RtspMessage.readResponse(evIn);
                ProbeTests.ok(uiAck.statusCode == 200, "EventChannel ACKed HAP requestUI");
                videoDeliveredLatch.await(3, TimeUnit.SECONDS);
                configRefreshedLatch.await(3, TimeUnit.SECONDS);
                Thread.sleep(60L);
                cancelFlag.set(true);
            } catch (Throwable ignored) {}
        });
        evThread.setDaemon(true);
        evThread.start();

        ServerSocket ctrlSrv = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        int ctrlPort = ctrlSrv.getLocalPort();
        Thread ctrlThread = new Thread(() -> {
            try (Socket ss = ctrlSrv.accept()) {
                ss.setSoTimeout(5000);
                InputStream srvIn = ss.getInputStream();
                OutputStream srvOut = ss.getOutputStream();
                byte[] pvClientXPub = null, pvSrvXPub = null, pvShared32 = null, pvKey = null;
                StringBuilder hdr = new StringBuilder();
                byte[] body;
                while ((body = ProbeTests.readFullRequest(srvIn, hdr)) != null) {
                    String hdrStr = hdr.toString();
                    String firstLine = hdrStr.split("\r\n")[0];
                    int cs = parseCSeq(hdrStr);
                    if (firstLine.startsWith("OPTIONS ")) {
                        srvOut.write(("RTSP/1.0 200 OK\r\nCSeq: " + cs + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        srvOut.flush();
                    } else if (firstLine.startsWith("POST /pair-verify ")) {
                        Map<Integer, byte[]> tlv = Tlv8.parse(body);
                        int stVal = tlv.get(Tlv8.TAG_STATE)[0] & 0xFF;
                        if (stVal == 1) {
                            pvClientXPub = tlv.get(Tlv8.TAG_PUBLIC_KEY);
                            byte[] srvCurvePriv = HapCrypto.generateX25519PrivateKey();
                            pvSrvXPub = HapCrypto.generateX25519PublicKey(srvCurvePriv);
                            pvShared32 = HapCrypto.computeX25519SharedSecret(srvCurvePriv, pvClientXPub);
                            pvKey = HapCrypto.deriveHapKey(pvShared32, "Pair-Verify-Encrypt-Salt", "Pair-Verify-Encrypt-Info");
                            byte[] accSig = HapCrypto.ed25519Sign(
                                accSeed, HapCrypto.buildPairVerifySignatureMessage(pvSrvXPub, accIdBytes, pvClientXPub));
                            byte[] encM2 = HapCrypto.chacha20Poly1305Encrypt(
                                pvKey, "\0\0\0\0PV-Msg02".getBytes(StandardCharsets.US_ASCII),
                                Tlv8.encodePairVerifyInner(accIdBytes, accSig));
                            ByteArrayOutputStream m2 = new ByteArrayOutputStream();
                            ProbeTests.writeTlvItem(m2, Tlv8.TAG_STATE, new byte[] { 2 });
                            ProbeTests.writeTlvItem(m2, Tlv8.TAG_PUBLIC_KEY, pvSrvXPub);
                            ProbeTests.writeTlvItem(m2, Tlv8.TAG_ENCRYPTED_DATA, encM2);
                            byte[] m2b = m2.toByteArray();
                            srvOut.write(("RTSP/1.0 200 OK\r\nCSeq: " + cs + "\r\nContent-Type: application/pairing+tlv8\r\nContent-Length: " + m2b.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                            srvOut.write(m2b);
                            srvOut.flush();
                        } else if (stVal == 3) {
                            ByteArrayOutputStream m4 = new ByteArrayOutputStream();
                            ProbeTests.writeTlvItem(m4, Tlv8.TAG_STATE, new byte[] { 4 });
                            byte[] m4b = m4.toByteArray();
                            srvOut.write(("RTSP/1.0 200 OK\r\nCSeq: " + cs + "\r\nContent-Type: application/pairing+tlv8\r\nContent-Length: " + m4b.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                            srvOut.write(m4b);
                            srvOut.flush();
                            shared32Ref.set(pvShared32);
                            srvIn = new HapStreamCipher.HapInputStream(
                                ss.getInputStream(), HapCrypto.deriveHapKey(pvShared32, "Control-Salt", "Control-Write-Encryption-Key"));
                            srvOut = new HapStreamCipher.HapOutputStream(
                                ss.getOutputStream(), HapCrypto.deriveHapKey(pvShared32, "Control-Salt", "Control-Read-Encryption-Key"));
                        }
                    } else if (firstLine.startsWith("POST /auth-setup ")) {
                        byte[] ab = new byte[32 + 4 + 16 + 4 + 16];
                        ab[35] = 16;
                        ab[36 + 16 + 3] = 16;
                        srvOut.write(("RTSP/1.0 200 OK\r\nCSeq: " + cs + "\r\nContent-Type: application/octet-stream\r\nContent-Length: " + ab.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        srvOut.write(ab);
                        srvOut.flush();
                    } else if (firstLine.startsWith("SETUP rtsp://127.0.0.1/ ")) {
                        Map<String, Object> sd = new LinkedHashMap<>();
                        sd.put("eventPort", (long) evPort);
                        sd.put("timingPort", 6020L);
                        sd.put("keepAlivePort", 5020L);
                        sd.put("enabledFeatures", Arrays.asList("viewAreas", "uiContext", "focusTransfer", "altScreen"));
                        byte[] sb = BinaryPlistWriter.write(sd);
                        srvOut.write(("RTSP/1.0 200 OK\r\nCSeq: " + cs + "\r\nContent-Type: application/x-apple-binary-plist\r\nContent-Length: " + sb.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        srvOut.write(sb);
                        srvOut.flush();
                    } else if (firstLine.startsWith("GET /info ")) {
                        byte[] ib = BinaryPlistWriter.write(Collections.singletonMap("model", "BMW_MGU48"));
                        srvOut.write(("RTSP/1.0 200 OK\r\nCSeq: " + cs + "\r\nContent-Type: application/x-apple-binary-plist\r\nContent-Length: " + ib.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        srvOut.write(ib);
                        srvOut.flush();
                    } else if (firstLine.startsWith("RECORD ")) {
                        srvOut.write(("RTSP/1.0 200 OK\r\nCSeq: " + cs + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        srvOut.flush();
                        recordDoneLatch.countDown();
                    } else if (firstLine.startsWith("SETUP rtsp://127.0.0.1/1 ")) {
                        if (!requestUiSent.get()) {
                            preEventSetup1Count.incrementAndGet();
                        }
                        postEventSetup1Count.incrementAndGet();
                        Map<String, Object> s1 = new LinkedHashMap<>();
                        s1.put("streams", Collections.singletonList(new LinkedHashMap<String, Object>() {{
                            put("type", 110L);
                            put("dataPort", (long) videoPort);
                        }}));
                        byte[] sb1 = BinaryPlistWriter.write(s1);
                        srvOut.write(("RTSP/1.0 200 OK\r\nCSeq: " + cs + "\r\nContent-Type: application/x-apple-binary-plist\r\nContent-Length: " + sb1.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        srvOut.write(sb1);
                        srvOut.flush();
                    } else if (firstLine.startsWith("POST /command ")) {
                        if (!requestUiSent.get()) {
                            Map<String, Object> command = BinaryPlistReader.parseRootDict(body);
                            String commandType = command != null ? String.valueOf(command.get("type")) : "";
                            if ("requestUI".equals(commandType)) {
                                startupRequestUiCount.incrementAndGet();
                            } else {
                                unsolicitedCmdCount.incrementAndGet();
                                if ("modesChanged".equals(commandType)) {
                                    startupModesChangedCount.incrementAndGet();
                                }
                            }
                        }
                        srvOut.write(("RTSP/1.0 200 OK\r\nCSeq: " + cs + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        srvOut.flush();
                    } else if (firstLine.startsWith("TEARDOWN ")) {
                        srvOut.write(("RTSP/1.0 200 OK\r\nCSeq: " + cs + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        srvOut.flush();
                        break;
                    }
                }
            } catch (Throwable ignored) {}
        });
        ctrlThread.setDaemon(true);
        ctrlThread.start();

        String rtspResult;
        try (Socket cliSock = new Socket("127.0.0.1", ctrlPort)) {
            cliSock.setSoTimeout(5000);
            rtspResult = RtspSession.run(
                cliSock.getInputStream(), cliSock.getOutputStream(),
                "127.0.0.1", ctrlPort, "127.0.0.1", cancelFlag::get,
                (s, d) -> {
                    logs.add(s + " " + d);
                    if ("RTSP_MODES_CHANGED_RESPONSE".equals(s)) {
                        configRefreshedLatch.countDown();
                    }
                },
                null, true, false, true, false, true,
                ms -> { try { cliSock.setSoTimeout(ms); } catch (Exception ignored) {} },
                store, null, false, true, null);
        } finally {
            cancelFlag.set(true);
            recordDoneLatch.countDown();
            videoDeliveredLatch.countDown();
            configRefreshedLatch.countDown();
            try { videoSrv.close(); } catch (Exception ignored) {}
            try { evSrv.close(); } catch (Exception ignored) {}
            try { ctrlSrv.close(); } catch (Exception ignored) {}
            ctrlThread.join(3000);
            evThread.join(3000);
            videoThread.join(3000);
        }

        ProbeTests.ok(preEventSetup1Count.get() == 0 && forceKeyFrameSent.get() && requestUiSent.get(),
            "Negative invariant: ZERO Track 1 SETUP /1 before requestUI takeover (pre-takeover forceKeyFrame deferred)");
        ProbeTests.ok(unsolicitedCmdCount.get() == 0
                && startupRequestUiCount.get() == 0
                && startupModesChangedCount.get() == 0
                && logs.stream().noneMatch(l -> l.startsWith("RTSP_STARTUP_REQUEST_UI_SENT"))
                && logs.stream().noneMatch(l -> l.startsWith("RTSP_STARTUP_MODES_CHANGED_SENT")),
            "BMW MGU startup sends zero reverse requestUI and zero unsolicited modesChanged before receiver grant");
        ProbeTests.ok(logs.stream().anyMatch(l -> l.startsWith("RTSP_STREAM_SETUP_DEFERRED_FOR_EVENT"))
                && logs.stream().anyMatch(l -> l.startsWith("RTSP_FORCE_KEYFRAME_DEFERRED"))
                && logs.stream().anyMatch(l -> l.startsWith("RTSP_GRANT_STREAM_SETUP_SENT")),
            "Logs deferred screen SETUP until receiver requestUI and then grants the stream");
        ProbeTests.ok(postEventSetup1Count.get() >= 1
                && logs.stream().anyMatch(l -> l.startsWith("RTSP_MODES_CHANGED_SENT"))
                && logs.stream().noneMatch(l -> l.startsWith("VIDEO_CODEC_CONFIG_REFRESHED")),
            "requestUI triggers modesChanged with ZERO duplicate VIDEO_CODEC_CONFIG_REFRESHED (" + postEventSetup1Count.get() + ")");
        ProbeTests.ok(logs.stream().anyMatch(l -> l.startsWith("VIDEO_TCP_CONNECTED")),
            "requestUI takeover SETUP /1 connects video TCP socket and starts ciphered H.264 stream");
        ProbeTests.ok(receivedVideoBytes.get() > 0,
            "Encrypted video bytes delivered on dataPort after forceKeyFrame SETUP /1 (" + receivedVideoBytes.get() + "B)");
        ProbeTests.ok("RTSP_HANDSHAKE_COMPLETE".equals(rtspResult),
            "Deferred event-driven RTSP session exits cleanly with RTSP_HANDSHAKE_COMPLETE (got " + rtspResult + ")");
    }

    private static void testAuditFixesBoundsAndSafety() throws Exception {
        // 1. BinaryPlistReader cyclic container rejection
        ByteArrayOutputStream cyclicOut = new ByteArrayOutputStream();
        cyclicOut.write("bplist00".getBytes(StandardCharsets.US_ASCII));
        cyclicOut.write(new byte[] { (byte) 0xA1, 0x00 }); // obj 0: Array(1) referencing obj 0
        cyclicOut.write(0x08); // offset table at byte 10: obj 0 is at offset 8
        cyclicOut.write(new byte[6]); // 6 unused trailer bytes
        cyclicOut.write(1); // offsetIntSize = 1
        cyclicOut.write(1); // objectRefSize = 1
        for (long v : new long[] { 1L, 0L, 10L }) {
            for (int shift = 56; shift >= 0; shift -= 8) cyclicOut.write((int) ((v >>> shift) & 0xFF));
        }
        ProbeTests.ok(BinaryPlistReader.parse(cyclicOut.toByteArray()) == null,
            "BinaryPlistReader rejects self-referencing cyclic Array without StackOverflowError");

        // 2. BinaryPlistReader exponential DAG bomb rejection (22 layers * 2 refs -> > 2^21 nodes > MAX_TOTAL_NODES)
        int layers = 22; // depth <= MAX_DEPTH (32), numObjects = 23 <= MAX_CONTAINER_SIZE
        ByteArrayOutputStream dagOut = new ByteArrayOutputStream();
        dagOut.write("bplist00".getBytes(StandardCharsets.US_ASCII));
        int[] dagOffsets = new int[layers + 1];
        for (int i = 0; i < layers; i++) {
            dagOffsets[i] = dagOut.size();
            dagOut.write(0xA2);
            dagOut.write(i + 1);
            dagOut.write(i + 1);
        }
        dagOffsets[layers] = dagOut.size();
        dagOut.write(0x09); // Boolean.TRUE leaf
        int offTableStart = dagOut.size();
        for (int off : dagOffsets) dagOut.write(off);
        dagOut.write(new byte[6]);
        dagOut.write(1); // offsetIntSize = 1 (max offset ~75 < 256)
        dagOut.write(1); // objectRefSize = 1
        for (long v : new long[] { layers + 1L, 0L, offTableStart }) {
            for (int shift = 56; shift >= 0; shift -= 8) dagOut.write((int) ((v >>> shift) & 0xFF));
        }
        long dagT0 = System.nanoTime();
        Object dagParsed = BinaryPlistReader.parse(dagOut.toByteArray());
        long dagMs = (System.nanoTime() - dagT0) / 1_000_000L;
        ProbeTests.ok(dagParsed == null && dagMs < 1000L,
            "BinaryPlistReader rejects exponential DAG bomb within MAX_TOTAL_NODES budget (" + dagMs + "ms)");

        // 3. HapCrypto RFC 7748 X25519 low-order peer point rejection
        byte[] clientPriv = HapCrypto.generateX25519PrivateKey();
        boolean rejectedZero = false;
        try {
            HapCrypto.computeX25519SharedSecret(clientPriv, new byte[32]);
        } catch (IllegalArgumentException expected) {
            rejectedZero = true;
        }
        byte[] lowOrderOne = new byte[32];
        lowOrderOne[0] = 1;
        boolean rejectedOne = false;
        try {
            HapCrypto.computeX25519SharedSecret(clientPriv, lowOrderOne);
        } catch (IllegalArgumentException expected) {
            rejectedOne = true;
        }
        ProbeTests.ok(rejectedZero && rejectedOne,
            "HapCrypto rejects X25519 all-zero shared secrets from low-order peer points");

        // 4. IdentityProbe.startStandbyAckLoop aborts safely if prior reader latch times out
        CountDownLatch stuckLatch = new CountDownLatch(1);
        AtomicInteger readCalls = new AtomicInteger(0);
        InputStream trackedIn = new InputStream() {
            @Override public int available() { return 1; }
            @Override public int read() { readCalls.incrementAndGet(); return -1; }
        };
        ByteArrayOutputStream dummyOut = new ByteArrayOutputStream();
        List<String> standbyLogs = Collections.synchronizedList(new ArrayList<>());
        Thread standbyThread = dev.carbridge.probe.domain.IdentityProbe.startStandbyAckLoop(
            trackedIn, dummyOut, stuckLatch, 5, () -> false, (s, d) -> standbyLogs.add(s + " " + d));
        standbyThread.join(2500L);
        ProbeTests.ok(!standbyThread.isAlive() && readCalls.get() == 0
                && standbyLogs.stream().anyMatch(l -> l.startsWith("BT_STANDBY_HANDOFF_TIMEOUT")),
            "IdentityProbe.startStandbyAckLoop aborts without concurrent read on priorReaderDone timeout");

        // 5. MdnsCarPlayResponder custom hostLabel parameter matching
        byte[] customSrv = buildDnsQuestionPacket("CustomPhone._carplay-ctrl._tcp.local", 33, 0);
        byte[] defaultSrv = buildDnsQuestionPacket("iPhone._carplay-ctrl._tcp.local", 33, 0);
        ProbeTests.ok(MdnsCarPlayResponder.parseDnsPacket(customSrv, customSrv.length, "CustomPhone").matchesCarPlayQuery
                && !MdnsCarPlayResponder.parseDnsPacket(defaultSrv, defaultSrv.length, "CustomPhone").matchesCarPlayQuery,
            "MdnsCarPlayResponder.parseDnsPacket honors configured hostLabel instead of hardcoded iPhone");

        // 6. WlanIap2Server accepts >8 sequential connections (MAX_CONNECTIONS is concurrent cap, not total)
        AtomicBoolean seqCancel = new AtomicBoolean(false);
        try (WlanIap2Server server = new WlanIap2Server("127.0.0.1", "73F2B678-908E-4D8D-9DED-94B1696E9193", seqCancel::get, null)) {
            server.start();
            int okResponses = 0;
            for (int idx = 0; idx < 10; idx++) {
                try (Socket s = new Socket("127.0.0.1", server.getPort())) {
                    s.setSoTimeout(2000);
                    s.getOutputStream().write("GET /ctrl-int/1/connect HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n"
                        .getBytes(StandardCharsets.US_ASCII));
                    s.getOutputStream().flush();
                    BufferedReader br = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII));
                    if ("HTTP/1.1 200 OK".equals(br.readLine())) {
                        okResponses++;
                    }
                }
                Thread.sleep(10L);
            }
            ProbeTests.ok(okResponses == 10 && server.getAcceptedCount() >= 10,
                "WlanIap2Server accepts 10 sequential connections without exhausting concurrent slot limit (ok=" + okResponses + ")");
        }
    }

    private static byte[] buildSimpleControlFrame(int seq, int ack, int session, int msgId, byte[] body) {
        byte[] msg = new byte[6 + body.length];
        msg[0] = 0x40; msg[1] = 0x40;
        msg[2] = (byte) (msg.length >> 8); msg[3] = (byte) (msg.length & 255);
        msg[4] = (byte) (msgId >> 8); msg[5] = (byte) (msgId & 255);
        System.arraycopy(body, 0, msg, 6, body.length);
        return buildIap2ControlPacket(seq, ack, session, msg);
    }

    private static byte[] buildIap2ControlPacket(int seq, int ack, int session, byte[] msgPayload) {
        int total = 9 + msgPayload.length + 1;
        byte[] f = new byte[total];
        f[0] = (byte) 0xFF; f[1] = 0x5A;
        f[2] = (byte) (total >> 8); f[3] = (byte) (total & 255);
        f[4] = 0x40; f[5] = (byte) seq; f[6] = (byte) ack; f[7] = (byte) session;
        int sum = 0;
        for (int i = 0; i < 8; i++) sum += f[i] & 255;
        f[8] = (byte) (-sum);
        System.arraycopy(msgPayload, 0, f, 9, msgPayload.length);
        sum = 0;
        for (int i = 9; i < total - 1; i++) sum += f[i] & 255;
        f[total - 1] = (byte) (-sum);
        return f;
    }

    private static byte[] readNextIap2Packet(InputStream in) throws IOException {
        byte[] hdr = readExactBytes(in, 9);
        if ((hdr[0] & 0xFF) != 0xFF || (hdr[1] & 0xFF) != 0x5A) {
            throw new IOException("Expected FF 5A header");
        }
        int total = ((hdr[2] & 0xFF) << 8) | (hdr[3] & 0xFF);
        byte[] full = new byte[total];
        System.arraycopy(hdr, 0, full, 0, 9);
        if (total > 9) {
            byte[] rest = readExactBytes(in, total - 9);
            System.arraycopy(rest, 0, full, 9, rest.length);
        }
        return full;
    }

    private static byte[] readExactBytes(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int r = in.read(buf, off, len - off);
            if (r < 0) throw new EOFException("Unexpected EOF after " + off + "/" + len);
            off += r;
        }
        return buf;
    }

    private static int readMsgId(byte[] frame) {
        return ((frame[13] & 0xFF) << 8) | (frame[14] & 0xFF);
    }

    private static int parseCSeq(String hdrStr) {
        for (String line : hdrStr.split("\r\n")) {
            if (line.regionMatches(true, 0, "CSeq:", 0, 5)) {
                try { return Integer.parseInt(line.substring(5).trim()); } catch (Exception ignored) {}
            }
        }
        return 1;
    }

    private static String extractHeader(String hdrStr, String name) {
        String prefix = name.toLowerCase(Locale.ROOT) + ":";
        for (String line : hdrStr.split("\r\n")) {
            if (line.toLowerCase(Locale.ROOT).startsWith(prefix)) {
                return line.substring(prefix.length()).trim();
            }
        }
        return null;
    }

    private static byte[] joinBytes(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }
}
