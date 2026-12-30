// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.Socket;

/**
 * AirPlay 2 screen mirroring H.264 video streamer for BMW iDrive 8.5 MGU22.
 * Packages video bitstreams according to Apple AirPlay 128-byte header specification
 * and streams to head-unit video data port (UDP 6030).
 */
public final class H264VideoStreamer {
    public static final int DEFAULT_VIDEO_PORT = 6030;
    public static final int DEFAULT_DISPLAY_WIDTH = 2732;
    public static final int DEFAULT_DISPLAY_HEIGHT = 794;
    public static final int AIRPLAY_HEADER_SIZE = 128;

    /**
     * Largest video payload carried by one datagram.
     *
     * <p>128 bytes of AirPlay header plus 1207 bytes of payload is exactly the 1335-byte limit the
     * synthetic IDR generator already targets, well below a 1400-byte Path MTU. The source path used
     * to ignore this and send whole encoded NAL units, so a detailed frame could leave as a
     * multi-kilobyte datagram.
     */
    public static final int MAX_VIDEO_PAYLOAD = 1207;
    /**
     * Single-NAL UDP datagram payload cap (128-byte AirPlay header + 1292-byte payload = 1420 bytes).
     * Keeps synthetic ~1215B slices intact in a single datagram while chunking oversized hardware NALUs.
     */
    public static final int MAX_UDP_SINGLE_NAL_PAYLOAD = 1292;

    public static final int TYPE_VIDEO_BITSTREAM = 0;
    public static final int TYPE_CODEC_CONFIG = 1;
    public static final int TYPE_HEARTBEAT = 2;
    public static final int OP_KEEPALIVE_WITH_BODY = 5;
    public static final int SMALL_PARAM_ENCRYPTED = 0x04;

    /**
     * Canonical 42-byte binary plist dictionary body for opcode 5 stats keepalive.
     * Used to refresh head unit activity clock and avoid receiver zero-body discard.
     */
    public static final byte[] KEEPALIVE_STATS_BODY = new byte[] {
        (byte)'b', (byte)'p', (byte)'l', (byte)'i', (byte)'s', (byte)'t', (byte)'0', (byte)'0',
        (byte)0xd0, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01, 0x01,
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00,
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        0x00, 0x00, 0x00, 0x09
    };

    public static final int FLAG_MEDIA_DATA_PLAIN = 0x0002;
    public static final int FLAG_MEDIA_DATA_ENCRYPTED = 0x0006;
    public static final int FLAG_MEDIA_DATA = FLAG_MEDIA_DATA_PLAIN;
    public static final int FLAG_HEARTBEAT = 0x0000;

    // Verified 10-byte SPS for 1920x720 (120x45 macroblocks, zero cropping) matching commercial dongle ground truth
    // profile_idc=100 (High), level_idc=40 (Level 4.0), chroma_format_idc=1 (4:2:0), sps_id=0, poc_type=0
    private static final byte[] DEFAULT_SPS_1920X720 = new byte[] {
        (byte) 0x67, (byte) 0x64, (byte) 0x00, (byte) 0x28,
        (byte) 0xAC, (byte) 0xE8, (byte) 0x07, (byte) 0x80,
        (byte) 0x5B, (byte) 0x90
    };

    // Verified 11-byte SPS for BMW MGU22 2732x794 (171x50 macroblocks cropped by 4px width, 6px height)
    // profile_idc=100 (High), level_idc=40 (Level 4.0), chroma_format_idc=1 (4:2:0), sps_id=0, poc_type=0
    private static final byte[] DEFAULT_SPS_2732X794 = new byte[] {
        (byte) 0x67, (byte) 0x64, (byte) 0x00, (byte) 0x28,
        (byte) 0xAC, (byte) 0xE8, (byte) 0x02, (byte) 0xAC,
        (byte) 0x19, (byte) 0x7B, (byte) 0x91
    };

    // Verified 10-byte SPS for BMW MGU-48 viewAreas full canvas 2736x800 (171x50 = 8550 macroblocks, zero cropping)
    // profile_idc=100 (High), level_idc=42 (Level 4.2, MaxFS=8704 >= 8550 MBs), chroma_format_idc=1 (4:2:0)
    private static final byte[] DEFAULT_SPS_2736X800 = new byte[] {
        (byte) 0x67, (byte) 0x64, (byte) 0x00, (byte) 0x2A,
        (byte) 0xAC, (byte) 0xE8, (byte) 0x02, (byte) 0xAC,
        (byte) 0x19, (byte) 0x64
    };

    // Verified 4-byte PPS with CAVLC (entropy_coding_mode_flag = 0) matching Exp-Golomb macroblocks
    private static final byte[] DEFAULT_PPS = new byte[] {
        (byte) 0x68, (byte) 0xCE, (byte) 0x38, (byte) 0x80
    };

    public static byte[] getSpsBytes() {
        return DEFAULT_SPS_2732X794.clone();
    }

    public static byte[] getSps1920x720Bytes() {
        return DEFAULT_SPS_1920X720.clone();
    }

    public static byte[] getSps2736x800Bytes() {
        return DEFAULT_SPS_2736X800.clone();
    }

    public static byte[] getPpsBytes() {
        return DEFAULT_PPS.clone();
    }

    /**
     * Builds a 128-byte AirPlay video framing header in little-endian byte order (plaintext media default).
     */
    public static byte[] buildAirPlayVideoHeader(int payloadSize, int payloadType, long ntpTimestamp) {
        return buildAirPlayVideoHeader(payloadSize, payloadType, ntpTimestamp, 2732.0f, 794.0f, false);
    }

    public static byte[] buildAirPlayVideoHeader(int payloadSize, int payloadType, long ntpTimestamp, float width, float height) {
        return buildAirPlayVideoHeader(payloadSize, payloadType, ntpTimestamp, width, height, false);
    }

    /**
     * Builds a 128-byte AirPlay video framing header adhering to Apple AirPlay 2 screen mirroring spec:
     * - OP_VIDEO_CONFIG (1): plaintext avcC payload. params[0] = 0, params[1] = (width_f32_le, height_f32_le); small_param[1] sets 0x04 only when encrypted=true.
     * - OP_VIDEO_FRAME (0): AVCC length-prefixed NALUs. params[0] = timestamp.
     * - OP_KEEPALIVE (2): legacy heartbeat.
     * - OP_KEEPALIVE_WITH_BODY (5): stats-as-body heartbeat. params[14] second f32 = body length f32.
     */
    public static byte[] buildAirPlayVideoHeader(int payloadSize, int payloadType, long ntpTimestamp, float width, float height, boolean encrypted) {
        byte[] hdr = new byte[AIRPLAY_HEADER_SIZE];

        // Bytes 0..3: payload size (uint32_t little-endian)
        hdr[0] = (byte) (payloadSize & 0xFF);
        hdr[1] = (byte) ((payloadSize >> 8) & 0xFF);
        hdr[2] = (byte) ((payloadSize >> 16) & 0xFF);
        hdr[3] = (byte) ((payloadSize >> 24) & 0xFF);

        // Byte 4: opcode / payload type
        hdr[4] = (byte) (payloadType & 0xFF);

        // Bytes 6..7: flags (uint16_t little-endian); clear 0x04 unless payload stream is actually encrypted,
        // and keep small_param=0 for KeepAliveWithBody (opcode=5) per ScreenFrame spec.
        int flags;
        if (payloadType == TYPE_HEARTBEAT) {
            flags = FLAG_HEARTBEAT;
        } else if (payloadType == OP_KEEPALIVE_WITH_BODY) {
            flags = 0;
        } else if (!encrypted) {
            flags = FLAG_MEDIA_DATA_PLAIN;
        } else {
            flags = FLAG_MEDIA_DATA_ENCRYPTED;
        }
        hdr[6] = (byte) (flags & 0xFF);
        hdr[7] = (byte) ((flags >> 8) & 0xFF);

        // Bytes 8..15: NTP timestamp (uint64_t little-endian); KeepAlive (opcode=2) keeps params zeroed
        if (payloadType != TYPE_HEARTBEAT) {
            for (int i = 0; i < 8; i++) {
                hdr[8 + i] = (byte) ((ntpTimestamp >> (i * 8)) & 0xFF);
            }
        }

        if (payloadType == TYPE_CODEC_CONFIG) { // 1
            if (encrypted) {
                hdr[6] |= (byte) SMALL_PARAM_ENCRYPTED;
            }
            float effW = width > 0 ? width : 2732.0f;
            float effH = height > 0 ? height : 794.0f;
            writeCodecConfigViewportFloats(hdr, effW, effH);
        } else if (payloadType == OP_KEEPALIVE_WITH_BODY) { // 5
            // params[14] = hdr[120..128]; second f32 (bytes 124..128) carries body length as float32 LE
            int lenBits = Float.floatToRawIntBits((float) payloadSize);
            hdr[124] = (byte) (lenBits & 0xFF);
            hdr[125] = (byte) ((lenBits >> 8) & 0xFF);
            hdr[126] = (byte) ((lenBits >> 16) & 0xFF);
            hdr[127] = (byte) ((lenBits >> 24) & 0xFF);
        }

        return hdr;
    }

    /**
     * Builds a 128-byte CarPlay {@code ScreenOpCode::VideoConfig (1)} header aligned with Apple AirPlay
     * receivers: {@code params[0]=0} (no config PTS), {@code params[1]=(width, height) f32 LE}, and
     * {@code small_param[1]} set to {@code 0x04 (SMALL_PARAM_ENCRYPTED)} only when frames are encrypted
     * (without setting {@code RespectTimestamps 0x02} so decoded frames display immediately).
     */
    public static byte[] buildScreenConfigHeader(int bodySize, float width, float height, boolean encrypted) {
        byte[] hdr = new byte[AIRPLAY_HEADER_SIZE];
        hdr[0] = (byte) (bodySize & 0xFF);
        hdr[1] = (byte) ((bodySize >> 8) & 0xFF);
        hdr[2] = (byte) ((bodySize >> 16) & 0xFF);
        hdr[3] = (byte) ((bodySize >> 24) & 0xFF);
        hdr[4] = TYPE_CODEC_CONFIG;
        hdr[6] = encrypted ? (byte) SMALL_PARAM_ENCRYPTED : 0;

        float effW = width > 0 ? width : (float) DEFAULT_DISPLAY_WIDTH;
        float effH = height > 0 ? height : (float) DEFAULT_DISPLAY_HEIGHT;
        writeCodecConfigViewportFloats(hdr, effW, effH);
        return hdr;
    }

    /**
     * Populates {@code params[1]} (bytes 16..23) of AirPlay {@code VideoConfig (opcode=1)} with
     * {@code (width, height)} IEEE-754 float32 LE while keeping {@code bytes 24..127} zeroed.
     */
    private static void writeCodecConfigViewportFloats(byte[] hdr, float effW, float effH) {
        writeFloat32Le(hdr, 16, effW);
        writeFloat32Le(hdr, 20, effH);
    }

    private static void writeFloat32Le(byte[] buf, int offset, float val) {
        int bits = Float.floatToRawIntBits(val);
        buf[offset] = (byte) (bits & 0xFF);
        buf[offset + 1] = (byte) ((bits >> 8) & 0xFF);
        buf[offset + 2] = (byte) ((bits >> 16) & 0xFF);
        buf[offset + 3] = (byte) ((bits >> 24) & 0xFF);
    }

    /** Public lowercase hex formatter for safe protocol diagnostics (e.g. SPS/PPS avcC bytes). */
    public static String hexBytes(byte[] data, int maxLen) {
        return hexPrefix(data, maxLen);
    }

    /**
     * Strips inline codec parameter-set NAL units (H.264 SPS=7/PPS=8; HEVC VPS=32/SPS=33/PPS=34/SEI=39,40)
     * from AVCC 4-byte length-prefixed NAL units so encrypted {@code VideoFrame (opcode=0)} packets
     * match strict CarPlay receivers (e.g. BMW MGU22 {@code type=111}) that expect parameter sets
     * solely in {@code VideoConfig (opcode=1)}.
     */
    public static java.util.List<byte[]> stripInlineParameterSetNals(
            java.util.List<byte[]> nals, boolean isHevc) {
        java.util.List<byte[]> out = new java.util.ArrayList<>();
        if (nals == null || nals.isEmpty()) return out;
        for (byte[] nal : nals) {
            if (isHevc) {
                if (nal == null || nal.length < 6) continue;
                int nt = (nal[4] >>> 1) & 0x3F;
                if (nt >= 32 && nt <= 34) continue;
                if (nt == 39 || nt == 40) continue;
            } else {
                if (nal == null || nal.length <= 4) continue;
                int nt = nal[4] & 0x1F;
                if (nt == 7 || nt == 8) continue;
            }
            out.add(nal);
        }
        return out;
    }

    private static String hexPrefix(byte[] data, int maxLen) {
        if (data == null || data.length == 0 || maxLen <= 0) return "";
        int n = Math.min(data.length, maxLen);
        StringBuilder sb = new StringBuilder(n * 2);
        for (int i = 0; i < n; i++) {
            int v = data[i] & 0xFF;
            sb.append(Character.forDigit((v >>> 4) & 0xF, 16));
            sb.append(Character.forDigit(v & 0xF, 16));
        }
        return sb.toString();
    }

    /**
     * Builds a 128-byte CarPlay {@code ScreenOpCode::VideoFrame (0)} header used as the ChaCha20-Poly1305
     * AAD: {@code bodySize = plainLen + 16}, {@code small_param = 0}, {@code params[0] = ntpTimestamp LE}.
     */
    public static byte[] buildScreenFrameHeader(int wireBodySize, long ntpTimestamp) {
        byte[] hdr = new byte[AIRPLAY_HEADER_SIZE];
        hdr[0] = (byte) (wireBodySize & 0xFF);
        hdr[1] = (byte) ((wireBodySize >> 8) & 0xFF);
        hdr[2] = (byte) ((wireBodySize >> 16) & 0xFF);
        hdr[3] = (byte) ((wireBodySize >> 24) & 0xFF);
        hdr[4] = TYPE_VIDEO_BITSTREAM;
        for (int i = 0; i < 8; i++) {
            hdr[8 + i] = (byte) ((ntpTimestamp >> (i * 8)) & 0xFF);
        }
        return hdr;
    }

    /**
     * Computes 64-bit NTP timestamp anchored to the shared monotonic nanosecond clock
     * ({@link NtpTimingResponder#currentMonotonicNtp64()}) so video, audio, and 0xD3 timing stay aligned.
     */
    public static long currentNtpTimestamp() {
        return NtpTimingResponder.currentMonotonicNtp64();
    }

    /**
     * Builds an ISO/IEC 14496-15 avcC configuration record containing SPS and PPS
     * (without High Profile trailing extension bytes, matching catplay/cardeck).
     */
    public static byte[] buildAvcCRecord(int width, int height) {
        byte[] sps = (width == 1920 && height == 720)
            ? DEFAULT_SPS_1920X720
            : (width == 2736 && height == 800) ? DEFAULT_SPS_2736X800 : DEFAULT_SPS_2732X794;
        byte[] pps = DEFAULT_PPS;

        int totalLen = 6 + 2 + sps.length + 1 + 2 + pps.length;
        byte[] avcc = new byte[totalLen];

        int idx = 0;
        avcc[idx++] = 0x01; // configurationVersion = 1
        avcc[idx++] = sps[1]; // AVCProfileIndication = High Profile (100)
        avcc[idx++] = sps[2]; // profile_compatibility
        avcc[idx++] = sps[3]; // AVCLevelIndication (Level 4.0 = 40, Level 4.2 = 42)
        avcc[idx++] = (byte) 0xFF; // lengthSizeMinusOne = 3 (4 bytes)
        avcc[idx++] = (byte) 0xE1; // numOfSequenceParameterSets = 1

        // SPS length (big-endian uint16)
        avcc[idx++] = (byte) ((sps.length >> 8) & 0xFF);
        avcc[idx++] = (byte) (sps.length & 0xFF);
        System.arraycopy(sps, 0, avcc, idx, sps.length);
        idx += sps.length;

        // PPS
        avcc[idx++] = 0x01; // numOfPictureParameterSets = 1
        avcc[idx++] = (byte) ((pps.length >> 8) & 0xFF);
        avcc[idx++] = (byte) (pps.length & 0xFF);
        System.arraycopy(pps, 0, avcc, idx, pps.length);
        return avcc;
    }

    private static final class CachedIdr {
        final int width;
        final int height;
        final byte[] payload;
        CachedIdr(int width, int height, byte[] payload) {
            this.width = width;
            this.height = height;
            this.payload = payload;
        }
    }

    private static volatile CachedIdr cachedIdr = null;

    /**
     * Bit-level writer for constructing compliant H.264 syntax elements (Exp-Golomb ue, se).
     */
    private static final class BitWriter {
        private byte[] buf = new byte[8192];
        private int bitCount = 0;

        void writeBit(int b) {
            int byteIdx = bitCount >> 3;
            if (byteIdx >= buf.length) {
                byte[] nb = new byte[buf.length * 2];
                System.arraycopy(buf, 0, nb, 0, buf.length);
                buf = nb;
            }
            if ((b & 1) != 0) {
                buf[byteIdx] |= (byte) (1 << (7 - (bitCount & 7)));
            }
            bitCount++;
        }

        void writeBits(int val, int n) {
            for (int i = n - 1; i >= 0; i--) {
                writeBit((val >> i) & 1);
            }
        }

        void writeUe(int val) {
            int v = val + 1;
            int m = 31 - Integer.numberOfLeadingZeros(v);
            writeBits(0, m);
            writeBits(v, m + 1);
        }

        void writeSe(int val) {
            if (val <= 0) {
                writeUe(-val * 2);
            } else {
                writeUe(val * 2 - 1);
            }
        }

        byte[] toRbspWithAntiEmulation() {
            writeBit(1); // rbsp_trailing_bits
            while ((bitCount & 7) != 0) {
                writeBit(0);
            }
            int numBytes = bitCount >> 3;
            // Apply anti-emulation 0x000003
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(numBytes + 64);
            int zeroCount = 0;
            for (int i = 0; i < numBytes; i++) {
                int b = buf[i] & 0xFF;
                if (zeroCount == 2 && b <= 3) {
                    out.write(0x03);
                    zeroCount = 0;
                }
                out.write(b);
                if (b == 0) {
                    zeroCount++;
                } else {
                    zeroCount = 0;
                }
            }
            return out.toByteArray();
        }
    }

    /**
     * Generates a fully compliant, self-contained H.264 IDR slice RBSP
     * covering every macroblock in the frame (e.g. 171x50 = 8550 macroblocks for 2732x794).
     */
    public static byte[] generateFullIdrSlice(int mbWidth, int mbHeight) {
        return generateIdrSlice(0, mbWidth * mbHeight);
    }

    /**
     * Generates an H.264 IDR slice RBSP starting at firstMb covering numMbs macroblocks.
     * Complies fully with ITU-T H.264 Section 7.3.3 (Slice Header) and Section 7.3.5 / 9.2 (CAVLC Macroblock Layer):
     * - slice_type = 2 (I slice), producing 0xB8 matching commercial dongle log (0x65 0xB8)
     * - dec_ref_pic_marking for IDR (no_output_of_prior_pics_flag=0, long_term_reference_flag=0)
     * - macroblock layer contains mb_type=3 (I_16x16_2_0_0), intra_chroma_pred_mode=0, mb_qp_delta=0,
     *   and coeff_token=1 (TotalCoeff=0) for Intra16x16DCLevel, eliminating all decoder syntax faults.
     */
    public static byte[] generateIdrSlice(int firstMb, int numMbs) {
        return generateIdrSlice(firstMb, numMbs, 0);
    }

    public static byte[] generateIdrSlice(int firstMb, int numMbs, int sliceQpDelta) {
        BitWriter bw = new BitWriter();
        // Slice Header (ITU-T H.264 Section 7.3.3):
        bw.writeUe(firstMb); // first_mb_in_slice
        bw.writeUe(2); // slice_type = 2 (I slice) -> ue(2) produces 011, combined with firstMb=0 produces 0xB8
        bw.writeUe(0); // pic_parameter_set_id = 0
        bw.writeBits(0, 4); // frame_num = 0 (4 bits)
        bw.writeUe(0); // idr_pic_id = 0
        bw.writeBits(0, 4); // pic_order_cnt_lsb = 0 (4 bits)
        // dec_ref_pic_marking (Section 7.3.3.3, nal_ref_idc != 0 and IdrPicFlag == 1):
        bw.writeBit(0); // no_output_of_prior_pics_flag = 0
        bw.writeBit(0); // long_term_reference_flag = 0
        bw.writeSe(sliceQpDelta); // slice_qp_delta

        // Macroblock layer (ITU-T H.264 Section 7.3.5 / 9.2 CAVLC):
        for (int i = 0; i < numMbs; i++) {
            bw.writeUe(3); // mb_type = 3 (I_16x16_2_0_0: Intra 16x16 DC, cbp_chroma=0, cbp_luma=0) -> 00100 (5 bits)
            bw.writeUe(0); // intra_chroma_pred_mode = 0 (DC prediction) -> 1 (1 bit)
            bw.writeSe(0); // mb_qp_delta = 0 (se(0)) -> 1 (1 bit)
            // residual(0, 15): residual_block(Intra16x16DCLevel, 16):
            // Table 9-5 with nC = 0: TotalCoeff = 0, TrailingOnes = 0 -> 1 (1 bit)
            bw.writeBit(1);
        }
        return bw.toRbspWithAntiEmulation();
    }

    public static void resetCache() {
        cachedIdr = null;
    }

    /**
     * Builds MTU-safe multi-slice IDR NAL units (AVCC length-prefixed) covering the entire screen.
     * For 2732x794 (171x50 = 8550 MBs), divides into 8 slices of up to 1197 MBs each (~1202 bytes),
     * ensuring every resulting UDP datagram (with 128-byte AirPlay header) is <= 1335 bytes,
     * completely eliminating IP fragmentation packet drops over wireless links.
     */
    public static java.util.List<byte[]> buildMtuSafeIdrSlices(int width, int height) {
        return buildMtuSafeIdrSlices(width, height, 0);
    }

    /**
     * Builds MTU-safe multi-slice IDR NAL units with dynamic QP waterfall rolling.
     * Each of the 8 slices cycles its slice_qp_delta every 6 frames (0.3s at 20fps),
     * producing a distinct waterfall grayscale transition across macroblock rows
     * while guaranteeing zero IP fragmentation and all-IDR keyframes.
     */
    public static java.util.List<byte[]> buildMtuSafeIdrSlices(int width, int height, long frameIndex) {
        int mbW = (width + 15) / 16;
        int mbH = (height + 15) / 16;
        int totalMbs = mbW * mbH;
        int rowsPerSlice = (width == 1920 && height == 720) ? 6 : 7;
        int mbsPerSlice = mbW * rowsPerSlice;
        if (mbsPerSlice <= 0 || mbsPerSlice > totalMbs) mbsPerSlice = totalMbs;

        int[] qpDeltas = { -14, -10, -6, -2, 2, 6, 10, 14 };
        int roll = (int) ((frameIndex / 6) % qpDeltas.length);

        java.util.List<byte[]> slices = new java.util.ArrayList<>();
        int currentMb = 0;
        int sliceIdx = 0;
        while (currentMb < totalMbs) {
            int count = Math.min(mbsPerSlice, totalMbs - currentMb);
            int qp = qpDeltas[(sliceIdx + roll) % qpDeltas.length];
            byte[] sliceRbsp = generateIdrSlice(currentMb, count, qp);
            byte[] nalu = new byte[4 + 1 + sliceRbsp.length];
            int len = 1 + sliceRbsp.length;
            nalu[0] = (byte) ((len >> 24) & 0xFF);
            nalu[1] = (byte) ((len >> 16) & 0xFF);
            nalu[2] = (byte) ((len >> 8) & 0xFF);
            nalu[3] = (byte) (len & 0xFF);
            nalu[4] = 0x65; // NALU header: type 5 (IDR slice)
            System.arraycopy(sliceRbsp, 0, nalu, 5, sliceRbsp.length);
            slices.add(nalu);
            currentMb += count;
            sliceIdx++;
        }
        return slices;
    }

    /**
     * Builds a length-prefixed (AVCC format) H.264 IDR keyframe payload
     * covering all macroblocks for BMW MGU22 display.
     */
    public static byte[] buildIdrFrame(int width, int height) {
        CachedIdr cur = cachedIdr;
        if (cur != null && cur.width == width && cur.height == height) {
            return cur.payload;
        }
        int mbW = (width + 15) / 16;
        int mbH = (height + 15) / 16;
        byte[] slice = generateFullIdrSlice(mbW, mbH);
        byte[] payload = new byte[4 + 1 + slice.length];
        int len = 1 + slice.length;
        // 4-byte big-endian length prefix
        payload[0] = (byte) ((len >> 24) & 0xFF);
        payload[1] = (byte) ((len >> 16) & 0xFF);
        payload[2] = (byte) ((len >> 8) & 0xFF);
        payload[3] = (byte) (len & 0xFF);
        payload[4] = 0x65; // NALU header: type 5 (IDR slice)
        System.arraycopy(slice, 0, payload, 5, slice.length);
        cachedIdr = new CachedIdr(width, height, payload);
        return payload;
    }

    /**
     * Sends an AirPlay video packet over UDP and/or TCP.
     * Implements isolated dual-homed dispatch: TCP failure does not block UDP,
     * and UDP failure does not block TCP. If TCP write fails, the socket is cleanly closed.
     *
     * <p>Every dispatch attempt is counted in {@link VideoSendStats} so callers can tell whether a
     * datagram actually left the device instead of only knowing that injection was attempted.
     */
    public static void sendPacket(DatagramSocket udpSock, Socket tcpSock, InetAddress host, int port, byte[] header128, byte[] payload) throws Exception {
        int payloadLen = (payload != null) ? payload.length : 0;
        byte[] fullPacket = new byte[header128.length + payloadLen];
        System.arraycopy(header128, 0, fullPacket, 0, header128.length);
        if (payloadLen > 0) {
            System.arraycopy(payload, 0, fullPacket, header128.length, payloadLen);
        }

        boolean tcpSent = false;
        if (tcpSock != null && tcpSock.isConnected() && !tcpSock.isClosed()) {
            try {
                synchronized (tcpSock) {
                    if (tcpSock.isClosed()) {
                        VideoSendStats.onTcpUnavailable();
                    } else {
                        OutputStream out = tcpSock.getOutputStream();
                        out.write(fullPacket);
                        out.flush();
                        VideoSendStats.onTcpSent();
                        tcpSent = true;
                    }
                }
            } catch (Exception tcpEx) {
                VideoSendStats.onTcpFailed(tcpEx.getClass().getSimpleName());
                try { tcpSock.close(); } catch (Exception ignored) {}
            }
        } else {
            VideoSendStats.onTcpUnavailable();
        }

        if (udpSock != null && !udpSock.isClosed()) {
            try {
                DatagramPacket pkt = new DatagramPacket(fullPacket, fullPacket.length, host, port);
                udpSock.send(pkt);
                VideoSendStats.onUdpSent(payloadLen);
            } catch (Exception udpEx) {
                VideoSendStats.onUdpFailed(udpEx.getClass().getSimpleName());
            }
        } else if (!tcpSent) {
            VideoSendStats.onUdpUnavailable();
        }
    }

    /**
     * Injects an AirPlay video heartbeat (Type 2).
     */
    public static void injectHeartbeat(DatagramSocket udpSock, Socket tcpSock, InetAddress host, int port) {
        injectHeartbeat(udpSock, tcpSock, host, port, null);
    }

    /**
     * Injects an AirPlay video heartbeat (Type 2), serialized via {@code cipher} when TCP is active.
     */
    public static void injectHeartbeat(DatagramSocket udpSock, Socket tcpSock, InetAddress host, int port, VideoStreamCipher cipher) {
        try {
            long ntp = currentNtpTimestamp();
            byte[] hdr = buildAirPlayVideoHeader(0, TYPE_HEARTBEAT, ntp);
            sendControlOrConfigPacket(udpSock, tcpSock, host, port, hdr, null, cipher);
        } catch (Exception ignored) {}
    }

    /**
     * Encodes an Apple CarPlay {@code ScreenSenderStats} binary plist payload for opcode 5
     * ({@code KeepAliveWithBody}).
     */
    public static byte[] buildKeepAliveStatsBody(
            double txUsageAvg, int encoderCurrentFps, int sentFramesAvg, int queuedFramesAvg, double lossAvg) {
        java.util.Map<String, Object> stats = new java.util.LinkedHashMap<>();
        stats.put("txUsageAvg", Double.valueOf(txUsageAvg));
        stats.put("encoderCurrentFPS", Long.valueOf(Math.max(0, encoderCurrentFps)));
        stats.put("sentFramesAvg", Long.valueOf(Math.max(0, sentFramesAvg)));
        stats.put("queuedFramesAvg", Long.valueOf(Math.max(0, queuedFramesAvg)));
        stats.put("lossAvg", Double.valueOf(lossAvg));
        return BinaryPlistWriter.write(stats);
    }

    /**
     * Injects an AirPlay video stats heartbeat (Type 5 with ScreenSenderStats bplist body).
     */
    public static void injectStatsHeartbeat(DatagramSocket udpSock, Socket tcpSock, InetAddress host, int port) {
        injectStatsHeartbeat(udpSock, tcpSock, host, port, null);
    }

    /**
     * Injects an AirPlay video stats heartbeat (Type 5), serialized via {@code cipher} when TCP is active.
     */
    public static void injectStatsHeartbeat(DatagramSocket udpSock, Socket tcpSock, InetAddress host, int port, VideoStreamCipher cipher) {
        try {
            byte[] statsBody = (cipher != null && cipher.matchesSocket(tcpSock))
                ? cipher.drainKeepAliveStatsBody()
                : buildKeepAliveStatsBody(0.0, 20, 20, 0, 0.0);
            byte[] statsHdr = buildAirPlayVideoHeader(statsBody.length, OP_KEEPALIVE_WITH_BODY, 0L);
            sendControlOrConfigPacket(udpSock, tcpSock, host, port, statsHdr, statsBody, cipher);
        } catch (Exception ignored) {}
    }

    private static void sendControlOrConfigPacket(DatagramSocket udpSock, Socket tcpSock, InetAddress host, int port,
                                                  byte[] header128, byte[] payload, VideoStreamCipher cipher) throws Exception {
        if (cipher != null && cipher.matchesSocket(tcpSock)) {
            cipher.sendPlaintextPacket(tcpSock, header128, payload);
            return;
        }
        sendPacket(udpSock, tcpSock, host, port, header128, payload);
    }

    /**
     * Injects a full keyframe sequence: Codec Config (Type 1) followed by IDR Keyframe (Type 0).
     */
    public static boolean injectKeyFrameSequence(DatagramSocket udpSock, Socket tcpSock, InetAddress host, int port, int width, int height, ProbeSession.Log log) {
        if ((udpSock == null || udpSock.isClosed()) && (tcpSock == null || tcpSock.isClosed())) {
            if (log != null) {
                log.event("VIDEO_SOCKET_UNAVAILABLE", "视频通道套接字未就绪 (udpSock=" + udpSock + ")，放弃注入关键帧序列");
            }
            return false;
        }
        try {
            long ntp = currentNtpTimestamp();

            // 1. Send Heartbeat
            byte[] hbHdr = buildAirPlayVideoHeader(0, TYPE_HEARTBEAT, ntp);
            sendPacket(udpSock, tcpSock, host, port, hbHdr, null);

            // 2. Send Codec Config (Type 1 avcC) carrying width/height in header params[1]
            byte[] avcc = buildAvcCRecord(width, height);
            byte[] cfgHdr = buildAirPlayVideoHeader(avcc.length, TYPE_CODEC_CONFIG, ntp, (float) width, (float) height);
            sendPacket(udpSock, tcpSock, host, port, cfgHdr, avcc);
            if (log != null) {
                log.event("VIDEO_CODEC_CONFIG_INJECTED", "已向车机视频端口 " + port + " 注入 H.264 avcC (SPS+PPS) 描述符，字节数=" + avcc.length + " (" + width + "x" + height + ")");
            }

            // 3. Send MTU-Safe IDR Multi-Slices (Type 0, all <= 1207 bytes to prevent IP fragmentation)
            java.util.List<byte[]> slices = buildMtuSafeIdrSlices(width, height);
            for (byte[] sliceNalu : slices) {
                byte[] sliceHdr = buildAirPlayVideoHeader(sliceNalu.length, TYPE_VIDEO_BITSTREAM, ntp);
                sendPacket(udpSock, tcpSock, host, port, sliceHdr, sliceNalu);
            }
            if (log != null) {
                log.event("VIDEO_MTU_SLICES_INJECTED", "已向车机视频端口 " + port + " 注入 MTU 安全多片 IDR 帧：片数=" + slices.size() + " 每片<=1207B (零分片)");
            }

            // 4. Send single-packet full IDR frame (Type 0) as full-frame fallback
            byte[] idr = buildIdrFrame(width, height);
            byte[] idrHdr = buildAirPlayVideoHeader(idr.length, TYPE_VIDEO_BITSTREAM, ntp);
            sendPacket(udpSock, tcpSock, host, port, idrHdr, idr);
            if (log != null) {
                log.event("VIDEO_KEYFRAME_INJECTED", "已向车机视频端口 " + port + " 注入 " + width + "x" + height + " H.264 IDR 关键帧，字节数=" + idr.length + " (出画面就绪)");
            }
            return true;
        } catch (Exception e) {
            if (log != null) {
                log.event("VIDEO_INJECTION_WARN", "exception=" + e.getClass().getSimpleName());
            }
            return false;
        }
    }

    /**
     * Injects the Codec Config (Type 1 avcC) descriptor containing SPS and PPS.
     */
    public static void injectCodecConfig(DatagramSocket udpSock, Socket tcpSock, InetAddress host, int port, int width, int height) {
        try {
            long ntp = currentNtpTimestamp();
            byte[] avcc = buildAvcCRecord(width, height);
            byte[] cfgHdr = buildAirPlayVideoHeader(avcc.length, TYPE_CODEC_CONFIG, ntp, (float) width, (float) height);
            sendPacket(udpSock, tcpSock, host, port, cfgHdr, avcc);
        } catch (Exception ignored) {}
    }

    /**
     * Injects a rapid burst of keyframe sequences to saturate the receiver buffer and guarantee
     * decoder synchronization during screen handover windows (transferType=3 / forceKeyFrame).
     */
    public static void injectBurstKeyFrames(DatagramSocket udpSock, Socket tcpSock, InetAddress host, int port, int width, int height, int burstCount, ProbeSession.Log log) {
        for (int i = 0; i < burstCount; i++) {
            injectKeyFrameSequence(udpSock, tcpSock, host, port, width, height, (i == 0) ? log : null);
            if (i < burstCount - 1) {
                try { Thread.sleep(10L); } catch (InterruptedException ignored) {}
            }
        }
    }

    /**
     * Injects a continuous H.264 video frame (Type 0) to keep the head-unit decoding pipeline saturated.
     */
    public static void injectVideoFrame(DatagramSocket udpSock, Socket tcpSock, InetAddress host, int port, int width, int height) {
        try {
            long ntp = currentNtpTimestamp();
            java.util.List<byte[]> slices = buildMtuSafeIdrSlices(width, height);
            for (byte[] sliceNalu : slices) {
                byte[] sliceHdr = buildAirPlayVideoHeader(sliceNalu.length, TYPE_VIDEO_BITSTREAM, ntp);
                sendPacket(udpSock, tcpSock, host, port, sliceHdr, sliceNalu);
            }
        } catch (Exception ignored) {}
    }

    // ------------------------------------------------------------------------------------------------
    // VideoFrameSource-driven injection.
    //
    // The synthetic generator above stays as the default (pure-Java) path. These entry points let the
    // application layer supply a frame source built on the platform hardware encoder (MediaCodec) while
    // reusing exactly the same AirPlay 128-byte header framing and dual-homed UDP/TCP dispatch.
    // ------------------------------------------------------------------------------------------------

    /**
     * Pure-Java fallback frame source backed by the synthetic generator in this class.
     * Returns no keyframe until the negotiated width/height are known.
     */
    public static VideoFrameSource syntheticSource(final int width, final int height) {
        return new VideoFrameSource() {
            private long frameIndex = 0;

            @Override public String describe() { return "synthetic:" + width + "x" + height; }
            @Override public int width() { return width; }
            @Override public int height() { return height; }

            @Override public byte[] codecConfig() {
                try {
                    return buildAvcCRecord(width, height);
                } catch (Exception e) {
                    return null;
                }
            }

            @Override public synchronized java.util.List<byte[]> keyFrameNalUnits() {
                try {
                    return buildMtuSafeIdrSlices(width, height, frameIndex++);
                } catch (Exception e) {
                    return java.util.Collections.emptyList();
                }
            }

            @Override public void release() {}
        };
    }

    /**
     * Injects the Codec Config (Type 1 avcC) taken from a frame source.
     *
     * @return true when a configuration record was sent
     */
    public static boolean injectCodecConfigFromSource(DatagramSocket udpSock, Socket tcpSock, InetAddress host, int port,
                                                      int width, int height,
                                                      VideoFrameSource source, ProbeSession.Log log) {
        return injectCodecConfigFromSource(udpSock, tcpSock, host, port, width, height, source, log, null);
    }

    public static boolean injectCodecConfigFromSource(DatagramSocket udpSock, Socket tcpSock, InetAddress host, int port,
                                                      int width, int height,
                                                      VideoFrameSource source, ProbeSession.Log log,
                                                      VideoStreamCipher cipher) {
        if (source == null) return false;
        if ((udpSock == null || udpSock.isClosed()) && (tcpSock == null || tcpSock.isClosed())) {
            if (log != null) {
                log.event("VIDEO_SOCKET_UNAVAILABLE", "视频通道套接字未就绪 (udpSock=" + udpSock + ")，放弃注入描述符");
            }
            return false;
        }
        try {
            byte[] config = source.codecConfig();
            boolean isHevc = source.isHevc();
            boolean sent = sendCodecConfigBytes(udpSock, tcpSock, host, port, width, height, config, log, cipher, false, isHevc);
            if (sent) source.onCodecConfigSent(config);
            return sent;
        } catch (Exception e) {
            if (log != null) {
                log.event("VIDEO_INJECTION_WARN", "视频描述符注入异常: " + e.getClass().getSimpleName());
            }
            return false;
        }
    }

    /**
     * Re-sends a clean unencrypted {@code VideoConfig (opcode=1)} packet on an already-configured
     * {@link VideoStreamCipher} TCP stream (e.g., when {@code modesChanged MainScreen=Controller}
     * confirms screen takeover) without incrementing the ChaCha20 frame nonce counter.
     */
    public static boolean injectCodecConfigRefresh(Socket tcpSock, int port, int width, int height,
                                                   VideoFrameSource source, ProbeSession.Log log,
                                                   VideoStreamCipher cipher) {
        if (source == null || cipher == null || !cipher.matchesSocket(tcpSock) || !cipher.hasSentCodecConfig()) {
            return false;
        }
        try {
            byte[] avcc = source.codecConfig();
            if (avcc == null || avcc.length == 0) {
                return false;
            }
            boolean isHevc = source.isHevc();
            String desc = isHevc ? HevcBitstream.describeHvc1Config(avcc) : H264Bitstream.describeAvcC(avcc);
            byte[] cfgHdr = buildScreenConfigHeader(avcc.length, (float) width, (float) height, true);
            cipher.sendPlaintextPacket(tcpSock, cfgHdr, avcc);
            if (!cipher.matchesSocket(tcpSock)) {
                return false;
            }
            if (log != null) {
                log.event("VIDEO_CODEC_CONFIG_REFRESHED", "已向车机视频端口 " + port + " 刷新注入 "
                    + (isHevc ? "HEVC hvc1 (VPS+SPS+PPS)" : "H.264 avcC (SPS+PPS)") + " 描述符，字节数=" + avcc.length
                    + " (" + width + "x" + height + ", " + desc
                    + ", flags=0x04 encryptedStream=true, hdr24=" + hexPrefix(cfgHdr, 24) + ")");
            }
            return true;
        } catch (Exception e) {
            if (log != null) {
                log.event("VIDEO_INJECTION_WARN", "视频描述符刷新异常: " + e.getClass().getSimpleName());
            }
            return false;
        }
    }

    private static boolean sendCodecConfigBytes(DatagramSocket udpSock, Socket tcpSock, InetAddress host, int port,
                                                int width, int height, byte[] avcc, ProbeSession.Log log,
                                                VideoStreamCipher cipher, boolean includeLeadingHeartbeat) throws Exception {
        return sendCodecConfigBytes(udpSock, tcpSock, host, port, width, height, avcc, log, cipher, includeLeadingHeartbeat, false);
    }

    private static boolean sendCodecConfigBytes(DatagramSocket udpSock, Socket tcpSock, InetAddress host, int port,
                                                int width, int height, byte[] avcc, ProbeSession.Log log,
                                                VideoStreamCipher cipher, boolean includeLeadingHeartbeat,
                                                boolean isHevc) throws Exception {
        if (avcc == null || avcc.length == 0) return false;
        String desc = isHevc ? HevcBitstream.describeHvc1Config(avcc) : H264Bitstream.describeAvcC(avcc);
        String label = isHevc ? "HEVC hvc1 (VPS+SPS+PPS)" : "H.264 avcC (SPS+PPS)";
        boolean useCipher = (cipher != null && cipher.matchesSocket(tcpSock));
        if (useCipher) {
            byte[] cfgHdr = buildScreenConfigHeader(avcc.length, (float) width, (float) height, true);
            byte[] hbHdr = includeLeadingHeartbeat ? buildAirPlayVideoHeader(0, TYPE_HEARTBEAT, currentNtpTimestamp()) : null;
            boolean sentNow = cipher.sendConfigPacketOnce(tcpSock, hbHdr, cfgHdr, avcc);
            if (sentNow && log != null) {
                log.event("VIDEO_CODEC_CONFIG_INJECTED", "已向车机视频端口 " + port + " 注入 " + label + " 描述符，字节数=" + avcc.length
                    + " (" + width + "x" + height + ", " + desc + ", flags=0x04 encryptedStream=true, hdr24=" + hexPrefix(cfgHdr, 24) + ")");
            }
            return sentNow;
        }
        if (includeLeadingHeartbeat) {
            injectHeartbeat(udpSock, tcpSock, host, port, null);
        }
        long ntp = currentNtpTimestamp();
        byte[] cfgHdr = buildAirPlayVideoHeader(avcc.length, TYPE_CODEC_CONFIG, ntp, (float) width, (float) height, false);
        sendPacket(udpSock, tcpSock, host, port, cfgHdr, avcc);
        if (log != null) {
            log.event("VIDEO_CODEC_CONFIG_INJECTED", "已向车机视频端口 " + port + " 注入 " + label + " 描述符，字节数=" + avcc.length
                + " (" + width + "x" + height + ", " + desc + ", flags=0x02 plaintext, hdr24=" + hexPrefix(cfgHdr, 24) + ")");
        }
        return true;
    }

    public static boolean injectCodecConfigFromSource(DatagramSocket udpSock, Socket tcpSock, InetAddress host, int port,
                                                      VideoFrameSource source, ProbeSession.Log log) {
        return injectCodecConfigFromSource(udpSock, tcpSock, host, port, DEFAULT_DISPLAY_WIDTH, DEFAULT_DISPLAY_HEIGHT, source, log, null);
    }

    public static boolean injectCodecConfigFromSource(DatagramSocket udpSock, Socket tcpSock, InetAddress host, int port,
                                                      VideoFrameSource source, ProbeSession.Log log, VideoStreamCipher cipher) {
        return injectCodecConfigFromSource(udpSock, tcpSock, host, port, DEFAULT_DISPLAY_WIDTH, DEFAULT_DISPLAY_HEIGHT, source, log, cipher);
    }

    /**
     * Injects a keyframe (Type 0) taken from a frame source, splitting oversized NAL units on UDP
     * or sealing the complete access unit via ChaCha20-Poly1305 when TCP {@code cipher} is active.
     *
     * @return number of NAL units sent, or 0 when the source produced no frame
     */
    public static int injectKeyFrameFromSource(DatagramSocket udpSock, Socket tcpSock, InetAddress host, int port,
                                               VideoFrameSource source, ProbeSession.Log log) {
        return injectKeyFrameFromSource(udpSock, tcpSock, host, port, DEFAULT_DISPLAY_WIDTH, DEFAULT_DISPLAY_HEIGHT, source, log, null);
    }

    public static int injectKeyFrameFromSource(DatagramSocket udpSock, Socket tcpSock, InetAddress host, int port,
                                               VideoFrameSource source, ProbeSession.Log log, VideoStreamCipher cipher) {
        return injectKeyFrameFromSource(udpSock, tcpSock, host, port, DEFAULT_DISPLAY_WIDTH, DEFAULT_DISPLAY_HEIGHT, source, log, cipher);
    }

    public static int injectKeyFrameFromSource(DatagramSocket udpSock, Socket tcpSock, InetAddress host, int port,
                                               int width, int height, VideoFrameSource source, ProbeSession.Log log,
                                               VideoStreamCipher cipher) {
        return injectKeyFrameFromSource(udpSock, tcpSock, host, port, width, height, source, log, cipher, false);
    }

    public static int injectKeyFrameFromSource(DatagramSocket udpSock, Socket tcpSock, InetAddress host, int port,
                                               int width, int height, VideoFrameSource source, ProbeSession.Log log,
                                               VideoStreamCipher cipher, boolean stripInlineParamSets) {
        if (source == null) return 0;
        if ((udpSock == null || udpSock.isClosed()) && (tcpSock == null || tcpSock.isClosed())) {
            if (log != null) {
                log.event("VIDEO_SOCKET_UNAVAILABLE", "视频通道套接字未就绪 (udpSock=" + udpSock + ")，放弃注入关键帧");
            }
            return 0;
        }
        try {
            boolean useCipher = (cipher != null && cipher.matchesSocket(tcpSock));
            byte[] avccForInline = (useCipher && !stripInlineParamSets) ? source.codecConfig() : null;
            return sendKeyFrameNalUnits(udpSock, tcpSock, host, port, width, height,
                source.keyFrameNalUnits(), log, cipher, avccForInline, source.isHevc(), stripInlineParamSets);
        } catch (Exception e) {
            if (log != null) {
                log.event("VIDEO_INJECTION_WARN", "视频关键帧注入异常: " + e.getClass().getSimpleName());
            }
            return 0;
        }
    }

    /**
     * Non-blocking drain variant used after the first frame in a pump burst: queries
     * {@link VideoFrameSource#pollQueuedNalUnits()} with 0ms wait and transmits only if an encoded
     * access unit is already queued.
     */
    public static int injectQueuedFrameFromSource(DatagramSocket udpSock, Socket tcpSock, InetAddress host, int port,
                                                  int width, int height, VideoFrameSource source, ProbeSession.Log log,
                                                  VideoStreamCipher cipher) {
        return injectQueuedFrameFromSource(udpSock, tcpSock, host, port, width, height, source, log, cipher, false);
    }

    public static int injectQueuedIdrFrameFromSource(DatagramSocket udpSock, Socket tcpSock, InetAddress host, int port,
                                                     int width, int height, VideoFrameSource source,
                                                     ProbeSession.Log log, VideoStreamCipher cipher,
                                                     boolean stripInlineParamSets) {
        if (source == null) return 0;
        try {
            java.util.List<byte[]> nals = source.pollQueuedNalUnits();
            if (!VideoSyncDelayBuffer.isIdrAccessUnit(nals, source.isHevc())) return 0;
            return sendAccessUnitFromSource(udpSock, tcpSock, host, port, width, height,
                nals, source, log, cipher, stripInlineParamSets);
        } catch (RuntimeException unavailable) {
            return 0;
        }
    }

    public static int injectQueuedFrameFromSource(DatagramSocket udpSock, Socket tcpSock, InetAddress host, int port,
                                                  int width, int height, VideoFrameSource source, ProbeSession.Log log,
                                                  VideoStreamCipher cipher, boolean stripInlineParamSets) {
        if (source == null) return 0;
        if ((udpSock == null || udpSock.isClosed()) && (tcpSock == null || tcpSock.isClosed())) {
            return 0;
        }
        try {
            java.util.List<byte[]> nals = source.pollQueuedNalUnits();
            if (nals == null || nals.isEmpty()) {
                return 0;
            }
            boolean useCipher = (cipher != null && cipher.matchesSocket(tcpSock));
            byte[] avccForInline = (useCipher && !stripInlineParamSets) ? source.codecConfig() : null;
            return sendKeyFrameNalUnits(udpSock, tcpSock, host, port, width, height,
                nals, log, cipher, avccForInline, source.isHevc(), stripInlineParamSets);
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * Transmits a previously polled encoded access unit ({@code List<byte[]>}) through the exact
     * same framing and encryption path as {@link #injectQueuedFrameFromSource}.
     */
    public static int sendAccessUnitFromSource(DatagramSocket udpSock, Socket tcpSock, InetAddress host, int port,
                                               int width, int height, java.util.List<byte[]> nals,
                                               VideoFrameSource source, ProbeSession.Log log,
                                               VideoStreamCipher cipher, boolean stripInlineParamSets) {
        if (source == null || nals == null || nals.isEmpty()) return 0;
        if ((udpSock == null || udpSock.isClosed()) && (tcpSock == null || tcpSock.isClosed())) {
            return 0;
        }
        try {
            boolean useCipher = (cipher != null && cipher.matchesSocket(tcpSock));
            byte[] avccForInline = (useCipher && !stripInlineParamSets) ? source.codecConfig() : null;
            return sendKeyFrameNalUnits(udpSock, tcpSock, host, port, width, height,
                nals, log, cipher, avccForInline, source.isHevc(), stripInlineParamSets);
        } catch (Exception e) {
            return 0;
        }
    }

    private static int sendKeyFrameNalUnits(DatagramSocket udpSock, Socket tcpSock, InetAddress host, int port,
                                            int width, int height, java.util.List<byte[]> nals,
                                            ProbeSession.Log log, VideoStreamCipher cipher) throws Exception {
        return sendKeyFrameNalUnits(udpSock, tcpSock, host, port, width, height, nals, log, cipher, null);
    }

    private static int sendKeyFrameNalUnits(DatagramSocket udpSock, Socket tcpSock, InetAddress host, int port,
                                            int width, int height, java.util.List<byte[]> nals,
                                            ProbeSession.Log log, VideoStreamCipher cipher, byte[] avccForInline) throws Exception {
        return sendKeyFrameNalUnits(udpSock, tcpSock, host, port, width, height, nals, log, cipher, avccForInline, false, false);
    }

    private static int sendKeyFrameNalUnits(DatagramSocket udpSock, Socket tcpSock, InetAddress host, int port,
                                            int width, int height, java.util.List<byte[]> nals,
                                            ProbeSession.Log log, VideoStreamCipher cipher, byte[] avccForInline,
                                            boolean isHevc) throws Exception {
        return sendKeyFrameNalUnits(udpSock, tcpSock, host, port, width, height, nals, log, cipher, avccForInline, isHevc, false);
    }

    private static int sendKeyFrameNalUnits(DatagramSocket udpSock, Socket tcpSock, InetAddress host, int port,
                                            int width, int height, java.util.List<byte[]> nals,
                                            ProbeSession.Log log, VideoStreamCipher cipher, byte[] avccForInline,
                                            boolean isHevc, boolean stripInlineParamSets) throws Exception {
        if (nals == null || nals.isEmpty()) return 0;
        long ntp = currentNtpTimestamp();
        boolean useCipher = (cipher != null && cipher.matchesSocket(tcpSock));
        java.util.List<byte[]> effectiveNals;
        if (useCipher && stripInlineParamSets) {
            effectiveNals = stripInlineParameterSetNals(nals, isHevc);
            if (effectiveNals.isEmpty()) return 0;
        } else if (useCipher && avccForInline != null) {
            effectiveNals = isHevc
                ? HevcBitstream.ensureHevcKeyFrameHasVpsSpsPps(nals, avccForInline)
                : H264Bitstream.ensureIdrHasSpsPps(nals, avccForInline);
        } else {
            effectiveNals = nals;
        }

        boolean udpOnly = (udpSock != null && tcpSock == null);
        int oversizedThreshold = udpOnly ? MAX_UDP_SINGLE_NAL_PAYLOAD : MAX_VIDEO_PAYLOAD;
        int largest = 0;
        int oversized = 0;
        for (byte[] nalu : effectiveNals) {
            if (nalu == null || nalu.length == 0) continue;
            if (nalu.length > largest) largest = nalu.length;
            if (nalu.length > oversizedThreshold) oversized++;
        }

        if (useCipher) {
            byte[] accessUnit = H264Bitstream.concatAvccNalUnits(effectiveNals);
            if (accessUnit.length == 0) return 0;
            boolean ok = cipher.sendEncryptedVideoFrame(tcpSock, accessUnit, ntp, width, height, log);
            if (ok && log != null) {
                String typeList = isHevc ? HevcBitstream.nalTypeSummary(effectiveNals) : nalTypeSummary(effectiveNals);
                log.event("VIDEO_KEYFRAME_INJECTED", "已向车机视频端口 " + port + " 注入 ChaCha20 加密 "
                    + (isHevc ? "HEVC" : "H.264") + " 帧，NAL 单元数=" + effectiveNals.size()
                    + " nalTypes=[" + typeList + "]"
                    + (isHevc ? "（19/20/21=IRAP 关键帧）" : "（5=IDR 关键帧，1=非关键帧）")
                    + " 明文=" + accessUnit.length + "B 密文=" + (accessUnit.length + VideoStreamCipher.TAG_BYTES) + "B");
            }
            return ok ? effectiveNals.size() : 0;
        }

        int sent = 0;
        for (byte[] nalu : nals) {
            if (nalu == null || nalu.length == 0) continue;
            if (udpOnly && nalu.length > MAX_UDP_SINGLE_NAL_PAYLOAD) {
                for (byte[] chunk : splitPayload(nalu, MAX_VIDEO_PAYLOAD)) {
                    byte[] chunkHdr = buildAirPlayVideoHeader(chunk.length, TYPE_VIDEO_BITSTREAM, ntp, width, height, false);
                    sendPacket(udpSock, null, host, port, chunkHdr, chunk);
                }
                sent++;
            } else {
                byte[] sliceHdr = buildAirPlayVideoHeader(nalu.length, TYPE_VIDEO_BITSTREAM, ntp, width, height, false);
                sendPacket(udpSock, tcpSock, host, port, sliceHdr, nalu);
                sent++;
            }
        }
        if (log != null && sent > 0) {
            log.event("VIDEO_KEYFRAME_INJECTED", "已向车机视频端口 " + port + " 注入 H.264 码流，NAL 单元数=" + sent
                + " nalTypes=[" + nalTypeSummary(nals) + "]（5=IDR 关键帧，1=非关键帧）"
                + " 最大 NAL=" + largest + "B" + (oversized > 0 ? " 分片=" + oversized + (udpOnly ? "(UDP已分片)" : "") : " (单包直出)"));
        }
        return sent;
    }

    /**
     * Splits one payload into datagram-sized chunks.
     *
     * <p>Pure helper so the split rule is testable without a socket. An empty or null payload yields
     * an empty list, and a payload that already fits yields a single chunk that is the same array.
     */
    public static java.util.List<byte[]> splitPayload(byte[] payload, int maxPayload) {
        java.util.List<byte[]> chunks = new java.util.ArrayList<>();
        if (payload == null || payload.length == 0) return chunks;
        int limit = maxPayload <= 0 ? MAX_VIDEO_PAYLOAD : maxPayload;
        if (payload.length <= limit) {
            chunks.add(payload);
            return chunks;
        }
        int offset = 0;
        while (offset < payload.length) {
            int length = Math.min(limit, payload.length - offset);
            byte[] chunk = new byte[length];
            System.arraycopy(payload, offset, chunk, 0, length);
            chunks.add(chunk);
            offset += length;
        }
        return chunks;
    }

    /**
     * Injects a keyframe sequence (heartbeat, then Codec Config, then keyframe) from a frame source.
     *
     * <p>Resolves both {@code avcC} and keyframe NALs before transmitting so a hardware encoder that
     * emits {@code BUFFER_FLAG_CODEC_CONFIG} lazily alongside its first keyframe never transmits an
     * IDR frame ahead of {@code TYPE_CODEC_CONFIG}.
     */
    public static boolean injectKeyFrameSequenceFromSource(DatagramSocket udpSock, Socket tcpSock, InetAddress host, int port,
                                                           int width, int height, VideoFrameSource source, ProbeSession.Log log) {
        return injectKeyFrameSequenceFromSource(udpSock, tcpSock, host, port, width, height, source, log, null);
    }

    public static boolean injectKeyFrameSequenceFromSource(DatagramSocket udpSock, Socket tcpSock, InetAddress host, int port,
                                                           int width, int height, VideoFrameSource source, ProbeSession.Log log,
                                                           VideoStreamCipher cipher) {
        if (source == null) {
            return injectKeyFrameSequence(udpSock, tcpSock, host, port, width, height, log);
        }
        if ((udpSock == null || udpSock.isClosed()) && (tcpSock == null || tcpSock.isClosed())) {
            if (log != null) {
                log.event("VIDEO_SOCKET_UNAVAILABLE", "视频通道套接字未就绪 (udpSock=" + udpSock + ")，放弃注入关键帧序列");
            }
            return false;
        }
        try {
            boolean useCipher = (cipher != null && cipher.matchesSocket(tcpSock));
            boolean isHevc = source.isHevc();
            boolean needConfig = !useCipher || !cipher.hasSentCodecConfig();
            byte[] avcc = needConfig ? source.codecConfig() : null;
            java.util.List<byte[]> nals = source.keyFrameNalUnits();
            if (needConfig && (avcc == null || avcc.length == 0)) {
                avcc = source.codecConfig();
            }
            if (needConfig) {
                if (!useCipher) {
                    injectHeartbeat(udpSock, tcpSock, host, port, null);
                }
                if (sendCodecConfigBytes(udpSock, tcpSock, host, port, width, height, avcc, log, cipher, false, isHevc)) {
                    source.onCodecConfigSent(avcc);
                }
            }
            byte[] avccForInline = avcc != null ? avcc : (useCipher ? source.codecConfig() : null);
            return sendKeyFrameNalUnits(udpSock, tcpSock, host, port, width, height, nals, log, cipher, avccForInline, isHevc) > 0;
        } catch (Exception e) {
            if (log != null) {
                log.event("VIDEO_INJECTION_WARN", "视频关键帧序列注入异常: " + e.getClass().getSimpleName());
            }
            return false;
        }
    }

    /**
     * Injects a burst of keyframe sequences from a frame source. Passing null keeps the original
     * synthetic burst behavior.
     *
     * <p>Each iteration first asks the source for an IDR, because hardware encoders otherwise emit
     * keyframes only at their configured interval.
     */
    public static void injectBurstKeyFramesFromSource(DatagramSocket udpSock, Socket tcpSock, InetAddress host, int port,
                                                      int width, int height, int burstCount,
                                                      VideoFrameSource source, ProbeSession.Log log) {
        injectBurstKeyFramesFromSource(udpSock, tcpSock, host, port, width, height, burstCount, source, log, null);
    }

    public static void injectBurstKeyFramesFromSource(DatagramSocket udpSock, Socket tcpSock, InetAddress host, int port,
                                                      int width, int height, int burstCount,
                                                      VideoFrameSource source, ProbeSession.Log log,
                                                      VideoStreamCipher cipher) {
        if (source == null) {
            injectBurstKeyFrames(udpSock, tcpSock, host, port, width, height, burstCount, log);
            return;
        }
        for (int i = 0; i < burstCount; i++) {
            try { source.requestKeyFrame(); } catch (Exception ignored) {}
            boolean useCipher = (cipher != null && cipher.matchesSocket(tcpSock));
            if (i == 0 && (!useCipher || !cipher.hasSentCodecConfig())) {
                injectKeyFrameSequenceFromSource(udpSock, tcpSock, host, port, width, height, source, log, cipher);
            } else {
                injectKeyFrameFromSource(udpSock, tcpSock, host, port, width, height, source, (i == 0) ? log : null, cipher);
            }
            if (i < burstCount - 1) {
                try { Thread.sleep(10L); } catch (InterruptedException ignored) {}
            }
        }
    }

    /**
     * Summarises H.264 NAL unit types from AVCC length-prefixed NAL units, for device logs.
     *
     * @return comma-separated types, for example {@code 5,1,1}
     */
    public static String nalTypeSummary(java.util.List<byte[]> nals) {
        if (nals == null) return "";
        StringBuilder sb = new StringBuilder();
        for (byte[] nalu : nals) {
            if (nalu == null || nalu.length <= 4) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(nalu[4] & 0x1F);
        }
        return sb.toString();
    }

    private H264VideoStreamer() {}
}
