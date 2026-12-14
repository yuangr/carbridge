// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure Java persistence abstraction for Apple HAP long-term pairing credentials
 * (controller Ed25519 seed/ID paired via /pair-setup M5/M6 and accessory Ed25519 LTPK).
 */
public interface HapPairingStore {

    final class Credential {
        public final String clientPairingId;
        public final byte[] clientEdSeed;
        public final byte[] clientEdPub;
        public final String accessoryId;
        public final byte[] accessoryLtpk;
        public final int preferredHkp;

        public Credential(
                String clientPairingId,
                byte[] clientEdSeed,
                String accessoryId,
                byte[] accessoryLtpk,
                int preferredHkp) {
            if (clientPairingId == null || clientPairingId.trim().isEmpty()) {
                throw new IllegalArgumentException("clientPairingId must be non-empty");
            }
            if (clientEdSeed == null || clientEdSeed.length != 32) {
                throw new IllegalArgumentException("clientEdSeed must be 32 bytes");
            }
            if (accessoryLtpk != null && accessoryLtpk.length != 32) {
                throw new IllegalArgumentException("accessoryLtpk must be null or 32 bytes");
            }
            this.clientPairingId = clientPairingId.trim();
            this.clientEdSeed = clientEdSeed.clone();
            this.clientEdPub = HapCrypto.ed25519GetPublicKey(this.clientEdSeed);
            this.accessoryId = (accessoryId != null && !accessoryId.trim().isEmpty()) ? accessoryId.trim() : null;
            this.accessoryLtpk = accessoryLtpk != null ? accessoryLtpk.clone() : null;
            this.preferredHkp = preferredHkp > 0 ? preferredHkp : 3;
        }

        public byte[] getClientEdSeedCopy() {
            return clientEdSeed.clone();
        }

        public byte[] getClientEdPubCopy() {
            return clientEdPub.clone();
        }

        public byte[] getAccessoryLtpkCopy() {
            return accessoryLtpk != null ? accessoryLtpk.clone() : null;
        }

        /** Privacy-safe summary omitting all key/seed material and masking accessory identifiers. */
        public String safeSummary() {
            return "clientId=" + clientPairingId
                + " accessoryId=" + (accessoryId != null ? InfoDescriptorParser.maskDeviceId(accessoryId) : "none")
                + " hasAccessoryLtpk=" + (accessoryLtpk != null)
                + " hkp=" + preferredHkp;
        }
    }

    Credential load();

    void save(Credential credential);

    void clear();

    static HapPairingStore inMemory() {
        return new HapPairingStore() {
            private final AtomicReference<Credential> ref = new AtomicReference<>(null);

            @Override
            public Credential load() {
                return ref.get();
            }

            @Override
            public void save(Credential credential) {
                ref.set(credential);
            }

            @Override
            public void clear() {
                ref.set(null);
            }
        };
    }
}
