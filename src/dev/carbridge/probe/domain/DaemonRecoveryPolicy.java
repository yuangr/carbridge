// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

/**
 * Pure-Java policy helpers governing mid-session {@code CarDisplayDaemon} hot recovery,
 * safe {@code adb_wifi_enabled} restoration, and seamless app task continuity across
 * virtual display attach/detach transitions. Zero {@code android.*} dependencies.
 */
public final class DaemonRecoveryPolicy {

    /** Initial delay after daemon death to let Android {@code init} finish restarting {@code adbd}. */
    public static final long INITIAL_RECOVERY_DELAY_MS = 1200L;
    /** Retry spacing between subsequent in-place recovery attempts. */
    public static final long RETRY_RECOVERY_DELAY_MS = 1500L;
    /** Maximum automatic recovery attempts per daemon death burst. */
    public static final int MAX_RECOVERY_ATTEMPTS = 3;
    /** Minimum cooldown between overlapping recovery triggers. */
    public static final long RECOVERY_COOLDOWN_MS = 2500L;
    /** Silence frame pacing interval (1024 samples @ 48kHz = 21.333ms) during audio pipe reconnect. */
    public static final long AUDIO_SILENCE_FRAME_MS = 21L;
    /** Poll interval for checking daemon recovery inside the audio capture feeder. */
    public static final long AUDIO_RECONNECT_POLL_MS = 350L;
    /** Maximum pixel width/height for density-matched VirtualDisplay surfaces (universal GPU safe). */
    public static final int MAX_VIRTUAL_SURFACE_DIM = 4096;
    /** Lower bound for VirtualDisplay density (dpi). */
    public static final int MIN_VIRTUAL_DENSITY_DPI = 160;
    /** Upper bound for VirtualDisplay density (dpi) to match high-DPI flagship displays (e.g. 450–640). */
    public static final int MAX_VIRTUAL_DENSITY_DPI = 640;
    /** Early pre-assert delay after wakeUpDevice() to suppress visible OLED flash on power-button sleep. */
    public static final long HEADLESS_POWER_OFF_PRE_ASSERT_DELAY_MS = 90L;
    /** First delay after wakeUpDevice() before re-asserting Display 0 hardware power-off. */
    public static final long HEADLESS_POWER_OFF_FIRST_DELAY_MS = 250L;
    /** Second delay to catch asynchronous OEM DisplayPowerController/LocalDisplayAdapter ON commits. */
    public static final long HEADLESS_POWER_OFF_SECOND_DELAY_MS = 350L;
    /** Final safety settle delay after wakeUpDevice() for slow OEM wake brightness ramps (e.g. Samsung One UI). */
    public static final long HEADLESS_POWER_OFF_FINAL_DELAY_MS = 450L;
    /** Second settle delay after manual screen-off to override any in-flight brightness ramp on Display 0. */
    public static final long HEADLESS_POWER_OFF_MANUAL_SETTLE_DELAY_MS = 300L;
    /** Short settle delay after pausing auto-brightness before asserting HWC Display 0 power-off. */
    public static final long HEADLESS_BRIGHTNESS_SETTLE_DELAY_MS = 80L;
    /** Fast power-button post-wake re-assert delays (ms) to suppress visible OLED flash cleanly. */
    public static final long HEADLESS_FAST_REASSERT_DELAY_1_MS = 15L;
    public static final long HEADLESS_FAST_REASSERT_DELAY_2_MS = 45L;
    public static final long HEADLESS_FAST_REASSERT_DELAY_3_MS = 120L;
    public static final long HEADLESS_FAST_REASSERT_DELAY_4_MS = 300L;
    public static final long HEADLESS_FAST_REASSERT_DELAY_5_MS = 550L;
    /** Delay after launching a third-party app on VirtualDisplay before sending a zero-click focus hover. */
    public static final long APP_LAUNCH_FOCUS_NUDGE_DELAY_MS = 220L;
    /** Static keepalive GL repaint interval (1 Hz) to avoid needless dual-encoder GPU wakeups when idle. */
    public static final long STATIC_REPAINT_INTERVAL_MS = 1000L;
    /** Cluster map GL compositor cadence (~24 fps) balancing smooth guidance with lower GPU/encoder heat. */
    public static final long CLUSTER_FRAME_INTERVAL_NS = 41_600_000L;
    /** Interrupt-driven MediaCodec dequeueOutputBuffer wait (20ms): zero latency on active frames, 3x fewer idle wakeups. */
    public static final long VIDEO_DEQUEUE_POLL_TIMEOUT_US = 20_000L;
    /** Brief sleep after an empty MediaCodec video pump poll to keep CPU cores out of busy-spin. */
    public static final long VIDEO_PUMP_IDLE_SLEEP_MS = 2L;
    /** Minimum debounce spacing for the car-screen media card screen-power toggle button. */
    public static final long MEDIA_SCREEN_POWER_DEBOUNCE_MS = 650L;
    /** Minimum cooldown between DisplayListener automatic re-blanking interventions while headless off. */
    public static final long DISPLAY_GUARD_COOLDOWN_MS = 350L;
    /** Delay after stopping REMOTE_SUBMIX so AudioPolicyManager settles routing back to speaker before restoring volume. */
    public static final long AUDIO_ROUTE_SETTLE_DELAY_MS = 220L;
    /** Delayed re-verification window after audio restore to catch late route-switch volume commits. */
    public static final long AUDIO_VOLUME_REVERIFY_DELAY_MS = 450L;
    /** Late safety re-verification window to catch delayed OEM AudioPolicyManager volume commits. */
    public static final long AUDIO_VOLUME_LATE_REVERIFY_DELAY_MS = 1200L;
    /** 30fps compositor cadence interval used for navigation cruise and low-FPS mode. */
    public static final long MIN_FRAME_INTERVAL_NS_30FPS = 31_000_000L;
    /** 60fps compositor cadence interval used during interaction and active video playback. */
    public static final long MIN_FRAME_INTERVAL_NS_60FPS = 14_000_000L;
    /** Idle window after user input before adaptive cruise lowers navigation cadence to 30fps. */
    public static final long ADAPTIVE_HIGH_FPS_WINDOW_NS = 6_000_000_000L;
    /** TCP SO_SNDBUF for CarPlay encrypted video transport (sized for smooth burst absorption). */
    public static final int VIDEO_TCP_SEND_BUFFER_BYTES = 512 * 1024;
    /** Keyframe interval (seconds) over lossless CarPlay TCP transport to minimize IDR size spikes. */
    public static final int VIDEO_IFRAME_INTERVAL_SEC = 10;
    /** Android BluetoothDevice transport/type constants mirrored here so domain stays pure Java. */
    public static final int BT_TRANSPORT_AUTO = 0;
    public static final int BT_TRANSPORT_BREDR = 1;
    public static final int BT_TRANSPORT_LE = 2;
    public static final int BT_DEVICE_TYPE_CLASSIC = 1;
    public static final int BT_DEVICE_TYPE_LE = 2;
    public static final int BT_DEVICE_TYPE_DUAL = 3;
    /** Cooldown after an explicit manual disconnect during which automatic background reconnect stays paused. */
    public static final long MANUAL_DISCONNECT_COOLDOWN_MS = 10L * 60L * 1000L;
    /** Debounce window preventing duplicate auto-pull handoffs when AmapLink guidance transitions active. */
    public static final long AMAP_NAV_AUTO_PULL_DEBOUNCE_MS = 3_000L;

    private static final String[] VIDEO_PLAYBACK_PACKAGE_TOKENS = new String[] {
        "youtube", "youku", "bilibili", ".bili", "iqiyi", "qiyi",
        "qqlive", "tencent.video", "mgtv", "hunantv", "douyin", "aweme",
        "kuaishou", "netflix", "disney", "primevideo", "plex",
        "mxtech", ".vlc", ".mpv", "emby", "jellyfin"
    };

    /**
     * Density-matched pixel surface specification for a CarPlay VirtualDisplay.
     * Matching the host phone's physical Display #0 density eliminates {@code CONFIG_DENSITY}
     * Activity recreation when live apps (such as Amap navigation) migrate between phone and car.
     */
    public static final class VirtualSurfaceSpec {
        public final int width;
        public final int height;
        public final int dpi;
        public final float scaleX;
        public final float scaleY;

        public VirtualSurfaceSpec(int width, int height, int dpi, float scaleX, float scaleY) {
            this.width = width;
            this.height = height;
            this.dpi = dpi;
            this.scaleX = scaleX;
            this.scaleY = scaleY;
        }
    }

    public enum HidRoute {
        VIRTUAL_DISPLAY,
        SUPPRESS_DURING_RECOVERY,
        ACCESSIBILITY_FALLBACK
    }

    private DaemonRecoveryPolicy() {}

    /**
     * Determines where an incoming CarPlay HID report should be routed.
     * During mid-session virtual display recovery, touches are suppressed instead of leaking
     * onto the phone's physical Display #0 via Accessibility.
     */
    public static HidRoute resolveHidRoute(boolean virtualDisplayActive, boolean virtualDisplaySessionMounted) {
        if (virtualDisplayActive) {
            return HidRoute.VIRTUAL_DISPLAY;
        }
        if (virtualDisplaySessionMounted) {
            return HidRoute.SUPPRESS_DURING_RECOVERY;
        }
        return HidRoute.ACCESSIBILITY_FALLBACK;
    }

    /**
     * Returns whether {@code BuiltinAdbEngine} should restore {@code adb_wifi_enabled=0} after
     * spawning the daemon. When USB debugging ({@code adb_enabled}) is off, disabling wireless
     * debugging stops {@code adbd} and kills all child processes in {@code adbd}'s cgroup.
     */
    public static boolean shouldRestoreAdbWifiOff(
            boolean toggledAdbWifiOn,
            boolean usbAdbEnabled,
            boolean priorRestoreKilledDaemon) {
        if (!toggledAdbWifiOn) {
            return false;
        }
        if (!usbAdbEnabled) {
            return false;
        }
        return !priorRestoreKilledDaemon;
    }

    /**
     * Returns whether {@code launchActivityOnDisplay} should attempt to move an existing living
     * task for {@code pkg} instead of cold-launching with reset flags.
     */
    public static boolean shouldPreserveExistingTask(String pkg) {
        if (pkg == null) return false;
        String trimmed = pkg.trim();
        return !trimmed.isEmpty() && !"dev.carbridge.probe".equals(trimmed);
    }

    /**
     * Computes delay before recovery attempt {@code attemptIndex} (0-based).
     */
    public static long recoveryDelayMs(int attemptIndex) {
        return attemptIndex <= 0 ? INITIAL_RECOVERY_DELAY_MS : RETRY_RECOVERY_DELAY_MS;
    }

    /**
     * Decides whether a new mid-session recovery attempt should start.
     */
    public static boolean shouldStartRecovery(
            boolean sessionMounted,
            boolean daemonConnected,
            boolean recoveryInFlight,
            long nowMs,
            long lastAttemptEndMs) {
        if (!sessionMounted || daemonConnected || recoveryInFlight) {
            return false;
        }
        if (lastAttemptEndMs > 0L && (nowMs - lastAttemptEndMs) < RECOVERY_COOLDOWN_MS) {
            return false;
        }
        return true;
    }

    /**
     * Computes a VirtualDisplay pixel surface matched to {@code hostDensityDpi} while preserving
     * the logical dp layout and aspect ratio of the target card ({@code cardWidth x cardHeight}
     * at {@code baseDpi}), capped at {@link #MAX_VIRTUAL_SURFACE_DIM}.
     */
    public static VirtualSurfaceSpec computeDensityMatchedSurface(
            int cardWidth,
            int cardHeight,
            int baseDpi,
            int hostDensityDpi) {
        int safeCardW = Math.max(240, cardWidth) & ~1;
        int safeCardH = Math.max(240, cardHeight) & ~1;
        int safeBaseDpi = Math.max(MIN_VIRTUAL_DENSITY_DPI, Math.min(MAX_VIRTUAL_DENSITY_DPI, baseDpi));
        if (hostDensityDpi < MIN_VIRTUAL_DENSITY_DPI
                || hostDensityDpi > MAX_VIRTUAL_DENSITY_DPI
                || hostDensityDpi == safeBaseDpi) {
            return new VirtualSurfaceSpec(safeCardW, safeCardH, safeBaseDpi, 1.0f, 1.0f);
        }
        float ratio = (float) hostDensityDpi / (float) safeBaseDpi;
        float desiredW = safeCardW * ratio;
        float desiredH = safeCardH * ratio;
        float maxDim = Math.max(desiredW, desiredH);
        if (maxDim > MAX_VIRTUAL_SURFACE_DIM) {
            float cap = (float) MAX_VIRTUAL_SURFACE_DIM / maxDim;
            desiredW *= cap;
            desiredH *= cap;
        }
        int outW = Math.max(240, Math.round(desiredW)) & ~1;
        int outH = Math.max(240, Math.round(desiredH)) & ~1;
        float sx = (float) outW / (float) safeCardW;
        float sy = (float) outH / (float) safeCardH;
        return new VirtualSurfaceSpec(outW, outH, hostDensityDpi, sx, sy);
    }

    /**
     * Computes VirtualDisplay surface geometry per target package. All regular phone applications
     * (such as phone Amap, YouTube Music, Spotify, WeChat, or CarPlay Home) stay density-matched
     * to {@code hostDensityDpi} so phone Display #0 never inherits wrong resource densities and
     * switching between phone apps never triggers {@code CONFIG_DENSITY} restarts. Dedicated
     * head-unit APKs (e.g. {@code com.autonavi.amapauto}) may retain 1:1 scaling on fresh creation.
     */
    public static VirtualSurfaceSpec computeVirtualSurfaceSpecForPackage(
            String pkg,
            int cardWidth,
            int cardHeight,
            int requestedDpi,
            int hostDensityDpi,
            boolean carLargeMode) {
        if (!CarDisplayLayout.isNativeAutoHeadunitPackage(pkg)) {
            return computeDensityMatchedSurface(cardWidth, cardHeight, requestedDpi, hostDensityDpi);
        }
        return computeVirtualSurfaceSpec(cardWidth, cardHeight, requestedDpi, hostDensityDpi, carLargeMode);
    }

    /**
     * Computes VirtualDisplay surface geometry while locking {@code densityDpi} to an active live
     * display's {@code lockedDisplayDpi} whenever {@code lockedDisplayDpi} is in range.
     *
     * <p>Changing {@code densityDpi} on a live VirtualDisplay broadcasts {@code CONFIG_DENSITY} to
     * every background task hosted on that display, destroying and restarting Activities that do
     * not handle {@code density} (such as phone Amap navigation). Keeping {@code dpi} invariant
     * across app switches, split/fullscreen toggles, and surface rebinds prevents background
     * navigation teardown while preserving each app's target logical dp layout.</p>
     */
    public static VirtualSurfaceSpec computeSessionLockedSurfaceSpec(
            String pkg,
            int cardWidth,
            int cardHeight,
            int requestedDpi,
            int hostDensityDpi,
            boolean carLargeMode,
            int lockedDisplayDpi) {
        if (lockedDisplayDpi >= MIN_VIRTUAL_DENSITY_DPI
                && lockedDisplayDpi <= MAX_VIRTUAL_DENSITY_DPI) {
            return computeDensityMatchedSurface(cardWidth, cardHeight, requestedDpi, lockedDisplayDpi);
        }
        return computeVirtualSurfaceSpecForPackage(
            pkg, cardWidth, cardHeight, requestedDpi, hostDensityDpi, carLargeMode);
    }

    /**
     * Returns true when an active route starts on phone Amap ({@code AMAP_LINK_CALLBACK} rising edge)
     * and the live {@code NewMapActivity} task should be pulled onto the mounted car VirtualDisplay.
     */
    public static boolean shouldAutoPullAmapOnNavStart(
            boolean prevActive,
            boolean nextActive,
            boolean sessionMounted,
            boolean daemonConnected,
            String lastPrimaryPkg,
            long nowElapsedMs,
            long lastPullElapsedMs) {
        if (prevActive || !nextActive || !sessionMounted || !daemonConnected) {
            return false;
        }
        if (CarDisplayLayout.isNativeAutoHeadunitPackage(lastPrimaryPkg)) {
            return false;
        }
        if (CarDisplayLayout.PKG_AMAP_PHONE.equals(lastPrimaryPkg)) {
            return false;
        }
        return lastPullElapsedMs <= 0L || (nowElapsedMs - lastPullElapsedMs) >= AMAP_NAV_AUTO_PULL_DEBOUNCE_MS;
    }

    /**
     * Returns true only when a manual disconnect occurred after an active streaming/connected
     * session was established; canceling a stuck Phase 1 bootstrap never starts the 600s cooldown.
     */
    public static boolean shouldSetManualDisconnectCooldown(String reason, boolean wasStreamingOrConnected) {
        return wasStreamingOrConnected && isManualDisconnectReason(reason);
    }

    /**
     * Computes VirtualDisplay surface geometry either as a native 1:1 card-pixel surface
     * (eliminating 4K GPU supersampling in automotive large-typography mode) or density-matched
     * to {@code hostDensityDpi} in legacy tablet-wide mode.
     */
    public static VirtualSurfaceSpec computeVirtualSurfaceSpec(
            int cardWidth,
            int cardHeight,
            int requestedDpi,
            int hostDensityDpi,
            boolean native1to1) {
        if (native1to1) {
            int outW = Math.max(240, cardWidth) & ~1;
            int outH = Math.max(240, cardHeight) & ~1;
            int safeDpi = Math.max(MIN_VIRTUAL_DENSITY_DPI, Math.min(480, requestedDpi > 0 ? requestedDpi : 292));
            return new VirtualSurfaceSpec(outW, outH, safeDpi, 1.0f, 1.0f);
        }
        return computeDensityMatchedSurface(cardWidth, cardHeight, requestedDpi, hostDensityDpi);
    }

    /**
     * Filters out BLE-only / digital-key ACL broadcasts while permitting classic BR/EDR CarPlay
     * vehicle connections.
     */
    public static boolean isClassicBluetoothAcl(int transport, int deviceType) {
        if (transport == BT_TRANSPORT_LE) {
            return false;
        }
        if (transport == BT_TRANSPORT_BREDR) {
            return true;
        }
        return deviceType != BT_DEVICE_TYPE_LE;
    }

    /**
     * Resolves the pre-CarPlay media volume to preserve across {@code REMOTE_SUBMIX} activation.
     * Once locked before {@code REMOTE_SUBMIX} opens, subsequent post-submix or hot-recovery
     * observations must never overwrite the original phone speaker volume.
     */
    public static int resolvePreSubmixVolumeCapture(
            boolean alreadyLocked,
            int existingSaved,
            int observedBeforeSubmix,
            int maxVolume) {
        if (maxVolume <= 0) return -1;
        int candidate = alreadyLocked && existingSaved >= 0 ? existingSaved : observedBeforeSubmix;
        return Math.max(0, Math.min(maxVolume, candidate));
    }

    /** Returns true only when an active exclusive-audio feeder belongs to the mounted session generation. */
    public static boolean shouldAttemptDaemonAudioReconnect(
            boolean released,
            boolean daemonConnected,
            boolean sessionMounted,
            int boundSessionGeneration,
            int currentSessionGeneration) {
        return !released
            && daemonConnected
            && sessionMounted
            && boundSessionGeneration > 0
            && boundSessionGeneration == currentSessionGeneration;
    }

    /** Returns true only when CarPlay session is mounted and output is actively routed to {@code REMOTE_SUBMIX}. */
    public static boolean shouldLockFullScaleVolume(
            boolean sessionMounted,
            boolean remoteSubmixActive) {
        return sessionMounted && remoteSubmixActive;
    }

    /**
     * Returns true when {@code pkg} belongs to a foreground/active video-streaming or media player
     * app (excluding navigation maps and audio-only music players).
     */
    public static boolean isVideoPlaybackPackage(String pkg) {
        if (pkg == null) return false;
        String lower = pkg.trim().toLowerCase(java.util.Locale.ROOT);
        if (lower.isEmpty()) return false;
        if (lower.contains("autonavi") || lower.contains("baidumap")
                || lower.endsWith(".maps") || lower.contains(".apps.maps")
                || lower.contains("qqmusic") || lower.contains("spotify")
                || lower.contains("cloudmusic") || lower.contains("kugou")
                || lower.contains("kuwo") || lower.contains("ximalaya")
                || lower.contains("youtube.music")) {
            return false;
        }
        for (String token : VIDEO_PLAYBACK_PACKAGE_TOKENS) {
            if (lower.contains(token)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Resolves the GL compositor swap cadence interval (nanoseconds). Suspends the 30fps
     * cruise power-saving throttle whenever an active video player is rendering on the display.
     */
    public static long resolveCompositorFrameIntervalNs(
            boolean highFpsMode,
            boolean adaptiveCruiseFps,
            long sinceInteractionNs,
            boolean activeVideoPlayback) {
        if (!highFpsMode) {
            return MIN_FRAME_INTERVAL_NS_30FPS;
        }
        if (activeVideoPlayback) {
            return MIN_FRAME_INTERVAL_NS_60FPS;
        }
        if (adaptiveCruiseFps && sinceInteractionNs >= ADAPTIVE_HIGH_FPS_WINDOW_NS) {
            return MIN_FRAME_INTERVAL_NS_30FPS;
        }
        return MIN_FRAME_INTERVAL_NS_60FPS;
    }

    /** Returns true when a disconnect reason reflects explicit user action rather than link failure. */
    public static boolean isManualDisconnectReason(String reason) {
        if (reason == null) return false;
        String r = reason.trim();
        return r.startsWith("USER_STOP");
    }

    /** Returns true while auto-connect should remain paused following an explicit manual disconnect. */
    public static boolean isAutoConnectCoolingDown(long lastManualDisconnectMs, long nowMs) {
        if (lastManualDisconnectMs <= 0L || nowMs < lastManualDisconnectMs) {
            return false;
        }
        return (nowMs - lastManualDisconnectMs) < MANUAL_DISCONNECT_COOLDOWN_MS;
    }

    /**
     * Returns true when the headless screen-off wakelock should use {@code SCREEN_BRIGHT_WAKE_LOCK}
     * rather than {@code SCREEN_DIM_WAKE_LOCK}. On Samsung One UI / Android 17, {@code SCREEN_DIM_WAKE_LOCK}
     * transitions from BRIGHT to DIM after {@code screen_off_timeout} (e.g. 30s), committing a
     * {@code setDisplayBrightness} update that flips SurfaceFlinger Display 0 from {@code powerMode=OFF}
     * back to {@code powerMode=ON}. Keeping the logical wakelock BRIGHT prevents the dim animation
     * completely while HWC Display 0 hardware remains powered OFF (0 mW).
     */
    public static boolean resolveDisplayWakeLockBright(boolean physicalScreenOff) {
        return physicalScreenOff;
    }

    /**
     * Returns true when {@code settings get system screen_brightness_mode} indicates automatic
     * adaptive brightness ({@code "1"}) is active and must be temporarily paused while Display 0 is
     * hardware-blanked, preventing ambient-light brightness updates from waking the panel back ON.
     */
    public static boolean shouldPauseAutoBrightnessForScreenOff(String rawBrightnessMode) {
        if (rawBrightnessMode == null) return false;
        return "1".equals(rawBrightnessMode.trim());
    }

    /**
     * Returns true when restoring physical screen ON while the device is still on Keyguard must
     * retain the UID 2000 display wakelock so the OS lockscreen timeout (e.g. 6s) does not fire,
     * sleep the shared display group, and trigger an on/off flicker loop.
     */
    public static boolean shouldRetainHeadlessWakeLockOnRestore(boolean keyguardLocked) {
        return keyguardLocked;
    }

    /**
     * Returns true when restoring physical screen ON should invoke {@code wakeUpDevice()} to refresh
     * user-activity timers (always for power-button restore, and for manual restore on Keyguard).
     */
    public static boolean shouldWakeDeviceOnRestore(boolean manual, boolean keyguardLocked) {
        return !manual || keyguardLocked;
    }

    /**
     * Returns true when unlocking the phone ({@code ACTION_USER_PRESENT}) may safely release a
     * previously retained UID 2000 headless wakelock (i.e. physical panel is not blanked off).
     */
    public static boolean shouldReleaseHeadlessWakeLockOnUserPresent(boolean physicalScreenOff) {
        return !physicalScreenOff;
    }

    /** Remaining auto-connect cooldown in whole rounded-up seconds, or {@code 0} when expired. */
    public static long remainingAutoConnectCooldownSec(long lastManualDisconnectMs, long nowMs) {
        if (!isAutoConnectCoolingDown(lastManualDisconnectMs, nowMs)) {
            return 0L;
        }
        long remMs = MANUAL_DISCONNECT_COOLDOWN_MS - (nowMs - lastManualDisconnectMs);
        return (remMs + 999L) / 1000L;
    }
}
