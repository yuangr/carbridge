// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java LRC timed-lyric parser &amp; notification lyric sanitizer for the CarPlay Right Media Card.
 * Zero {@code android.*} imports so it runs directly inside {@code ProbeTests}.
 */
public final class MusicLyricsHelper {

    public static final String PKG_NETEASE_CLOUDMUSIC = "com.netease.cloudmusic";
    public static final String NETEASE_UCAR_SERVICE = "com.netease.cloudmusic.module.ucar.UCarService";

    public static final String[] METADATA_LYRIC_KEYS = new String[] {
        "android.media.metadata.LYRIC",
        "ucar.media.metadata.LYRICS_WHOLE",
        "android.media.metadata.LYRICS",
        "android.media.metadata.LRC"
    };

    public static final String[] METADATA_SINGLE_LINE_LYRIC_KEYS = new String[] {
        "ucar.media.metadata.LYRICS_LINE",
        "android.media.metadata.LYRIC",
        "android.media.metadata.LYRICS"
    };

    private static final Set<String> EXTRA_LYRIC_FIELD_NAMES = new HashSet<>(Arrays.asList(
        "currentlyric", "lyric", "lyrics", "lrc",
        "syncedlyrics", "synced_lyrics", "unsyncedlyrics", "unsynced_lyrics"
    ));

    private static final Set<String> SUPPORTED_NOTIF_LYRIC_PACKAGES = new HashSet<>(Arrays.asList(
        "com.tencent.qqmusic",
        "com.netease.cloudmusic",
        "com.kugou.android",
        "cn.kuwo.player",
        "com.luna.music",
        "com.apple.android.music"
    ));

    private static final Pattern TIME_TAG_PATTERN =
        Pattern.compile("\\[(\\d{1,3}):([0-5]\\d)(?:\\.(\\d{1,3}))?\\]");
    private static final Pattern OFFSET_TAG_PATTERN =
        Pattern.compile("\\[offset:([+-]?\\d{1,6})\\]", Pattern.CASE_INSENSITIVE);
    private static final Pattern META_TAG_PATTERN =
        Pattern.compile("^\\[(?:ti|ar|al|by|re|ve|length|offset):[^\\]]*\\]$", Pattern.CASE_INSENSITIVE);

    private static final int MAX_LRC_CHARS = 65_536;
    private static final int MAX_SINGLE_LINE_CHARS = 96;
    private static final String NETEASE_OTHER_ID_PREFIX = "other_id__";
    private static final Set<String> IGNORED_LYRIC_TEXTS = new HashSet<>(Arrays.asList(
        "正在播放", "已暂停", "已停止", "playing", "paused", "stopped",
        "网易云音乐正在播放", "qq音乐正在播放", "酷狗音乐正在播放", "酷我音乐正在播放",
        "汽水音乐正在播放", "音乐正在播放",
        "暂无歌词", "纯音乐", "纯音乐，请欣赏", "纯音乐,请欣赏", "纯音乐 请欣赏",
        "歌词加载中", "加载歌词中", "no lyrics", "instrumental"
    ));

    private MusicLyricsHelper() {}

    /**
     * Normalizes track media IDs across car-protocol reconnects. For NetEase Cloud Music,
     * {@code UCarService} wraps the numeric song ID with {@code other_id__}.
     */
    public static String normalizeMediaId(String packageName, String mediaId) {
        if (mediaId == null) return "";
        String trimmed = mediaId.trim();
        if (trimmed.isEmpty()) return "";
        if (PKG_NETEASE_CLOUDMUSIC.equals(packageName) && trimmed.startsWith(NETEASE_OTHER_ID_PREFIX)) {
            String suffix = trimmed.substring(NETEASE_OTHER_ID_PREFIX.length());
            if (!suffix.isEmpty() && isAllDigits(suffix)) {
                return suffix;
            }
        }
        return trimmed;
    }

    private static boolean isAllDigits(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    /**
     * Builds a normalized composite track-ownership key for LRU timed-LRC retention and
     * stale-LRC rejection across metadata enrichments and rapid track skips.
     */
    public static String buildLyricOwnerKey(
            String packageName,
            String title,
            String artist,
            String album,
            String mediaId,
            long durationMs) {
        String p = packageName != null ? packageName.trim() : "";
        String t = title != null ? title.trim().toLowerCase(Locale.ROOT) : "";
        String ar = artist != null ? artist.trim().toLowerCase(Locale.ROOT) : "";
        String al = album != null ? album.trim().toLowerCase(Locale.ROOT) : "";
        String id = normalizeMediaId(p, mediaId);
        if (p.isEmpty() && t.isEmpty() && id.isEmpty()) {
            return "";
        }
        long durSec = durationMs > 0L ? (durationMs / 1000L) : 0L;
        return p + "|" + t + "|" + ar + "|" + al + "|" + id + "|" + durSec;
    }

    /**
     * Returns true when two composite owner keys represent the same track across progressive
     * metadata enrichment (for example QQ Music populating duration or album after initial load).
     */
    public static boolean isSameTrackOwnerKey(String firstKey, String secondKey) {
        if (firstKey == null || secondKey == null || firstKey.isEmpty() || secondKey.isEmpty()) {
            return false;
        }
        if (firstKey.equals(secondKey)) {
            return true;
        }
        String[] a = firstKey.split("\\|", -1);
        String[] b = secondKey.split("\\|", -1);
        if (a.length != 6 || b.length != 6) {
            return false;
        }
        if (a[0].isEmpty() || !a[0].equals(b[0])) return false;
        if (a[1].isEmpty() || !a[1].equals(b[1])) return false;
        if (!a[2].isEmpty() && !b[2].isEmpty() && !a[2].equals(b[2])) return false;
        if (!a[3].isEmpty() && !b[3].isEmpty() && !a[3].equals(b[3])) return false;
        if (!a[4].isEmpty() && !b[4].isEmpty() && !a[4].equals(b[4])) return false;
        if (!a[5].equals(b[5]) && !"0".equals(a[5]) && !"0".equals(b[5])) {
            try {
                long d1 = Long.parseLong(a[5]);
                long d2 = Long.parseLong(b[5]);
                if (Math.abs(d1 - d2) > 2L) return false;
            } catch (NumberFormatException ignored) {
                return false;
            }
        }
        return true;
    }

    /**
     * Computes milliseconds until the next timed-LRC line change (scaled by playback speed and
     * clamped to {@code [80, 2500]} ms), or {@code -1} if no upcoming line remains in this track.
     */
    public static long nextLyricChangeDelayMs(
            NavigableMap<Long, String> lrc,
            long positionMs,
            float playbackSpeed,
            long durationMs) {
        if (lrc == null || lrc.isEmpty() || positionMs < 0L) {
            return -1L;
        }
        Long nextTs = lrc.higherKey(positionMs);
        if (nextTs == null) {
            return -1L;
        }
        if (durationMs > 0L && nextTs > durationMs) {
            return -1L;
        }
        double effSpeed = playbackSpeed > 0f ? playbackSpeed : 1.0d;
        long rawMs = (long) Math.ceil((nextTs - positionMs) / effSpeed);
        if (rawMs < 80L) return 80L;
        return Math.min(rawMs, 2500L);
    }

    /**
     * Returns true when an ongoing media notification body text looks like a live lyric line
     * rather than a duplicate of the track title, subtitle, or generic playback status.
     */
    public static boolean isLikelyNotificationBodyLyric(
            String body, String notifTitle, String notifSubText) {
        if (body == null) return false;
        String trimmed = body.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_SINGLE_LINE_CHARS) {
            return false;
        }
        String normSub = notifSubText != null ? notifSubText.trim().toLowerCase(Locale.ROOT) : "";
        if (!normSub.isEmpty() && trimmed.toLowerCase(Locale.ROOT).equals(normSub)) {
            return false;
        }
        return !sanitizeSingleLineLyric(trimmed, notifTitle, notifSubText).isEmpty();
    }

    public static boolean supportsNotificationLyrics(String packageName) {
        return packageName != null && SUPPORTED_NOTIF_LYRIC_PACKAGES.contains(packageName);
    }

    public static boolean isLyricExtraKey(String extraKey) {
        if (extraKey == null || extraKey.isEmpty()) return false;
        int dot = extraKey.lastIndexOf('.');
        int colon = extraKey.lastIndexOf(':');
        int cut = Math.max(dot, colon);
        String tail = (cut >= 0 ? extraKey.substring(cut + 1) : extraKey).toLowerCase(Locale.ROOT);
        return EXTRA_LYRIC_FIELD_NAMES.contains(tail);
    }

    public static boolean looksLikeTimedLrc(String text) {
        return text != null && !text.isEmpty() && text.length() <= MAX_LRC_CHARS
            && TIME_TAG_PATTERN.matcher(text).find();
    }

    /**
     * Parses standard LRC text into a timestamp-ordered map (milliseconds -> clean lyric line).
     * Handles multiple time tags per line and optional {@code [offset:±ms]} header.
     */
    public static NavigableMap<Long, String> parseLrc(String rawLrc) {
        TreeMap<Long, String> map = new TreeMap<>();
        if (rawLrc == null || rawLrc.isEmpty() || rawLrc.length() > MAX_LRC_CHARS) {
            return map;
        }
        long offsetMs = 0L;
        Matcher om = OFFSET_TAG_PATTERN.matcher(rawLrc);
        if (om.find()) {
            try {
                offsetMs = Long.parseLong(om.group(1));
            } catch (NumberFormatException ignored) {}
        }

        String[] lines = rawLrc.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        for (String rawLine : lines) {
            String trimmed = rawLine.trim();
            if (trimmed.isEmpty() || META_TAG_PATTERN.matcher(trimmed).matches()) {
                continue;
            }
            Matcher tm = TIME_TAG_PATTERN.matcher(trimmed);
            List<Long> timestamps = new ArrayList<>();
            int lastEnd = 0;
            while (tm.find()) {
                long min = Long.parseLong(tm.group(1));
                long sec = Long.parseLong(tm.group(2));
                String frac = tm.group(3);
                long ms = 0L;
                if (frac != null && !frac.isEmpty()) {
                    if (frac.length() == 1) ms = Long.parseLong(frac) * 100L;
                    else if (frac.length() == 2) ms = Long.parseLong(frac) * 10L;
                    else ms = Long.parseLong(frac);
                }
                long totalMs = Math.max(0L, (min * 60L + sec) * 1000L + ms + offsetMs);
                timestamps.add(totalMs);
                lastEnd = tm.end();
            }
            if (timestamps.isEmpty()) continue;
            String lyric = TIME_TAG_PATTERN.matcher(trimmed.substring(lastEnd)).replaceAll("").trim();
            if (lyric.isEmpty()) continue;
            if (lyric.length() > MAX_SINGLE_LINE_CHARS) {
                lyric = lyric.substring(0, MAX_SINGLE_LINE_CHARS).trim();
            }
            for (Long ts : timestamps) {
                map.put(ts, lyric);
            }
        }
        return map;
    }

    /** Returns the active lyric line for {@code positionMs}, or empty string if none. */
    public static String resolveLyricAtPosition(NavigableMap<Long, String> lrc, long positionMs) {
        if (lrc == null || lrc.isEmpty() || positionMs < 0L) {
            return "";
        }
        Map.Entry<Long, String> entry = lrc.floorEntry(positionMs);
        return entry != null && entry.getValue() != null ? entry.getValue() : "";
    }

    /**
     * Returns a 5-line lyric window centered on {@code positionMs}:
     * {@code [prev2, prev1, current, next1, next2]} (empty string for missing/out-of-range slots).
     * When no floor entry exists yet (intro before the first timestamp), the current slot stays
     * empty and upcoming lines populate {@code next1/next2}.
     */
    public static String[] resolveLyricWindowAtPosition(NavigableMap<Long, String> lrc, long positionMs) {
        String[] window = new String[] { "", "", "", "", "" };
        if (lrc == null || lrc.isEmpty() || positionMs < 0L) {
            return window;
        }
        Map.Entry<Long, String> cur = lrc.floorEntry(positionMs);
        if (cur == null) {
            Map.Entry<Long, String> n1 = lrc.ceilingEntry(positionMs);
            if (n1 != null) {
                window[3] = n1.getValue() != null ? n1.getValue() : "";
                Map.Entry<Long, String> n2 = lrc.higherEntry(n1.getKey());
                if (n2 != null) {
                    window[4] = n2.getValue() != null ? n2.getValue() : "";
                }
            }
            return window;
        }
        window[2] = cur.getValue() != null ? cur.getValue() : "";
        Map.Entry<Long, String> p1 = lrc.lowerEntry(cur.getKey());
        if (p1 != null) {
            window[1] = p1.getValue() != null ? p1.getValue() : "";
            Map.Entry<Long, String> p2 = lrc.lowerEntry(p1.getKey());
            if (p2 != null) {
                window[0] = p2.getValue() != null ? p2.getValue() : "";
            }
        }
        Map.Entry<Long, String> n1 = lrc.higherEntry(cur.getKey());
        if (n1 != null) {
            window[3] = n1.getValue() != null ? n1.getValue() : "";
            Map.Entry<Long, String> n2 = lrc.higherEntry(n1.getKey());
            if (n2 != null) {
                window[4] = n2.getValue() != null ? n2.getValue() : "";
            }
        }
        return window;
    }

    /**
     * Cleans a single-line lyric from notification ticker / lyric extra and rejects duplicates
     * of the track title or generic status text.
     */
    public static String sanitizeSingleLineLyric(String candidate, String trackTitle, String artist) {
        if (candidate == null) return "";
        String clean = TIME_TAG_PATTERN.matcher(candidate).replaceAll("")
            .replace('\n', ' ').replace('\r', ' ').trim();
        if (clean.isEmpty()) return "";
        if (clean.length() > MAX_SINGLE_LINE_CHARS) {
            clean = clean.substring(0, MAX_SINGLE_LINE_CHARS).trim();
        }
        String lower = clean.toLowerCase(Locale.ROOT);
        if (IGNORED_LYRIC_TEXTS.contains(lower)) {
            return "";
        }
        if (lower.length() <= 16
                && (lower.endsWith("正在播放") || lower.endsWith("正在运行")
                    || lower.endsWith(" is playing"))) {
            return "";
        }
        String normTitle = trackTitle != null ? trackTitle.trim().toLowerCase(Locale.ROOT) : "";
        if (!normTitle.isEmpty() && lower.equals(normTitle)) {
            return "";
        }
        String normArtist = artist != null ? artist.trim().toLowerCase(Locale.ROOT) : "";
        if (!normArtist.isEmpty() && lower.equals(normArtist)) {
            return "";
        }
        if (!normTitle.isEmpty() && !normArtist.isEmpty()
                && (lower.equals(normTitle + " - " + normArtist)
                    || lower.equals(normArtist + " - " + normTitle)
                    || lower.equals(normTitle + " · " + normArtist)
                    || lower.equals(normArtist + " · " + normTitle))) {
            return "";
        }
        return clean;
    }
}
