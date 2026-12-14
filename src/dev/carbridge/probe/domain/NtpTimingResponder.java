// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * Ephemeral UDP timing socket with an NTP mode-4 echo daemon answering the head unit.
 * start() returns the local timing port; stop() releases the socket. Split from RtspSession.
 */
public final class NtpTimingResponder {
    private static final long MONO_ANCHOR_WALL_MS = System.currentTimeMillis();
    private static final long MONO_ANCHOR_NANO = System.nanoTime();

    /**
     * Process-wide monotonic-anchored wall clock in fractional milliseconds so RTCP Timing
     * ({@code 0xD2->0xD3}) and Audio RTCP Sync ({@code PT=84}) share the exact same sub-ms clock.
     */
    public static double currentMonotonicEpochMillis() {
        return MONO_ANCHOR_WALL_MS + ((System.nanoTime() - MONO_ANCHOR_NANO) / 1_000_000.0);
    }

    /** Current 64-bit AirPlay NTP timestamp from the process-wide monotonic-anchored clock. */
    public static long currentMonotonicNtp64() {
        return CarPlayAudioStreamer.ntpFromEpochMillisDouble(currentMonotonicEpochMillis());
    }

    private java.net.DatagramSocket timingSocket;
    private final java.util.concurrent.atomic.AtomicBoolean ntpRunning = new java.util.concurrent.atomic.AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicInteger ntpSyncCount = new java.util.concurrent.atomic.AtomicInteger(0);
    private final java.util.concurrent.atomic.AtomicReference<java.net.InetSocketAddress> peerEndpoint = new java.util.concurrent.atomic.AtomicReference<>(null);

    void setPeerTimingEndpoint(String host, int port) {
        if (host != null && !host.trim().isEmpty() && port > 0) {
            try {
                peerEndpoint.set(new java.net.InetSocketAddress(host, port));
            } catch (Exception ignored) {}
        }
    }

    int getSyncCount() {
        return ntpSyncCount.get();
    }

    /** Binds the ephemeral timing socket, starts the NTP daemon and returns the local timing port. */
    int start(ProbeSession.Log log) {
        return start(log, null, 0);
    }

    /** Binds the ephemeral timing socket, starts NTP responder and active client prober, and returns local timing port. */
    int start(ProbeSession.Log log, String defaultPeerHost, int defaultPeerPort) {
        return start(log, defaultPeerHost, defaultPeerPort, null);
    }

    /** Binds the ephemeral timing socket (optionally to non-loopback {@code localIp}), starts NTP responder and prober. */
    int start(ProbeSession.Log log, String defaultPeerHost, int defaultPeerPort, String localIp) {
        int localTimingPort = 50003;
        try {
            java.net.InetAddress bindAddr = RtspRunState.parseNonLoopbackIpv4(localIp);
            if (bindAddr != null) {
                try {
                    timingSocket = new java.net.DatagramSocket(new java.net.InetSocketAddress(bindAddr, 0));
                } catch (Exception bindErr) {
                    timingSocket = new java.net.DatagramSocket();
                }
            } else {
                timingSocket = new java.net.DatagramSocket();
            }
            timingSocket.setSoTimeout(1000);
            try { timingSocket.setTrafficClass(0xC0); } catch (Exception ignored) {}
            localTimingPort = timingSocket.getLocalPort();
            if (defaultPeerHost != null && !defaultPeerHost.trim().isEmpty() && defaultPeerPort > 0) {
                setPeerTimingEndpoint(defaultPeerHost, defaultPeerPort);
            }
            ntpRunning.set(true);
            final java.net.DatagramSocket fTimingSocket = timingSocket;

            Thread ntpThread = new Thread(() -> {
                byte[] buf = new byte[256];
                int unknownLogged = 0;
                java.net.DatagramPacket packet = new java.net.DatagramPacket(buf, buf.length);
                while (ntpRunning.get() && !fTimingSocket.isClosed()) {
                    try {
                        fTimingSocket.receive(packet);
                        long rxNtp64 = currentMonotonicNtp64();
                        int len = packet.getLength();
                        byte[] data = packet.getData();
                        String fromAddr = packet.getAddress().getHostAddress() + ":" + packet.getPort();
                        if (len >= 32) {
                            int b0 = data[0] & 0xFF;
                            int b1 = data[1] & 0xFF;
                            int mode = b0 & 0x07;
                            boolean isAirPlayRtpTiming = (b0 & 0xC0) == 0x80 && (b1 == 0xD2 || b1 == 0xD3);
                            boolean isLegacy32Timing = (len == 32 && mode == 0 && b1 != 0xD3);

                            if ((isAirPlayRtpTiming && b1 == 0xD2) || isLegacy32Timing) {
                                // Apple AirPlay 32-byte RTCP Timing Request (0x80 0xD2) -> Reply (0x80 0xD3)
                                byte[] resp = new byte[32];
                                resp[0] = (byte) 0x80;
                                resp[1] = (byte) 0xD3;
                                resp[2] = 0x00;
                                resp[3] = 0x07;
                                System.arraycopy(data, 24, resp, 8, 8); // Originate/Reference Timestamp = incoming Transmit Time
                                writeNtpTimestamp64(resp, 16, rxNtp64);
                                writeNtpTimestamp64(resp, 24, currentMonotonicNtp64());
                                java.net.DatagramPacket outPkt = new java.net.DatagramPacket(resp, resp.length, packet.getAddress(), packet.getPort());
                                fTimingSocket.send(outPkt);
                                int sc = ntpSyncCount.incrementAndGet();
                                if (sc <= 3 || sc % 50 == 0) {
                                    log.event("RTSP_TIMING_NTP_SYNC", "已响应车机 AirPlay RTCP Timing 对钟包 (0xD2->0xD3): from=" + fromAddr + " count=" + sc + " len=" + len);
                                }
                            } else if (isAirPlayRtpTiming && b1 == 0xD3) {
                                int sc = ntpSyncCount.incrementAndGet();
                                if (sc <= 3 || sc % 50 == 0) {
                                    log.event("RTSP_TIMING_NTP_SYNC", "已收到车机 AirPlay RTCP Timing 响应 (0xD3): from=" + fromAddr + " count=" + sc + " len=" + len);
                                }
                            } else if (mode == 3 && len >= 48) {
                                // Mode 3 Client Request from car -> respond with Mode 4 Server Reply
                                byte[] resp = new byte[len];
                                System.arraycopy(data, 0, resp, 0, len);
                                resp[0] = (byte) ((resp[0] & 0x38) | 0x04); // Mode 4 (Server)
                                resp[1] = 0x01; // Stratum 1
                                System.arraycopy(data, 40, resp, 24, 8); // Originate Timestamp = Client Transmit
                                writeNtpTimestamp64(resp, 32, rxNtp64);
                                writeNtpTimestamp64(resp, 40, currentMonotonicNtp64());
                                java.net.DatagramPacket outPkt = new java.net.DatagramPacket(resp, resp.length, packet.getAddress(), packet.getPort());
                                fTimingSocket.send(outPkt);
                                int sc = ntpSyncCount.incrementAndGet();
                                if (sc <= 3 || sc % 50 == 0) {
                                    log.event("RTSP_TIMING_NTP_SYNC", "已响应车机 NTP 授时对钟包 (Mode 4 Server): from=" + fromAddr + " count=" + sc + " len=" + len);
                                }
                            } else if (mode == 4) {
                                // Mode 4 Server Reply from car in response to a Mode 3 client probe
                                int sc = ntpSyncCount.incrementAndGet();
                                if (sc <= 3 || sc % 50 == 0) {
                                    log.event("RTSP_TIMING_NTP_SYNC", "已收到车机 NTP 授时对钟包 (Mode 4 Server): from=" + fromAddr + " count=" + sc + " len=" + len);
                                }
                            } else if (unknownLogged < 5) {
                                unknownLogged++;
                                log.event("RTSP_TIMING_UNKNOWN_PACKET", "收到未识别定时端口数据包: from=" + fromAddr + " len=" + len + " hdr=" + formatHeaderTag(data, len));
                            }
                        } else if (len >= 8 && unknownLogged < 5) {
                            unknownLogged++;
                            log.event("RTSP_TIMING_UNKNOWN_PACKET", "收到短定时端口数据包: from=" + fromAddr + " len=" + len + " hdr=" + formatHeaderTag(data, len));
                        }
                    } catch (java.net.SocketTimeoutException ignored) {
                        // normal periodic check
                    } catch (Exception e) {
                        if (ntpRunning.get() && !fTimingSocket.isClosed()) {
                            log.event("RTSP_TIMING_NTP_WARN", "exception=" + e.getClass().getSimpleName());
                        }
                        break;
                    }
                }
            }, "NTP-Timing-Responder");
            ntpThread.setDaemon(true);
            ntpThread.start();

            // Active 32-byte AirPlay RTCP Timing (0x80 0xD2) prober thread to awaken car's timing engine
            Thread proberThread = new Thread(() -> {
                while (ntpRunning.get() && !fTimingSocket.isClosed()) {
                    try {
                        java.net.InetSocketAddress peer = peerEndpoint.get();
                        if (peer != null) {
                            byte[] probe = buildAirPlayTimingRequestPacket();
                            java.net.DatagramPacket outPkt = new java.net.DatagramPacket(probe, probe.length, peer.getAddress(), peer.getPort());
                            fTimingSocket.send(outPkt);
                        }
                    } catch (Exception ignored) {}
                    try {
                        int interval = ntpSyncCount.get() >= 10 ? 2000 : 800;
                        Thread.sleep(interval);
                    } catch (InterruptedException e) {
                        break;
                    }
                }
            }, "NTP-Timing-Prober");
            proberThread.setDaemon(true);
            proberThread.start();

            log.event("RTSP_TIMING_SOCKET_INIT", "timingSocket init succ, socket port:" + localTimingPort + (defaultPeerHost != null ? " peer=" + defaultPeerHost + ":" + defaultPeerPort : ""));
        } catch (Exception e) {
            log.event("RTSP_TIMING_SOCKET_WARN", "fallback_port=50003 exception=" + e.getClass().getSimpleName());
        }
        return localTimingPort;
    }

    /**
     * Builds a standard 32-byte AirPlay RTCP Timing Request packet (0x80 0xD2, PT=210).
     */
    public static byte[] buildAirPlayTimingRequestPacket() {
        byte[] pkt = new byte[32];
        pkt[0] = (byte) 0x80; // V=2, P=0, RC=0
        pkt[1] = (byte) 0xD2; // PT=210 (Timing Request)
        pkt[2] = 0x00;
        pkt[3] = 0x07; // 7 32-bit words following header (= 32 bytes total)
        writeNtpTimestamp64(pkt, 24, currentMonotonicNtp64());
        return pkt;
    }

    /**
     * Builds a standard 48-byte NTP Mode 3 (Client) probe packet.
     * LI=0, VN=4, Mode=3, Stratum=0, Transmit Timestamp = current NTP time.
     */
    public static byte[] buildClientProbePacket() {
        byte[] pkt = new byte[48];
        pkt[0] = 0x23; // LI=0, VN=4, Mode=3 (Client)
        pkt[1] = 0x00; // Stratum 0
        pkt[2] = 0x06; // Poll interval
        pkt[3] = (byte) 0xEC; // Precision (-20)
        writeNtpTimestamp64(pkt, 40, currentMonotonicNtp64());
        return pkt;
    }

    private static void writeNtpTimestamp64(byte[] buf, int offset, long ntpTime) {
        for (int i = 0; i < 8; i++) {
            buf[offset + i] = (byte) ((ntpTime >> ((7 - i) * 8)) & 0xFF);
        }
    }

    private static String formatHeaderTag(byte[] data, int len) {
        if (data == null || len < 2) {
            return "short";
        }
        return String.format(java.util.Locale.ROOT, "%02X_%02X", data[0] & 0xFF, data[1] & 0xFF);
    }

    /** Stops the NTP daemon and releases the timing socket. */
    void stop() {
        if (ntpRunning != null) {
            ntpRunning.set(false);
        }
        if (timingSocket != null) {
            try { timingSocket.close(); } catch (Exception ignored) {}
        }
    }
}
