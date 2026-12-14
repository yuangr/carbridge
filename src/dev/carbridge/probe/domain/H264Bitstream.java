// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Pure-Java helpers for converting between H.264 byte-stream formats.
 *
 * <p>Hardware encoders (Android MediaCodec) emit Annex-B byte streams with 3- or 4-byte start codes,
 * while the AirPlay video bitstream payload expects AVCC length-prefixed NAL units and an avcC
 * configuration record. Keeping this logic in {@code domain} makes it testable on the JVM without
 * an Android runtime, and keeps the platform encoder class free of bitstream parsing.
 */
public final class H264Bitstream {

    private H264Bitstream() {}

    /**
     * Splits an Annex-B byte stream into raw NAL units (start codes removed, trailing zero padding
     * trimmed).
     */
    public static List<byte[]> splitAnnexBNalUnits(byte[] data) {
        List<byte[]> out = new ArrayList<>();
        if (data == null || data.length == 0) return out;

        List<Integer> starts = new ArrayList<>();
        List<Integer> startCodeLengths = new ArrayList<>();
        int i = 0;
        while (i + 2 < data.length) {
            if (data[i] == 0 && data[i + 1] == 0) {
                int scLen;
                if (data[i + 2] == 1) {
                    scLen = 3;
                } else if (i + 3 < data.length && data[i + 2] == 0 && data[i + 3] == 1) {
                    scLen = 4;
                } else {
                    i++;
                    continue;
                }
                starts.add(i + scLen);
                startCodeLengths.add(scLen);
                i += scLen;
            } else {
                i++;
            }
        }

        for (int s = 0; s < starts.size(); s++) {
            int begin = starts.get(s);
            int end = (s + 1 < starts.size()) ? (starts.get(s + 1) - startCodeLengths.get(s + 1)) : data.length;
            while (end > begin && data[end - 1] == 0) end--;
            if (end > begin) {
                byte[] nalu = new byte[end - begin];
                System.arraycopy(data, begin, nalu, 0, nalu.length);
                out.add(nalu);
            }
        }
        return out;
    }

    private static final int MIN_SPS_LEVEL_IDC = 40;

    /**
     * Raises SPS {@code level_idc} to Level 4.0 ({@code 40 = 0x28}) when below 4.0 while keeping
     * level 4.0+ (e.g. 4.2) untouched. Some strict CarPlay decoders silently ignore level 3.1/3.2 streams.
     */
    public static byte[] ensureMinSpsLevel40(byte[] sps) {
        if (sps == null || sps.length < 4 || (sps[0] & 0x1F) != 7) {
            return sps;
        }
        if ((sps[3] & 0xFF) >= MIN_SPS_LEVEL_IDC) {
            return sps;
        }
        byte[] patched = sps.clone();
        patched[3] = (byte) MIN_SPS_LEVEL_IDC;
        return patched;
    }

    /** Concatenates AVCC length-prefixed NAL units into one contiguous access-unit byte array. */
    public static byte[] concatAvccNalUnits(List<byte[]> nals) {
        if (nals == null || nals.isEmpty()) return new byte[0];
        if (nals.size() == 1) {
            byte[] single = nals.get(0);
            return single != null ? single : new byte[0];
        }
        int total = 0;
        for (byte[] n : nals) {
            if (n != null && n.length > 0) total += n.length;
        }
        byte[] out = new byte[total];
        int offset = 0;
        for (byte[] n : nals) {
            if (n != null && n.length > 0) {
                System.arraycopy(n, 0, out, offset, n.length);
                offset += n.length;
            }
        }
        return out;
    }

    /** Converts an Annex-B byte stream to a single AVCC length-prefixed access unit. */
    public static byte[] toAvccLengthPrefixed(byte[] annexB) {
        if (annexB == null || annexB.length == 0) return new byte[0];
        return toAvccLengthPrefixed(annexB, 0, annexB.length);
    }

    /**
     * Converts a slice {@code annexB[offset .. offset+length)} directly into a single AVCC
     * length-prefixed access unit in one pass with zero per-NAL temporary array allocations.
     */
    public static byte[] toAvccLengthPrefixed(byte[] annexB, int offset, int length) {
        if (annexB == null || length <= 0 || offset < 0 || offset + length > annexB.length) {
            return new byte[0];
        }
        final int limit = offset + length;
        int cap = 16;
        int[] starts = new int[cap];
        int[] scLens = new int[cap];
        int count = 0;

        int i = offset;
        while (i + 2 < limit) {
            if (annexB[i] == 0 && annexB[i + 1] == 0) {
                int scLen;
                if (annexB[i + 2] == 1) {
                    scLen = 3;
                } else if (i + 3 < limit && annexB[i + 2] == 0 && annexB[i + 3] == 1) {
                    scLen = 4;
                } else {
                    i++;
                    continue;
                }
                if (count == cap) {
                    cap *= 2;
                    starts = Arrays.copyOf(starts, cap);
                    scLens = Arrays.copyOf(scLens, cap);
                }
                starts[count] = i + scLen;
                scLens[count] = scLen;
                count++;
                i += scLen;
            } else {
                i++;
            }
        }
        if (count == 0) return new byte[0];

        int[] ends = new int[count];
        int total = 0;
        for (int s = 0; s < count; s++) {
            int begin = starts[s];
            int end = (s + 1 < count) ? (starts[s + 1] - scLens[s + 1]) : limit;
            while (end > begin && annexB[end - 1] == 0) end--;
            ends[s] = end;
            if (end > begin) {
                total += 4 + (end - begin);
            }
        }
        if (total == 0) return new byte[0];

        byte[] out = new byte[total];
        int idx = 0;
        for (int s = 0; s < count; s++) {
            int begin = starts[s];
            int nLen = ends[s] - begin;
            if (nLen <= 0) continue;
            out[idx++] = (byte) ((nLen >> 24) & 0xFF);
            out[idx++] = (byte) ((nLen >> 16) & 0xFF);
            out[idx++] = (byte) ((nLen >> 8) & 0xFF);
            out[idx++] = (byte) (nLen & 0xFF);
            System.arraycopy(annexB, begin, out, idx, nLen);
            if ((out[idx] & 0x1F) == 7 && nLen >= 4 && (out[idx + 3] & 0xFF) < MIN_SPS_LEVEL_IDC) {
                out[idx + 3] = (byte) MIN_SPS_LEVEL_IDC;
            }
            idx += nLen;
        }
        return out;
    }

    /** Splits an AVCC length-prefixed access unit into individual length-prefixed NAL units. */
    public static List<byte[]> splitAvccNalUnits(byte[] avcc) {
        List<byte[]> out = new ArrayList<>();
        if (avcc == null) return out;
        int i = 0;
        while (i + 4 <= avcc.length) {
            int len = ((avcc[i] & 0xFF) << 24) | ((avcc[i + 1] & 0xFF) << 16)
                | ((avcc[i + 2] & 0xFF) << 8) | (avcc[i + 3] & 0xFF);
            if (len <= 0 || i + 4 + len > avcc.length) break;
            byte[] nalu = new byte[4 + len];
            System.arraycopy(avcc, i, nalu, 0, 4 + len);
            out.add(nalu);
            i += 4 + len;
        }
        return out;
    }

    /**
     * Builds an ISO/IEC 14496-15 avcC configuration record from an Annex-B SPS/PPS buffer.
     *
     * @return the avcC record, or null when either SPS or PPS is missing
     */
    public static byte[] buildAvcCRecordFromAnnexB(byte[] spsPpsAnnexB) {
        List<byte[]> nals = splitAnnexBNalUnits(spsPpsAnnexB);
        byte[] sps = null;
        byte[] pps = null;
        for (byte[] n : nals) {
            if (n.length == 0) continue;
            int type = n[0] & 0x1F;
            if (type == 7 && sps == null) sps = n;
            else if (type == 8 && pps == null) pps = n;
        }
        if (sps == null || pps == null || sps.length < 4) return null;
        sps = ensureMinSpsLevel40(sps);

        int totalLen = 6 + 2 + sps.length + 1 + 2 + pps.length;
        byte[] avcc = new byte[totalLen];

        int idx = 0;
        avcc[idx++] = 0x01;             // configurationVersion
        avcc[idx++] = sps[1];           // AVCProfileIndication
        avcc[idx++] = sps[2];           // profile_compatibility
        avcc[idx++] = sps[3];           // AVCLevelIndication
        avcc[idx++] = (byte) 0xFF;      // lengthSizeMinusOne = 3 (4-byte lengths)
        avcc[idx++] = (byte) 0xE1;      // numOfSequenceParameterSets = 1
        avcc[idx++] = (byte) ((sps.length >> 8) & 0xFF);
        avcc[idx++] = (byte) (sps.length & 0xFF);
        System.arraycopy(sps, 0, avcc, idx, sps.length);
        idx += sps.length;
        avcc[idx++] = 0x01;             // numOfPictureParameterSets = 1
        avcc[idx++] = (byte) ((pps.length >> 8) & 0xFF);
        avcc[idx++] = (byte) (pps.length & 0xFF);
        System.arraycopy(pps, 0, avcc, idx, pps.length);
        return avcc;
    }

    /**
     * Extracts SPS and PPS NAL units from an ISO/IEC 14496-15 {@code avcC} record as 4-byte
     * big-endian length-prefixed AVCC NAL units ({@code [len][nal]}).
     */
    public static List<byte[]> extractAvccParameterSetNals(byte[] avcc) {
        List<byte[]> out = new ArrayList<>();
        if (avcc == null || avcc.length < 9 || avcc[0] != 0x01) {
            return out;
        }
        int pos = 5;
        int spsCount = avcc[pos++] & 0x1F;
        for (int i = 0; i < spsCount; i++) {
            if (pos + 2 > avcc.length) return new ArrayList<>();
            int spsLen = ((avcc[pos] & 0xFF) << 8) | (avcc[pos + 1] & 0xFF);
            pos += 2;
            if (spsLen <= 0 || pos + spsLen > avcc.length) return new ArrayList<>();
            byte[] entry = new byte[4 + spsLen];
            entry[0] = (byte) ((spsLen >> 24) & 0xFF);
            entry[1] = (byte) ((spsLen >> 16) & 0xFF);
            entry[2] = (byte) ((spsLen >> 8) & 0xFF);
            entry[3] = (byte) (spsLen & 0xFF);
            System.arraycopy(avcc, pos, entry, 4, spsLen);
            out.add(entry);
            pos += spsLen;
        }
        if (pos >= avcc.length) return new ArrayList<>();
        int ppsCount = avcc[pos++] & 0xFF;
        for (int i = 0; i < ppsCount; i++) {
            if (pos + 2 > avcc.length) return new ArrayList<>();
            int ppsLen = ((avcc[pos] & 0xFF) << 8) | (avcc[pos + 1] & 0xFF);
            pos += 2;
            if (ppsLen <= 0 || pos + ppsLen > avcc.length) return new ArrayList<>();
            byte[] entry = new byte[4 + ppsLen];
            entry[0] = (byte) ((ppsLen >> 24) & 0xFF);
            entry[1] = (byte) ((ppsLen >> 16) & 0xFF);
            entry[2] = (byte) ((ppsLen >> 8) & 0xFF);
            entry[3] = (byte) (ppsLen & 0xFF);
            System.arraycopy(avcc, pos, entry, 4, ppsLen);
            out.add(entry);
            pos += ppsLen;
        }
        return out;
    }

    /**
     * Ensures every IDR access unit carries inline SPS (type 7) and PPS (type 8) NAL units
     * ahead of its slice NALUs while leaving non-IDR P-frames and already self-describing IDRs
     * unchanged.
     */
    public static List<byte[]> ensureIdrHasSpsPps(List<byte[]> nals, byte[] avcc) {
        if (nals == null || nals.isEmpty() || avcc == null || avcc.length < 9) {
            return nals;
        }
        boolean hasIdr = false;
        boolean hasSps = false;
        boolean hasPps = false;
        for (byte[] nalu : nals) {
            if (nalu == null || nalu.length < 5) continue;
            int nalType = nalu[4] & 0x1F;
            if (nalType == 5) hasIdr = true;
            else if (nalType == 7) hasSps = true;
            else if (nalType == 8) hasPps = true;
        }
        if (!hasIdr || (hasSps && hasPps)) {
            return nals;
        }
        List<byte[]> paramNals = extractAvccParameterSetNals(avcc);
        if (paramNals.isEmpty()) {
            return nals;
        }
        List<byte[]> combined = new ArrayList<>(paramNals.size() + nals.size());
        for (byte[] ps : paramNals) {
            if (ps.length < 5) continue;
            int t = ps[4] & 0x1F;
            if ((t == 7 && !hasSps) || (t == 8 && !hasPps)) {
                combined.add(ps);
            }
        }
        combined.addAll(nals);
        return combined;
    }

    /**
     * Returns non-payload header metadata describing an ISO/IEC 14496-15 avcC record for logs.
     */
    public static String describeAvcC(byte[] avcc) {
        if (avcc == null || avcc.length < 5) {
            return "none";
        }
        int ver = avcc[0] & 0xFF;
        int profile = avcc[1] & 0xFF;
        int compat = avcc[2] & 0xFF;
        int level = avcc[3] & 0xFF;
        int lengthSize = (avcc[4] & 0x03) + 1;
        int spsTotal = 0;
        int ppsTotal = 0;
        int extBytes = 0;
        if (avcc.length >= 6) {
            int pos = 5;
            int spsCount = avcc[pos++] & 0x1F;
            boolean ok = true;
            for (int i = 0; i < spsCount; i++) {
                if (pos + 2 > avcc.length) { ok = false; break; }
                int len = ((avcc[pos] & 0xFF) << 8) | (avcc[pos + 1] & 0xFF);
                pos += 2;
                if (pos + len > avcc.length) { ok = false; break; }
                spsTotal += len;
                pos += len;
            }
            if (ok && pos < avcc.length) {
                int ppsCount = avcc[pos++] & 0xFF;
                for (int i = 0; i < ppsCount; i++) {
                    if (pos + 2 > avcc.length) { ok = false; break; }
                    int len = ((avcc[pos] & 0xFF) << 8) | (avcc[pos + 1] & 0xFF);
                    pos += 2;
                    if (pos + len > avcc.length) { ok = false; break; }
                    ppsTotal += len;
                    pos += len;
                }
            }
            if (ok) {
                extBytes = Math.max(0, avcc.length - pos);
            }
        }
        return String.format(java.util.Locale.US,
            "len=%d ver=%d profile=%d compat=0x%02X level=%d lengthSize=%d spsLen=%d ppsLen=%d extBytes=%d",
            avcc.length, ver, profile, compat, level, lengthSize, spsTotal, ppsTotal, extBytes);
    }

    /**
     * Converts a 4-byte length-prefixed AVCC access unit into Annex-B byte stream format
     * ({@code 0x00 00 00 01 || nal}).
     */
    public static byte[] avccToAnnexB(byte[] avccAccessUnit) {
        if (avccAccessUnit == null || avccAccessUnit.length < 5) {
            return new byte[0];
        }
        List<byte[]> nals = splitAvccNalUnits(avccAccessUnit);
        if (nals.isEmpty()) {
            return new byte[0];
        }
        int total = 0;
        for (byte[] nalu : nals) {
            if (nalu != null && nalu.length > 4) {
                total += nalu.length;
            }
        }
        if (total == 0) {
            return new byte[0];
        }
        byte[] out = new byte[total];
        int offset = 0;
        for (byte[] nalu : nals) {
            if (nalu == null || nalu.length <= 4) continue;
            out[offset++] = 0x00;
            out[offset++] = 0x00;
            out[offset++] = 0x00;
            out[offset++] = 0x01;
            int payloadLen = nalu.length - 4;
            System.arraycopy(nalu, 4, out, offset, payloadLen);
            offset += payloadLen;
        }
        return out;
    }

    /**
     * Extracts SPS (type 7) and PPS (type 8) from an ISO/IEC 14496-15 {@code avcC} record as two
     * Annex-B buffers ({@code [0]=spsAnnexB, [1]=ppsAnnexB}), or returns null when missing.
     */
    public static byte[][] extractAvccParameterSetNalsAnnexB(byte[] avcc) {
        List<byte[]> paramNals = extractAvccParameterSetNals(avcc);
        if (paramNals.isEmpty()) {
            return null;
        }
        byte[] sps = null;
        byte[] pps = null;
        for (byte[] nalu : paramNals) {
            if (nalu == null || nalu.length <= 4) continue;
            int nalType = nalu[4] & 0x1F;
            if (nalType == 7 && sps == null) {
                sps = new byte[nalu.length];
                sps[0] = 0x00;
                sps[1] = 0x00;
                sps[2] = 0x00;
                sps[3] = 0x01;
                System.arraycopy(nalu, 4, sps, 4, nalu.length - 4);
            } else if (nalType == 8 && pps == null) {
                pps = new byte[nalu.length];
                pps[0] = 0x00;
                pps[1] = 0x00;
                pps[2] = 0x00;
                pps[3] = 0x01;
                System.arraycopy(nalu, 4, pps, 4, nalu.length - 4);
            }
        }
        if (sps == null || pps == null) {
            return null;
        }
        return new byte[][] { sps, pps };
    }

    /** Alias matching extractAvccSpsPpsAnnexB naming. */
    public static byte[][] extractAvccSpsPpsAnnexB(byte[] avcc) {
        return extractAvccParameterSetNalsAnnexB(avcc);
    }
}
