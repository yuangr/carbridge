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
 * Framework-free domain logic for resolving target head unit host candidates.
 * Prioritizes BMW MGU22 standard IP (172.16.222.97) when BMW hotspot or subnet is detected.
 */
public final class TargetHostSelector {
    public static final String BMW_HEAD_UNIT_IP = "172.16.222.97";
    public static final String BMW_DEFAULT_SUBNET_PREFIX = "172.16.222.";
    public static final String DEFAULT_ROUTER_IP = "192.168.1.1";
    public static final String CARLINKIT_DEFAULT_IP = "192.168.50.2";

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

    private TargetHostSelector() {}
}
