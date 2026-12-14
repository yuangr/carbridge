// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.content.Context;
import android.util.AtomicFile;
import dev.carbridge.probe.domain.HapPairingStore;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import org.json.JSONObject;

/**
 * App-private JSON persistence for HAP Pair-Setup long-term credentials using Android AtomicFile.
 */
public final class FileHapPairingStore implements HapPairingStore {
    private static final String DEFAULT_FILE_NAME = "hap_pairing_store.json";
    private final File file;

    public FileHapPairingStore(Context context) {
        this(context, "default");
    }

    public FileHapPairingStore(Context context, String slot) {
        this.file = context != null ? new File(context.getFilesDir(), resolveSlotFileName(slot)) : null;
    }

    public static String resolveSlotFileName(String slot) {
        if (slot == null) {
            return DEFAULT_FILE_NAME;
        }
        String trimmed = slot.trim().toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty() || "default".equals(trimmed)) {
            return DEFAULT_FILE_NAME;
        }
        StringBuilder safe = new StringBuilder(trimmed.length());
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-') {
                safe.append(c);
            }
        }
        if (safe.length() == 0) {
            return DEFAULT_FILE_NAME;
        }
        return "hap_pairing_store_" + safe + ".json";
    }

    @Override
    public synchronized Credential load() {
        if (file == null || !file.exists()) {
            return null;
        }
        try {
            byte[] raw = new AtomicFile(file).readFully();
            JSONObject json = new JSONObject(new String(raw, StandardCharsets.UTF_8));
            String clientId = json.optString("client_pairing_id", "");
            byte[] seed = fromHex(json.optString("client_ed_seed_hex", ""));
            String accId = json.optString("accessory_id", "");
            String accLtpkHex = json.optString("accessory_ltpk_hex", "");
            byte[] accLtpk = accLtpkHex.isEmpty() ? null : fromHex(accLtpkHex);
            int hkp = json.optInt("preferred_hkp", 3);
            if (clientId.isEmpty() || seed == null || seed.length != 32) {
                return null;
            }
            if (!accLtpkHex.isEmpty() && (accLtpk == null || accLtpk.length != 32)) {
                return null;
            }
            return new Credential(clientId, seed, accId.isEmpty() ? null : accId, accLtpk, hkp);
        } catch (Throwable ignored) {
            return null;
        }
    }

    @Override
    public synchronized void save(Credential credential) {
        if (file == null || credential == null) {
            return;
        }
        AtomicFile atomic = new AtomicFile(file);
        FileOutputStream fos = null;
        try {
            JSONObject json = new JSONObject();
            json.put("schema_version", 1);
            json.put("client_pairing_id", credential.clientPairingId);
            json.put("client_ed_seed_hex", toHex(credential.getClientEdSeedCopy()));
            if (credential.accessoryId != null) {
                json.put("accessory_id", credential.accessoryId);
            }
            byte[] ltpk = credential.getAccessoryLtpkCopy();
            if (ltpk != null) {
                json.put("accessory_ltpk_hex", toHex(ltpk));
            }
            json.put("preferred_hkp", credential.preferredHkp);
            fos = atomic.startWrite();
            fos.write(json.toString(2).getBytes(StandardCharsets.UTF_8));
            atomic.finishWrite(fos);
        } catch (Throwable ignored) {
            if (fos != null) {
                atomic.failWrite(fos);
            }
        }
    }

    @Override
    public synchronized void clear() {
        if (file == null) {
            return;
        }
        try {
            new AtomicFile(file).delete();
        } catch (Throwable ignored) {}
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
        }
        return sb.toString();
    }

    private static byte[] fromHex(String hex) {
        if (hex == null || (hex.length() & 1) != 0 || hex.isEmpty()) {
            return null;
        }
        int len = hex.length() / 2;
        byte[] out = new byte[len];
        for (int i = 0; i < len; i++) {
            int hi = Character.digit(hex.charAt(i * 2), 16);
            int lo = Character.digit(hex.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) return null;
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }
}
