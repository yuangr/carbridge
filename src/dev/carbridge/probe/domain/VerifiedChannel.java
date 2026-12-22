// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

/**
 * Bluetooth address validation and suffix matching helpers.
 * Keeps legacy {@link #CHANNEL} / {@link #PEER_SUFFIX} constants for backward-compatible
 * BMW MGU-48 fast-wakeup tests, while new callers should prefer dynamic profile/suffix matching.
 */
public final class VerifiedChannel {
    public static final int CHANNEL=4;
    public static final String PEER_SUFFIX="62:36";
    private VerifiedChannel(){}

    public static boolean isValidBluetoothAddress(String address){
        return address!=null && address.matches("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}");
    }

    public static boolean matchesSuffix(String address, String suffix){
        if(!isValidBluetoothAddress(address) || suffix==null || suffix.isEmpty() || suffix.length()>address.length()){
            return false;
        }
        return address.regionMatches(true, address.length()-suffix.length(), suffix, 0, suffix.length());
    }

    public static boolean matches(String address){
        return matchesSuffix(address, PEER_SUFFIX);
    }
}
