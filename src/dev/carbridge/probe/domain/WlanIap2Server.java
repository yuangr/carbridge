// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.io.*;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * Pure-Java bounded TCP server handling BMW iAP2-over-WLAN back-connects (085004.log L1409-1640)
 * as well as HTTP/RTSP control probes on the advertised CarPlay/iAP2 port.
 */
public final class WlanIap2Server implements AutoCloseable {
    public static final int MAX_CONNECTIONS = 8;
    public static final int MAX_TOTAL_CONNECTIONS = 32;
    public static final int MAX_SESSION_BYTES = 524_288;
    public static final long MAX_SESSION_MS = 300_000L;
    public static final int TERTIARY_DIAGNOSTIC_PORT = 62078;

    private final String localIp;
    private final String clientPairingId;
    private final BooleanSupplier canceled;
    private final ProbeSession.Log log;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean handshakeCompleted = new AtomicBoolean(false);
    private final AtomicInteger acceptedCount = new AtomicInteger(0);
    private final List<Socket> clientSockets = new ArrayList<>();

    private ServerSocket primaryServer;
    private ServerSocket secondaryServer;
    private ServerSocket tertiaryServer;
    private Thread primaryAcceptThread;
    private Thread secondaryAcceptThread;
    private Thread tertiaryAcceptThread;
    private int primaryPort;
    private int secondaryPort;
    private int tertiaryPort;

    public WlanIap2Server(String localIp, String clientPairingId, BooleanSupplier canceled, ProbeSession.Log log) {
        this.localIp = localIp;
        this.clientPairingId = (clientPairingId != null && !clientPairingId.trim().isEmpty())
            ? clientPairingId.trim()
            : PairingProbe.DEFAULT_PERSISTENT_PAIRING_ID;
        this.canceled = canceled != null ? canceled : () -> false;
        this.log = log != null ? log : (stage, detail) -> {};
    }

    public void start() throws IOException {
        if (closed.get() || primaryServer != null) {
            return;
        }
        InetAddress literalAddr = RtspRunState.parseLiteralIpv4(localIp);
        InetAddress bindAddr = (literalAddr != null && literalAddr.isLoopbackAddress()) ? literalAddr : null;
        primaryServer = bindServerSocket(bindAddr, 0);
        primaryPort = primaryServer.getLocalPort();

        try {
            secondaryServer = bindServerSocket(bindAddr, 5000);
            secondaryPort = secondaryServer.getLocalPort();
        } catch (IOException ignored) {
            secondaryServer = null;
            secondaryPort = 0;
        }

        try {
            tertiaryServer = bindServerSocket(bindAddr, TERTIARY_DIAGNOSTIC_PORT);
            tertiaryPort = tertiaryServer.getLocalPort();
        } catch (IOException ignored) {
            tertiaryServer = null;
            tertiaryPort = 0;
        }

        primaryAcceptThread = startAcceptThread(primaryServer, "CarPlay-Wlan-iAP2-Accept");
        if (secondaryServer != null) {
            secondaryAcceptThread = startAcceptThread(secondaryServer, "CarPlay-Wlan-5000-Accept");
        }
        if (tertiaryServer != null) {
            tertiaryAcceptThread = startAcceptThread(tertiaryServer, "CarPlay-Wlan-62078-Accept");
        }
        log.event("WLAN_IAP2_LISTENING", "port=" + primaryPort
            + " secondaryPort=" + (secondaryPort > 0 ? String.valueOf(secondaryPort) : "none")
            + " bindIp=" + (bindAddr != null ? bindAddr.getHostAddress() : "dual-stack(0.0.0.0/::)")
            + " advertisedIp=" + (literalAddr != null ? literalAddr.getHostAddress() : (localIp != null ? localIp : "unknown"))
            + " tertiaryPort=" + (tertiaryPort > 0 ? String.valueOf(tertiaryPort) : "none"));
    }

    private static ServerSocket bindServerSocket(InetAddress bindAddr, int port) throws IOException {
        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        try {
            if (bindAddr != null) {
                ss.bind(new InetSocketAddress(bindAddr, port), MAX_CONNECTIONS);
                return ss;
            }
        } catch (IOException bindSpecificErr) {
            if (port == 0) {
                try { ss.close(); } catch (IOException ignored) {}
                ServerSocket fallback = new ServerSocket();
                fallback.setReuseAddress(true);
                fallback.bind(new InetSocketAddress(0), MAX_CONNECTIONS);
                return fallback;
            }
            try { ss.close(); } catch (IOException ignored) {}
            throw bindSpecificErr;
        }
        ss.bind(new InetSocketAddress(port), MAX_CONNECTIONS);
        return ss;
    }

    private Thread startAcceptThread(final ServerSocket ss, String threadName) {
        Thread t = new Thread(() -> {
            while (!closed.get() && !ss.isClosed() && !canceled.getAsBoolean()) {
                try {
                    ss.setSoTimeout(1000);
                    Socket client = ss.accept();
                    int connIdx = acceptedCount.incrementAndGet();
                    if (connIdx > MAX_TOTAL_CONNECTIONS || closed.get()) {
                        try { client.close(); } catch (IOException ignored) {}
                        continue;
                    }
                    synchronized (clientSockets) {
                        if (closed.get() || clientSockets.size() >= MAX_CONNECTIONS) {
                            try { client.close(); } catch (IOException ignored) {}
                            continue;
                        }
                        clientSockets.add(client);
                    }
                    Thread handler = new Thread(() -> handleConnection(client, ss.getLocalPort(), connIdx),
                        "CarPlay-Wlan-iAP2-Conn-" + connIdx);
                    handler.setDaemon(true);
                    handler.start();
                } catch (SocketTimeoutException idle) {
                    // Check loop bounds
                } catch (IOException acceptEnd) {
                    if (!closed.get() && !ss.isClosed()) {
                        log.event("WLAN_IAP2_ACCEPT_WARN", "exception=" + acceptEnd.getClass().getSimpleName());
                    }
                    break;
                }
            }
        }, threadName);
        t.setDaemon(true);
        t.start();
        return t;
    }

    private void handleConnection(Socket client, int listenPort, int connIdx) {
        String remoteDesc = (client.getInetAddress() != null ? client.getInetAddress().getHostAddress() : "unknown")
            + ":" + client.getPort();
        log.event("WLAN_IAP2_TCP_CONNECTED", "conn=" + connIdx + " localPort=" + listenPort + " from=" + remoteDesc);
        try {
            client.setTcpNoDelay(true);
            client.setSoTimeout(1500);
            InputStream in = client.getInputStream();
            OutputStream out = client.getOutputStream();

            byte[] sniff = new byte[4096];
            int sniffLen = readInitialChunk(in, sniff);
            if (sniffLen <= 0) {
                log.event("WLAN_IAP2_CLIENT_CLOSED", "conn=" + connIdx + " reason=eof_before_first_byte");
                return;
            }
            if (startsWithHttpOrRtspMethod(sniff, sniffLen)) {
                handleHttpControlLoop(client, sniff, sniffLen, in, out, connIdx);
            } else {
                handleIap2Loop(client, sniff, sniffLen, in, out, connIdx);
            }
        } catch (IOException e) {
            if (!closed.get() && !client.isClosed()) {
                log.event("WLAN_IAP2_CONN_WARN", "conn=" + connIdx + " exception=" + e.getClass().getSimpleName());
            }
        } finally {
            synchronized (clientSockets) {
                clientSockets.remove(client);
            }
            try { client.close(); } catch (IOException ignored) {}
        }
    }

    private int readInitialChunk(InputStream in, byte[] sniff) throws IOException {
        long deadline = System.currentTimeMillis() + 5000L;
        while (!closed.get() && !canceled.getAsBoolean() && System.currentTimeMillis() < deadline) {
            try {
                return in.read(sniff, 0, sniff.length);
            } catch (SocketTimeoutException idle) {
                // Retry until initial deadline
            }
        }
        return -1;
    }

    private void handleHttpControlLoop(Socket client, byte[] initial, int initialLen, InputStream rawIn, OutputStream out, int connIdx) throws IOException {
        PushbackInputStream pbin = new PushbackInputStream(
            new SequenceInputStream(new ByteArrayInputStream(initial, 0, initialLen), rawIn), 16);
        long started = System.currentTimeMillis();
        int requests = 0;
        while (!closed.get() && !client.isClosed() && !canceled.getAsBoolean()
                && (System.currentTimeMillis() - started) < MAX_SESSION_MS && requests < 64) {
            int first;
            try {
                first = pbin.read();
            } catch (SocketTimeoutException idle) {
                continue;
            }
            if (first < 0) {
                break;
            }
            pbin.unread(first);
            if ((first & 0xFF) == 0xFF) {
                byte[] upg = new byte[4096];
                int upgLen = pbin.read(upg, 0, upg.length);
                if (upgLen > 0) {
                    log.event("WLAN_CTRL_UPGRADED_TO_IAP2", "conn=" + connIdx + " requests_before_upgrade=" + requests);
                    handleIap2Loop(client, upg, upgLen, pbin, out, connIdx);
                }
                return;
            }
            byte[] msg;
            try {
                msg = EventChannelListener.readNextEventMessage(pbin);
            } catch (SocketTimeoutException idle) {
                continue;
            }
            if (msg == null || msg.length == 0) {
                break;
            }
            requests++;
            String preview = new String(msg, 0, Math.min(msg.length, 256), StandardCharsets.US_ASCII);
            String[] lines = preview.split("\r?\n");
            String firstLine = lines.length > 0 ? lines[0] : "";
            int qIdx = firstLine.indexOf('?');
            if (qIdx >= 0) {
                int spIdx = firstLine.indexOf(' ', qIdx);
                firstLine = firstLine.substring(0, qIdx) + (spIdx > qIdx ? firstLine.substring(spIdx) : "");
            }
            if (firstLine.length() > 120) {
                firstLine = firstLine.substring(0, 120);
            }
            int cseq = -1;
            for (String line : lines) {
                if (line.regionMatches(true, 0, "CSeq:", 0, 5)) {
                    try { cseq = Integer.parseInt(line.substring(5).trim()); } catch (Exception ignored) {}
                    break;
                }
            }
            log.event("WLAN_CTRL_HTTP_REQUEST", "conn=" + connIdx + " line=" + firstLine
                + (cseq >= 0 ? " cseq=" + cseq : "") + " len=" + msg.length);
            StringBuilder rsp = new StringBuilder();
            if (firstLine.contains("RTSP/")) {
                rsp.append("RTSP/1.0 200 OK\r\n");
                if (cseq >= 0) {
                    rsp.append("CSeq: ").append(cseq).append("\r\n");
                }
            } else {
                rsp.append("HTTP/1.1 200 OK\r\n");
            }
            rsp.append("Content-Length: 0\r\n\r\n");
            out.write(rsp.toString().getBytes(StandardCharsets.US_ASCII));
            out.flush();
        }
    }

    private void handleIap2Loop(Socket client, byte[] initial, int initialLen, InputStream in, OutputStream out, int connIdx) throws IOException {
        runIap2Session(client, initial, initialLen, in, out, connIdx,
            clientPairingId, closed, canceled, handshakeCompleted, log, "WLAN_IAP2");
    }

    /**
     * Runs one bounded iAP2 link/control handshake loop on either the WLAN iAP2 back-connect
     * server or the outbound AirPlay Data Stream {@code type=130} tunnel.
     */
    static void runIap2Session(
            Socket client,
            byte[] initial,
            int initialLen,
            InputStream in,
            OutputStream out,
            int connIdx,
            String clientPairingId,
            AtomicBoolean closed,
            BooleanSupplier canceled,
            AtomicBoolean handshakeCompleted,
            ProbeSession.Log log,
            String logPrefix) throws IOException {
        final String prefix = (logPrefix != null && !logPrefix.isEmpty()) ? logPrefix : "WLAN_IAP2";
        final String effectivePairingId = (clientPairingId != null && !clientPairingId.trim().isEmpty())
            ? clientPairingId.trim()
            : PairingProbe.DEFAULT_PERSISTENT_PAIRING_ID;
        final BooleanSupplier effCanceled = canceled != null ? canceled : () -> false;
        final ProbeSession.Log effLog = log != null ? log : (stage, detail) -> {};
        final Iap2Inspector parser = new Iap2Inspector(true);
        final IdentificationInspector idInspector = new IdentificationInspector();
        final boolean[] markerSeen = { false };
        final boolean[] markerEchoSent = { false };
        final boolean[] synAckSent = { false };
        final boolean[] idReqSent = { false };
        final boolean[] acceptedSent = { false };
        final boolean[] reliableZeroTimerLink = { false };
        final int[] remoteCtrlSession = { 1 };
        final int[] lastPeerSeq = { 0 };
        final int[] nextOutSeq = { 2 };
        final String[] fatal = { null };
        final ArrayDeque<byte[]> outQueue = new ArrayDeque<>();
        final int[] msgLogCount = { 0 };

        long started = System.currentTimeMillis();
        int totalBytes = 0;
        byte[] chunk = new byte[4096];

        byte[] activeBuf = initial;
        int activeLen = initialLen;

        while (!closed.get() && !client.isClosed() && !effCanceled.getAsBoolean()
                && fatal[0] == null && totalBytes < MAX_SESSION_BYTES
                && (System.currentTimeMillis() - started) < MAX_SESSION_MS) {
            if (activeLen < 0) {
                effLog.event(prefix + "_CLIENT_CLOSED", "conn=" + connIdx + " total_bytes=" + totalBytes);
                break;
            }
            if (activeLen > 0) {
                totalBytes += activeLen;
                final boolean[] hadPayloadFrame = { false };
                parser.feed(activeBuf, activeLen, new Iap2Inspector.Sink() {
                    @Override
                    public void marker() {
                        if (!markerSeen[0]) {
                            markerSeen[0] = true;
                            effLog.event(prefix + "_DETECTION_RECEIVED", "conn=" + connIdx + " marker=FF550200EE10");
                        }
                        if (!markerEchoSent[0]) {
                            markerEchoSent[0] = true;
                            outQueue.add(Iap2Inspector.DETECTION);
                            effLog.event(prefix + "_DETECTION_SENT", "conn=" + connIdx + " marker=FF550200EE10");
                        }
                    }

                    @Override
                    public void frame(Iap2Inspector.Frame frame) {}

                    @Override
                    public void payload(Iap2Inspector.Frame f, byte[] data, int offset, int size) {
                        if (fatal[0] != null) {
                            return;
                        }
                        if ((f.control & 0x10) != 0) {
                            fatal[0] = "PEER_RESET";
                            effLog.event(prefix + "_PEER_RESET", "conn=" + connIdx);
                            return;
                        }
                        if ((f.control & 0x80) != 0) {
                            if (f.syn == null) {
                                fatal[0] = "SYN_REJECTED";
                                effLog.event(prefix + "_SYN_REJECTED", "conn=" + connIdx + " " + f.summary());
                                return;
                            }
                            effLog.event(prefix + "_SYN_RECEIVED", "conn=" + connIdx + " " + f.syn.summary());
                            int ctrlVer = f.syn.controlVersionForProbe();
                            if (ctrlVer == 0) ctrlVer = 2;
                            int ctrlSess = f.syn.controlSessionForProbe();
                            remoteCtrlSession[0] = ctrlSess > 0 ? ctrlSess : 1;
                            lastPeerSeq[0] = f.sequence;
                            reliableZeroTimerLink[0] = (f.syn.retransmitMs == 0 && f.syn.ackMs == 0 && f.syn.maxAck == 0);
                            if (!synAckSent[0]) {
                                synAckSent[0] = true;
                                outQueue.add(LinkProbeSession.wlanSynAckResponse(f.sequence, f.syn, ctrlVer));
                                effLog.event(prefix + "_SYN_ACK_SENT", "conn=" + connIdx + " seq=1 ack=" + f.sequence
                                    + " session=" + remoteCtrlSession[0] + " ver=" + ctrlVer
                                    + " zero_timer=" + reliableZeroTimerLink[0]);
                            } else if (f.control == 0xC0 && f.acknowledgment == 1 && !idReqSent[0]) {
                                idReqSent[0] = true;
                                outQueue.add(LinkProbeSession.acknowledgment(f.sequence));
                                outQueue.add(IdentityProbe.request(f.sequence, remoteCtrlSession[0]));
                                nextOutSeq[0] = 3;
                                effLog.event(prefix + "_ID_REQUEST_SENT", "conn=" + connIdx + " seq=2 ack=" + f.sequence);
                            }
                            return;
                        }
                        if (f.control != 0x40) {
                            return;
                        }
                        if (size == 0) {
                            if (f.session == 0 && f.acknowledgment == 1 && synAckSent[0] && !idReqSent[0]) {
                                lastPeerSeq[0] = f.sequence;
                                idReqSent[0] = true;
                                outQueue.add(IdentityProbe.request(lastPeerSeq[0], remoteCtrlSession[0]));
                                nextOutSeq[0] = 3;
                                effLog.event(prefix + "_ID_REQUEST_SENT", "conn=" + connIdx + " seq=2 ack=" + lastPeerSeq[0]);
                            }
                            return;
                        }

                        hadPayloadFrame[0] = true;
                        lastPeerSeq[0] = f.sequence;
                        int queuedBefore = outQueue.size();

                        if (f.session == remoteCtrlSession[0] && !acceptedSent[0]
                                && ((size >= 6 && (data[offset] & 0xFF) == 0x40 && (data[offset + 1] & 0xFF) == 0x40)
                                    || idInspector.received() > 0)) {
                            int msgId = (size >= 6 && (data[offset] & 0xFF) == 0x40 && (data[offset + 1] & 0xFF) == 0x40)
                                ? (((data[offset + 4] & 0xFF) << 8) | (data[offset + 5] & 0xFF))
                                : 0x1D01;
                            int declaredLen = (size >= 6 && (data[offset] & 0xFF) == 0x40 && (data[offset + 1] & 0xFF) == 0x40)
                                ? (((data[offset + 2] & 0xFF) << 8) | (data[offset + 3] & 0xFF))
                                : idInspector.declared();
                            if (msgLogCount[0] < 40) {
                                msgLogCount[0]++;
                                effLog.event(prefix + "_CONTROL_MSG", String.format(Locale.ROOT,
                                    "conn=%d message_id=0x%04X len=%d seq=%d", connIdx, msgId, size, f.sequence));
                            }
                            idInspector.accept(data, offset, size, effLog);
                            boolean idComplete = idInspector.complete();
                            if (!idComplete && idInspector.error() != null) {
                                effLog.event(prefix + "_ID_INSPECT_WARN", "conn=" + connIdx + " error=" + idInspector.error());
                                if (msgId == 0x1D01 && declaredLen >= 6 && size >= declaredLen) {
                                    idComplete = true;
                                }
                            }
                            if (idComplete) {
                                acceptedSent[0] = true;
                                int seq1 = (nextOutSeq[0]++) & 0xFF;
                                int seq2 = (nextOutSeq[0]++) & 0xFF;
                                outQueue.add(IdentityProbe.accept(seq1, lastPeerSeq[0], remoteCtrlSession[0]));
                                outQueue.add(IdentityProbe.certificateRequest(seq2, lastPeerSeq[0], remoteCtrlSession[0]));
                                effLog.event(prefix + "_ACCEPT_AND_CERT_SENT", "conn=" + connIdx
                                    + " accept_seq=" + seq1 + " cert_seq=" + seq2 + " ack=" + lastPeerSeq[0]);
                            }
                        } else if (f.session == remoteCtrlSession[0] && size >= 6
                                && (data[offset] & 0xFF) == 0x40 && (data[offset + 1] & 0xFF) == 0x40) {
                            int msgId = ((data[offset + 4] & 0xFF) << 8) | (data[offset + 5] & 0xFF);
                            if (msgLogCount[0] < 40) {
                                msgLogCount[0]++;
                                effLog.event(prefix + "_CONTROL_MSG", String.format(Locale.ROOT,
                                    "conn=%d message_id=0x%04X len=%d seq=%d", connIdx, msgId, size, f.sequence));
                            }
                            if (msgId == 0xAA06) {
                                int s = (nextOutSeq[0]++) & 0xFF;
                                outQueue.add(IdentityProbe.certificateRequest(s, lastPeerSeq[0], remoteCtrlSession[0]));
                            } else if (msgId == 0xAA01) {
                                int s = (nextOutSeq[0]++) & 0xFF;
                                outQueue.add(IdentityProbe.challenge(s, lastPeerSeq[0], remoteCtrlSession[0]));
                                effLog.event(prefix + "_CHALLENGE_SENT", "conn=" + connIdx + " seq=" + s + " ack=" + lastPeerSeq[0]);
                            } else if (msgId == 0xAA03) {
                                // WLAN iAP2 declares 0x4E0C, 0x4E0A, 0x4E09, 0x4E0B (omits BT-only 0x4E0D and 0x5702).
                                int s1 = (nextOutSeq[0]++) & 0xFF;
                                int s2 = (nextOutSeq[0]++) & 0xFF;
                                int s3 = (nextOutSeq[0]++) & 0xFF;
                                int s4 = (nextOutSeq[0]++) & 0xFF;
                                int s5 = (nextOutSeq[0]++) & 0xFF;
                                outQueue.add(IdentityProbe.authSuccess(s1, lastPeerSeq[0], remoteCtrlSession[0]));
                                outQueue.add(IdentityProbe.deviceUuid(s2, lastPeerSeq[0], remoteCtrlSession[0], effectivePairingId));
                                outQueue.add(IdentityProbe.deviceLanguage(s3, lastPeerSeq[0], remoteCtrlSession[0]));
                                outQueue.add(IdentityProbe.deviceName(s4, lastPeerSeq[0], remoteCtrlSession[0], "iPhone"));
                                outQueue.add(IdentityProbe.deviceAppInfo(s5, lastPeerSeq[0], remoteCtrlSession[0]));
                                if (handshakeCompleted != null) {
                                    handshakeCompleted.set(true);
                                }
                                effLog.event(prefix + "_AUTH_SUCCEEDED_SENT", "conn=" + connIdx
                                    + " seq_start=" + s1 + " seq_end=" + s5 + " ack=" + lastPeerSeq[0]);
                            } else if (msgId == 0xAE00 || msgId == 0x4C00) {
                                int s1 = (nextOutSeq[0]++) & 0xFF;
                                int s2 = (nextOutSeq[0]++) & 0xFF;
                                int s3 = (nextOutSeq[0]++) & 0xFF;
                                outQueue.add(IdentityProbe.vehicleInfoUpdate(s1, lastPeerSeq[0], remoteCtrlSession[0], 4, 1, 1));
                                outQueue.add(IdentityProbe.vehicleInfoUpdate(s2, lastPeerSeq[0], remoteCtrlSession[0], 5, 1, 1));
                                outQueue.add(IdentityProbe.vehicleInfoUpdate(s3, lastPeerSeq[0], remoteCtrlSession[0], 6, 0x0062, 2));
                                effLog.event(prefix + "_VEHICLE_STATUS_SENT", "conn=" + connIdx + " seq_start=" + s1 + " seq_end=" + s3);
                            }
                        }
                        if (outQueue.size() == queuedBefore && !reliableZeroTimerLink[0]) {
                            int ackOutSeq = idReqSent[0] ? ((nextOutSeq[0] - 1) & 0xFF) : LinkProbeSession.LOCAL_SEQUENCE;
                            outQueue.add(IdentityProbe.acknowledgment(lastPeerSeq[0], ackOutSeq));
                        }
                    }
                });
                while (!outQueue.isEmpty() && !closed.get() && !effCanceled.getAsBoolean()) {
                    byte[] pkt = outQueue.remove();
                    out.write(pkt);
                    out.flush();
                }
                if (fatal[0] != null) {
                    break;
                }
            }
            activeBuf = chunk;
            try {
                activeLen = in.read(chunk, 0, chunk.length);
            } catch (SocketTimeoutException idle) {
                activeLen = 0;
            }
        }
        idInspector.clear();
    }

    private static boolean startsWithHttpOrRtspMethod(byte[] b, int len) {
        return startsWith(b, len, "GET ") || startsWith(b, len, "POST ")
            || startsWith(b, len, "OPTIONS ") || startsWith(b, len, "HEAD ")
            || startsWith(b, len, "PUT ");
    }

    private static boolean startsWith(byte[] b, int len, String prefix) {
        if (len < prefix.length()) {
            return false;
        }
        for (int i = 0; i < prefix.length(); i++) {
            if ((b[i] & 0xFF) != prefix.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    public int getPort() {
        return primaryPort;
    }

    public int getSecondaryPort() {
        return secondaryPort;
    }

    public int getTertiaryPort() {
        return tertiaryPort;
    }

    public int getAcceptedCount() {
        return acceptedCount.get();
    }

    public boolean isHandshakeCompleted() {
        return handshakeCompleted.get();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        if (primaryServer != null) {
            try { primaryServer.close(); } catch (IOException ignored) {}
        }
        if (secondaryServer != null) {
            try { secondaryServer.close(); } catch (IOException ignored) {}
        }
        if (tertiaryServer != null) {
            try { tertiaryServer.close(); } catch (IOException ignored) {}
        }
        List<Socket> toClose;
        synchronized (clientSockets) {
            toClose = new ArrayList<>(clientSockets);
            clientSockets.clear();
        }
        for (Socket s : toClose) {
            try { s.close(); } catch (IOException ignored) {}
        }
        if (primaryAcceptThread != null) {
            primaryAcceptThread.interrupt();
        }
        if (secondaryAcceptThread != null) {
            secondaryAcceptThread.interrupt();
        }
        if (tertiaryAcceptThread != null) {
            tertiaryAcceptThread.interrupt();
        }
        log.event("WLAN_IAP2_CLOSED", "accepted=" + acceptedCount.get()
            + " handshake_completed=" + handshakeCompleted.get()
            + " primaryPort=" + primaryPort
            + " secondaryPort=" + secondaryPort
            + " tertiaryPort=" + tertiaryPort);
    }
}
