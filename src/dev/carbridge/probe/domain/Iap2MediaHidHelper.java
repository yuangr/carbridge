// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-Java iAP2 media/HID protocol helper (zero {@code android.*} dependencies):
 * <ul>
 *   <li>Parses iAP2 {@code 0x6800 StartHID} USB HID Consumer Control ({@code Usage Page 0x0C})
 *       report descriptors and edge-decodes {@code 0x6802 AccessoryHIDReport} steering-wheel keys.</li>
 *   <li>Builds iAP2 {@code 0x5001 NowPlayingUpdates} control session TLV payloads to activate
 *       head-unit steering-wheel track controls and populate instrument cluster / HUD track display.</li>
 *   <li>Summarizes iAP2 {@code 0x5200 StartRouteGuidanceUpdates} payloads for read-only cluster
 *       navigation diagnostics.</li>
 * </ul>
 */
public final class Iap2MediaHidHelper {

    public static final int MSG_START_NOW_PLAYING_UPDATES = 0x5000;
    public static final int MSG_NOW_PLAYING_UPDATES = 0x5001;
    public static final int MSG_STOP_NOW_PLAYING_UPDATES = 0x5002;
    public static final int MSG_START_ROUTE_GUIDANCE_UPDATES = 0x5200;
    public static final int MSG_STOP_ROUTE_GUIDANCE_UPDATES = 0x5203;
    public static final int MSG_START_HID = 0x6800;
    public static final int MSG_ACCESSORY_HID_REPORT = 0x6802;
    public static final int MSG_STOP_HID = 0x6803;

    private static final int USAGE_PAGE_CONSUMER = 0x0C;
    public static final int USAGE_PAGE_TELEPHONY = 0x0B;
    private static final int MAX_UTF8_FIELD_BYTES = 128;

    private Iap2MediaHidHelper() {}

    public enum ConsumerAction {
        NEXT_TRACK,
        PREV_TRACK,
        PLAY_PAUSE,
        PLAY,
        PAUSE,
        MUTE,
        VOLUME_UP,
        VOLUME_DOWN,
        VOICE_ASSIST,
        PHONE_HOOK_SWITCH,
        PHONE_DROP,
        PHONE_MUTE
    }

    public static final class NowPlayingInfo {
        public final boolean hasSession;
        public final boolean isPlaying;
        public final String title;
        public final String artist;
        public final String album;
        public final String appName;
        public final String packageName;
        public final long durationMs;
        public final long elapsedMs;
        public final byte[] artworkJpeg;

        public NowPlayingInfo(
                boolean hasSession,
                boolean isPlaying,
                String title,
                String artist,
                String album,
                String appName,
                String packageName,
                long durationMs,
                long elapsedMs) {
            this(hasSession, isPlaying, title, artist, album, appName, packageName, durationMs, elapsedMs, null);
        }

        public NowPlayingInfo(
                boolean hasSession,
                boolean isPlaying,
                String title,
                String artist,
                String album,
                String appName,
                String packageName,
                long durationMs,
                long elapsedMs,
                byte[] artworkJpeg) {
            this.hasSession = hasSession;
            this.isPlaying = hasSession && isPlaying;
            this.title = title != null ? title.trim() : "";
            this.artist = artist != null ? artist.trim() : "";
            this.album = album != null ? album.trim() : "";
            this.appName = appName != null ? appName.trim() : "";
            this.packageName = packageName != null ? packageName.trim() : "";
            this.durationMs = Math.max(0L, durationMs);
            this.elapsedMs = Math.max(0L, elapsedMs);
            if (artworkJpeg != null && artworkJpeg.length > 0
                    && artworkJpeg.length <= Iap2FileTransferSession.MAX_ARTWORK_BYTES) {
                this.artworkJpeg = artworkJpeg.clone();
            } else {
                this.artworkJpeg = null;
            }
        }

        public static NowPlayingInfo stopped() {
            return new NowPlayingInfo(false, false, "", "", "", "CarBridge", "", 0L, 0L, null);
        }

        public long progressBucketSec() {
            return hasSession ? (elapsedMs / 1000L) : 0L;
        }

        /** Fingerprint ignoring fine-grained elapsedMs drift so unchanged tracks are not spammed. */
        public String contentFingerprint() {
            return (hasSession ? "1" : "0") + "|" + (isPlaying ? "1" : "0")
                + "|" + title + "|" + artist + "|" + album + "|" + appName
                + "|" + packageName + "|" + durationMs
                + "|" + artworkFingerprint();
        }

        private long artworkFingerprint() {
            if (artworkJpeg == null || artworkJpeg.length == 0) {
                return 0L;
            }
            long hash = 0xCBF29CE484222325L ^ artworkJpeg.length;
            int step = Math.max(1, artworkJpeg.length / 64);
            for (int i = 0; i < artworkJpeg.length; i += step) {
                hash ^= (artworkJpeg[i] & 0xFFL);
                hash *= 0x100000001B3L;
            }
            return hash == 0L ? 1L : hash;
        }

        public long persistentId() {
            String key = packageName + "|" + title + "|" + artist + "|" + album;
            long h = 0xCBF29CE484222325L;
            for (int i = 0; i < key.length(); i++) {
                h ^= key.charAt(i);
                h *= 0x100000001B3L;
            }
            return h == 0L ? 1L : h;
        }
    }

    public static final class BitBinding {
        public final int reportId;
        public final int bitOffset;
        public final ConsumerAction action;

        BitBinding(int reportId, int bitOffset, ConsumerAction action) {
            this.reportId = reportId;
            this.bitOffset = bitOffset;
            this.action = action;
        }
    }

    public static final class ArrayField {
        public final int reportId;
        public final int bitOffset;
        public final int reportSizeBits;
        public final int usageMin;
        public final int usageMax;
        public final int usagePage;

        ArrayField(int reportId, int bitOffset, int reportSizeBits, int usageMin, int usageMax) {
            this(reportId, bitOffset, reportSizeBits, usageMin, usageMax, USAGE_PAGE_CONSUMER);
        }

        ArrayField(int reportId, int bitOffset, int reportSizeBits, int usageMin, int usageMax, int usagePage) {
            this.reportId = reportId;
            this.bitOffset = bitOffset;
            this.reportSizeBits = reportSizeBits;
            this.usageMin = usageMin;
            this.usageMax = usageMax;
            this.usagePage = usagePage;
        }
    }

    public static final class ConsumerReportMap {
        public final boolean usesReportId;
        public final List<BitBinding> bitBindings;
        public final List<ArrayField> arrayFields;

        ConsumerReportMap(boolean usesReportId, List<BitBinding> bitBindings, List<ArrayField> arrayFields) {
            this.usesReportId = usesReportId;
            this.bitBindings = Collections.unmodifiableList(bitBindings);
            this.arrayFields = Collections.unmodifiableList(arrayFields);
        }

        public boolean hasBindings() {
            return !bitBindings.isEmpty() || !arrayFields.isEmpty();
        }

        public EnumSet<ConsumerAction> decodeReport(byte[] report) {
            EnumSet<ConsumerAction> out = EnumSet.noneOf(ConsumerAction.class);
            if (report == null || report.length == 0 || !hasBindings()) {
                return out;
            }
            int reportId = 0;
            int dataStartByte = 0;
            if (usesReportId) {
                reportId = report[0] & 0xFF;
                dataStartByte = 1;
                if (report.length <= 1) {
                    return out;
                }
            }
            int dataBits = (report.length - dataStartByte) * 8;
            for (BitBinding b : bitBindings) {
                if (usesReportId && b.reportId != reportId) {
                    continue;
                }
                if (b.bitOffset < 0 || b.bitOffset >= dataBits) {
                    continue;
                }
                int byteIdx = dataStartByte + (b.bitOffset >>> 3);
                int bitMask = 1 << (b.bitOffset & 7);
                if ((report[byteIdx] & bitMask) != 0) {
                    out.add(b.action);
                }
            }
            for (ArrayField af : arrayFields) {
                if (usesReportId && af.reportId != reportId) {
                    continue;
                }
                if (af.bitOffset < 0 || af.bitOffset + af.reportSizeBits > dataBits) {
                    continue;
                }
                int rawVal = readUnsignedBits(report, dataStartByte, af.bitOffset, af.reportSizeBits);
                if (rawVal <= 0) {
                    continue;
                }
                ConsumerAction act = mapUsageForPage(af.usagePage, rawVal);
                if (act != null && (af.usageMax < 0 || (rawVal >= af.usageMin && rawVal <= af.usageMax))) {
                    out.add(act);
                }
            }
            return out;
        }

        public String describeBindings() {
            if (!hasBindings()) {
                return "none";
            }
            StringBuilder sb = new StringBuilder();
            for (BitBinding b : bitBindings) {
                if (sb.length() > 0) sb.append(',');
                sb.append(b.action.name()).append("@b").append(b.bitOffset);
                if (usesReportId) {
                    sb.append("(id=").append(b.reportId).append(')');
                }
            }
            for (ArrayField af : arrayFields) {
                if (sb.length() > 0) sb.append(',');
                sb.append("ARRAY").append(af.reportSizeBits).append("@b").append(af.bitOffset);
                if (usesReportId) {
                    sb.append("(id=").append(af.reportId).append(')');
                }
            }
            return sb.toString();
        }
    }

    public static final class StartHidResult {
        public final int componentId;
        public final int vendorId;
        public final int productId;
        public final int descriptorLen;
        public final ConsumerReportMap reportMap;

        StartHidResult(int componentId, int vendorId, int productId, int descriptorLen, ConsumerReportMap reportMap) {
            this.componentId = componentId;
            this.vendorId = vendorId;
            this.productId = productId;
            this.descriptorLen = descriptorLen;
            this.reportMap = reportMap;
        }

        public String summary() {
            return String.format(Locale.ROOT,
                "comp=%d vid=0x%04X pid=0x%04X descLen=%d usesRid=%s bindings=[%s]",
                componentId, vendorId & 0xFFFF, productId & 0xFFFF, descriptorLen,
                reportMap != null && reportMap.usesReportId,
                reportMap != null ? reportMap.describeBindings() : "none");
        }
    }

    public static final class HidReportResult {
        public final int componentId;
        public final String reportHex;
        public final List<ConsumerAction> risingActions;
        public final EnumSet<ConsumerAction> activeActions;

        HidReportResult(
                int componentId,
                String reportHex,
                List<ConsumerAction> risingActions,
                EnumSet<ConsumerAction> activeActions) {
            this.componentId = componentId;
            this.reportHex = reportHex;
            this.risingActions = Collections.unmodifiableList(risingActions);
            this.activeActions = activeActions;
        }
    }

    private static final class ComponentState {
        final ConsumerReportMap reportMap;
        EnumSet<ConsumerAction> activeActions = EnumSet.noneOf(ConsumerAction.class);

        ComponentState(ConsumerReportMap reportMap) {
            this.reportMap = reportMap;
        }
    }

    /** Stateful per-session HID registry mapping {@code HIDComponentIdentifier} to its descriptor & edge state. */
    public static final class SessionState {
        private final Map<Integer, ComponentState> components = new LinkedHashMap<>();

        public StartHidResult onStartHid(byte[] data, int offset, int size) {
            int compId = -1;
            int vid = 0;
            int pid = 0;
            byte[] descriptor = null;
            List<TlvParam> params = parseControlTlvs(data, offset, size);
            for (TlvParam p : params) {
                if (p.id == 0 && p.value.length == 2) {
                    compId = ((p.value[0] & 0xFF) << 8) | (p.value[1] & 0xFF);
                } else if (p.id == 1 && p.value.length == 2) {
                    vid = ((p.value[0] & 0xFF) << 8) | (p.value[1] & 0xFF);
                } else if (p.id == 2 && p.value.length == 2) {
                    pid = ((p.value[0] & 0xFF) << 8) | (p.value[1] & 0xFF);
                } else if (p.id == 4 && p.value.length > 0) {
                    descriptor = p.value;
                }
            }
            ConsumerReportMap map = parseConsumerDescriptor(descriptor);
            if (compId >= 0) {
                components.put(compId, new ComponentState(map));
            }
            return new StartHidResult(compId, vid, pid, descriptor != null ? descriptor.length : 0, map);
        }

        public HidReportResult onAccessoryHidReport(byte[] data, int offset, int size) {
            int compId = -1;
            byte[] report = null;
            List<TlvParam> params = parseControlTlvs(data, offset, size);
            for (TlvParam p : params) {
                if (p.id == 0 && p.value.length == 2) {
                    compId = ((p.value[0] & 0xFF) << 8) | (p.value[1] & 0xFF);
                } else if (p.id == 1) {
                    report = p.value;
                }
            }
            String hex = formatHex(report, 0, report != null ? report.length : 0, 16);
            ComponentState st = compId >= 0 ? components.get(compId) : null;
            if (st == null || report == null || report.length == 0) {
                return new HidReportResult(compId, hex, Collections.emptyList(), EnumSet.noneOf(ConsumerAction.class));
            }
            EnumSet<ConsumerAction> current = st.reportMap.decodeReport(report);
            List<ConsumerAction> rising = new ArrayList<>();
            for (ConsumerAction act : current) {
                if (!st.activeActions.contains(act)) {
                    rising.add(act);
                }
            }
            st.activeActions = current;
            return new HidReportResult(compId, hex, rising, EnumSet.copyOf(current));
        }

        public int onStopHid(byte[] data, int offset, int size) {
            int compId = -1;
            List<TlvParam> params = parseControlTlvs(data, offset, size);
            for (TlvParam p : params) {
                if (p.id == 0 && p.value.length == 2) {
                    compId = ((p.value[0] & 0xFF) << 8) | (p.value[1] & 0xFF);
                    break;
                }
            }
            if (compId >= 0) {
                components.remove(compId);
            }
            return compId;
        }

        public void reset() {
            components.clear();
        }
    }

    /** Parses a USB HID Report Descriptor for Consumer Control ({@code Usage Page 0x0C}) inputs. */
    public static ConsumerReportMap parseConsumerDescriptor(byte[] desc) {
        List<BitBinding> bitBindings = new ArrayList<>();
        List<ArrayField> arrayFields = new ArrayList<>();
        if (desc == null || desc.length == 0) {
            return new ConsumerReportMap(false, bitBindings, arrayFields);
        }

        int usagePage = 0;
        int reportSize = 0;
        int reportCount = 0;
        int reportId = 0;
        boolean usesReportId = false;
        Map<Integer, Integer> bitOffsetsByReportId = new HashMap<>();

        List<Integer> localUsages = new ArrayList<>();
        int usageMin = -1;
        int usageMax = -1;

        int i = 0;
        while (i < desc.length) {
            int prefix = desc[i++] & 0xFF;
            if (prefix == 0xFE) {
                // Long item: [0xFE][dataSize][longTag][data...]
                if (i + 1 >= desc.length) break;
                int dataSize = desc[i] & 0xFF;
                i += 2 + dataSize;
                continue;
            }
            int sizeCode = prefix & 0x03;
            int dataLen = (sizeCode == 3) ? 4 : sizeCode;
            int type = (prefix >>> 2) & 0x03;
            int tag = (prefix >>> 4) & 0x0F;
            if (i + dataLen > desc.length) {
                break;
            }
            int val = 0;
            for (int k = 0; k < dataLen; k++) {
                val |= (desc[i + k] & 0xFF) << (k * 8);
            }
            i += dataLen;

            if (type == 1) { // Global item
                if (tag == 0) {
                    usagePage = val;
                } else if (tag == 7) {
                    reportSize = val;
                } else if (tag == 8) {
                    reportId = val & 0xFF;
                    usesReportId = true;
                } else if (tag == 9) {
                    reportCount = val;
                }
            } else if (type == 2) { // Local item
                if (tag == 0) {
                    localUsages.add(val);
                } else if (tag == 1) {
                    usageMin = val;
                } else if (tag == 2) {
                    usageMax = val;
                }
            } else if (type == 0) { // Main item
                if (tag == 8) { // Input
                    int curBitOffset = bitOffsetsByReportId.getOrDefault(reportId, 0);
                    boolean isConstant = (val & 0x01) != 0;
                    boolean isVariable = (val & 0x02) != 0;
                    if (!isConstant
                            && (usagePage == USAGE_PAGE_CONSUMER || usagePage == USAGE_PAGE_TELEPHONY)
                            && reportSize > 0 && reportCount > 0) {
                        if (isVariable) {
                            for (int idx = 0; idx < reportCount; idx++) {
                                int usage = -1;
                                if (!localUsages.isEmpty()) {
                                    usage = localUsages.get(Math.min(idx, localUsages.size() - 1));
                                } else if (usageMin >= 0 && usageMax >= usageMin) {
                                    usage = Math.min(usageMin + idx, usageMax);
                                }
                                ConsumerAction act = mapUsageForPage(usagePage, usage);
                                if (act != null && reportSize == 1) {
                                    bitBindings.add(new BitBinding(reportId, curBitOffset + idx, act));
                                }
                            }
                        } else if (reportSize == 8 || reportSize == 16) {
                            for (int idx = 0; idx < reportCount; idx++) {
                                arrayFields.add(new ArrayField(
                                    reportId, curBitOffset + (idx * reportSize), reportSize,
                                    usageMin, usageMax, usagePage));
                            }
                        }
                    }
                    bitOffsetsByReportId.put(reportId, curBitOffset + (reportSize * reportCount));
                }
                // Reset local items after any Main item (Input/Output/Feature/Collection/EndCollection).
                localUsages.clear();
                usageMin = -1;
                usageMax = -1;
            }
        }
        return new ConsumerReportMap(usesReportId, bitBindings, arrayFields);
    }

    public static ConsumerAction mapUsageForPage(int usagePage, int usage) {
        if (usagePage == USAGE_PAGE_TELEPHONY) {
            return mapTelephonyUsage(usage);
        }
        if (usagePage == USAGE_PAGE_CONSUMER) {
            return mapConsumerUsage(usage);
        }
        return null;
    }

    public static ConsumerAction mapTelephonyUsage(int usage) {
        switch (usage) {
            case 0x20: return ConsumerAction.PHONE_HOOK_SWITCH;
            case 0x26: return ConsumerAction.PHONE_DROP;
            case 0x2F: return ConsumerAction.PHONE_MUTE;
            default: return null;
        }
    }

    public static ConsumerAction mapConsumerUsage(int usage) {
        switch (usage) {
            case 0xB5: return ConsumerAction.NEXT_TRACK;
            case 0xB6: return ConsumerAction.PREV_TRACK;
            case 0xCD: return ConsumerAction.PLAY_PAUSE;
            case 0xB0: return ConsumerAction.PLAY;
            case 0xB1:
            case 0xB7: return ConsumerAction.PAUSE;
            case 0xE2: return ConsumerAction.MUTE;
            case 0xE9: return ConsumerAction.VOLUME_UP;
            case 0xEA: return ConsumerAction.VOLUME_DOWN;
            case 0xCF: return ConsumerAction.VOICE_ASSIST;
            default: return null;
        }
    }

    /**
     * Builds a bare iAP2 Control Session payload ({@code 40 40 [len] 50 01 ...}) for
     * {@code NowPlayingUpdates (0x5001)} containing {@code MediaItemAttributes (0)} and
     * {@code PlaybackAttributes (1)}.
     */
    public static byte[] buildNowPlayingUpdateControlPayload(NowPlayingInfo rawInfo) {
        return buildNowPlayingUpdateControlPayload(rawInfo, -1);
    }

    /**
     * Builds a full {@code NowPlayingUpdates (0x5001)} control payload with an optional
     * {@code MediaItemArtworkFileTransferIdentifier (TLV 0x1A)} binding album artwork.
     */
    public static byte[] buildNowPlayingUpdateControlPayload(NowPlayingInfo rawInfo, int artworkFileTransferId) {
        NowPlayingInfo info = rawInfo != null ? rawInfo : NowPlayingInfo.stopped();
        ByteArrayOutputStream params = new ByteArrayOutputStream(256);

        if (info.hasSession) {
            ByteArrayOutputStream mediaItem = new ByteArrayOutputStream(160);
            writeU64Tlv(mediaItem, 0, info.persistentId());
            String title = !info.title.isEmpty() ? info.title
                : (!info.appName.isEmpty() ? info.appName : "CarBridge Audio");
            writeUtf8Tlv(mediaItem, 1, title);
            if (info.durationMs > 0L) {
                writeU32Tlv(mediaItem, 4, info.durationMs);
            }
            if (!info.album.isEmpty()) {
                writeUtf8Tlv(mediaItem, 6, info.album);
            }
            if (!info.artist.isEmpty()) {
                writeUtf8Tlv(mediaItem, 12, info.artist);
            }
            if (artworkFileTransferId >= 0 && artworkFileTransferId <= 255) {
                writeU8Tlv(mediaItem, 0x1A, artworkFileTransferId);
            }
            writeTlv(params, 0, mediaItem.toByteArray());
        }

        ByteArrayOutputStream playback = new ByteArrayOutputStream(96);
        int status = !info.hasSession ? 0 : (info.isPlaying ? 1 : 2);
        writeU8Tlv(playback, 0, status);
        writeU32Tlv(playback, 1, info.hasSession ? info.elapsedMs : 0L);
        String appName = !info.appName.isEmpty() ? info.appName : "CarBridge";
        writeUtf8Tlv(playback, 7, appName);
        if (!info.packageName.isEmpty()) {
            writeUtf8Tlv(playback, 16, info.packageName);
        }
        writeTlv(params, 1, playback.toByteArray());

        return wrapControlPayload(MSG_NOW_PLAYING_UPDATES, params.toByteArray());
    }

    /**
     * Builds a lightweight PlaybackAttributes-only {@code NowPlayingUpdates (0x5001)} frame for
     * 1Hz playback progress synchronization without re-sending MediaItemAttributes.
     */
    public static byte[] buildNowPlayingProgressUpdateControlPayload(NowPlayingInfo rawInfo) {
        NowPlayingInfo info = rawInfo != null ? rawInfo : NowPlayingInfo.stopped();
        ByteArrayOutputStream params = new ByteArrayOutputStream(96);
        ByteArrayOutputStream playback = new ByteArrayOutputStream(96);
        int status = !info.hasSession ? 0 : (info.isPlaying ? 1 : 2);
        writeU8Tlv(playback, 0, status);
        writeU32Tlv(playback, 1, info.hasSession ? info.elapsedMs : 0L);
        String appName = !info.appName.isEmpty() ? info.appName : "CarBridge";
        writeUtf8Tlv(playback, 7, appName);
        if (!info.packageName.isEmpty()) {
            writeUtf8Tlv(playback, 16, info.packageName);
        }
        writeTlv(params, 1, playback.toByteArray());
        return wrapControlPayload(MSG_NOW_PLAYING_UPDATES, params.toByteArray());
    }

    /**
     * Parses {@code 0x5000 StartNowPlayingUpdates} to determine whether the head unit requested
     * {@code MediaItemArtworkFileTransferIdentifier} (group 0, sub-TLV 26 / {@code 0x1A}).
     * Empty legacy {@code 0x5000} messages default to {@code true}.
     */
    public static boolean parseStartNowPlayingWantsArtwork(byte[] data, int offset, int size) {
        if (data == null || offset < 0 || size < 6 || offset > data.length - size) {
            return true;
        }
        int declared = ((data[offset + 2] & 0xFF) << 8) | (data[offset + 3] & 0xFF);
        int limit = offset + Math.min(size, declared);
        if (limit <= offset + 6) {
            return true;
        }
        int pos = offset + 6;
        boolean sawMediaItemGroup = false;
        while (pos + 4 <= limit) {
            int tlvLen = ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
            int tlvId = ((data[pos + 2] & 0xFF) << 8) | (data[pos + 3] & 0xFF);
            if (tlvLen < 4 || pos + tlvLen > limit) {
                break;
            }
            if (tlvId == 0) {
                sawMediaItemGroup = true;
                int subPos = pos + 4;
                int subEnd = pos + tlvLen;
                while (subPos + 4 <= subEnd) {
                    int subLen = ((data[subPos] & 0xFF) << 8) | (data[subPos + 1] & 0xFF);
                    int subId = ((data[subPos + 2] & 0xFF) << 8) | (data[subPos + 3] & 0xFF);
                    if (subLen < 4 || subPos + subLen > subEnd) {
                        break;
                    }
                    if (subId == 26) {
                        return true;
                    }
                    subPos += subLen;
                }
            }
            pos += tlvLen;
        }
        return !sawMediaItemGroup;
    }

    private static byte[] wrapControlPayload(int msgId, byte[] paramBytes) {
        int totalLen = 6 + paramBytes.length;
        byte[] ctrl = new byte[totalLen];
        ctrl[0] = 0x40;
        ctrl[1] = 0x40;
        ctrl[2] = (byte) ((totalLen >>> 8) & 0xFF);
        ctrl[3] = (byte) (totalLen & 0xFF);
        ctrl[4] = (byte) ((msgId >>> 8) & 0xFF);
        ctrl[5] = (byte) (msgId & 0xFF);
        System.arraycopy(paramBytes, 0, ctrl, 6, paramBytes.length);
        return ctrl;
    }

    /** Summarizes an inbound {@code 0x5200 StartRouteGuidanceUpdates} message for cluster nav diagnostics. */
    public static String summarizeRouteGuidanceStart(byte[] data, int offset, int size) {
        List<TlvParam> params = parseControlTlvs(data, offset, size);
        int compId = -1;
        StringBuilder tlvDesc = new StringBuilder();
        for (TlvParam p : params) {
            if (tlvDesc.length() > 0) tlvDesc.append(',');
            tlvDesc.append(p.id).append(':').append(p.value.length).append('B');
            if (p.id == 0 && p.value.length == 2) {
                compId = ((p.value[0] & 0xFF) << 8) | (p.value[1] & 0xFF);
            }
        }
        String payloadHex = formatHex(data, offset + 6, Math.max(0, size - 6), 64);
        return "comp=" + compId + " size=" + size + " tlvs=[" + tlvDesc + "] hex=" + payloadHex;
    }

    static final class TlvParam {
        final int id;
        final byte[] value;

        TlvParam(int id, byte[] value) {
            this.id = id;
            this.value = value;
        }
    }

    static List<TlvParam> parseControlTlvs(byte[] data, int offset, int size) {
        List<TlvParam> out = new ArrayList<>();
        if (data == null || offset < 0 || size < 6 || offset + size > data.length) {
            return out;
        }
        int idx = offset + 6;
        int end = offset + size;
        while (idx + 4 <= end) {
            int pLen = ((data[idx] & 0xFF) << 8) | (data[idx + 1] & 0xFF);
            int pId = ((data[idx + 2] & 0xFF) << 8) | (data[idx + 3] & 0xFF);
            if (pLen < 4 || idx + pLen > end) {
                break;
            }
            int vLen = pLen - 4;
            byte[] val = new byte[vLen];
            if (vLen > 0) {
                System.arraycopy(data, idx + 4, val, 0, vLen);
            }
            out.add(new TlvParam(pId, val));
            idx += pLen;
        }
        return out;
    }

    private static int readUnsignedBits(byte[] buf, int startByte, int bitOffset, int bitCount) {
        int val = 0;
        for (int b = 0; b < bitCount; b++) {
            int absBit = bitOffset + b;
            int byteIdx = startByte + (absBit >>> 3);
            if (byteIdx >= buf.length) break;
            if (((buf[byteIdx] >>> (absBit & 7)) & 1) != 0) {
                val |= (1 << b);
            }
        }
        return val;
    }

    private static void writeTlv(ByteArrayOutputStream out, int paramId, byte[] value) {
        int vLen = value != null ? value.length : 0;
        int pLen = 4 + vLen;
        out.write((pLen >>> 8) & 0xFF);
        out.write(pLen & 0xFF);
        out.write((paramId >>> 8) & 0xFF);
        out.write(paramId & 0xFF);
        if (vLen > 0) {
            out.write(value, 0, vLen);
        }
    }

    private static void writeU8Tlv(ByteArrayOutputStream out, int paramId, int val) {
        writeTlv(out, paramId, new byte[] { (byte) (val & 0xFF) });
    }

    private static void writeU32Tlv(ByteArrayOutputStream out, int paramId, long val) {
        long clamped = Math.max(0L, Math.min(0xFFFFFFFFL, val));
        writeTlv(out, paramId, new byte[] {
            (byte) ((clamped >>> 24) & 0xFF),
            (byte) ((clamped >>> 16) & 0xFF),
            (byte) ((clamped >>> 8) & 0xFF),
            (byte) (clamped & 0xFF)
        });
    }

    private static void writeU64Tlv(ByteArrayOutputStream out, int paramId, long val) {
        writeTlv(out, paramId, new byte[] {
            (byte) ((val >>> 56) & 0xFF),
            (byte) ((val >>> 48) & 0xFF),
            (byte) ((val >>> 40) & 0xFF),
            (byte) ((val >>> 32) & 0xFF),
            (byte) ((val >>> 24) & 0xFF),
            (byte) ((val >>> 16) & 0xFF),
            (byte) ((val >>> 8) & 0xFF),
            (byte) (val & 0xFF)
        });
    }

    private static void writeUtf8Tlv(ByteArrayOutputStream out, int paramId, String text) {
        String s = text != null ? text : "";
        byte[] raw = s.getBytes(StandardCharsets.UTF_8);
        int copyLen = raw.length;
        if (copyLen > MAX_UTF8_FIELD_BYTES) {
            copyLen = MAX_UTF8_FIELD_BYTES;
            // Avoid splitting a multi-byte UTF-8 character at the truncation boundary.
            while (copyLen > 0 && (raw[copyLen] & 0xC0) == 0x80) {
                copyLen--;
            }
        }
        byte[] nulTerminated = new byte[copyLen + 1];
        if (copyLen > 0) {
            System.arraycopy(raw, 0, nulTerminated, 0, copyLen);
        }
        nulTerminated[copyLen] = 0;
        writeTlv(out, paramId, nulTerminated);
    }

    public static String formatHex(byte[] data, int offset, int len, int maxBytes) {
        if (data == null || len <= 0 || offset < 0 || offset >= data.length || maxBytes <= 0) {
            return "none";
        }
        int limit = Math.min(Math.min(len, maxBytes), data.length - offset);
        StringBuilder sb = new StringBuilder(limit * 2);
        for (int i = 0; i < limit; i++) {
            int b = data[offset + i] & 0xFF;
            if (b < 16) sb.append('0');
            sb.append(Integer.toHexString(b));
        }
        return sb.toString();
    }
}
