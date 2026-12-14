// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Pure-Java HEVC (H.265) bitstream utilities and ISO BMFF {@code hvc1/hvcC} descriptor builder
 * matching CarPlay/BMW receiver wire expectations. Zero {@code android.*} imports.
 */
public final class HevcBitstream {

    public static final int NAL_TYPE_IDR_W_RADL = 19;
    public static final int NAL_TYPE_IDR_N_LP = 20;
    public static final int NAL_TYPE_CRA_NUT = 21;
    public static final int NAL_TYPE_VPS = 32;
    public static final int NAL_TYPE_SPS = 33;
    public static final int NAL_TYPE_PPS = 34;

    private static final int HVC1_HEADER_LEN = 94;

    private HevcBitstream() {}

    /** Returns the 6-bit HEVC NAL unit type (0..63), or {@code -1} when invalid. */
    public static int nalType(byte[] nal) {
        if (nal == null || nal.length < 2) return -1;
        if ((nal[0] & 0x80) != 0 || (nal[1] & 0x07) == 0) return -1;
        return (nal[0] >>> 1) & 0x3F;
    }

    /** True for HEVC IRAP IDR/CRA random-access keyframes (types 19, 20, 21). */
    public static boolean isIdrOrCraNalType(int nalType) {
        return nalType == NAL_TYPE_IDR_W_RADL
            || nalType == NAL_TYPE_IDR_N_LP
            || nalType == NAL_TYPE_CRA_NUT;
    }

    /** Returns true when a 4-byte length-prefixed access unit contains an HEVC keyframe NAL. */
    public static boolean containsHevcKeyFrameAvcc(byte[] avcc) {
        if (avcc == null || avcc.length < 6) return false;
        List<byte[]> nals = H264Bitstream.splitAvccNalUnits(avcc);
        for (byte[] nalu : nals) {
            if (nalu != null && nalu.length >= 6) {
                byte[] headerBytes = new byte[] { nalu[4], nalu[5] };
                if (isIdrOrCraNalType(nalType(headerBytes))) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Parses Annex-B VPS/SPS/PPS NAL units and constructs a 94-byte {@code hvc1} SampleEntry box
     * wrapping the standard {@code hvcC} decoder configuration record. Returns {@code null} when
     * VPS, SPS, or PPS is missing or SPS syntax fails validation.
     */
    public static byte[] buildHvc1ConfigFromAnnexB(byte[] annexB) {
        if (annexB == null || annexB.length == 0) return null;
        List<byte[]> rawNals = H264Bitstream.splitAnnexBNalUnits(annexB);
        byte[] vps = null;
        byte[] sps = null;
        byte[] pps = null;
        for (byte[] nal : rawNals) {
            int t = nalType(nal);
            if (t == NAL_TYPE_VPS && vps == null) {
                vps = nal;
            } else if (t == NAL_TYPE_SPS && sps == null) {
                sps = nal;
            } else if (t == NAL_TYPE_PPS && pps == null) {
                pps = nal;
            }
        }
        return buildHvc1ConfigFromNals(vps, sps, pps);
    }

    /** Builds a full {@code hvc1/hvcC} descriptor from raw VPS, SPS, and PPS NAL units. */
    public static byte[] buildHvc1ConfigFromNals(byte[] vps, byte[] sps, byte[] pps) {
        if (nalType(vps) != NAL_TYPE_VPS || vps.length > 65535) return null;
        if (nalType(sps) != NAL_TYPE_SPS || sps.length > 65535) return null;
        if (nalType(pps) != NAL_TYPE_PPS || pps.length > 65535) return null;

        byte[] spsRbsp = unescapeRbsp(sps, 2);
        BitCursor br = new BitCursor(spsRbsp);
        int vpsId = br.readBits(4);
        int maxSubLayers = br.readBits(3);
        int nested = br.readBits(1);
        if (vpsId < 0 || maxSubLayers < 0 || maxSubLayers > 6 || nested < 0) return null;

        byte[] ptl = new byte[12];
        for (int i = 0; i < 12; i++) {
            int b = br.readBits(8);
            if (b < 0) return null;
            ptl[i] = (byte) b;
        }
        boolean[] subProfFlags = new boolean[maxSubLayers];
        boolean[] subLvlFlags = new boolean[maxSubLayers];
        for (int i = 0; i < maxSubLayers; i++) {
            int pf = br.readBits(1);
            int lf = br.readBits(1);
            if (pf < 0 || lf < 0) return null;
            subProfFlags[i] = (pf != 0);
            subLvlFlags[i] = (lf != 0);
        }
        if (maxSubLayers > 0) {
            for (int i = maxSubLayers; i < 8; i++) {
                if (br.readBits(2) < 0) return null;
            }
        }
        for (int i = 0; i < maxSubLayers; i++) {
            if (subProfFlags[i]) {
                if (br.readBits(32) < 0 || br.readBits(32) < 0 || br.readBits(24) < 0) return null;
            }
            if (subLvlFlags[i]) {
                if (br.readBits(8) < 0) return null;
            }
        }

        int spsId = br.readUe();
        int chroma = br.readUe();
        if (spsId < 0 || spsId > 15 || chroma < 0 || chroma > 3) return null;
        boolean separateColourPlane = false;
        if (chroma == 3) {
            int sep = br.readBits(1);
            if (sep < 0) return null;
            separateColourPlane = (sep != 0);
        }
        int w = br.readUe();
        int h = br.readUe();
        if (w <= 0 || h <= 0) return null;

        int confWindow = br.readBits(1);
        if (confWindow < 0) return null;
        if (confWindow != 0) {
            int left = br.readUe();
            int right = br.readUe();
            int top = br.readUe();
            int bottom = br.readUe();
            if (left < 0 || right < 0 || top < 0 || bottom < 0) return null;
            int arrayType = separateColourPlane ? 0 : chroma;
            int ux = (arrayType == 1 || arrayType == 2) ? 2 : 1;
            int uy = (arrayType == 1) ? 2 : 1;
            w -= (left + right) * ux;
            h -= (top + bottom) * uy;
        }
        int depthLuma = br.readUe();
        int depthChroma = br.readUe();
        if (w < 2 || h < 2 || w > 65535 || h > 65535
                || depthLuma < 0 || depthLuma > 7
                || depthChroma < 0 || depthChroma > 7) {
            return null;
        }

        ByteArrayOutputStream hvcc = new ByteArrayOutputStream(23 + 15 + vps.length + sps.length + pps.length);
        byte[] hdr = new byte[23];
        hdr[0] = 1;
        System.arraycopy(ptl, 0, hdr, 1, 12);
        hdr[13] = (byte) 0xF0;
        hdr[15] = (byte) 0xFC;
        hdr[16] = (byte) (0xFC | chroma);
        hdr[17] = (byte) (0xF8 | depthLuma);
        hdr[18] = (byte) (0xF8 | depthChroma);
        hdr[21] = (byte) (((maxSubLayers + 1) << 3) | (nested << 2) | 3);
        hdr[22] = 3;
        hvcc.write(hdr, 0, hdr.length);

        writeNalArray(hvcc, NAL_TYPE_VPS, vps);
        writeNalArray(hvcc, NAL_TYPE_SPS, sps);
        writeNalArray(hvcc, NAL_TYPE_PPS, pps);
        byte[] hvccBytes = hvcc.toByteArray();

        byte[] box = new byte[HVC1_HEADER_LEN + hvccBytes.length];
        writeUint32Be(box, 0, box.length);
        box[4] = 'h'; box[5] = 'v'; box[6] = 'c'; box[7] = '1';
        box[14] = (byte) 0xFF; box[15] = (byte) 0xFF;
        box[26] = 2; box[30] = 2;
        box[32] = (byte) ((w >>> 8) & 0xFF);
        box[33] = (byte) (w & 0xFF);
        box[34] = (byte) ((h >>> 8) & 0xFF);
        box[35] = (byte) (h & 0xFF);
        box[37] = 72;
        box[41] = 72;
        box[49] = 1;
        box[50] = 0x04; box[51] = 'H'; box[52] = 'E'; box[53] = 'V'; box[54] = 'C';
        box[83] = 24;
        box[84] = (byte) 0xFF; box[85] = (byte) 0xFF;
        writeUint32Be(box, 86, 8 + hvccBytes.length);
        box[90] = 'h'; box[91] = 'v'; box[92] = 'c'; box[93] = 'C';
        System.arraycopy(hvccBytes, 0, box, HVC1_HEADER_LEN, hvccBytes.length);
        return box;
    }

    /**
     * Prepends length-prefixed VPS/SPS/PPS NAL units from {@code hvc1Config} before an HEVC keyframe
     * access unit that lacks inline parameter sets. Returns {@code avccNals} unchanged when already
     * present or when {@code avccNals} contains no keyframe.
     */
    public static List<byte[]> ensureHevcKeyFrameHasVpsSpsPps(List<byte[]> avccNals, byte[] hvc1Config) {
        if (avccNals == null || avccNals.isEmpty() || hvc1Config == null) {
            return avccNals;
        }
        boolean hasKeyFrame = false;
        boolean hasVps = false;
        boolean hasSps = false;
        boolean hasPps = false;
        for (byte[] nalu : avccNals) {
            if (nalu == null || nalu.length < 6) continue;
            byte[] hdr = new byte[] { nalu[4], nalu[5] };
            int t = nalType(hdr);
            if (isIdrOrCraNalType(t)) hasKeyFrame = true;
            else if (t == NAL_TYPE_VPS) hasVps = true;
            else if (t == NAL_TYPE_SPS) hasSps = true;
            else if (t == NAL_TYPE_PPS) hasPps = true;
        }
        if (!hasKeyFrame || (hasVps && hasSps && hasPps)) {
            return avccNals;
        }
        List<byte[]> params = extractParameterNalsFromHvc1(hvc1Config);
        if (params.isEmpty()) {
            return avccNals;
        }
        List<byte[]> out = new ArrayList<>(params.size() + avccNals.size());
        for (byte[] p : params) {
            out.add(wrapLengthPrefixed(p));
        }
        out.addAll(avccNals);
        return out;
    }

    /** Safe non-PII diagnostic summary of an {@code hvc1} descriptor. */
    public static String describeHvc1Config(byte[] hvc1) {
        if (!isValidHvc1Box(hvc1)) {
            return "hvc1 invalid";
        }
        int w = ((hvc1[32] & 0xFF) << 8) | (hvc1[33] & 0xFF);
        int h = ((hvc1[34] & 0xFF) << 8) | (hvc1[35] & 0xFF);
        int hvccLen = hvc1.length - HVC1_HEADER_LEN;
        return String.format(Locale.ROOT, "hvc1 len=%d dim=%dx%d hvccLen=%d", hvc1.length, w, h, hvccLen);
    }

    /** Extracts comma-separated HEVC NAL types from AVCC length-prefixed NAL units. */
    public static String nalTypeSummary(List<byte[]> nals) {
        if (nals == null) return "";
        StringBuilder sb = new StringBuilder();
        for (byte[] nalu : nals) {
            if (nalu == null || nalu.length < 6) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(nalType(new byte[] { nalu[4], nalu[5] }));
        }
        return sb.toString();
    }

    private static boolean isValidHvc1Box(byte[] hvc1) {
        return hvc1 != null
            && hvc1.length > HVC1_HEADER_LEN + 23
            && "hvc1".equals(new String(hvc1, 4, 4, StandardCharsets.US_ASCII))
            && "hvcC".equals(new String(hvc1, 90, 4, StandardCharsets.US_ASCII));
    }

    private static List<byte[]> extractParameterNalsFromHvc1(byte[] hvc1) {
        List<byte[]> params = new ArrayList<>(3);
        if (!isValidHvc1Box(hvc1)) return params;
        int off = HVC1_HEADER_LEN;
        int numArrays = hvc1[off + 22] & 0xFF;
        int pos = off + 23;
        for (int i = 0; i < numArrays && pos + 3 <= hvc1.length; i++) {
            int type = hvc1[pos] & 0x3F;
            int count = ((hvc1[pos + 1] & 0xFF) << 8) | (hvc1[pos + 2] & 0xFF);
            pos += 3;
            for (int j = 0; j < count && pos + 2 <= hvc1.length; j++) {
                int nLen = ((hvc1[pos] & 0xFF) << 8) | (hvc1[pos + 1] & 0xFF);
                pos += 2;
                if (nLen <= 0 || pos + nLen > hvc1.length) {
                    return params;
                }
                if (type == NAL_TYPE_VPS || type == NAL_TYPE_SPS || type == NAL_TYPE_PPS) {
                    byte[] raw = new byte[nLen];
                    System.arraycopy(hvc1, pos, raw, 0, nLen);
                    params.add(raw);
                }
                pos += nLen;
            }
        }
        return params;
    }

    private static byte[] wrapLengthPrefixed(byte[] rawNal) {
        byte[] nalu = new byte[4 + rawNal.length];
        writeUint32Be(nalu, 0, rawNal.length);
        System.arraycopy(rawNal, 0, nalu, 4, rawNal.length);
        return nalu;
    }

    private static void writeNalArray(ByteArrayOutputStream out, int type, byte[] nal) {
        out.write(0x80 | (type & 0x3F));
        out.write(0x00);
        out.write(0x01);
        out.write((nal.length >>> 8) & 0xFF);
        out.write(nal.length & 0xFF);
        out.write(nal, 0, nal.length);
    }

    private static void writeUint32Be(byte[] buf, int offset, int val) {
        buf[offset] = (byte) ((val >>> 24) & 0xFF);
        buf[offset + 1] = (byte) ((val >>> 16) & 0xFF);
        buf[offset + 2] = (byte) ((val >>> 8) & 0xFF);
        buf[offset + 3] = (byte) (val & 0xFF);
    }

    private static byte[] unescapeRbsp(byte[] nal, int startOffset) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(nal.length);
        int zeros = 0;
        for (int i = startOffset; i < nal.length; i++) {
            int b = nal[i] & 0xFF;
            if (zeros >= 2 && b == 3) {
                zeros = 0;
                continue;
            }
            out.write(b);
            zeros = (b == 0) ? (zeros + 1) : 0;
        }
        return out.toByteArray();
    }

    private static final class BitCursor {
        private final byte[] data;
        private int bitPos = 0;

        BitCursor(byte[] data) {
            this.data = data;
        }

        int readBits(int count) {
            if (count < 0 || count > 32 || bitPos + count > data.length * 8) {
                return -1;
            }
            int val = 0;
            for (int i = 0; i < count; i++) {
                int b = (data[bitPos >>> 3] >>> (7 - (bitPos & 7))) & 1;
                val = (val << 1) | b;
                bitPos++;
            }
            return val;
        }

        int readUe() {
            int leadingZeros = 0;
            while (true) {
                int bit = readBits(1);
                if (bit < 0) return -1;
                if (bit != 0) break;
                leadingZeros++;
                if (leadingZeros > 30) return -1;
            }
            if (leadingZeros == 0) return 0;
            int rest = readBits(leadingZeros);
            if (rest < 0) return -1;
            long val = ((1L << leadingZeros) - 1L) + (rest & 0xFFFFFFFFL);
            return val > Integer.MAX_VALUE ? -1 : (int) val;
        }
    }
}
