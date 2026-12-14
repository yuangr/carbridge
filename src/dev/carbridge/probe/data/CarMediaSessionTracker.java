// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.KeyEvent;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Queries the active third-party Android {@link MediaController} so the Right Card displays native
 * Apple CarPlay "Now Playing" metadata (album art, title, artist, playback state, and progress).
 */
public final class CarMediaSessionTracker {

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
                buildTrackKey(packageName, title, artist, album), albumArt, isPlaying, durationMs, positionMs);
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
        }
    }

    private static final int ALBUM_ART_MAX_DIM_PX = 256;
    private static final int IAP2_ARTWORK_MAX_DIM_PX = 320;
    private static final int IAP2_ARTWORK_MAX_BYTES = 262_144;
    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<>();
    private static final ConcurrentHashMap<String, String> APP_LABEL_CACHE = new ConcurrentHashMap<>();
    private static final Object IAP2_ART_CACHE_LOCK = new Object();
    private static String cachedIap2ArtTrackKey = "";
    private static byte[] cachedIap2ArtJpeg = null;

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
                PlaybackState ps = mc.getPlaybackState();
                MediaMetadata meta = mc.getMetadata();
                if (ps != null && ps.getState() == PlaybackState.STATE_PLAYING) {
                    return mc;
                }
                if (fallback == null && meta != null) {
                    String title = safeMetaStr(meta, MediaMetadata.METADATA_KEY_TITLE);
                    if (!title.isEmpty()) {
                        fallback = mc;
                    }
                }
            }
            return fallback != null ? fallback : list.get(0);
        } catch (SecurityException se) {
            return null;
        } catch (Throwable t) {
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
        boolean hasContent = !title.isEmpty() || art != null;
        return new NowPlayingSnapshot(
            true, hasContent, pkg, appLabel,
            title.isEmpty() ? appLabel : title,
            artist, album, trackKey, art, playing, duration, pos);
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

    public static void playPause(Context ctx) {
        MediaController mc = resolveBestController(ctx);
        if (mc != null) {
            try {
                PlaybackState ps = mc.getPlaybackState();
                MediaController.TransportControls tc = mc.getTransportControls();
                if (ps != null && ps.getState() == PlaybackState.STATE_PLAYING) {
                    tc.pause();
                } else {
                    tc.play();
                }
                return;
            } catch (Throwable ignored) {}
        }
        CarDisplayController.dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE);
    }

    public static void play(Context ctx) {
        MediaController mc = resolveBestController(ctx);
        if (mc != null) {
            try {
                mc.getTransportControls().play();
                return;
            } catch (Throwable ignored) {}
        }
        CarDisplayController.dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY);
    }

    public static void pause(Context ctx) {
        MediaController mc = resolveBestController(ctx);
        if (mc != null) {
            try {
                mc.getTransportControls().pause();
                return;
            } catch (Throwable ignored) {}
        }
        CarDisplayController.dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE);
    }

    /**
     * Pauses any currently playing media sessions (never toggles/starts paused playback).
     * Returns a non-empty summary when a pause action was dispatched, or empty string otherwise.
     */
    public static String pauseAllPlaying(Context ctx) {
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
                                mc.getTransportControls().pause();
                                pausedCount++;
                                String pkg = mc.getPackageName();
                                if (pkg != null && !pkg.isEmpty()) {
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
                CarDisplayController.dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE);
                return "fallbackKey=true";
            }
        } catch (Throwable ignored) {}
        return "";
    }

    public static void skipNext(Context ctx) {
        MediaController mc = resolveBestController(ctx);
        if (mc != null) {
            try {
                mc.getTransportControls().skipToNext();
                return;
            } catch (Throwable ignored) {}
        }
        CarDisplayController.dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT);
    }

    public static void skipPrevious(Context ctx) {
        MediaController mc = resolveBestController(ctx);
        if (mc != null) {
            try {
                mc.getTransportControls().skipToPrevious();
                return;
            } catch (Throwable ignored) {}
        }
        CarDisplayController.dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS);
    }

    private static String safeMetaStr(MediaMetadata meta, String key) {
        try {
            CharSequence cs = meta.getText(key);
            return cs != null ? cs.toString().trim() : "";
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
