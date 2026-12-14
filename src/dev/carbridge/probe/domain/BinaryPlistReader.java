// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Pure Java Apple Binary Property List (bplist00) parser for AirPlay / CarPlay metadata negotiation.
 * Strictly bounded: max payload 512KB, max depth 32, max elements 16384, no external dependencies.
 */
public final class BinaryPlistReader {
    public static final int MAX_PLIST_BYTES = 524288;
    public static final int MAX_DEPTH = 32;
    public static final int MAX_CONTAINER_SIZE = 16384;
    public static final int MAX_TOTAL_NODES = 32768;
    private static final byte[] MAGIC = new byte[]{'b', 'p', 'l', 'i', 's', 't', '0', '0'};

    public static Map<String, Object> parseRootDict(byte[] data) {
        Object root = parse(data);
        if (root instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> map = (Map<String, Object>) root;
            return map;
        }
        return null;
    }

    public static Object parse(byte[] data) {
        if (data == null || data.length < 32 || data.length > MAX_PLIST_BYTES) return null;
        for (int i = 0; i < 8; i++) {
            if (data[i] != MAGIC[i]) return null;
        }

        try {
            // Trailer is exactly 32 bytes at the end of the payload:
            // 6 unused bytes
            // 1 byte offsetIntSize
            // 1 byte objectRefSize
            // 8 bytes numObjects
            // 8 bytes topObject
            // 8 bytes offsetTableOffset
            int trailerStart = data.length - 32;
            int offsetIntSize = data[trailerStart + 6] & 0xFF;
            int objectRefSize = data[trailerStart + 7] & 0xFF;
            if (offsetIntSize < 1 || offsetIntSize > 8 || objectRefSize < 1 || objectRefSize > 8) return null;

            long numObjects = readBigEndian(data, trailerStart + 8, 8);
            long topObject = readBigEndian(data, trailerStart + 16, 8);
            long offsetTableOffset = readBigEndian(data, trailerStart + 24, 8);

            if (numObjects < 1 || numObjects > MAX_CONTAINER_SIZE) return null;
            if (topObject < 0 || topObject >= numObjects) return null;
            if (offsetTableOffset < 8 || offsetTableOffset >= trailerStart || offsetTableOffset + (numObjects * offsetIntSize) > trailerStart) return null;

            int[] offsets = new int[(int) numObjects];
            for (int i = 0; i < numObjects; i++) {
                int offIdx = (int) (offsetTableOffset + (long) i * offsetIntSize);
                long offsetVal = readBigEndian(data, offIdx, offsetIntSize);
                if (offsetVal < 8 || offsetVal >= trailerStart) return null;
                offsets[i] = (int) offsetVal;
            }

            int[] remainingNodes = new int[]{ MAX_TOTAL_NODES };
            boolean[] visiting = new boolean[(int) numObjects];
            boolean[] aborted = new boolean[1];
            Object root = parseObject(data, offsets, objectRefSize, (int) topObject, 0, remainingNodes, visiting, aborted);
            return aborted[0] ? null : root;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object parseObject(
            byte[] data,
            int[] offsets,
            int refSize,
            int ref,
            int depth,
            int[] remainingNodes,
            boolean[] visiting,
            boolean[] aborted) {
        if (aborted[0] || depth > MAX_DEPTH || ref < 0 || ref >= offsets.length) return null;
        if (visiting[ref] || --remainingNodes[0] < 0) {
            aborted[0] = true;
            return null;
        }
        int off = offsets[ref];
        if (off < 0 || off >= data.length) return null;

        int header = data[off] & 0xFF;
        int type = (header & 0xF0) >> 4;
        int info = header & 0x0F;
        int cur = off + 1;

        switch (type) {
            case 0x0: // Primitive
                if (info == 0x0) return null;
                if (info == 0x8) return Boolean.FALSE;
                if (info == 0x9) return Boolean.TRUE;
                return null;

            case 0x1: { // Integer
                if (info > 3) return null; // 2^0, 2^1, 2^2, 2^3 -> 1, 2, 4, 8 bytes
                int len = 1 << info;
                if (cur + len > data.length) return null;
                return readBigEndian(data, cur, len);
            }

            case 0x2: { // Real
                if (info == 2) {
                    if (cur + 4 > data.length) return null;
                    int bits = (int) readBigEndian(data, cur, 4);
                    return Float.intBitsToFloat(bits);
                } else if (info == 3) {
                    if (cur + 8 > data.length) return null;
                    long bits = readBigEndian(data, cur, 8);
                    return Double.longBitsToDouble(bits);
                }
                return null;
            }

            case 0x3: { // Date (8-byte double representing seconds since 2001-01-01)
                if (info == 3) {
                    if (cur + 8 > data.length) return null;
                    long bits = readBigEndian(data, cur, 8);
                    return Double.longBitsToDouble(bits);
                }
                return null;
            }

            case 0x8: { // UID (info + 1 bytes integer)
                int uidLen = info + 1;
                if (cur + uidLen > data.length) return null;
                return readBigEndian(data, cur, uidLen);
            }

            case 0x4: { // Data
                int[] sizeAndPos = readSize(data, info, cur);
                if (sizeAndPos == null) return null;
                int size = sizeAndPos[0];
                cur = sizeAndPos[1];
                if (size < 0 || size > MAX_PLIST_BYTES || cur + size > data.length) return null;
                byte[] bytes = new byte[size];
                System.arraycopy(data, cur, bytes, 0, size);
                return bytes;
            }

            case 0x5: { // ASCII String
                int[] sizeAndPos = readSize(data, info, cur);
                if (sizeAndPos == null) return null;
                int size = sizeAndPos[0];
                cur = sizeAndPos[1];
                if (size < 0 || size > MAX_PLIST_BYTES || cur + size > data.length) return null;
                return new String(data, cur, size, StandardCharsets.US_ASCII);
            }

            case 0x6: { // UTF-16BE String
                int[] sizeAndPos = readSize(data, info, cur);
                if (sizeAndPos == null) return null;
                int charCount = sizeAndPos[0];
                cur = sizeAndPos[1];
                int byteLen = charCount * 2;
                if (byteLen < 0 || byteLen > MAX_PLIST_BYTES || cur + byteLen > data.length) return null;
                return new String(data, cur, byteLen, StandardCharsets.UTF_16BE);
            }

            case 0xA: { // Array
                int[] sizeAndPos = readSize(data, info, cur);
                if (sizeAndPos == null) return null;
                int count = sizeAndPos[0];
                cur = sizeAndPos[1];
                if (count < 0 || count > MAX_CONTAINER_SIZE || cur + ((long) count * refSize) > data.length) return null;

                List<Object> list = new ArrayList<>(count);
                visiting[ref] = true;
                try {
                    for (int i = 0; i < count; i++) {
                        int itemRef = (int) readBigEndian(data, cur, refSize);
                        cur += refSize;
                        list.add(parseObject(data, offsets, refSize, itemRef, depth + 1, remainingNodes, visiting, aborted));
                        if (aborted[0]) return null;
                    }
                } finally {
                    visiting[ref] = false;
                }
                return list;
            }

            case 0xD: { // Dict
                int[] sizeAndPos = readSize(data, info, cur);
                if (sizeAndPos == null) return null;
                int count = sizeAndPos[0];
                cur = sizeAndPos[1];
                if (count < 0 || count > MAX_CONTAINER_SIZE || cur + ((long) count * 2L * refSize) > data.length) return null;

                int[] keyRefs = new int[count];
                for (int i = 0; i < count; i++) {
                    keyRefs[i] = (int) readBigEndian(data, cur, refSize);
                    cur += refSize;
                }
                int[] valRefs = new int[count];
                for (int i = 0; i < count; i++) {
                    valRefs[i] = (int) readBigEndian(data, cur, refSize);
                    cur += refSize;
                }

                Map<String, Object> map = new LinkedHashMap<>(count);
                visiting[ref] = true;
                try {
                    for (int i = 0; i < count; i++) {
                        Object keyObj = parseObject(data, offsets, refSize, keyRefs[i], depth + 1, remainingNodes, visiting, aborted);
                        if (aborted[0]) return null;
                        if (keyObj != null) {
                            String key = keyObj.toString();
                            Object val = parseObject(data, offsets, refSize, valRefs[i], depth + 1, remainingNodes, visiting, aborted);
                            if (aborted[0]) return null;
                            map.put(key, val);
                        }
                    }
                } finally {
                    visiting[ref] = false;
                }
                return map;
            }

            default:
                return null;
        }
    }

    private static int[] readSize(byte[] data, int info, int cur) {
        if (info < 15) {
            return new int[]{info, cur};
        }
        if (cur >= data.length) return null;
        int intHeader = data[cur] & 0xFF;
        cur++;
        if ((intHeader & 0xF0) != 0x10) return null; // must be integer
        int intInfo = intHeader & 0x0F;
        if (intInfo > 3) return null;
        int len = 1 << intInfo;
        if (cur + len > data.length) return null;
        long sz = readBigEndian(data, cur, len);
        cur += len;
        if (sz < 0 || sz > MAX_PLIST_BYTES) return null;
        return new int[]{(int) sz, cur};
    }

    private static long readBigEndian(byte[] data, int start, int len) {
        long val = 0;
        for (int i = 0; i < len; i++) {
            val = (val << 8) | (data[start + i] & 0xFFL);
        }
        return val;
    }

    public static String getString(Map<String, Object> map, String key) {
        if (map == null || key == null) return null;
        Object v = map.get(key);
        return v != null ? v.toString() : null;
    }

    public static Long getLong(Map<String, Object> map, String key) {
        if (map == null || key == null) return null;
        Object v = map.get(key);
        if (v instanceof Number) return ((Number) v).longValue();
        if (v instanceof String) {
            try { return Long.parseLong(((String) v).trim()); } catch (NumberFormatException ignored) {}
        }
        return null;
    }

    private BinaryPlistReader() {}
}
