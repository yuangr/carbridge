// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.util.Locale;

/**
 * Pure-Java media transport routing policy for CarPlay Right Media Card, steering-wheel keys,
 * and automatic playback pause. Handles AndroidX Media3 sessions (such as Apple Music
 * {@code com.apple.android.music}) whose {@code MediaSession.Callback.onConnect()} rejects
 * legacy third-party {@code MediaController.TransportControls} calls by preferring the app's own
 * {@code MediaStyle} notification action {@code PendingIntent} or a UID-2000 system media key.
 * Zero {@code android.*} dependencies.
 */
public final class MediaControlPolicy {

    public enum Command {
        PLAY_PAUSE,
        PLAY,
        PAUSE,
        NEXT,
        PREVIOUS
    }

    private static final String[] EXCLUSION_TOKENS = {
        "随机", "重复", "循环", "自动播放", "电台", "列表", "喜爱", "喜欢", "收藏", "添加", "移除", "删除",
        "shuffle", "repeat", "loop", "autoplay", "auto-play", "radio", "station", "queue",
        "playlist", "favorite", "favourite", "like", "love", "add", "library", "thumbs", "dislike"
    };

    private static final String[] PREVIOUS_TOKENS = {
        "上一", "前へ", "이전", "previous", "prev", "vorherig", "précédent", "precedent",
        "anterior", "precedente", "rewind"
    };

    private static final String[] NEXT_TOKENS = {
        "下一", "次へ", "다음", "next", "nächst", "naechst", "suivant", "siguiente", "successiv"
    };

    private static final String[] PAUSE_TOKENS = {
        "暂停", "一時停止", "일시정지", "pause", "pausieren", "pausa", "pausar"
    };

    private static final String[] PLAY_TOKENS = {
        "播放", "继续", "再生", "재생", "play", "resume", "wiedergabe", "lire", "reproducir", "riproduci"
    };

    private MediaControlPolicy() {}

    /**
     * Returns {@code true} when the target session is known to use AndroidX Media3 or a strict
     * controller allowlist (e.g. Apple Music) where third-party {@code TransportControls} calls
     * are silently dropped and notification action {@code PendingIntent} / system media keys
     * should be preferred.
     */
    public static boolean prefersNotificationOrSystemKey(String packageName, String sessionTag) {
        if (packageName != null) {
            String pkg = packageName.trim().toLowerCase(Locale.ROOT);
            if ("com.apple.android.music".equals(pkg)
                    || "com.apple.android.music.classical".equals(pkg)) {
                return true;
            }
        }
        if (sessionTag != null) {
            String tag = sessionTag.trim().toLowerCase(Locale.ROOT);
            if (tag.contains("androidx.media3.session")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns {@code true} for system telephony/UI packages that may briefly register a media
     * session during calls or transitions but must never be picked for music auto-resume.
     */
    public static boolean isNonMusicSystemPackage(String packageName) {
        if (packageName == null) {
            return false;
        }
        String pkg = packageName.trim().toLowerCase(Locale.ROOT);
        if (pkg.isEmpty()) {
            return false;
        }
        switch (pkg) {
            case "com.android.server.telecom":
            case "com.android.phone":
            case "com.android.dialer":
            case "com.android.incallui":
            case "com.samsung.android.incallui":
            case "com.samsung.android.dialer":
            case "com.android.systemui":
            case "android":
                return true;
            default:
                return false;
        }
    }

    /**
     * Returns {@code true} for packages that must never be targeted by automatic music resume or
     * persisted as {@code lastActiveMediaPackage} (system telephony/UI and video players).
     */
    public static boolean isExcludedAutoResumePackage(String packageName) {
        if (packageName == null) {
            return false;
        }
        String trimmed = packageName.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        return isNonMusicSystemPackage(trimmed)
            || AppCatalog.isKnownVideoPackage(trimmed)
            || AppCatalog.isKnownNavPackage(trimmed);
    }

    /**
     * Returns {@code true} only for music, podcast, audiobook, or verified audio-only
     * {@code MediaBrowserService} packages eligible for the CarPlay right media card and
     * background auto-resume. Video players, navigation apps, and system UI/telephony are excluded.
     */
    public static boolean isEligibleMediaCardPackage(String packageName) {
        if (packageName == null) {
            return false;
        }
        String trimmed = packageName.trim();
        if (trimmed.isEmpty() || isNonMusicSystemPackage(trimmed)) {
            return false;
        }
        return AppCatalog.isEligibleMediaCardPackage(trimmed);
    }

    /**
     * Resolves the best {@code Notification.Action} index inside a {@code MediaStyle} notification
     * for {@code command}, or {@code -1} if no safe action matches.
     *
     * <p>Pass 1 matches localized action titles while explicitly excluding secondary transport
     * toggles such as "随机播放" (Shuffle), "重复播放" (Repeat), and "自动播放" (Autoplay).
     * Pass 2 falls back to standard 3-slot {@code EXTRA_COMPACT_ACTIONS} order
     * ({@code [prev, play/pause, next]}) for unrecognized locales.
     */
    public static int resolveNotificationActionIndex(
            String[] actionTitles, int[] compactIndices, Command command) {
        if (actionTitles == null || actionTitles.length == 0 || command == null) {
            return -1;
        }

        // Pass 1: Semantic localized title match (safe against extra actions like Shuffle/Repeat).
        for (int i = 0; i < actionTitles.length; i++) {
            String title = normalize(actionTitles[i]);
            if (title.isEmpty()) continue;
            if (containsAny(title, EXCLUSION_TOKENS)) continue;
            if (matchesCommandTitle(title, command)) {
                return i;
            }
        }

        // Pass 2: Standard 3-button compact media notification fallback [prev, play/pause, next].
        if (compactIndices != null && compactIndices.length == 3) {
            int slotIdx;
            switch (command) {
                case PREVIOUS:
                    slotIdx = compactIndices[0];
                    break;
                case PLAY_PAUSE:
                case PLAY:
                case PAUSE:
                    slotIdx = compactIndices[1];
                    break;
                case NEXT:
                    slotIdx = compactIndices[2];
                    break;
                default:
                    slotIdx = -1;
                    break;
            }
            if (slotIdx >= 0 && slotIdx < actionTitles.length) {
                String title = normalize(actionTitles[slotIdx]);
                if (!containsAny(title, EXCLUSION_TOKENS)) {
                    // Guard explicit PLAY vs PAUSE against toggling the opposite state.
                    if (command == Command.PLAY && containsAny(title, PAUSE_TOKENS)) {
                        return -1;
                    }
                    if (command == Command.PAUSE && containsAny(title, PLAY_TOKENS)) {
                        return -1;
                    }
                    return slotIdx;
                }
            }
        }

        return -1;
    }

    /**
     * Returns {@code true} only when a posted or removed Android notification is relevant to
     * media playback or lyrics, preventing high-frequency non-media notifications (such as 1 Hz
     * navigation updates, IM messages, or system battery/status ticks) from triggering redundant
     * {@code MediaSessionManager.getActiveSessions()} IPC polls on every tick.
     */
    public static boolean shouldRefreshMediaSessionForNotification(
            String packageName,
            String category,
            String template,
            boolean hasMediaSessionExtra,
            boolean supportsNotificationLyrics,
            boolean matchesActiveMediaPackage) {
        if (hasMediaSessionExtra || supportsNotificationLyrics || matchesActiveMediaPackage) {
            return true;
        }
        if (category != null && "transport".equalsIgnoreCase(category.trim())) {
            return true;
        }
        if (template != null && template.contains("MediaStyle")) {
            return true;
        }
        return false;
    }

    /**
     * Returns {@code true} when a known video app is in the CarPlay foreground and actively
     * outputting audio — either via its own {@code MediaSession} or via the system music stream
     * fallback (for players such as Youku that omit standard {@code STATE_PLAYING} sessions) when
     * no separate music-card app is playing.
     */
    public static boolean isForegroundVideoActivelyPlaying(
            String foregroundPkg,
            boolean videoMediaSessionActive,
            boolean otherMusicSessionPlaying,
            boolean systemMusicAudioActive) {
        if (!AppCatalog.isKnownVideoPackage(foregroundPkg)) {
            return false;
        }
        return videoMediaSessionActive || (systemMusicAudioActive && !otherMusicSessionPlaying);
    }

    /** Returns true when background music should pause because a video app is foregrounded. */
    public static boolean shouldPauseBackgroundMusicForForegroundVideo(
            String fgPkg,
            boolean anyMusicPlaying,
            boolean userRecentlyRequestedMusicPlay) {
        return AppCatalog.isKnownVideoPackage(fgPkg) && anyMusicPlaying && !userRecentlyRequestedMusicPlay;
    }

    /**
     * Returns true when background music should pause because a video app is foregrounded,
     * while yielding to music when the user intentionally resumed music over a paused foreground
     * video until that video explicitly starts playing again or the user switches apps.
     */
    public static boolean shouldPauseBackgroundMusicForForegroundVideo(
            String fgPkg,
            boolean anyMusicPlaying,
            boolean userRecentlyRequestedMusicPlay,
            boolean musicYieldedForCurrentVideo,
            boolean videoSessionPlaying) {
        if (!shouldPauseBackgroundMusicForForegroundVideo(
                fgPkg, anyMusicPlaying, userRecentlyRequestedMusicPlay)) {
            return false;
        }
        return !musicYieldedForCurrentVideo || videoSessionPlaying;
    }

    public static final int PLAYBACK_STATE_PLAYING = 3;
    public static final int PLAYBACK_STATE_BUFFERING = 6;

    /** Returns true when foreground video should pause because music just resumed playing. */
    public static boolean shouldPauseForegroundVideoForMusicResume(
            String fgPkg,
            boolean otherMusicPlaying,
            boolean prevOtherMusicPlaying) {
        return AppCatalog.isKnownVideoPackage(fgPkg) && otherMusicPlaying && !prevOtherMusicPlaying;
    }

    /**
     * Returns {@code true} when a background music session stayed playing after the initial
     * pause attempt while a video app is foregrounded and has not started playing yet, making
     * escalated media-button / system {@code KEYCODE_MEDIA_PAUSE} dispatch safe.
     */
    public static boolean shouldEscalateFailedBackgroundPause(
            String targetPkg,
            String foregroundPkg,
            int verifiedPlaybackState,
            boolean foregroundVideoPlaying) {
        if (targetPkg == null || targetPkg.trim().isEmpty()
                || foregroundPkg == null || foregroundPkg.trim().isEmpty()) {
            return false;
        }
        String target = targetPkg.trim();
        String fg = foregroundPkg.trim();
        if (target.equals(fg)) {
            return false;
        }
        if (!isEligibleMediaCardPackage(target) || !AppCatalog.isKnownVideoPackage(fg)) {
            return false;
        }
        boolean stillPlaying = (verifiedPlaybackState == PLAYBACK_STATE_PLAYING
            || verifiedPlaybackState == PLAYBACK_STATE_BUFFERING);
        return stillPlaying && !foregroundVideoPlaying;
    }

    private static boolean matchesCommandTitle(String normalizedTitle, Command command) {
        switch (command) {
            case PREVIOUS:
                return containsAny(normalizedTitle, PREVIOUS_TOKENS);
            case NEXT:
                return containsAny(normalizedTitle, NEXT_TOKENS);
            case PAUSE:
                return containsAny(normalizedTitle, PAUSE_TOKENS);
            case PLAY:
                return containsAny(normalizedTitle, PLAY_TOKENS)
                    && !containsAny(normalizedTitle, PAUSE_TOKENS);
            case PLAY_PAUSE:
                return containsAny(normalizedTitle, PAUSE_TOKENS)
                    || containsAny(normalizedTitle, PLAY_TOKENS);
            default:
                return false;
        }
    }

    private static String normalize(String raw) {
        if (raw == null) return "";
        return raw.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean containsAny(String haystack, String[] needles) {
        if (haystack == null || haystack.isEmpty() || needles == null) return false;
        for (String n : needles) {
            if (haystack.contains(n)) {
                return true;
            }
        }
        return false;
    }
}
