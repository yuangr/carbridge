// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pure-Java {@code 0x4E0C} device UUID coordinator keeping Bluetooth and Wi-Fi iAP2 transports
 * aligned on the same UUID per vehicle slot, retaining the value across short disconnects
 * ({@code < 60s}) while keeping the verified {@code "default"} slot on
 * {@link PairingProbe#DEFAULT_PERSISTENT_PAIRING_ID}.
 */
public final class DeviceUuidSession {

    public static final long RETAIN_WINDOW_MS = 60_000L;

    private static final class Entry {
        final String uuid;
        long disconnectedAtMs;

        Entry(String uuid, long disconnectedAtMs) {
            this.uuid = uuid;
            this.disconnectedAtMs = disconnectedAtMs;
        }
    }

    private static final Map<String, Entry> ENTRIES = new ConcurrentHashMap<>();

    private DeviceUuidSession() {}

    /** Resolves and caches the active {@code 0x4E0C} UUID for {@code slot} at wall/monotonic {@code nowMs}. */
    public static synchronized String resolveForSlot(String slot, String persistentPairingId) {
        return resolveForSlot(slot, persistentPairingId, System.currentTimeMillis());
    }

    public static synchronized String resolveForSlot(String slot, String persistentPairingId, long nowMs) {
        String cleanSlot = (slot == null || slot.trim().isEmpty())
            ? "default"
            : slot.trim().toLowerCase(Locale.ROOT);
        if ("default".equals(cleanSlot)) {
            return PairingProbe.DEFAULT_PERSISTENT_PAIRING_ID;
        }
        if (persistentPairingId != null && !persistentPairingId.trim().isEmpty()) {
            String trimmed = persistentPairingId.trim();
            ENTRIES.put(cleanSlot, new Entry(trimmed, 0L));
            return trimmed;
        }
        Entry cur = ENTRIES.get(cleanSlot);
        if (cur != null && (cur.disconnectedAtMs <= 0L || (nowMs - cur.disconnectedAtMs) < RETAIN_WINDOW_MS)) {
            cur.disconnectedAtMs = 0L;
            return cur.uuid;
        }
        String fresh = UUID.randomUUID().toString().toUpperCase(Locale.ROOT);
        ENTRIES.put(cleanSlot, new Entry(fresh, 0L));
        return fresh;
    }

    /** Marks the last transport link for {@code slot} as disconnected so the 60s retention window begins. */
    public static synchronized void markDisconnected(String slot, long nowMs) {
        if (slot == null || slot.trim().isEmpty()) return;
        String cleanSlot = slot.trim().toLowerCase(Locale.ROOT);
        if ("default".equals(cleanSlot)) return;
        Entry cur = ENTRIES.get(cleanSlot);
        if (cur != null) {
            cur.disconnectedAtMs = nowMs;
        }
    }

    /** Clears cached dynamic UUID entries (intended for unit tests). */
    public static synchronized void resetForTests() {
        ENTRIES.clear();
    }
}
