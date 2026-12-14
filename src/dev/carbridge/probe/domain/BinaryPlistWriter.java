// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Pure Java Apple Binary Property List (bplist00) encoder.
 * Strictly bounded: max objects 16384, max output 512KB, zero external dependencies.
 */
public final class BinaryPlistWriter {
    public static final int MAX_OBJECTS = 16384;
    public static final int MAX_BYTES = 524288;
    private static final byte[] MAGIC = new byte[]{'b', 'p', 'l', 'i', 's', 't', '0', '0'};

    private final List<Object> objects = new ArrayList<>();
    private final Map<Object, Integer> primitiveMap = new HashMap<>();

    public static byte[] write(Object root) {
        return new BinaryPlistWriter().encode(root);
    }

    private byte[] encode(Object root) {
        if (root == null) throw new IllegalArgumentException("Root cannot be null");
        collect(root);
        int numObjects = objects.size();
        if (numObjects > MAX_OBJECTS) {
            throw new IllegalStateException("Exceeded max bplist objects: " + numObjects);
        }

        int refSize = numObjects < 256 ? 1 : 2;

        ByteArrayOutputStream buf = new ByteArrayOutputStream(1024);
        try {
            buf.write(MAGIC);
            int[] offsets = new int[numObjects];

            for (int i = 0; i < numObjects; i++) {
                offsets[i] = buf.size();
                Object obj = objects.get(i);
                writeObject(buf, obj, refSize);
            }

            int offsetTableStart = buf.size();
            int offsetIntSize = offsetTableStart < 256 ? 1 : (offsetTableStart < 65536 ? 2 : 4);

            for (int off : offsets) {
                writeBigEndian(buf, off, offsetIntSize);
            }

            // Trailer (32 bytes)
            byte[] trailer = new byte[32];
            trailer[6] = (byte) offsetIntSize;
            trailer[7] = (byte) refSize;
            putLongBigEndian(trailer, 8, numObjects);
            putLongBigEndian(trailer, 16, 0); // top object
            putLongBigEndian(trailer, 24, offsetTableStart);
            buf.write(trailer);

            byte[] result = buf.toByteArray();
            if (result.length > MAX_BYTES) {
                throw new IllegalStateException("bplist size exceeded limit: " + result.length);
            }
            return result;
        } catch (IOException e) {
            throw new RuntimeException("Failed to encode bplist", e);
        }
    }

    private int collect(Object obj) {
        if (obj == null) {
            Integer idx = primitiveMap.get(null);
            if (idx != null) return idx;
            idx = objects.size();
            objects.add(null);
            primitiveMap.put(null, idx);
            return idx;
        }

        if (obj instanceof String || obj instanceof Number || obj instanceof Boolean) {
            Integer idx = primitiveMap.get(obj);
            if (idx != null) return idx;
            idx = objects.size();
            objects.add(obj);
            primitiveMap.put(obj, idx);
            return idx;
        }

        int idx = objects.size();
        objects.add(obj);

        if (obj instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, ?> map = (Map<String, ?>) obj;
            List<String> sortedKeys = new ArrayList<>(map.keySet());
            Collections.sort(sortedKeys);
            // Collect keys first
            for (String k : sortedKeys) {
                collect(k);
            }
            // Collect values
            for (String k : sortedKeys) {
                collect(map.get(k));
            }
        } else if (obj instanceof List) {
            List<?> list = (List<?>) obj;
            for (Object item : list) {
                collect(item);
            }
        }
        return idx;
    }

    private void writeObject(ByteArrayOutputStream buf, Object obj, int refSize) throws IOException {
        if (obj == null) {
            buf.write(0x00);
            return;
        }

        if (obj instanceof Boolean) {
            buf.write(((Boolean) obj) ? 0x09 : 0x08);
            return;
        }

        if (obj instanceof Double || obj instanceof Float) {
            buf.write(0x23);
            writeBigEndianLong(buf, Double.doubleToRawLongBits(((Number) obj).doubleValue()));
            return;
        }

        if (obj instanceof Number) {
            long val = ((Number) obj).longValue();
            if (val >= 0 && val <= 0xFFL) {
                buf.write(0x10);
                buf.write((int) val);
            } else if (val >= 0 && val <= 0xFFFFL) {
                buf.write(0x11);
                writeBigEndian(buf, (int) val, 2);
            } else if (val >= 0 && val <= 0xFFFFFFFFL) {
                buf.write(0x12);
                writeBigEndian(buf, (int) val, 4);
            } else {
                buf.write(0x13);
                writeBigEndianLong(buf, val);
            }
            return;
        }

        if (obj instanceof String) {
            byte[] strBytes = ((String) obj).getBytes(StandardCharsets.US_ASCII);
            int len = strBytes.length;
            if (len < 15) {
                buf.write(0x50 | len);
            } else {
                buf.write(0x5F);
                writeSizeInt(buf, len);
            }
            buf.write(strBytes);
            return;
        }

        if (obj instanceof byte[]) {
            byte[] dataBytes = (byte[]) obj;
            int len = dataBytes.length;
            if (len < 15) {
                buf.write(0x40 | len);
            } else {
                buf.write(0x4F);
                writeSizeInt(buf, len);
            }
            buf.write(dataBytes);
            return;
        }

        if (obj instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, ?> map = (Map<String, ?>) obj;
            int count = map.size();
            if (count < 15) {
                buf.write(0xD0 | count);
            } else {
                buf.write(0xDF);
                writeSizeInt(buf, count);
            }

            List<String> sortedKeys = new ArrayList<>(map.keySet());
            Collections.sort(sortedKeys);

            // Write key references
            for (String k : sortedKeys) {
                int ref = primitiveMap.get(k);
                writeBigEndian(buf, ref, refSize);
            }

            // Write value references
            for (String k : sortedKeys) {
                Object val = map.get(k);
                int ref = getRef(val);
                writeBigEndian(buf, ref, refSize);
            }
            return;
        }

        if (obj instanceof List) {
            List<?> list = (List<?>) obj;
            int count = list.size();
            if (count < 15) {
                buf.write(0xA0 | count);
            } else {
                buf.write(0xAF);
                writeSizeInt(buf, count);
            }

            for (Object item : list) {
                int ref = getRef(item);
                writeBigEndian(buf, ref, refSize);
            }
            return;
        }

        throw new IllegalArgumentException("Unsupported bplist type: " + obj.getClass());
    }

    private int getRef(Object obj) {
        if (obj == null || obj instanceof String || obj instanceof Number || obj instanceof Boolean) {
            Integer idx = primitiveMap.get(obj);
            if (idx != null) return idx;
        }
        for (int i = 0; i < objects.size(); i++) {
            if (objects.get(i) == obj) return i;
        }
        throw new IllegalStateException("Object not found in bplist table: " + obj);
    }

    private void writeSizeInt(ByteArrayOutputStream buf, int size) throws IOException {
        if (size <= 0xFF) {
            buf.write(0x10);
            buf.write(size);
        } else if (size <= 0xFFFF) {
            buf.write(0x11);
            writeBigEndian(buf, size, 2);
        } else {
            buf.write(0x12);
            writeBigEndian(buf, size, 4);
        }
    }

    private static void writeBigEndian(ByteArrayOutputStream buf, int val, int bytes) {
        for (int i = bytes - 1; i >= 0; i--) {
            buf.write((val >>> (i * 8)) & 0xFF);
        }
    }

    private static void writeBigEndianLong(ByteArrayOutputStream buf, long val) {
        for (int i = 7; i >= 0; i--) {
            buf.write((int) ((val >>> (i * 8)) & 0xFFL));
        }
    }

    private static void putLongBigEndian(byte[] arr, int offset, long val) {
        for (int i = 7; i >= 0; i--) {
            arr[offset + (7 - i)] = (byte) ((val >>> (i * 8)) & 0xFF);
        }
    }
}
