// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

/** One vehicle's observed SDP parameter; never a channel range or universal CarPlay port. */
public final class VerifiedChannel {
    public static final int CHANNEL=4;
    public static final String PEER_SUFFIX="62:36";
    private VerifiedChannel(){}
    public static boolean matches(String address){
        return address!=null && address.matches("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}")
            && address.regionMatches(true,address.length()-5,PEER_SUFFIX,0,5);
    }
}
