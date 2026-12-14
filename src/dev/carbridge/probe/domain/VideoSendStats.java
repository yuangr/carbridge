// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

/**
 * Counters for AirPlay video packet dispatch.
 *
 * <p>{@link H264VideoStreamer#sendPacket} used to swallow transport failures, so an
 * "injected" log line never proved that a datagram actually left the device. Every dispatch
 * attempt now lands in one of three buckets per transport (sent / failed / unavailable) so a
 * device log can distinguish "we tried and the socket rejected it" from "we sent it".
 *
 * <p>Only exception class names are recorded, never exception messages or packet payloads.
 */
public final class VideoSendStats {

    private static long udpSent;
    private static long udpFailed;
    private static long udpUnavailable;
    private static long tcpSent;
    private static long tcpFailed;
    private static long tcpUnavailable;
    private static long udpBytes;
    private static long maxUdpPayload;
    private static long fragmentedPackets;
    private static long tcpBytes;
    private static long maxTcpPayload;
    private static long maxTcpWriteMs;
    private static String lastUdpError = "none";
    private static String lastTcpError = "none";

    /** Clears every counter and the recorded error classes. */
    public static synchronized void reset() {
        udpSent = 0L;
        udpFailed = 0L;
        udpUnavailable = 0L;
        tcpSent = 0L;
        tcpFailed = 0L;
        tcpUnavailable = 0L;
        udpBytes = 0L;
        maxUdpPayload = 0L;
        fragmentedPackets = 0L;
        tcpBytes = 0L;
        maxTcpPayload = 0L;
        maxTcpWriteMs = 0L;
        lastUdpError = "none";
        lastTcpError = "none";
    }

    static synchronized void onUdpSent(int payloadBytes) {
        udpSent++;
        if (payloadBytes > 0) {
            udpBytes += payloadBytes;
            if (payloadBytes > maxUdpPayload) maxUdpPayload = payloadBytes;
        }
    }

    /**
     * Counts extra datagrams produced by splitting one NAL unit.
     *
     * <p>The payload sizes matter because the source path used to send every encoded NAL unit as a
     * single datagram regardless of size, so a complex frame could leave as a multi-kilobyte
     * datagram that a constrained receiver drops.
     */
    static synchronized void onFragmented(int extraDatagrams) {
        if (extraDatagrams > 0) fragmentedPackets += extraDatagrams;
    }

    static synchronized void onUdpUnavailable() {
        udpUnavailable++;
    }

    static synchronized void onUdpFailed(String errorClass) {
        udpFailed++;
        lastUdpError = (errorClass == null || errorClass.isEmpty()) ? "unknown" : errorClass;
    }

    static synchronized void onTcpSent() {
        tcpSent++;
    }

    static synchronized void onTcpSent(int payloadBytes, long writeMs) {
        tcpSent++;
        if (payloadBytes > 0) {
            tcpBytes += payloadBytes;
            if (payloadBytes > maxTcpPayload) maxTcpPayload = payloadBytes;
        }
        if (writeMs > maxTcpWriteMs) {
            maxTcpWriteMs = writeMs;
        }
    }

    static synchronized void onTcpUnavailable() {
        tcpUnavailable++;
    }

    static synchronized void onTcpFailed(String errorClass) {
        tcpFailed++;
        lastTcpError = (errorClass == null || errorClass.isEmpty()) ? "unknown" : errorClass;
    }

    public static synchronized long getUdpSent() { return udpSent; }
    public static synchronized long getUdpFailed() { return udpFailed; }
    public static synchronized long getUdpUnavailable() { return udpUnavailable; }
    public static synchronized long getTcpSent() { return tcpSent; }
    public static synchronized long getTcpFailed() { return tcpFailed; }
    public static synchronized long getTcpUnavailable() { return tcpUnavailable; }

    /** Total payload bytes handed to the UDP socket (video payload, not the 128-byte header). */
    public static synchronized long getUdpBytes() { return udpBytes; }

    /** Largest single payload handed to the UDP socket, header excluded. */
    public static synchronized long getMaxUdpPayload() { return maxUdpPayload; }

    /** Extra datagrams produced by splitting oversized NAL units. */
    public static synchronized long getFragmentedPackets() { return fragmentedPackets; }
    public static synchronized long getTcpBytes() { return tcpBytes; }
    public static synchronized long getMaxTcpPayload() { return maxTcpPayload; }
    public static synchronized long getMaxTcpWriteMs() { return maxTcpWriteMs; }
    public static synchronized String getLastUdpError() { return lastUdpError; }
    public static synchronized String getLastTcpError() { return lastTcpError; }

    /** True when at least one packet left the device on either transport. */
    public static synchronized boolean anySent() {
        return udpSent > 0L || tcpSent > 0L;
    }

    /** Compact one-line summary for device logs. */
    public static synchronized String summary() {
        return "udpSent=" + udpSent + " udpFailed=" + udpFailed + " udpUnavailable=" + udpUnavailable
            + " udpBytes=" + udpBytes + " maxPayload=" + maxUdpPayload + " fragmented=" + fragmentedPackets
            + " tcpSent=" + tcpSent + " tcpFailed=" + tcpFailed + " tcpUnavailable=" + tcpUnavailable
            + " tcpBytes=" + tcpBytes + " maxTcpPayload=" + maxTcpPayload + " maxTcpWriteMs=" + maxTcpWriteMs
            + " lastUdpError=" + lastUdpError + " lastTcpError=" + lastTcpError;
    }

    private VideoSendStats() {}
}
