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

    public static final String[] METADATA_LYRIC_KEYS = new String[] {
        "android.media.metadata.LYRIC",
        "ucar.media.metadata.LYRICS_WHOLE",
        "android.media.metadata.LYRICS",
        "android.media.metadata.LRC"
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

    private MusicLyricsHelper() {}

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
        if (lower.equals("正在播放") || lower.equals("已暂停") || lower.equals("playing") || lower.equals("paused")) {
            return "";
        }
        String normTitle = trackTitle != null ? trackTitle.trim().toLowerCase(Locale.ROOT) : "";
        if (!normTitle.isEmpty() && lower.equals(normTitle)) {
            return "";
        }
        String normArtist = artist != null ? artist.trim().toLowerCase(Locale.ROOT) : "";
        if (!normTitle.isEmpty() && !normArtist.isEmpty()
                && (lower.equals(normTitle + " - " + normArtist) || lower.equals(normArtist + " - " + normTitle))) {
            return "";
        }
        return clean;
    }
}
