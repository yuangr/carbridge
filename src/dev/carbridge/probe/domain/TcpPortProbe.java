// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;

/**
 * Minimal TCP connect scan used to find out whether the head unit exposes a listener for the video
 * channel.
 *
 * <p>Evidence from the device rounds so far: a scan taken before the session starts finds only the
 * RTSP port open, and the head unit never returns a {@code dataPort} in the stream SETUP response.
 * If it opens a video listener only after it grants the screen to the sender, the pre-session scan
 * cannot see it. This probe is therefore run again inside the grant window.
 *
 * <p>Pure Java, no Android dependency: unit tests point it at a local {@link java.net.ServerSocket}.
 */
public final class TcpPortProbe {

    /** Per-port connect timeout for the post-grant scan. */
    public static final int DEFAULT_TIMEOUT_MS = 300;

    /**
     * Ports probed after the screen grant: the RTSP/control port, the AirPlay timing and event
     * ports seen in past rounds, the video fallback port, and the common mirroring ports.
     */
    public static final int[] GRANT_PORTS = new int[] { 7000, 7001, 7100, 6030, 6040, 6200, 5001, 6020 };

    /**
     * Probes each port with a TCP connect.
     *
     * @return ports that accepted the connection, in the order given
     */
    public static List<Integer> scan(String host, int[] ports, int timeoutMs) {
        List<Integer> open = new ArrayList<>();
        if (host == null || ports == null) return open;
        int timeout = timeoutMs > 0 ? timeoutMs : DEFAULT_TIMEOUT_MS;
        for (int port : ports) {
            if (port <= 0 || port > 65535) continue;
            Socket socket = new Socket();
            try {
                socket.connect(new InetSocketAddress(host, port), timeout);
                open.add(port);
            } catch (IOException ignored) {
                // Closed, filtered or timed out; nothing to record.
            } catch (RuntimeException ignored) {
                // Illegal port or resolver failure; keep the scan going.
            } finally {
                try { socket.close(); } catch (IOException ignored) {}
            }
        }
        return open;
    }

    private TcpPortProbe() {}
}
