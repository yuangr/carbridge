// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.browse.MediaBrowser;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.KeyEvent;

import dev.carbridge.probe.domain.AppCatalog;
import dev.carbridge.probe.domain.MediaControlPolicy;
import dev.carbridge.probe.domain.MusicLyricsHelper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Queries the active third-party Android {@link MediaController} so the Right Card displays native
 * Apple CarPlay "Now Playing" metadata (album art, title, artist, playback state, and progress).
 */
public final class CarMediaSessionTracker {
    private static volatile Handoff currentHandoff;

    static synchronized void startHandoff(Context context) {
        stopHandoff();
        if (context == null) return;
        Handoff handoff = new Handoff(context.getApplicationContext());
        currentHandoff = handoff;
        Thread worker = new Thread(handoff, "CarBridge-MediaHandoff");
        worker.setDaemon(true);
        worker.start();
    }

    static synchronized void stopHandoff() {
        Handoff prev = currentHandoff;
        currentHandoff = null;
        userMusicYieldVideoPkg = "";
        if (prev != null) {
            prev.unregisterLyricCallback();
        }
        dev.carbridge.probe.domain.StreamSetupProbe.updatePlayingVideo("");
    }

    private static final class Handoff implements Runnable {
        private final Context context;
        private String previous = "";
        private String music = "";
        private String video = "";
        private String musicYieldVideoPkg = "";
        private boolean prevOtherMusicPlaying = false;
        private long lastMusicPauseAttemptMs = 0L;
        private long lastEscalatedPauseMs = 0L;
        private MediaController verifyPause;
        private long lastSample;
        private MediaController observedController;
        private MediaSession.Token observedToken;
        private final MediaController.Callback lyricCallback = new MediaController.Callback() {
            @Override
            public void onMetadataChanged(MediaMetadata metadata) {
                notifyChanged();
            }

            @Override
            public void onPlaybackStateChanged(PlaybackState state) {
                notifyChanged();
            }
        };

        void unregisterLyricCallback() {
            final MediaController mc = observedController;
            observedController = null;
            observedToken = null;
            if (mc != null) {
                MAIN_HANDLER.post(() -> {
                    try { mc.unregisterCallback(lyricCallback); } catch (Throwable ignored) {}
                });
            }
        }

        private void syncLyricCallback(List<MediaController> sessions) {
            MediaController target = null;
            if (sessions != null) {
                for (MediaController mc : sessions) {
                    if (mc == null) continue;
                    String pkg = mc.getPackageName();
                    if (!AppCatalog.isEligibleMediaCardPackage(pkg)) continue;
                    PlaybackState ps = mc.getPlaybackState();
                    if (ps != null && ps.getState() == PlaybackState.STATE_PLAYING) {
                        target = mc;
                        break;
                    }
                }
            }
            MediaSession.Token nextTok = target != null ? target.getSessionToken() : null;
            if ((observedToken == null && nextTok == null)
                    || (observedToken != null && observedToken.equals(nextTok))) {
                return;
            }
            final MediaController oldMc = observedController;
            final MediaController newMc = target;
            observedController = newMc;
            observedToken = nextTok;
            MAIN_HANDLER.post(() -> {
                if (oldMc != null) {
                    try { oldMc.unregisterCallback(lyricCallback); } catch (Throwable ignored) {}
                }
                if (newMc != null && currentHandoff == Handoff.this) {
                    try { newMc.registerCallback(lyricCallback, MAIN_HANDLER); } catch (Throwable ignored) {}
                }
            });
        }

        Handoff(Context context) {
            this.context = context;
        }

        private boolean active(String pkg) {
            return currentHandoff == this && CarDisplayController.isVirtualDisplaySessionMounted()
                && pkg.equals(dev.carbridge.probe.domain.StreamSetupProbe.getForegroundPrimaryPackage());
        }

        @Override public void run() {
            MediaSessionManager manager = context.getSystemService(MediaSessionManager.class);
            AudioManager audio = context.getSystemService(AudioManager.class);
            ComponentName listener = new ComponentName(context, CarMediaNotificationListener.class);
            while (currentHandoff == this) {
                try {
                    String pkg = dev.carbridge.probe.domain.StreamSetupProbe.getForegroundPrimaryPackage();
                    if (manager != null && audio != null && audio.getMode() == AudioManager.MODE_NORMAL) {
                        sample(pkg, manager.getActiveSessions(listener), audio.isMusicActive());
                    }
                    long now = SystemClock.elapsedRealtime();
                    if (now - lastSample >= 30000L && active(pkg)) {
                        lastSample = now;
                        Runtime runtime = Runtime.getRuntime();
                        android.os.PowerManager power = context.getSystemService(android.os.PowerManager.class);
                        CarDisplayController.logSessionEvent("SESSION_LOAD", "heapMiB="
                            + ((runtime.totalMemory() - runtime.freeMemory()) / 1048576L)
                            + " thermal=" + power.getCurrentThermalStatus());
                    }
                } catch (RuntimeException error) {
                    if (currentHandoff == this) dev.carbridge.probe.domain.StreamSetupProbe.updatePlayingVideo("");
                }
                try {
                    Thread.sleep(450L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }

        private void sample(String pkg, List<MediaController> sessions, boolean systemMusicActive) {
            if (!active(pkg)) return;
            MediaController pendingVerify = verifyPause;
            verifyPause = null;
            boolean changed = !previous.equals(pkg);
            boolean playing = false;
            boolean otherMusicPlaying = false;
            for (MediaController controller : sessions) {
                String name = controller.getPackageName();
                PlaybackState state = controller.getPlaybackState();
                if (state == null) continue;
                int pbState = state.getState();
                boolean isPlaying = (pbState == PlaybackState.STATE_PLAYING);
                boolean isBuffering = (pbState == PlaybackState.STATE_BUFFERING);
                if (!isPlaying && !isBuffering) continue;
                if (name.equals(pkg) && AppCatalog.isKnownVideoPackage(name)) playing = true;
                if (isPlaying && AppCatalog.isEligibleMediaCardPackage(name)) {
                    music = name;
                    if (!name.equals(pkg)) {
                        otherMusicPlaying = true;
                    }
                }
            }
            if (!active(pkg)) return;
            syncLyricCallback(sessions);
            long now = SystemClock.elapsedRealtime();
            if (pendingVerify != null) {
                PlaybackState checked = pendingVerify.getPlaybackState();
                int checkedState = (checked == null ? -1 : checked.getState());
                CarDisplayController.logSessionEvent("MEDIA_HANDOFF_VERIFY", "state=" + checkedState);
                String vPkg = pendingVerify.getPackageName();
                if (MediaControlPolicy.shouldEscalateFailedBackgroundPause(vPkg, pkg, checkedState, playing)
                        && (now - lastEscalatedPauseMs) >= 2500L) {
                    lastEscalatedPauseMs = now;
                    dispatchMediaButtonToController(pendingVerify, KeyEvent.KEYCODE_MEDIA_PAUSE);
                    CarDisplayController.dispatchSystemMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE);
                    sendPackageScopedPauseBroadcast(context, vPkg);
                    CarDisplayController.logSessionEvent("MEDIA_HANDOFF_ESCALATE",
                        "pkg=" + vPkg + " state=" + checkedState);
                }
            }
            boolean recentMusicPlay = (now - lastUserMusicPlayRequestMs) < 3000L;
            if (changed || playing) {
                musicYieldVideoPkg = "";
                if (changed || (playing && !recentMusicPlay)) {
                    userMusicYieldVideoPkg = "";
                }
            }
            if (recentMusicPlay && AppCatalog.isKnownVideoPackage(pkg)
                    && pkg.equals(userMusicYieldVideoPkg)) {
                musicYieldVideoPkg = pkg;
            }
            boolean effectiveVideoPlaying = MediaControlPolicy.isForegroundVideoActivelyPlaying(
                pkg, playing, otherMusicPlaying, systemMusicActive);
            dev.carbridge.probe.domain.StreamSetupProbe.updatePlayingVideo(effectiveVideoPlaying ? pkg : "");

            // Case A: Music just started/resumed playing while a video app is foregrounded.
            if (!changed && MediaControlPolicy.shouldPauseForegroundVideoForMusicResume(
                    pkg, otherMusicPlaying, prevOtherMusicPlaying)) {
                musicYieldVideoPkg = pkg;
                userMusicYieldVideoPkg = pkg;
                boolean pausedVideoController = false;
                for (MediaController controller : sessions) {
                    String name = controller.getPackageName();
                    if (!AppCatalog.isKnownVideoPackage(name)) continue;
                    PlaybackState state = controller.getPlaybackState();
                    if (state != null && (state.getState() == PlaybackState.STATE_PLAYING
                            || state.getState() == PlaybackState.STATE_BUFFERING) && active(pkg)) {
                        pauseControllerReliably(controller);
                        verifyPause = controller;
                        pausedVideoController = true;
                    }
                }
                if (!pausedVideoController && !recentMusicPlay) {
                    pauseSpecificPackageReliably(context, pkg);
                }
                CarDisplayController.logSessionEvent("MEDIA_HANDOFF",
                    "pause_video=" + pkg + " reason=music_resumed");
                video = "";
            } else {
                // Case B: Video app is foregrounded while background music is playing.
                boolean musicYieldedForPkg = pkg.equals(musicYieldVideoPkg);
                if (MediaControlPolicy.shouldPauseBackgroundMusicForForegroundVideo(
                        pkg, otherMusicPlaying, recentMusicPlay, musicYieldedForPkg, playing)
                        && (changed || playing || (now - lastMusicPauseAttemptMs) >= 2500L)) {
                    for (MediaController controller : sessions) {
                        String name = controller.getPackageName();
                        if (name.equals(pkg) || !AppCatalog.isEligibleMediaCardPackage(name)) continue;
                        PlaybackState state = controller.getPlaybackState();
                        if (state != null && (state.getState() == PlaybackState.STATE_PLAYING
                                || state.getState() == PlaybackState.STATE_BUFFERING) && active(pkg)) {
                            pauseControllerReliably(controller);
                            verifyPause = controller;
                            CarDisplayController.logSessionEvent("MEDIA_HANDOFF",
                                "pause=" + name + " reason=video_fg");
                        }
                    }
                    lastMusicPauseAttemptMs = now;
                    video = pkg;
                } else {
                    boolean returnToMusic = changed && AppCatalog.isEligibleMediaCardPackage(pkg)
                        && !video.isEmpty();
                    if ((playing && !pkg.equals(video)) || returnToMusic) {
                        for (MediaController controller : sessions) {
                            String name = controller.getPackageName();
                            if (name.equals(pkg) || (!name.equals(video) && !name.equals(music))) continue;
                            PlaybackState state = controller.getPlaybackState();
                            if (state != null && state.getState() == PlaybackState.STATE_PLAYING && active(pkg)) {
                                pauseControllerReliably(controller);
                                verifyPause = controller;
                                CarDisplayController.logSessionEvent("MEDIA_HANDOFF", "pause=" + name);
                            }
                        }
                        if (returnToMusic) {
                            video = "";
                        } else {
                            video = pkg;
                        }
                    }
                }
            }
            prevOtherMusicPlaying = otherMusicPlaying;
            previous = pkg;
        }
    }

    public interface Listener {
        void onMediaSessionChanged();
    }

    public static final class NowPlayingSnapshot {
        public final boolean hasAccess;
        public final boolean hasSession;
        public final String packageName;
        public final String appLabel;
        public final String title;
        public final String artist;
        public final String album;
        public final String trackKey;
        public final Bitmap albumArt;
        public final boolean isPlaying;
        public final long durationMs;
        public final long positionMs;
        public final String lyricLine;
        public final long nextLyricDelayMs;
        public final String lyricSource;
        /** 5-line lyric window centered on current line: {@code [prev2, prev1, current, next1, next2]}. */
        public final String[] lyricWindow;

        public NowPlayingSnapshot(
                boolean hasAccess,
                boolean hasSession,
                String packageName,
                String appLabel,
                String title,
                String artist,
                String album,
                Bitmap albumArt,
                boolean isPlaying,
                long durationMs,
                long positionMs) {
            this(hasAccess, hasSession, packageName, appLabel, title, artist, album,
                buildTrackKey(packageName, title, artist, album), albumArt, isPlaying, durationMs, positionMs,
                "", -1L, "");
        }

        public NowPlayingSnapshot(
                boolean hasAccess,
                boolean hasSession,
                String packageName,
                String appLabel,
                String title,
                String artist,
                String album,
                String trackKey,
                Bitmap albumArt,
                boolean isPlaying,
                long durationMs,
                long positionMs) {
            this(hasAccess, hasSession, packageName, appLabel, title, artist, album,
                trackKey, albumArt, isPlaying, durationMs, positionMs, "", -1L, "");
        }

        public NowPlayingSnapshot(
                boolean hasAccess,
                boolean hasSession,
                String packageName,
                String appLabel,
                String title,
                String artist,
                String album,
                String trackKey,
                Bitmap albumArt,
                boolean isPlaying,
                long durationMs,
                long positionMs,
                String lyricLine) {
            this(hasAccess, hasSession, packageName, appLabel, title, artist, album,
                trackKey, albumArt, isPlaying, durationMs, positionMs, lyricLine, -1L, "");
        }

        public NowPlayingSnapshot(
                boolean hasAccess,
                boolean hasSession,
                String packageName,
                String appLabel,
                String title,
                String artist,
                String album,
                String trackKey,
                Bitmap albumArt,
                boolean isPlaying,
                long durationMs,
                long positionMs,
                String lyricLine,
                long nextLyricDelayMs,
                String lyricSource) {
            this(hasAccess, hasSession, packageName, appLabel, title, artist, album,
                trackKey, albumArt, isPlaying, durationMs, positionMs,
                lyricLine, nextLyricDelayMs, lyricSource, null);
        }

        public NowPlayingSnapshot(
                boolean hasAccess,
                boolean hasSession,
                String packageName,
                String appLabel,
                String title,
                String artist,
                String album,
                String trackKey,
                Bitmap albumArt,
                boolean isPlaying,
                long durationMs,
                long positionMs,
                String lyricLine,
                long nextLyricDelayMs,
                String lyricSource,
                String[] lyricWindow) {
            this.hasAccess = hasAccess;
            this.hasSession = hasSession;
            this.packageName = packageName != null ? packageName : "";
            this.appLabel = appLabel != null ? appLabel : "";
            this.title = title != null ? title : "";
            this.artist = artist != null ? artist : "";
            this.album = album != null ? album : "";
            this.trackKey = trackKey != null ? trackKey : "";
            this.albumArt = albumArt;
            this.isPlaying = isPlaying;
            this.durationMs = Math.max(0L, durationMs);
            this.positionMs = Math.max(0L, positionMs);
            this.lyricLine = lyricLine != null ? lyricLine : "";
            this.nextLyricDelayMs = nextLyricDelayMs;
            this.lyricSource = lyricSource != null ? lyricSource : "";
            String[] win = new String[] { "", "", this.lyricLine, "", "" };
            if (lyricWindow != null && lyricWindow.length == 5) {
                for (int i = 0; i < 5; i++) {
                    win[i] = lyricWindow[i] != null ? lyricWindow[i] : "";
                }
            }
            this.lyricWindow = win;
        }
    }

    private static final int ALBUM_ART_MAX_DIM_PX = 256;
    private static final int IAP2_ARTWORK_MAX_DIM_PX = 320;
    private static final int IAP2_ARTWORK_MAX_BYTES = 262_144;
    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<>();
    private static volatile String lastActiveMediaPackage = "";
    private static volatile long lastPlayingElapsedMs = 0L;
    private static final ConcurrentHashMap<String, String> APP_LABEL_CACHE = new ConcurrentHashMap<>();
    private static final Object IAP2_ART_CACHE_LOCK = new Object();
    private static String cachedIap2ArtTrackKey = "";
    private static byte[] cachedIap2ArtJpeg = null;

    private static final long NOTIF_LYRIC_TTL_MS = 20_000L;
    private static final int MAX_CACHED_LRC_TRACKS = 8;
    private static final long NETEASE_BROWSER_RETRY_COOLDOWN_MS = 5_000L;
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final Object NETEASE_BROWSER_LOCK = new Object();
    private static MediaBrowser neteaseLyricsBrowser = null;
    private static boolean neteaseBrowserActive = false;
    private static int neteaseBrowserEpoch = 0;
    private static long lastNeteaseBrowserFailElapsedMs = 0L;

    private static final class CachedTimedLrc {
        final NavigableMap<Long, String> map;
        final String source;
        CachedTimedLrc(NavigableMap<Long, String> map, String source) {
            this.map = map;
            this.source = source;
        }
    }

    private static final class ResolvedLyric {
        static final String[] EMPTY_WINDOW = new String[] { "", "", "", "", "" };
        static final ResolvedLyric EMPTY = new ResolvedLyric("", -1L, "none", 0, "", EMPTY_WINDOW);
        final String line;
        final long nextDelayMs;
        final String source;
        final int lineCount;
        final String metaDiag;
        final String[] window;
        ResolvedLyric(String line, long nextDelayMs, String source, int lineCount) {
            this(line, nextDelayMs, source, lineCount, "", null);
        }
        ResolvedLyric(String line, long nextDelayMs, String source, int lineCount, String metaDiag) {
            this(line, nextDelayMs, source, lineCount, metaDiag, null);
        }
        ResolvedLyric(
                String line,
                long nextDelayMs,
                String source,
                int lineCount,
                String metaDiag,
                String[] window) {
            this.line = line != null ? line : "";
            this.nextDelayMs = nextDelayMs;
            this.source = source != null ? source : "none";
            this.lineCount = lineCount;
            this.metaDiag = metaDiag != null ? metaDiag : "";
            if (window != null && window.length == 5) {
                this.window = window;
            } else {
                this.window = new String[] { "", "", this.line, "", "" };
            }
        }
    }

    private static final Object LYRIC_LOCK = new Object();
    private static final LinkedHashMap<String, CachedTimedLrc> TIMED_LRC_CACHE =
        new LinkedHashMap<String, CachedTimedLrc>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, CachedTimedLrc> eldest) {
                return size() > MAX_CACHED_LRC_TRACKS;
            }
        };
    private static final LinkedHashMap<String, String> RECENT_RAW_LRC_OWNERS =
        new LinkedHashMap<String, String>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                return size() > MAX_CACHED_LRC_TRACKS;
            }
        };
    private static String liveNotifLyricPkg = "";
    private static String liveNotifLyricText = "";
    private static MediaSession.Token liveNotifLyricToken = null;
    private static String liveNotifLyricTitle = "";
    private static long liveNotifLyricElapsedMs = 0L;
    private static String notifTimedLrcPkg = "";
    private static NavigableMap<Long, String> notifTimedLrc = null;
    private static int loggedLyricSessionGen = -1;
    private static String loggedLyricOwnerKey = "";
    private static String loggedLyricSource = "";

    private static void syncNeteaseLyricsBrowser(Context ctx, String activePkg) {
        boolean shouldConnect = ctx != null
            && CarDisplayController.isVirtualDisplaySessionMounted()
            && MusicLyricsHelper.PKG_NETEASE_CLOUDMUSIC.equals(activePkg);
        if (!shouldConnect) {
            disconnectNeteaseLyricsBrowser();
            return;
        }
        final Context appCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        final long now = SystemClock.elapsedRealtime();
        final int epoch;
        synchronized (NETEASE_BROWSER_LOCK) {
            if (neteaseBrowserActive) return;
            if (lastNeteaseBrowserFailElapsedMs > 0L
                    && (now - lastNeteaseBrowserFailElapsedMs) < NETEASE_BROWSER_RETRY_COOLDOWN_MS) {
                return;
            }
            neteaseBrowserActive = true;
            epoch = ++neteaseBrowserEpoch;
        }
        // Lightweight UCarService connection unlocks ucar.media.metadata.LYRICS_WHOLE; never browse/subscribe.
        MAIN_HANDLER.post(() -> {
            synchronized (NETEASE_BROWSER_LOCK) {
                if (!neteaseBrowserActive || neteaseBrowserEpoch != epoch) return;
            }
            MediaBrowser browser = null;
            try {
                final int myEpoch = epoch;
                ComponentName cn = new ComponentName(
                    MusicLyricsHelper.PKG_NETEASE_CLOUDMUSIC,
                    MusicLyricsHelper.NETEASE_UCAR_SERVICE);
                browser = new MediaBrowser(appCtx, cn, new MediaBrowser.ConnectionCallback() {
                    @Override
                    public void onConnected() {
                        synchronized (NETEASE_BROWSER_LOCK) {
                            if (neteaseBrowserEpoch != myEpoch || !neteaseBrowserActive) return;
                        }
                        notifyChanged();
                        MAIN_HANDLER.postDelayed(CarMediaSessionTracker::notifyChanged, 600L);
                    }

                    @Override
                    public void onConnectionSuspended() {
                        handleNeteaseBrowserFailure(myEpoch);
                    }

                    @Override
                    public void onConnectionFailed() {
                        handleNeteaseBrowserFailure(myEpoch);
                    }
                }, null);
                synchronized (NETEASE_BROWSER_LOCK) {
                    if (neteaseBrowserEpoch != myEpoch || !neteaseBrowserActive) {
                        return;
                    }
                    neteaseLyricsBrowser = browser;
                }
                browser.connect();
            } catch (Throwable ignored) {
                if (browser != null) {
                    try { browser.disconnect(); } catch (Throwable ignoredDisconnect) {}
                }
                handleNeteaseBrowserFailure(epoch);
            }
        });
    }

    private static void handleNeteaseBrowserFailure(int epoch) {
        MediaBrowser toClose = null;
        synchronized (NETEASE_BROWSER_LOCK) {
            if (neteaseBrowserEpoch != epoch) return;
            lastNeteaseBrowserFailElapsedMs = SystemClock.elapsedRealtime();
            neteaseBrowserActive = false;
            toClose = neteaseLyricsBrowser;
            neteaseLyricsBrowser = null;
        }
        if (toClose != null) {
            final MediaBrowser closing = toClose;
            MAIN_HANDLER.post(() -> {
                try { closing.disconnect(); } catch (Throwable ignored) {}
            });
        }
    }

    /** Disconnects the lightweight NetEase {@code UCarService} lyric browser if connected. */
    public static void disconnectNeteaseLyricsBrowser() {
        final MediaBrowser toClose;
        synchronized (NETEASE_BROWSER_LOCK) {
            if (!neteaseBrowserActive && neteaseLyricsBrowser == null) return;
            neteaseBrowserEpoch++;
            neteaseBrowserActive = false;
            toClose = neteaseLyricsBrowser;
            neteaseLyricsBrowser = null;
        }
        if (toClose != null) {
            Runnable disconnectTask = () -> {
                try { toClose.disconnect(); } catch (Throwable ignored) {}
            };
            if (Looper.myLooper() == Looper.getMainLooper()) {
                disconnectTask.run();
            } else {
                MAIN_HANDLER.post(disconnectTask);
            }
        }
    }

    /** Called by {@link CarMediaNotificationListener} when a player posts a lyric update. */
    public static void updateNotificationLyric(String packageName, String rawText, boolean isTimedLrc) {
        updateNotificationLyric(packageName, rawText, isTimedLrc, null, "");
    }

    /** Called by {@link CarMediaNotificationListener} with optional session token scoping. */
    public static void updateNotificationLyric(
            String packageName,
            String rawText,
            boolean isTimedLrc,
            MediaSession.Token token,
            String notifTitle) {
        if (packageName == null || packageName.isEmpty() || rawText == null || rawText.isEmpty()) return;
        synchronized (LYRIC_LOCK) {
            if (isTimedLrc) {
                NavigableMap<Long, String> parsed = MusicLyricsHelper.parseLrc(rawText);
                if (!parsed.isEmpty()) {
                    notifTimedLrcPkg = packageName;
                    notifTimedLrc = parsed;
                }
            } else {
                liveNotifLyricPkg = packageName;
                liveNotifLyricText = rawText;
                liveNotifLyricToken = token;
                liveNotifLyricTitle = notifTitle != null ? notifTitle : "";
                liveNotifLyricElapsedMs = SystemClock.elapsedRealtime();
            }
        }
    }

    private static ResolvedLyric resolveActiveLyric(
            String pkg,
            String ownerKey,
            String title,
            String artist,
            MediaMetadata meta,
            MediaSession.Token mcToken,
            boolean playing,
            long posMs,
            float playbackSpeed,
            long durationMs) {
        if (!playing || pkg == null || pkg.isEmpty()) return ResolvedLyric.EMPTY;
        boolean cacheHit = false;
        boolean staleReuse = false;
        boolean ucarKeyPresent = false;
        int ucarLen = 0;
        boolean ucarTimed = false;
        int anyMetaLen = 0;
        boolean anyMetaTimed = false;
        int parsedLines = 0;
        boolean ucarBrowserConn = false;
        synchronized (NETEASE_BROWSER_LOCK) {
            ucarBrowserConn = neteaseLyricsBrowser != null && neteaseLyricsBrowser.isConnected();
        }
        if (meta != null) {
            String ucarVal = safeMetaStr(meta, "ucar.media.metadata.LYRICS_WHOLE");
            if (ucarVal != null && !ucarVal.isEmpty()) {
                ucarKeyPresent = true;
                ucarLen = ucarVal.length();
                ucarTimed = MusicLyricsHelper.looksLikeTimedLrc(ucarVal);
            }
            for (String key : MusicLyricsHelper.METADATA_LYRIC_KEYS) {
                String val = safeMetaStr(meta, key);
                if (val != null && val.length() > anyMetaLen) {
                    anyMetaLen = val.length();
                    anyMetaTimed = MusicLyricsHelper.looksLikeTimedLrc(val);
                }
            }
        }
        // 1. Check retained per-track LRU cache or MediaMetadata timed LRC fields
        if (ownerKey != null && !ownerKey.isEmpty()) {
            CachedTimedLrc cached;
            synchronized (LYRIC_LOCK) {
                cached = TIMED_LRC_CACHE.get(ownerKey);
            }
            cacheHit = (cached != null);
            if (cached == null && meta != null) {
                String rawLrc = null;
                String matchedSource = "meta_lrc";
                for (String key : MusicLyricsHelper.METADATA_LYRIC_KEYS) {
                    String candidate = safeMetaStr(meta, key);
                    if (MusicLyricsHelper.looksLikeTimedLrc(candidate)) {
                        rawLrc = candidate;
                        matchedSource = "ucar.media.metadata.LYRICS_WHOLE".equals(key)
                            ? "ucar_lrc" : "meta_lrc";
                        break;
                    }
                }
                if (rawLrc != null) {
                    synchronized (LYRIC_LOCK) {
                        String priorOwner = RECENT_RAW_LRC_OWNERS.get(rawLrc);
                        staleReuse = priorOwner != null
                            && !MusicLyricsHelper.isSameTrackOwnerKey(priorOwner, ownerKey);
                    }
                    if (!staleReuse) {
                        NavigableMap<Long, String> parsed = MusicLyricsHelper.parseLrc(rawLrc);
                        parsedLines = parsed.size();
                        if (!parsed.isEmpty()) {
                            cached = new CachedTimedLrc(parsed, matchedSource);
                            synchronized (LYRIC_LOCK) {
                                RECENT_RAW_LRC_OWNERS.put(rawLrc, ownerKey);
                                TIMED_LRC_CACHE.put(ownerKey, cached);
                            }
                        }
                    }
                }
            }
            if (cached != null && !cached.map.isEmpty()) {
                String[] win = MusicLyricsHelper.resolveLyricWindowAtPosition(cached.map, posMs);
                String line = win[2];
                long delay = MusicLyricsHelper.nextLyricChangeDelayMs(
                    cached.map, posMs, playbackSpeed, durationMs);
                String diag = "hasMeta=" + (meta != null) + " cacheHit=" + cacheHit
                    + " ucarConn=" + ucarBrowserConn + " ucarKey=" + ucarKeyPresent
                    + " ucarLen=" + ucarLen + " ucarTimed=" + ucarTimed
                    + " metaLen=" + anyMetaLen + " metaTimed=" + anyMetaTimed
                    + " staleReuse=" + staleReuse + " parsed=" + parsedLines;
                return new ResolvedLyric(line, delay, cached.source, cached.map.size(), diag, win);
            }
        }
        String diag = "hasMeta=" + (meta != null) + " cacheHit=" + cacheHit
            + " ucarConn=" + ucarBrowserConn + " ucarKey=" + ucarKeyPresent
            + " ucarLen=" + ucarLen + " ucarTimed=" + ucarTimed
            + " metaLen=" + anyMetaLen + " metaTimed=" + anyMetaTimed
            + " staleReuse=" + staleReuse + " parsed=" + parsedLines;
        // 1b. Single-line live lyric in MediaMetadata (e.g. NetEase ucar.media.metadata.LYRICS_LINE)
        if (meta != null) {
            for (String key : MusicLyricsHelper.METADATA_SINGLE_LINE_LYRIC_KEYS) {
                String rawLine = safeMetaStr(meta, key);
                if (rawLine == null || rawLine.isEmpty()) continue;
                String clean = MusicLyricsHelper.sanitizeSingleLineLyric(rawLine, title, artist);
                if (!clean.isEmpty()) {
                    String src = "ucar.media.metadata.LYRICS_LINE".equals(key)
                        ? "ucar_line" : "meta_line";
                    return new ResolvedLyric(clean, 400L, src, 1, diag);
                }
            }
        }
        // 2. Check timed LRC or single-line live lyric from NotificationListenerService
        long now = SystemClock.elapsedRealtime();
        synchronized (LYRIC_LOCK) {
            if (pkg.equals(notifTimedLrcPkg) && notifTimedLrc != null && !notifTimedLrc.isEmpty()) {
                String[] win = MusicLyricsHelper.resolveLyricWindowAtPosition(notifTimedLrc, posMs);
                String line = win[2];
                long delay = MusicLyricsHelper.nextLyricChangeDelayMs(
                    notifTimedLrc, posMs, playbackSpeed, durationMs);
                return new ResolvedLyric(line, delay, "notif_lrc", notifTimedLrc.size(), diag, win);
            }
            if (pkg.equals(liveNotifLyricPkg) && !liveNotifLyricText.isEmpty()
                    && (now - liveNotifLyricElapsedMs) >= 0L
                    && (now - liveNotifLyricElapsedMs) <= NOTIF_LYRIC_TTL_MS) {
                boolean tokenOk = (liveNotifLyricToken == null || mcToken == null
                    || liveNotifLyricToken.equals(mcToken));
                if (tokenOk) {
                    String effTitle = (title != null && !title.isEmpty()) ? title : liveNotifLyricTitle;
                    String clean = MusicLyricsHelper.sanitizeSingleLineLyric(
                        liveNotifLyricText, effTitle, artist);
                    if (!clean.isEmpty()) {
                        return new ResolvedLyric(clean, -1L, "notif_live", 1, diag);
                    }
                }
            }
        }
        return new ResolvedLyric("", -1L, "none", 0, diag);
    }

    private static void logLyricSourceIfChanged(String pkg, String ownerKey, ResolvedLyric resolved) {
        if (!CarDisplayController.isVirtualDisplaySessionMounted()) return;
        int gen = CarDisplayController.getSessionGeneration();
        boolean shouldLog;
        synchronized (LYRIC_LOCK) {
            shouldLog = (loggedLyricSessionGen != gen)
                || !ownerKey.equals(loggedLyricOwnerKey)
                || !resolved.source.equals(loggedLyricSource);
            if (shouldLog) {
                loggedLyricSessionGen = gen;
                loggedLyricOwnerKey = ownerKey;
                loggedLyricSource = resolved.source;
            }
        }
        if (shouldLog) {
            CarDisplayController.logSessionEvent(
                "MEDIA_LYRIC_SOURCE",
                "pkg=" + pkg + " source=" + resolved.source + " lines=" + resolved.lineCount);
            if (!resolved.metaDiag.isEmpty()) {
                CarDisplayController.logSessionEvent(
                    "MEDIA_LYRIC_META_DIAG",
                    "pkg=" + pkg + " source=" + resolved.source + " " + resolved.metaDiag);
            }
        }
    }

    private static String buildTrackKey(String pkg, String title, String artist, String album) {
        String p = pkg != null ? pkg : "";
        String t = title != null ? title : "";
        String ar = artist != null ? artist : "";
        String al = album != null ? album : "";
        if (p.isEmpty() && t.isEmpty() && ar.isEmpty() && al.isEmpty()) {
            return "";
        }
        return p + "|" + t + "|" + ar + "|" + al;
    }

    private CarMediaSessionTracker() {}

    public static void addListener(Listener l) {
        if (l != null) LISTENERS.addIfAbsent(l);
    }

    public static void removeListener(Listener l) {
        if (l != null) LISTENERS.remove(l);
    }

    public static String getLastActiveMediaPackage() {
        return lastActiveMediaPackage;
    }

    public static void notifyChanged() {
        for (Listener l : LISTENERS) {
            try {
                l.onMediaSessionChanged();
            } catch (Throwable ignored) {}
        }
    }

    public static boolean isNotificationAccessEnabled(Context ctx) {
        if (ctx == null) return false;
        try {
            String flat = Settings.Secure.getString(
                ctx.getContentResolver(), "enabled_notification_listeners");
            if (flat == null || flat.isEmpty()) return false;
            return flat.contains(CarMediaNotificationListener.class.getName());
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static MediaController resolveBestController(Context ctx) {
        if (ctx == null) return null;
        try {
            MediaSessionManager msm = (MediaSessionManager) ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);
            if (msm == null) return null;
            ComponentName cn = new ComponentName(ctx, CarMediaNotificationListener.class);
            List<MediaController> list = msm.getActiveSessions(cn);
            if (list == null || list.isEmpty()) return null;
            MediaController fallback = null;
            for (MediaController mc : list) {
                if (mc == null) continue;
                String mcPkg = mc.getPackageName();
                if (!MediaControlPolicy.isEligibleMediaCardPackage(mcPkg)) continue;
                PlaybackState ps = mc.getPlaybackState();
                MediaMetadata meta = mc.getMetadata();
                if (ps != null && ps.getState() == PlaybackState.STATE_PLAYING) {
                    if (mcPkg != null && !mcPkg.isEmpty()) {
                        lastActiveMediaPackage = mcPkg;
                        AppPreferences.saveLastMediaPackage(ctx, mcPkg);
                    }
                    return mc;
                }
                if (fallback == null && meta != null) {
                    String title = safeMetaStr(meta, MediaMetadata.METADATA_KEY_TITLE);
                    if (!title.isEmpty()) {
                        fallback = mc;
                    }
                }
            }
            MediaController chosen = fallback;
            if (chosen == null) {
                for (MediaController mc : list) {
                    if (mc != null && MediaControlPolicy.isEligibleMediaCardPackage(mc.getPackageName())) {
                        chosen = mc;
                        break;
                    }
                }
            }
            if (chosen != null) {
                String p = chosen.getPackageName();
                if (p != null && !p.isEmpty()) {
                    lastActiveMediaPackage = p;
                    AppPreferences.saveLastMediaPackage(ctx, p);
                }
            }
            return chosen;
        } catch (SecurityException se) {
            return null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static MediaController resolveAutoResumeController(Context ctx) {
        if (ctx == null) return null;
        try {
            MediaSessionManager msm = (MediaSessionManager) ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);
            if (msm == null) return null;
            ComponentName cn = new ComponentName(ctx, CarMediaNotificationListener.class);
            List<MediaController> list = msm.getActiveSessions(cn);
            if (list == null || list.isEmpty()) return null;
            MediaController knownMusicWithMeta = null;
            MediaController knownMusicAny = null;
            MediaController otherWithMeta = null;
            MediaController otherAny = null;
            for (MediaController mc : list) {
                if (mc == null) continue;
                String mcPkg = mc.getPackageName();
                if (!MediaControlPolicy.isEligibleMediaCardPackage(mcPkg)) continue;
                PlaybackState ps = mc.getPlaybackState();
                if (ps != null && (ps.getState() == PlaybackState.STATE_PLAYING
                        || ps.getState() == PlaybackState.STATE_BUFFERING)) {
                    if (mcPkg != null && !mcPkg.isEmpty()) {
                        lastActiveMediaPackage = mcPkg;
                        AppPreferences.saveLastMediaPackage(ctx, mcPkg);
                    }
                    return mc;
                }
                MediaMetadata meta = mc.getMetadata();
                boolean hasTitle = meta != null && !safeMetaStr(meta, MediaMetadata.METADATA_KEY_TITLE).isEmpty();
                if (AppCatalog.isKnownMediaPackage(mcPkg)) {
                    if (hasTitle && knownMusicWithMeta == null) knownMusicWithMeta = mc;
                    if (knownMusicAny == null) knownMusicAny = mc;
                } else {
                    if (hasTitle && otherWithMeta == null) otherWithMeta = mc;
                    if (otherAny == null) otherAny = mc;
                }
            }
            MediaController chosen = knownMusicWithMeta != null ? knownMusicWithMeta
                : (knownMusicAny != null ? knownMusicAny
                : (otherWithMeta != null ? otherWithMeta : otherAny));
            if (chosen != null) {
                String p = chosen.getPackageName();
                if (p != null && !p.isEmpty()) {
                    lastActiveMediaPackage = p;
                    AppPreferences.saveLastMediaPackage(ctx, p);
                }
            }
            return chosen;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static NowPlayingSnapshot queryNowPlaying(Context ctx) {
        return queryNowPlaying(ctx, null, null);
    }

    /**
     * Lightweight metadata-only query (skips album art Bitmap decoding/scaling) for periodic
     * iAP2 {@code 0x5001 NowPlayingUpdates} synchronization.
     */
    public static NowPlayingSnapshot queryNowPlayingMetadataOnly(Context ctx) {
        return queryNowPlayingForIap2(ctx, false);
    }

    /**
     * Queries Now Playing metadata plus a per-track cached JPEG artwork byte array
     * ({@code <= 320px}, {@code <= 256 KiB}) for iAP2 {@code 0x5001} + File Transfer.
     */
    public static NowPlayingSnapshot queryNowPlayingWithCachedArtwork(Context ctx) {
        return queryNowPlayingForIap2(ctx, true);
    }

    public static byte[] getCachedArtworkJpegForTrack(String trackKey) {
        if (trackKey == null || trackKey.isEmpty()) return null;
        synchronized (IAP2_ART_CACHE_LOCK) {
            return trackKey.equals(cachedIap2ArtTrackKey) ? cachedIap2ArtJpeg : null;
        }
    }

    private static NowPlayingSnapshot queryNowPlayingForIap2(Context ctx, boolean includeCachedArtwork) {
        boolean access = isNotificationAccessEnabled(ctx);
        if (ctx == null || !access) {
            return new NowPlayingSnapshot(access, false, "", "", "", "", "", "", null, false, 0L, 0L);
        }
        MediaController mc = resolveBestController(ctx);
        if (mc == null) {
            return new NowPlayingSnapshot(true, false, "", "", "", "", "", "", null, false, 0L, 0L);
        }
        String pkg = mc.getPackageName() != null ? mc.getPackageName() : "";
        String appLabel = resolveAppLabel(ctx, pkg);
        MediaMetadata meta = mc.getMetadata();
        PlaybackState state = mc.getPlaybackState();
        String title = meta != null ? firstNonEmpty(
            safeMetaStr(meta, MediaMetadata.METADATA_KEY_DISPLAY_TITLE),
            safeMetaStr(meta, MediaMetadata.METADATA_KEY_TITLE)) : "";
        String artist = meta != null ? firstNonEmpty(
            safeMetaStr(meta, MediaMetadata.METADATA_KEY_ARTIST),
            safeMetaStr(meta, MediaMetadata.METADATA_KEY_ALBUM_ARTIST),
            safeMetaStr(meta, MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)) : "";
        String album = meta != null ? safeMetaStr(meta, MediaMetadata.METADATA_KEY_ALBUM) : "";
        String trackKey = buildTrackKey(pkg, title, artist, album);
        long duration = meta != null ? meta.getLong(MediaMetadata.METADATA_KEY_DURATION) : 0L;
        boolean playing = state != null && state.getState() == PlaybackState.STATE_PLAYING;
        if (playing) {
            lastPlayingElapsedMs = SystemClock.elapsedRealtime();
        }
        long pos = 0L;
        if (state != null) {
            pos = Math.max(0L, state.getPosition());
            if (playing && state.getLastPositionUpdateTime() > 0L) {
                long delta = SystemClock.elapsedRealtime() - state.getLastPositionUpdateTime();
                if (delta > 0L) {
                    float speed = state.getPlaybackSpeed();
                    if (speed <= 0f) speed = 1.0f;
                    pos += Math.round(delta * speed);
                }
            }
            if (duration > 0L) {
                pos = Math.min(duration, pos);
            }
        }
        boolean hasContent = !title.isEmpty() || playing;
        if (includeCachedArtwork && hasContent && !trackKey.isEmpty()) {
            boolean needEncode;
            synchronized (IAP2_ART_CACHE_LOCK) {
                needEncode = !trackKey.equals(cachedIap2ArtTrackKey) || cachedIap2ArtJpeg == null;
            }
            if (needEncode && meta != null) {
                Bitmap raw = meta.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
                if (raw == null) raw = meta.getBitmap(MediaMetadata.METADATA_KEY_ART);
                if (raw == null) raw = meta.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
                byte[] jpeg = encodeAlbumArtJpegBounded(raw);
                synchronized (IAP2_ART_CACHE_LOCK) {
                    cachedIap2ArtTrackKey = trackKey;
                    cachedIap2ArtJpeg = jpeg;
                }
            }
        }
        return new NowPlayingSnapshot(
            true, hasContent, pkg, appLabel,
            title.isEmpty() ? appLabel : title,
            artist, album, trackKey, null, playing, duration, pos);
    }

    private static byte[] encodeAlbumArtJpegBounded(Bitmap raw) {
        if (raw == null || raw.isRecycled()) return null;
        Bitmap scaled = scaleAlbumArtIfNeeded(raw, IAP2_ARTWORK_MAX_DIM_PX);
        if (scaled == null || scaled.isRecycled()) return null;
        try {
            java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream(32768);
            scaled.compress(Bitmap.CompressFormat.JPEG, 80, baos);
            byte[] out = baos.toByteArray();
            if (out.length > IAP2_ARTWORK_MAX_BYTES) {
                baos.reset();
                scaled.compress(Bitmap.CompressFormat.JPEG, 60, baos);
                out = baos.toByteArray();
            }
            return out.length <= IAP2_ARTWORK_MAX_BYTES ? out : null;
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (scaled != raw) {
                try { scaled.recycle(); } catch (Throwable ignored) {}
            }
        }
    }

    public static NowPlayingSnapshot queryNowPlaying(Context ctx, String cachedTrackKey, Bitmap cachedArt) {
        boolean access = isNotificationAccessEnabled(ctx);
        if (ctx == null || !access) {
            return new NowPlayingSnapshot(access, false, "", "", "", "", "", "", null, false, 0L, 0L);
        }
        MediaController mc = resolveBestController(ctx);
        if (mc == null) {
            return new NowPlayingSnapshot(true, false, "", "", "", "", "", "", null, false, 0L, 0L);
        }

        String pkg = mc.getPackageName() != null ? mc.getPackageName() : "";
        syncNeteaseLyricsBrowser(ctx, pkg);
        String appLabel = resolveAppLabel(ctx, pkg);
        MediaMetadata meta = mc.getMetadata();
        PlaybackState state = mc.getPlaybackState();

        String title = meta != null ? firstNonEmpty(
            safeMetaStr(meta, MediaMetadata.METADATA_KEY_DISPLAY_TITLE),
            safeMetaStr(meta, MediaMetadata.METADATA_KEY_TITLE)) : "";
        String artist = meta != null ? firstNonEmpty(
            safeMetaStr(meta, MediaMetadata.METADATA_KEY_ARTIST),
            safeMetaStr(meta, MediaMetadata.METADATA_KEY_ALBUM_ARTIST),
            safeMetaStr(meta, MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)) : "";
        String album = meta != null ? safeMetaStr(meta, MediaMetadata.METADATA_KEY_ALBUM) : "";
        String mediaId = meta != null ? safeMetaStr(meta, MediaMetadata.METADATA_KEY_MEDIA_ID) : "";
        String trackKey = buildTrackKey(pkg, title, artist, album);

        Bitmap art = null;
        if (cachedTrackKey != null && !cachedTrackKey.isEmpty()
                && trackKey.equals(cachedTrackKey)
                && cachedArt != null && !cachedArt.isRecycled()) {
            art = cachedArt;
        } else if (meta != null) {
            Bitmap raw = meta.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
            if (raw == null) {
                raw = meta.getBitmap(MediaMetadata.METADATA_KEY_ART);
            }
            if (raw == null) {
                raw = meta.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
            }
            art = scaleAlbumArtIfNeeded(raw, ALBUM_ART_MAX_DIM_PX);
        }
        long duration = meta != null ? meta.getLong(MediaMetadata.METADATA_KEY_DURATION) : 0L;
        boolean playing = state != null && state.getState() == PlaybackState.STATE_PLAYING;
        if (playing) {
            lastPlayingElapsedMs = SystemClock.elapsedRealtime();
        }
        float speed = (state != null && state.getPlaybackSpeed() > 0f) ? state.getPlaybackSpeed() : 1.0f;
        long pos = 0L;
        if (state != null) {
            pos = Math.max(0L, state.getPosition());
            if (playing && state.getLastPositionUpdateTime() > 0L) {
                long delta = SystemClock.elapsedRealtime() - state.getLastPositionUpdateTime();
                if (delta > 0L) {
                    pos += Math.round(delta * speed);
                }
            }
            if (duration > 0L) {
                pos = Math.min(duration, pos);
            }
        }
        boolean hasContent = !title.isEmpty() || art != null;
        ResolvedLyric resolved = ResolvedLyric.EMPTY;
        if (hasContent && playing) {
            String ownerKey = MusicLyricsHelper.buildLyricOwnerKey(pkg, title, artist, album, mediaId, duration);
            MediaSession.Token mcToken = null;
            try { mcToken = mc.getSessionToken(); } catch (Throwable ignored) {}
            resolved = resolveActiveLyric(
                pkg, ownerKey, title, artist, meta, mcToken, playing, pos, speed, duration);
            logLyricSourceIfChanged(pkg, ownerKey, resolved);
        }
        return new NowPlayingSnapshot(
            true, hasContent, pkg, appLabel,
            title.isEmpty() ? appLabel : title,
            artist, album, trackKey, art, playing, duration, pos,
            resolved.line, resolved.nextDelayMs, resolved.source, resolved.window);
    }

    private static Bitmap scaleAlbumArtIfNeeded(Bitmap src, int maxDimPx) {
        if (src == null || src.isRecycled() || maxDimPx <= 0) return null;
        int w = src.getWidth();
        int h = src.getHeight();
        if (w <= 0 || h <= 0) return src;
        int maxDim = Math.max(w, h);
        if (maxDim <= maxDimPx) return src;
        float scale = maxDimPx / (float) maxDim;
        int dstW = Math.max(1, Math.round(w * scale));
        int dstH = Math.max(1, Math.round(h * scale));
        try {
            return Bitmap.createScaledBitmap(src, dstW, dstH, true);
        } catch (Throwable t) {
            return src;
        }
    }

    public static boolean seekRelativeMs(Context ctx, long deltaMs) {
        if (ctx == null || deltaMs == 0L) return false;
        try {
            MediaSessionManager msm = (MediaSessionManager) ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);
            if (msm == null) return false;
            ComponentName cn = new ComponentName(ctx, CarMediaNotificationListener.class);
            List<MediaController> list = msm.getActiveSessions(cn);
            if (list == null || list.isEmpty()) return false;
            String fgPkg = dev.carbridge.probe.domain.StreamSetupProbe.getForegroundPrimaryPackage();
            MediaController target = null;
            for (MediaController mc : list) {
                if (mc != null && fgPkg != null && !fgPkg.isEmpty() && fgPkg.equals(mc.getPackageName())) {
                    target = mc;
                    break;
                }
            }
            if (target == null) {
                target = resolveBestController(ctx);
            }
            if (target == null) return false;
            PlaybackState ps = target.getPlaybackState();
            if (ps != null && ps.getPosition() >= 0L) {
                long pos = ps.getPosition();
                if (ps.getState() == PlaybackState.STATE_PLAYING) {
                    long deltaElapsed = SystemClock.elapsedRealtime() - ps.getLastPositionUpdateTime();
                    if (deltaElapsed > 0L) {
                        pos += Math.round(deltaElapsed * Math.max(0.25f, ps.getPlaybackSpeed()));
                    }
                }
                long seekTarget = Math.max(0L, pos + deltaMs);
                target.getTransportControls().seekTo(seekTarget);
                return true;
            }
            if (deltaMs > 0L) {
                target.getTransportControls().fastForward();
            } else {
                target.getTransportControls().rewind();
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void playPause(Context ctx) {
        playPauseWithRoute(ctx);
    }

    public static String playPauseWithRoute(Context ctx) {
        return dispatchCommand(ctx, MediaControlPolicy.Command.PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE);
    }

    public static void play(Context ctx) {
        dispatchCommand(ctx, MediaControlPolicy.Command.PLAY, KeyEvent.KEYCODE_MEDIA_PLAY);
    }

    public static void pause(Context ctx) {
        dispatchCommand(ctx, MediaControlPolicy.Command.PAUSE, KeyEvent.KEYCODE_MEDIA_PAUSE);
    }

    /** Returns true if a tracked media session reported {@code STATE_PLAYING} within {@code windowMs}. */
    public static boolean wasRecentlyPlaying(long windowMs) {
        long last = lastPlayingElapsedMs;
        return last > 0L && windowMs > 0L && (SystemClock.elapsedRealtime() - last) <= windowMs;
    }

    /** Returns true if a media session is actively playing (falling back to {@link AudioManager#isMusicActive()}). */
    public static boolean isCurrentlyPlaying(Context ctx) {
        if (ctx == null) return false;
        try {
            NowPlayingSnapshot snap = queryNowPlayingMetadataOnly(ctx);
            if (snap != null && snap.isPlaying) {
                return true;
            }
        } catch (Throwable ignored) {}
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            return am != null && am.isMusicActive();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Pauses any currently playing media sessions (never toggles/starts paused playback).
     * Returns a non-empty summary when a pause action was dispatched, or empty string otherwise.
     */
    private static volatile long lastUserMusicPlayRequestMs = 0L;
    private static volatile String userMusicYieldVideoPkg = "";

    /** Notes that the user explicitly requested music playback (e.g. Right Media Card Play). */
    public static void noteUserRequestedMusicPlay() {
        noteUserRequestedMusicPlay("");
    }

    /** Notes that the user explicitly requested music playback while a video package is foregrounded. */
    public static void noteUserRequestedMusicPlay(String fgVideoPkg) {
        lastUserMusicPlayRequestMs = SystemClock.elapsedRealtime();
        userMusicYieldVideoPkg = (fgVideoPkg != null && AppCatalog.isKnownVideoPackage(fgVideoPkg))
            ? fgVideoPkg : "";
    }

    /**
     * Pauses only the specified package using its active MediaController or a package-scoped
     * {@code ACTION_MEDIA_BUTTON} broadcast (never an untargeted global media key that could
     * accidentally pause the newly resumed music player).
     */
    public static boolean pauseSpecificPackageReliably(Context ctx, String targetPkg) {
        if (ctx == null || targetPkg == null || targetPkg.isEmpty()) return false;
        boolean pausedController = false;
        try {
            MediaSessionManager msm = (MediaSessionManager) ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);
            if (msm != null) {
                ComponentName cn = new ComponentName(ctx, CarMediaNotificationListener.class);
                List<MediaController> list = msm.getActiveSessions(cn);
                if (list != null) {
                    for (MediaController mc : list) {
                        if (mc == null || !targetPkg.equals(mc.getPackageName())) continue;
                        PlaybackState ps = mc.getPlaybackState();
                        if (ps != null && (ps.getState() == PlaybackState.STATE_PLAYING
                                || ps.getState() == PlaybackState.STATE_BUFFERING)) {
                            pauseControllerReliably(mc);
                            pausedController = true;
                        }
                    }
                }
            }
        } catch (SecurityException ignored) {
        } catch (Throwable ignored) {}
        if (pausedController) {
            return true;
        }
        return sendPackageScopedPauseBroadcast(ctx, targetPkg);
    }

    private static boolean sendPackageScopedPauseBroadcast(Context ctx, String targetPkg) {
        if (ctx == null || targetPkg == null || targetPkg.isEmpty()) return false;
        try {
            long now = SystemClock.uptimeMillis();
            android.content.Intent down = new android.content.Intent(android.content.Intent.ACTION_MEDIA_BUTTON);
            down.setPackage(targetPkg);
            down.putExtra(android.content.Intent.EXTRA_KEY_EVENT,
                new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 0));
            ctx.sendBroadcast(down);
            android.content.Intent up = new android.content.Intent(android.content.Intent.ACTION_MEDIA_BUTTON);
            up.setPackage(targetPkg);
            up.putExtra(android.content.Intent.EXTRA_KEY_EVENT,
                new KeyEvent(now, now + 10L, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE, 0));
            ctx.sendBroadcast(up);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void pauseControllerReliably(MediaController mc) {
        if (mc == null) return;
        String pkg = mc.getPackageName() != null ? mc.getPackageName() : "";
        String tag = safeControllerTag(mc);
        if (MediaControlPolicy.prefersNotificationOrSystemKey(pkg, tag)) {
            dispatchMediaButtonToController(mc, KeyEvent.KEYCODE_MEDIA_PAUSE);
            CarMediaNotificationListener.dispatchMediaNotificationAction(
                pkg, MediaControlPolicy.Command.PAUSE);
        }
        try {
            mc.getTransportControls().pause();
        } catch (Throwable ignored) {}
    }

    public static String pauseAllPlaying(Context ctx) {
        disconnectNeteaseLyricsBrowser();
        if (ctx == null) return "";
        int pausedCount = 0;
        StringBuilder pkgs = new StringBuilder();
        try {
            MediaSessionManager msm = (MediaSessionManager) ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);
            if (msm != null) {
                ComponentName cn = new ComponentName(ctx, CarMediaNotificationListener.class);
                List<MediaController> list = msm.getActiveSessions(cn);
                if (list != null) {
                    for (MediaController mc : list) {
                        if (mc == null) continue;
                        try {
                            PlaybackState ps = mc.getPlaybackState();
                            if (ps != null && (ps.getState() == PlaybackState.STATE_PLAYING
                                    || ps.getState() == PlaybackState.STATE_BUFFERING)) {
                                String pkg = mc.getPackageName() != null ? mc.getPackageName() : "";
                                String tag = safeControllerTag(mc);
                                // Always issue idempotent non-toggling pause paths first so strict
                                // AndroidX Media3 sessions (e.g. Apple Music) stop permanently and
                                // can never be accidentally toggled back to PLAYING.
                                boolean sysKeySent = false;
                                if (MediaControlPolicy.prefersNotificationOrSystemKey(pkg, tag)) {
                                    sysKeySent = CarDisplayController.dispatchSystemMediaKey(
                                        KeyEvent.KEYCODE_MEDIA_PAUSE);
                                    try {
                                        mc.getTransportControls().pause();
                                    } catch (Throwable ignored) {}
                                    if (!sysKeySent) {
                                        dispatchMediaButtonToController(mc, KeyEvent.KEYCODE_MEDIA_PAUSE);
                                        CarMediaNotificationListener.dispatchMediaNotificationAction(
                                            pkg, MediaControlPolicy.Command.PAUSE);
                                    } else {
                                        // Verify state briefly before touching notification PendingIntent
                                        // (Media3 notification PendingIntents can behave as toggle if stale).
                                        try { Thread.sleep(60L); } catch (InterruptedException ie) {
                                            Thread.currentThread().interrupt();
                                        }
                                        PlaybackState afterPs = null;
                                        try { afterPs = mc.getPlaybackState(); } catch (Throwable ignored) {}
                                        if (afterPs != null && (afterPs.getState() == PlaybackState.STATE_PLAYING
                                                || afterPs.getState() == PlaybackState.STATE_BUFFERING)) {
                                            CarMediaNotificationListener.dispatchMediaNotificationAction(
                                                pkg, MediaControlPolicy.Command.PAUSE);
                                        }
                                    }
                                } else {
                                    mc.getTransportControls().pause();
                                }
                                pausedCount++;
                                if (!pkg.isEmpty()) {
                                    if (pkgs.length() > 0) pkgs.append(',');
                                    pkgs.append(pkg);
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                }
            }
        } catch (SecurityException ignored) {
        } catch (Throwable ignored) {}

        if (pausedCount > 0) {
            return "count=" + pausedCount + " pkgs=" + pkgs;
        }
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am != null && am.isMusicActive()) {
                if (!CarDisplayController.dispatchSystemMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)) {
                    CarDisplayController.dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE);
                }
                return "fallbackKey=true";
            }
        } catch (Throwable ignored) {}
        return "";
    }

    /**
     * Tiered auto-resume when a CarPlay session enters STREAMING:
     * 1) Skip if audio/session is already playing.
     * 2) Resume an existing paused MediaController directly (or via its notification action).
     * 3) Dispatch system-level {@code KEYCODE_MEDIA_PLAY} and verify playback started.
     * 4) Send targeted {@code ACTION_MEDIA_BUTTON} to the persisted last music app package.
     */
    private static final java.util.concurrent.atomic.AtomicBoolean PENDING_UNLOCK_AUTO_RESUME =
        new java.util.concurrent.atomic.AtomicBoolean(false);

    public static boolean consumePendingUnlockAutoResume() {
        return PENDING_UNLOCK_AUTO_RESUME.getAndSet(false);
    }

    private static boolean isKeyguardLockedSafe(Context ctx) {
        if (ctx == null) return false;
        try {
            android.app.KeyguardManager km =
                (android.app.KeyguardManager) ctx.getSystemService(Context.KEYGUARD_SERVICE);
            return km != null && km.isKeyguardLocked();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean tryMediaBrowserDirectPlay(Context ctx, String targetPkg) {
        if (ctx == null || targetPkg == null || targetPkg.isEmpty()) return false;
        try {
            android.content.pm.PackageManager pm = ctx.getPackageManager();
            if (pm == null) return false;
            android.content.Intent mbsIntent = new android.content.Intent("android.media.browse.MediaBrowserService");
            mbsIntent.setPackage(targetPkg);
            List<android.content.pm.ResolveInfo> services = pm.queryIntentServices(mbsIntent, 0);
            if (services == null || services.isEmpty() || services.get(0).serviceInfo == null) {
                return false;
            }
            ComponentName cn = new ComponentName(
                services.get(0).serviceInfo.packageName, services.get(0).serviceInfo.name);
            final Context appCtx = ctx.getApplicationContext();
            final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            final java.util.concurrent.atomic.AtomicBoolean ok = new java.util.concurrent.atomic.AtomicBoolean(false);
            final MediaBrowser[] holder = new MediaBrowser[1];
            android.os.Handler mainH = new android.os.Handler(android.os.Looper.getMainLooper());
            mainH.post(() -> {
                try {
                    MediaBrowser mb = new MediaBrowser(appCtx, cn, new MediaBrowser.ConnectionCallback() {
                        @Override
                        public void onConnected() {
                            try {
                                MediaBrowser b = holder[0];
                                if (b != null && b.isConnected()) {
                                    MediaController ctrl = new MediaController(appCtx, b.getSessionToken());
                                    ctrl.getTransportControls().play();
                                    ok.set(true);
                                }
                            } catch (Throwable ignored) {
                            } finally {
                                latch.countDown();
                            }
                        }
                        @Override
                        public void onConnectionFailed() { latch.countDown(); }
                        @Override
                        public void onConnectionSuspended() { latch.countDown(); }
                    }, null);
                    holder[0] = mb;
                    mb.connect();
                } catch (Throwable ignored) {
                    latch.countDown();
                }
            });
            latch.await(1200L, java.util.concurrent.TimeUnit.MILLISECONDS);
            mainH.postDelayed(() -> {
                MediaBrowser b = holder[0];
                if (b != null) {
                    try { b.disconnect(); } catch (Throwable ignored) {}
                }
            }, 1500L);
            return ok.get();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static String autoResumePlayback(Context ctx) {
        if (ctx == null) return "no_context";
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am != null && am.isMusicActive()) {
                PENDING_UNLOCK_AUTO_RESUME.set(false);
                return "already_playing:audio";
            }
        } catch (Throwable ignored) {}

        MediaController mc = resolveAutoResumeController(ctx);
        if (mc != null) {
            String pkg = mc.getPackageName() != null ? mc.getPackageName() : "";
            try {
                PlaybackState ps = mc.getPlaybackState();
                if (ps != null && (ps.getState() == PlaybackState.STATE_PLAYING
                        || ps.getState() == PlaybackState.STATE_BUFFERING)) {
                    PENDING_UNLOCK_AUTO_RESUME.set(false);
                    return "already_playing:" + pkg;
                }
            } catch (Throwable ignored) {}
            String tag = safeControllerTag(mc);
            if (MediaControlPolicy.prefersNotificationOrSystemKey(pkg, tag)) {
                if (CarMediaNotificationListener.dispatchMediaNotificationAction(
                        pkg, MediaControlPolicy.Command.PLAY)) {
                    try { Thread.sleep(260L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                    if (isAnyMediaPlaying(ctx)) {
                        PENDING_UNLOCK_AUTO_RESUME.set(false);
                        return "notif_play:" + pkg;
                    }
                }
                if (CarDisplayController.dispatchDaemonMediaSessionPlay()) {
                    try { Thread.sleep(240L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                    if (isAnyMediaPlaying(ctx)) {
                        PENDING_UNLOCK_AUTO_RESUME.set(false);
                        return "cmd_media_session:" + pkg;
                    }
                }
                if (CarDisplayController.dispatchSystemMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)) {
                    try { Thread.sleep(220L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                    if (isAnyMediaPlaying(ctx)) {
                        PENDING_UNLOCK_AUTO_RESUME.set(false);
                        return "daemon_play:" + pkg;
                    }
                }
                if (dispatchMediaButtonToController(mc, KeyEvent.KEYCODE_MEDIA_PLAY)) {
                    PENDING_UNLOCK_AUTO_RESUME.set(false);
                    return "media_btn:" + pkg;
                }
            }
            try {
                mc.getTransportControls().play();
                try { Thread.sleep(220L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                if (isAnyMediaPlaying(ctx)) {
                    PENDING_UNLOCK_AUTO_RESUME.set(false);
                    return "controller_play:" + pkg;
                }
            } catch (Throwable ignored) {}
        }

        if (CarDisplayController.dispatchDaemonMediaSessionPlay()) {
            try { Thread.sleep(240L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            if (isAnyMediaPlaying(ctx)) {
                PENDING_UNLOCK_AUTO_RESUME.set(false);
                return "cmd_media_session";
            }
        }

        boolean sysSent = CarDisplayController.dispatchSystemMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY);
        if (sysSent) {
            try { Thread.sleep(220L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            if (isAnyMediaPlaying(ctx)) {
                PENDING_UNLOCK_AUTO_RESUME.set(false);
                return "system_key";
            }
        }

        String targetPkg = lastActiveMediaPackage;
        if (targetPkg == null || targetPkg.isEmpty()
                || !MediaControlPolicy.isEligibleMediaCardPackage(targetPkg)) {
            targetPkg = AppPreferences.loadLastMediaPackage(ctx);
        }
        if (!MediaControlPolicy.isEligibleMediaCardPackage(targetPkg)) {
            targetPkg = "";
        }
        if (targetPkg != null && !targetPkg.isEmpty()) {
            if (tryMediaBrowserDirectPlay(ctx, targetPkg)) {
                try { Thread.sleep(240L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                if (isAnyMediaPlaying(ctx)) {
                    PENDING_UNLOCK_AUTO_RESUME.set(false);
                    return "media_browser_play:" + targetPkg;
                }
            }
            if (sendTargetedMediaButtonPlay(ctx, targetPkg)) {
                try { Thread.sleep(220L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                if (isAnyMediaPlaying(ctx)) {
                    PENDING_UNLOCK_AUTO_RESUME.set(false);
                    return "targeted_broadcast:" + targetPkg;
                }
            }
        }
        if (isKeyguardLockedSafe(ctx)) {
            PENDING_UNLOCK_AUTO_RESUME.set(true);
            return "deferred_unlock:" + (targetPkg != null ? targetPkg : "");
        }
        CarDisplayController.dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY);
        return sysSent ? "system_key_unverified" : "fallback_key";
    }

    private static boolean isAnyMediaPlaying(Context ctx) {
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am != null && am.isMusicActive()) return true;
        } catch (Throwable ignored) {}
        MediaController mc = resolveBestController(ctx);
        if (mc != null) {
            try {
                PlaybackState ps = mc.getPlaybackState();
                if (ps != null && (ps.getState() == PlaybackState.STATE_PLAYING
                        || ps.getState() == PlaybackState.STATE_BUFFERING)) {
                    return true;
                }
            } catch (Throwable ignored) {}
        }
        return false;
    }

    private static boolean sendTargetedMediaButtonPlay(Context ctx, String pkg) {
        if (ctx == null || pkg == null || pkg.isEmpty()) return false;
        try {
            long now = SystemClock.uptimeMillis();
            android.content.Intent down = new android.content.Intent(android.content.Intent.ACTION_MEDIA_BUTTON);
            down.setPackage(pkg);
            down.putExtra(android.content.Intent.EXTRA_KEY_EVENT,
                new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY, 0));
            ctx.sendBroadcast(down);

            android.content.Intent up = new android.content.Intent(android.content.Intent.ACTION_MEDIA_BUTTON);
            up.setPackage(pkg);
            up.putExtra(android.content.Intent.EXTRA_KEY_EVENT,
                new KeyEvent(now, now + 10L, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY, 0));
            ctx.sendBroadcast(up);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void skipNext(Context ctx) {
        skipNextWithRoute(ctx);
    }

    public static String skipNextWithRoute(Context ctx) {
        return dispatchCommand(ctx, MediaControlPolicy.Command.NEXT, KeyEvent.KEYCODE_MEDIA_NEXT);
    }

    public static void skipPrevious(Context ctx) {
        skipPreviousWithRoute(ctx);
    }

    public static String skipPreviousWithRoute(Context ctx) {
        return dispatchCommand(ctx, MediaControlPolicy.Command.PREVIOUS, KeyEvent.KEYCODE_MEDIA_PREVIOUS);
    }

    private static String dispatchCommand(
            Context ctx, MediaControlPolicy.Command command, int fallbackKeyCode) {
        MediaController mc = resolveBestController(ctx);
        if (mc != null) {
            String pkg = mc.getPackageName() != null ? mc.getPackageName() : "";
            String tag = safeControllerTag(mc);
            PlaybackState ps = null;
            try {
                ps = mc.getPlaybackState();
            } catch (Throwable ignored) {}
            boolean isPlaying = (ps != null && ps.getState() == PlaybackState.STATE_PLAYING);
            int effectiveKeyCode = fallbackKeyCode;
            if (command == MediaControlPolicy.Command.PLAY_PAUSE) {
                effectiveKeyCode = isPlaying
                    ? KeyEvent.KEYCODE_MEDIA_PAUSE
                    : KeyEvent.KEYCODE_MEDIA_PLAY;
            }

            if (MediaControlPolicy.prefersNotificationOrSystemKey(pkg, tag)) {
                if (CarMediaNotificationListener.dispatchMediaNotificationAction(pkg, command)) {
                    return "notif_action:" + pkg;
                }
                if (CarDisplayController.dispatchSystemMediaKey(effectiveKeyCode)) {
                    return "daemon_key:" + pkg;
                }
                if (dispatchMediaButtonToController(mc, effectiveKeyCode)) {
                    return "media_btn:" + pkg;
                }
                CarDisplayController.dispatchMediaKey(effectiveKeyCode);
                return "audio_key:" + pkg;
            }

            try {
                MediaController.TransportControls tc = mc.getTransportControls();
                switch (command) {
                    case PLAY_PAUSE:
                        if (isPlaying) {
                            tc.pause();
                        } else {
                            tc.play();
                        }
                        break;
                    case PLAY:
                        tc.play();
                        break;
                    case PAUSE:
                        tc.pause();
                        break;
                    case NEXT:
                        tc.skipToNext();
                        break;
                    case PREVIOUS:
                        tc.skipToPrevious();
                        break;
                }
                return "transport:" + pkg;
            } catch (Throwable ignored) {}
        }

        if (command == MediaControlPolicy.Command.PLAY_PAUSE
                || command == MediaControlPolicy.Command.PLAY) {
            return autoResumePlayback(ctx);
        }

        if (CarDisplayController.dispatchSystemMediaKey(fallbackKeyCode)) {
            return "daemon_key:none";
        }
        CarDisplayController.dispatchMediaKey(fallbackKeyCode);
        return "audio_key:none";
    }

    private static boolean dispatchMediaButtonToController(MediaController mc, int keyCode) {
        if (mc == null || keyCode <= 0) return false;
        try {
            long now = SystemClock.uptimeMillis();
            boolean d = mc.dispatchMediaButtonEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0));
            boolean u = mc.dispatchMediaButtonEvent(new KeyEvent(now, now + 10L, KeyEvent.ACTION_UP, keyCode, 0));
            return d || u;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String safeControllerTag(MediaController mc) {
        if (mc == null) return "";
        try {
            String t = mc.getTag();
            return t != null ? t : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String safeMetaStr(MediaMetadata meta, String key) {
        try {
            CharSequence cs = meta.getText(key);
            if (cs != null) return cs.toString().trim();
            String s = meta.getString(key);
            return s != null ? s.trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String firstNonEmpty(String... vals) {
        for (String v : vals) {
            if (v != null && !v.isEmpty()) return v;
        }
        return "";
    }

    private static String resolveAppLabel(Context ctx, String pkg) {
        if (ctx == null || pkg == null || pkg.isEmpty()) return "";
        String cached = APP_LABEL_CACHE.get(pkg);
        if (cached != null) return cached;
        try {
            PackageManager pm = ctx.getPackageManager();
            CharSequence cs = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0));
            if (cs != null && cs.length() > 0) {
                String resolved = cs.toString().trim();
                APP_LABEL_CACHE.put(pkg, resolved);
                return resolved;
            }
        } catch (Throwable ignored) {}
        return pkg;
    }
}
