// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Framework-free domain logic for resolving target head unit host and port candidates.
 * Prioritizes BMW MGU22 standard IP (172.16.222.97) when BMW hotspot or subnet is detected,
 * while supporting mDNS-discovered endpoints and multi-brand fallback AirPlay ports.
 */
public final class TargetHostSelector {
    public static final String BMW_HEAD_UNIT_IP = "172.16.222.97";
    public static final String BMW_DEFAULT_SUBNET_PREFIX = "172.16.222.";
    public static final String DEFAULT_ROUTER_IP = "192.168.1.1";
    public static final String CARLINKIT_DEFAULT_IP = "192.168.50.2";

    public static final class EndpointCandidate {
        public final String host;
        public final int port;
        public final String source;

        public EndpointCandidate(String host, int port, String source) {
            this.host = host;
            this.port = port;
            this.source = source != null ? source : "fallback";
        }

        public String key() {
            return host + ":" + port;
        }

        @Override
        public String toString() {
            return host + ":" + port + "(" + source + ")";
        }
    }

    private static final String[] CAR_HOTSPOT_KEYWORDS = new String[] {
        "DIRECT-", "CARPLAY", "BMW", "MINI", "AUDI", "MMI", "MIB", "VW", "PORSCHE",
        "MBUX", "MERCEDES", "MB_", "CADILLAC", "BUICK", "CHEVROLET", "TOYOTA", "LEXUS",
        "HONDA", "ACURA", "SYNC", "LINCOLN", "FORD", "CITROEN", "PEUGEOT",
        "AUTOKIT", "CARLINKIT", "CP-", "SMARTBOX", "CHIGEE", "CARPURIDE"
    };

    public static boolean isBmwHotspot(String ssid, String localIp, String gatewayIp) {
        if (ssid != null) {
            String upper = ssid.toUpperCase(Locale.ROOT);
            if (upper.startsWith("DIRECT-BMW") || upper.contains("BMW")) {
                return true;
            }
        }
        if (gatewayIp != null && gatewayIp.startsWith("172.16.")) {
            return true;
        }
        if (localIp != null && localIp.startsWith("172.16.")) {
            return true;
        }
        return false;
    }

    /**
     * Checks whether the currently attached Wi-Fi looks like a wireless CarPlay headunit AP
     * (BMW hotspot, saved vehicle SSID, or known multi-brand headunit hotspot prefix/subnet).
     */
    public static boolean isLikelyCarHotspot(String ssid, String localIp, String gatewayIp, String savedCarSsid) {
        if (isBmwHotspot(ssid, localIp, gatewayIp)) {
            return true;
        }
        if (ssid != null && savedCarSsid != null && !savedCarSsid.trim().isEmpty()
                && ssid.trim().equalsIgnoreCase(savedCarSsid.trim())) {
            return true;
        }
        if (ssid != null) {
            String upper = ssid.trim().toUpperCase(Locale.ROOT);
            for (String kw : CAR_HOTSPOT_KEYWORDS) {
                if (upper.contains(kw)) {
                    return true;
                }
            }
        }
        if (CARLINKIT_DEFAULT_IP.equals(gatewayIp)
                || (localIp != null && localIp.startsWith("192.168.50."))) {
            return true;
        }
        return false;
    }

    public static List<String> resolveCandidates(String hostOverride, boolean isBmw, String localIp, String gatewayIp) {
        if (hostOverride != null && !hostOverride.trim().isEmpty()) {
            return Collections.singletonList(hostOverride.trim());
        }
        Set<String> candidates = new LinkedHashSet<>();
        boolean isBmwSubnet = isBmw
            || (localIp != null && localIp.startsWith(BMW_DEFAULT_SUBNET_PREFIX))
            || (gatewayIp != null && gatewayIp.startsWith(BMW_DEFAULT_SUBNET_PREFIX));

        if (isBmwSubnet) {
            candidates.add(BMW_HEAD_UNIT_IP);
            if (gatewayIp != null && !gatewayIp.equals("无") && !gatewayIp.isEmpty() && !gatewayIp.equals(BMW_HEAD_UNIT_IP)) {
                candidates.add(gatewayIp);
            }
            candidates.add(DEFAULT_ROUTER_IP);
            candidates.add(CARLINKIT_DEFAULT_IP);
        } else {
            if (gatewayIp != null && !gatewayIp.equals("无") && !gatewayIp.isEmpty()) {
                candidates.add(gatewayIp);
            }
            candidates.add(BMW_HEAD_UNIT_IP);
            candidates.add(DEFAULT_ROUTER_IP);
            candidates.add(CARLINKIT_DEFAULT_IP);
        }
        return new ArrayList<>(candidates);
    }

    /**
     * Builds deduplicated (host, port) connection candidates.
     * Priority:
     * 1. Explicit hostOverride (single host:defaultPort)
     * 2. Live mDNS-discovered AirPlay/CarPlay endpoint (host:port) when available
     * 3. Primary port (defaultPort) across all resolved host candidates
     * 4. Additional profile fallback ports across primary host candidates (capped for fast failover)
     */
    public static List<EndpointCandidate> buildEndpointCandidates(
            String hostOverride,
            int defaultPort,
            List<String> hostCandidates,
            String discoveredHost,
            int discoveredPort,
            HeadunitProfileRegistry.HeadunitProfile profile) {
        int effDefaultPort = (defaultPort > 0 && defaultPort <= 65535) ? defaultPort : 7000;
        List<EndpointCandidate> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();

        if (hostOverride != null && !hostOverride.trim().isEmpty()) {
            addUnique(out, seen, hostOverride.trim(), effDefaultPort, "override");
            return out;
        }

        if (discoveredHost != null && !discoveredHost.trim().isEmpty()
                && discoveredPort > 0 && discoveredPort <= 65535) {
            addUnique(out, seen, discoveredHost.trim(), discoveredPort, "mdns");
        }

        List<String> hosts = hostCandidates != null ? hostCandidates : Collections.emptyList();
        List<Integer> ports = new ArrayList<>();
        ports.add(effDefaultPort);
        if (profile != null && profile.fallbackAirplayPorts != null) {
            for (Integer p : profile.fallbackAirplayPorts) {
                if (p != null && p > 0 && p <= 65535 && !ports.contains(p)) {
                    ports.add(p);
                }
            }
        }

        // First try primary port across all candidate hosts (keeps BMW 172.16.222.97:7000 strictly #1)
        for (String h : hosts) {
            if (h != null && !h.trim().isEmpty()) {
                addUnique(out, seen, h.trim(), effDefaultPort, "host_primary");
            }
        }

        // Then try extra profile fallback ports on top 2 hosts (e.g., gateway + mDNS host)
        if (ports.size() > 1) {
            List<String> altHosts = new ArrayList<>();
            if (discoveredHost != null && !discoveredHost.trim().isEmpty()) {
                altHosts.add(discoveredHost.trim());
            }
            for (String h : hosts) {
                if (h != null && !h.trim().isEmpty() && !altHosts.contains(h.trim()) && altHosts.size() < 2) {
                    altHosts.add(h.trim());
                }
            }
            for (int pi = 1; pi < ports.size(); pi++) {
                int p = ports.get(pi);
                for (String h : altHosts) {
                    addUnique(out, seen, h, p, "profile_port_fallback");
                }
            }
        }

        return out;
    }

    /**
     * Returns true when a late mDNS + multi-port discovery pass should run after all primary
     * candidates failed with {@code RTSP_CONNECT_FAILED} (e.g. a BMW iDrive 9 head unit whose
     * Bluetooth name matched {@code bmw_mgu} with {@code preferMdnsAirplay=false}).
     */
    public static boolean shouldRunLateMdnsFallback(
            boolean loopbackOverride,
            String hostOverride,
            boolean alreadyTriedMdns,
            String lastError) {
        return !loopbackOverride
            && (hostOverride == null || hostOverride.trim().isEmpty())
            && !alreadyTriedMdns
            && "RTSP_CONNECT_FAILED".equals(lastError);
    }

    /**
     * Builds deduplicated late-fallback candidates prioritizing any newly discovered mDNS endpoint
     * followed by {@code [7000, 7001, 7100]} on top hosts, skipping pairs already attempted.
     */
    public static List<EndpointCandidate> buildLateFallbackCandidates(
            List<String> hostCandidates,
            String mdnsHost,
            int mdnsPort,
            List<EndpointCandidate> alreadyTried) {
        List<EndpointCandidate> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        if (alreadyTried != null) {
            for (EndpointCandidate prev : alreadyTried) {
                if (prev != null) seen.add(prev.key());
            }
        }
        if (mdnsHost != null && !mdnsHost.trim().isEmpty()
                && mdnsPort > 0 && mdnsPort <= 65535) {
            addUnique(out, seen, mdnsHost.trim(), mdnsPort, "late_mdns");
        }
        int[] extraPorts = new int[] { 7000, 7001, 7100 };
        List<String> hosts = new ArrayList<>();
        if (mdnsHost != null && !mdnsHost.trim().isEmpty()) {
            hosts.add(mdnsHost.trim());
        }
        if (hostCandidates != null) {
            for (String h : hostCandidates) {
                if (h != null && !h.trim().isEmpty() && !hosts.contains(h.trim()) && hosts.size() < 2) {
                    hosts.add(h.trim());
                }
            }
        }
        for (int p : extraPorts) {
            for (String h : hosts) {
                addUnique(out, seen, h, p, "late_port_fallback");
            }
        }
        return out;
    }

    private static void addUnique(
            List<EndpointCandidate> out,
            Set<String> seen,
            String host,
            int port,
            String source) {
        String key = host + ":" + port;
        if (seen.add(key)) {
            out.add(new EndpointCandidate(host, port, source));
        }
    }

    private TargetHostSelector() {}
}
