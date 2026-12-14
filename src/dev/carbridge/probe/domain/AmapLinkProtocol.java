// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure Java protocol codec for real {@code com.autonavi.minimap} {@code AmapLinkService} AIDL
 * callbacks: multi-chunk Base64 reassembly, {@code LinkEnvelope} AES-GCM decryption, and
 * {@code bizType == 113} item extraction without {@code org.json} or {@code android.*} dependencies.
 */
public final class AmapLinkProtocol {

    public static final int BIZ_TYPE_NAVIGATION = 113;
    public static final int MAX_PAYLOAD_BYTES = 4 * 1024 * 1024;
    public static final int MAX_CHUNKS = 1024;
    public static final int MAX_ID_BYTES = 65536;
    public static final int MAX_ITEMS_PER_CALLBACK = 64;

    public static final class NavItem {
        public final int type;
        public final String dataJson;

        public NavItem(int type, String dataJson) {
            this.type = type;
            this.dataJson = dataJson != null ? dataJson : "";
        }
    }

    private AmapLinkProtocol() {}

    /** Decodes an optional {@code LinkEnvelope} AES-GCM frame, or returns plaintext JSON unchanged. */
    public static String decodeEnvelope(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_PAYLOAD_BYTES * 2) {
            return null;
        }
        String content = trimmed;
        if (trimmed.startsWith("{")) {
            if (!extractJsonBoolean(trimmed, "encrypted", false)) {
                return trimmed;
            }
            content = extractJsonString(trimmed, "content");
            if (content.isEmpty()) {
                content = extractJsonString(trimmed, "data");
            }
            if (content.isEmpty()) {
                return null;
            }
        }
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(stripWhitespace(content));
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (decoded.length < 36 || decoded.length > MAX_PAYLOAD_BYTES) {
            return null;
        }
        ByteBuffer bb = ByteBuffer.wrap(decoded);
        int idSize = bb.getInt();
        if (idSize <= 0 || idSize > MAX_ID_BYTES || bb.remaining() < idSize + 4) {
            return null;
        }
        byte[] id = new byte[idSize];
        bb.get(id);
        int keySize = bb.getInt();
        if ((keySize != 16 && keySize != 24 && keySize != 32) || bb.remaining() < keySize + 12 + 16) {
            return null;
        }
        byte[] key = new byte[keySize];
        bb.get(key);
        byte[] nonce = new byte[12];
        bb.get(nonce);
        byte[] encrypted = new byte[bb.remaining()];
        bb.get(encrypted);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
            cipher.updateAAD(id);
            byte[] plainBytes = cipher.doFinal(encrypted);
            String plain = new String(plainBytes, StandardCharsets.UTF_8);
            String unwrapped = unwrapSingleDataJson(plain);
            return unwrapped != null ? unwrapped : plain;
        } catch (Exception e) {
            return null;
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    /** Encrypts a test {@code LinkEnvelope} JSON string using AES-GCM + AAD for unit tests. */
    public static String encryptEnvelopeForTest(byte[] id, byte[] key, byte[] nonce, String plaintext) {
        if (id == null || id.length == 0 || key == null || nonce == null || nonce.length != 12 || plaintext == null) {
            throw new IllegalArgumentException("Invalid envelope test inputs");
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
            cipher.updateAAD(id);
            byte[] cipherBytes = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            ByteBuffer bb = ByteBuffer.allocate(4 + id.length + 4 + key.length + nonce.length + cipherBytes.length);
            bb.putInt(id.length);
            bb.put(id);
            bb.putInt(key.length);
            bb.put(key);
            bb.put(nonce);
            bb.put(cipherBytes);
            String b64 = Base64.getEncoder().encodeToString(bb.array());
            return "{\"encrypted\":true,\"content\":\"" + b64 + "\"}";
        } catch (Exception e) {
            throw new IllegalStateException("Test envelope encryption failed", e);
        }
    }

    /** Builds an {@code ILinkSdkControl.transact(2)} guidance query request JSON. */
    public static String buildGuidanceQueryJson(int cmd, int requestId, String authToken, String sessionId) {
        StringBuilder sb = new StringBuilder(128);
        sb.append("{\"cmd\":").append(cmd)
          .append(",\"requestId\":").append(requestId)
          .append(",\"token\":\"").append(escapeJsonString(authToken != null ? authToken : ""))
          .append("\",\"sessionId\":\"").append(escapeJsonString(sessionId != null ? sessionId : ""))
          .append("\"}");
        return sb.toString();
    }

    /** Extracts navigation items when {@code envelopeJson} has {@code bizType == 113}. */
    public static List<NavItem> extractNavItems(String envelopeJson) {
        if (envelopeJson == null || envelopeJson.trim().isEmpty()) {
            return Collections.emptyList();
        }
        if (extractJsonInt(envelopeJson, "bizType", -1) != BIZ_TYPE_NAVIGATION) {
            return Collections.emptyList();
        }
        String datasRaw = extractJsonValueRaw(envelopeJson, "datas");
        if (datasRaw == null || datasRaw.isEmpty()) {
            return Collections.emptyList();
        }
        String arrayJson = datasRaw.trim();
        if (arrayJson.startsWith("\"")) {
            arrayJson = unquoteJsonString(arrayJson);
        }
        if (arrayJson == null || !arrayJson.trim().startsWith("[")) {
            return Collections.emptyList();
        }
        List<String> objects = splitTopLevelJsonObjects(arrayJson.trim(), MAX_ITEMS_PER_CALLBACK);
        if (objects.isEmpty()) {
            return Collections.emptyList();
        }
        List<NavItem> out = new ArrayList<>(objects.size());
        for (String itemObj : objects) {
            int type = extractJsonInt(itemObj, "type", -1);
            if (type < 0) continue;
            String dataRaw = extractJsonValueRaw(itemObj, "data");
            String dataJson = "";
            if (dataRaw != null && !dataRaw.isEmpty()) {
                String trimmedData = dataRaw.trim();
                if (trimmedData.startsWith("\"")) {
                    String unquoted = unquoteJsonString(trimmedData);
                    dataJson = unquoted != null ? unquoted : "";
                } else if (trimmedData.startsWith("{")) {
                    dataJson = trimmedData;
                }
            }
            out.add(new NavItem(type, dataJson));
        }
        return out;
    }

    /** Bounded stateful reassembler for chunked Base64 AIDL callback payloads (<= 4 MiB). */
    public static final class ChunkAssembler {
        private String activeTransferId;
        private int expectedChunks;
        private int declaredTotalBytes;
        private byte[][] chunks;
        private int accumulatedBytes;

        public synchronized void reset() {
            activeTransferId = null;
            expectedChunks = 0;
            declaredTotalBytes = -1;
            chunks = null;
            accumulatedBytes = 0;
        }

        public synchronized String accept(String raw) {
            if (raw == null) return null;
            String trimmed = raw.trim();
            if (trimmed.isEmpty() || trimmed.length() > MAX_PAYLOAD_BYTES * 2) {
                return null;
            }
            if (!trimmed.startsWith("{")) {
                return raw;
            }
            String type = extractJsonString(trimmed, "type");
            if (!"begin_transfer".equals(type)
                    && !"chunk_data".equals(type)
                    && !"end_transfer".equals(type)) {
                return raw;
            }
            String transferId = extractJsonString(trimmed, "transferId");
            if (transferId.isEmpty() || transferId.length() > 128) {
                reset();
                return null;
            }
            if ("begin_transfer".equals(type)) {
                int count = extractJsonInt(trimmed, "totalChunks", -1);
                int totalSize = extractJsonInt(trimmed, "totalSize",
                    extractJsonInt(trimmed, "total_size", -1));
                if (count < 1 || count > MAX_CHUNKS) {
                    reset();
                    return null;
                }
                if (totalSize > MAX_PAYLOAD_BYTES || totalSize == 0) {
                    reset();
                    return null;
                }
                activeTransferId = transferId;
                expectedChunks = count;
                declaredTotalBytes = totalSize;
                chunks = new byte[count][];
                accumulatedBytes = 0;
                return null;
            }
            if (!transferId.equals(activeTransferId) || chunks == null) {
                reset();
                return null;
            }
            if ("chunk_data".equals(type)) {
                int idx = extractJsonInt(trimmed, "chunkIndex", -1);
                String b64 = extractJsonString(trimmed, "data");
                if (idx < 0 || idx >= expectedChunks || b64.isEmpty()) {
                    reset();
                    return null;
                }
                byte[] decoded;
                try {
                    decoded = Base64.getDecoder().decode(stripWhitespace(b64));
                } catch (IllegalArgumentException e) {
                    reset();
                    return null;
                }
                if (chunks[idx] != null) {
                    if (!Arrays.equals(chunks[idx], decoded)) {
                        reset();
                    }
                    return null;
                }
                if (accumulatedBytes + decoded.length > MAX_PAYLOAD_BYTES
                        || (declaredTotalBytes > 0 && accumulatedBytes + decoded.length > declaredTotalBytes)) {
                    reset();
                    return null;
                }
                chunks[idx] = decoded;
                accumulatedBytes += decoded.length;
                return null;
            }
            // end_transfer
            String status = extractJsonString(trimmed, "status");
            if (!status.isEmpty() && !"success".equalsIgnoreCase(status)) {
                reset();
                return null;
            }
            if (declaredTotalBytes > 0 && accumulatedBytes != declaredTotalBytes) {
                reset();
                return null;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(16, accumulatedBytes));
            for (int i = 0; i < expectedChunks; i++) {
                if (chunks[i] == null) {
                    reset();
                    return null;
                }
                out.write(chunks[i], 0, chunks[i].length);
            }
            reset();
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    /** Extracts a JSON string property from raw JSON without {@code org.json}. */
    public static String extractJsonString(String json, String key) {
        String raw = extractJsonValueRaw(json, key);
        if (raw == null || raw.isEmpty()) return "";
        String trimmed = raw.trim();
        if (!trimmed.startsWith("\"")) return "";
        String res = unquoteJsonString(trimmed);
        return res != null ? res : "";
    }

    /** Extracts a JSON integer property from raw JSON without {@code org.json}. */
    public static int extractJsonInt(String json, String key, int fallback) {
        String raw = extractJsonValueRaw(json, key);
        if (raw == null || raw.isEmpty()) return fallback;
        String trimmed = raw.trim();
        if (trimmed.startsWith("\"") && trimmed.endsWith("\"") && trimmed.length() >= 2) {
            trimmed = trimmed.substring(1, trimmed.length() - 1).trim();
        }
        try {
            return Integer.parseInt(trimmed);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** Extracts a JSON boolean property from raw JSON without {@code org.json}. */
    public static boolean extractJsonBoolean(String json, String key, boolean fallback) {
        String raw = extractJsonValueRaw(json, key);
        if (raw == null || raw.isEmpty()) return fallback;
        String trimmed = raw.trim();
        if ("true".equalsIgnoreCase(trimmed)) return true;
        if ("false".equalsIgnoreCase(trimmed)) return false;
        return fallback;
    }

    /** Extracts a nested JSON object property string (e.g. {@code "data": {...}}) without {@code org.json}. */
    public static String extractJsonObject(String json, String key) {
        String raw = extractJsonValueRaw(json, key);
        if (raw == null) return "";
        String trimmed = raw.trim();
        return trimmed.startsWith("{") ? trimmed : "";
    }

    private static String unwrapSingleDataJson(String plain) {
        if (plain == null) return null;
        String trimmed = plain.trim();
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return null;
        int pos = skipWs(trimmed, 1);
        if (pos >= trimmed.length() || trimmed.charAt(pos) != '"') return null;
        int keyEnd = findStringEnd(trimmed, pos);
        if (keyEnd < 0) return null;
        String key = unquoteJsonString(trimmed.substring(pos, keyEnd + 1));
        if (!"data".equals(key)) return null;
        pos = skipWs(trimmed, keyEnd + 1);
        if (pos >= trimmed.length() || trimmed.charAt(pos) != ':') return null;
        pos = skipWs(trimmed, pos + 1);
        if (pos >= trimmed.length() || trimmed.charAt(pos) != '"') return null;
        int valEnd = findStringEnd(trimmed, pos);
        if (valEnd < 0) return null;
        int tail = skipWs(trimmed, valEnd + 1);
        if (tail != trimmed.length() - 1 || trimmed.charAt(tail) != '}') return null;
        return unquoteJsonString(trimmed.substring(pos, valEnd + 1));
    }

    static String extractJsonValueRaw(String json, String targetKey) {
        if (json == null || targetKey == null || targetKey.isEmpty()) return null;
        int n = json.length();
        int i = 0;
        int depth = 0;
        while (i < n) {
            char c = json.charAt(i);
            if (c == '{' || c == '[') {
                depth++;
                i++;
            } else if (c == '}' || c == ']') {
                depth--;
                i++;
            } else if (c == '"') {
                int end = findStringEnd(json, i);
                if (end < 0) return null;
                if (depth == 1) {
                    int after = skipWs(json, end + 1);
                    if (after < n && json.charAt(after) == ':') {
                        String key = unquoteJsonString(json.substring(i, end + 1));
                        int valStart = skipWs(json, after + 1);
                        if (valStart >= n) return null;
                        int valEnd = findValueEnd(json, valStart);
                        if (valEnd < valStart) return null;
                        if (targetKey.equals(key)) {
                            return json.substring(valStart, valEnd);
                        }
                        i = valEnd;
                        continue;
                    }
                }
                i = end + 1;
            } else {
                i++;
            }
        }
        return null;
    }

    private static List<String> splitTopLevelJsonObjects(String arrayJson, int maxItems) {
        List<String> out = new ArrayList<>();
        int n = arrayJson.length();
        int i = skipWs(arrayJson, 0);
        if (i >= n || arrayJson.charAt(i) != '[') return out;
        i++;
        while (i < n && out.size() < maxItems) {
            i = skipWs(arrayJson, i);
            if (i >= n || arrayJson.charAt(i) == ']') break;
            char c = arrayJson.charAt(i);
            if (c == ',') {
                i++;
                continue;
            }
            int end = findValueEnd(arrayJson, i);
            if (end <= i) break;
            if (c == '{') {
                out.add(arrayJson.substring(i, end));
            }
            i = end;
        }
        return out;
    }

    private static int findValueEnd(String s, int start) {
        if (start >= s.length()) return -1;
        char c = s.charAt(start);
        if (c == '"') {
            int end = findStringEnd(s, start);
            return end >= 0 ? end + 1 : -1;
        }
        if (c == '{' || c == '[') {
            char open = c;
            char close = (c == '{') ? '}' : ']';
            int depth = 0;
            for (int i = start; i < s.length(); i++) {
                char ch = s.charAt(i);
                if (ch == '"') {
                    int strEnd = findStringEnd(s, i);
                    if (strEnd < 0) return -1;
                    i = strEnd;
                } else if (ch == open) {
                    depth++;
                } else if (ch == close) {
                    depth--;
                    if (depth == 0) return i + 1;
                }
            }
            return -1;
        }
        int i = start;
        while (i < s.length()) {
            char ch = s.charAt(i);
            if (ch == ',' || ch == '}' || ch == ']' || Character.isWhitespace(ch)) {
                break;
            }
            i++;
        }
        return i;
    }

    private static int findStringEnd(String s, int openQuoteIdx) {
        for (int i = openQuoteIdx + 1; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') {
                i++;
            } else if (c == '"') {
                return i;
            }
        }
        return -1;
    }

    private static int skipWs(String s, int idx) {
        int i = idx;
        while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
            i++;
        }
        return i;
    }

    static String unquoteJsonString(String quoted) {
        if (quoted == null || quoted.length() < 2
                || quoted.charAt(0) != '"' || quoted.charAt(quoted.length() - 1) != '"') {
            return null;
        }
        StringBuilder sb = new StringBuilder(quoted.length() - 2);
        for (int i = 1; i < quoted.length() - 1; i++) {
            char c = quoted.charAt(i);
            if (c != '\\') {
                sb.append(c);
                continue;
            }
            if (i + 1 >= quoted.length() - 1) break;
            char esc = quoted.charAt(++i);
            switch (esc) {
                case '"': sb.append('"'); break;
                case '\\': sb.append('\\'); break;
                case '/': sb.append('/'); break;
                case 'b': sb.append('\b'); break;
                case 'f': sb.append('\f'); break;
                case 'n': sb.append('\n'); break;
                case 'r': sb.append('\r'); break;
                case 't': sb.append('\t'); break;
                case 'u':
                    if (i + 4 < quoted.length() - 1) {
                        try {
                            int code = Integer.parseInt(quoted.substring(i + 1, i + 5), 16);
                            sb.append((char) code);
                            i += 4;
                        } catch (NumberFormatException ignored) {
                            sb.append('u');
                        }
                    } else {
                        sb.append('u');
                    }
                    break;
                default:
                    sb.append(esc);
                    break;
            }
        }
        return sb.toString();
    }

    private static String escapeJsonString(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') {
                sb.append('\\').append(c);
            } else if (c == '\n') {
                sb.append("\\n");
            } else if (c == '\r') {
                sb.append("\\r");
            } else if (c == '\t') {
                sb.append("\\t");
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String stripWhitespace(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!Character.isWhitespace(c)) {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
