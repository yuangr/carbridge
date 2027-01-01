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
    /** Thermal-safe VirtualDisplay pixel cap (cuts ~58-61% GPU fill-rate vs 4K oversampling). */
    public static final int MAX_THERMAL_VIRTUAL_SURFACE_DIM = 2560;
    /** Pixel cap for host-DPI LARGE split mode (preserves native DPI without raising tablet thermal cap). */
    public static final int MAX_HOST_DENSITY_LARGE_SURFACE_DIM = 3200;
    /** Thermal-safe pixel cap for ultrawide fullscreen native-DPI mode (keeps height consistent with split). */
    public static final int MAX_THERMAL_FULLSCREEN_SURFACE_DIM = 3600;
    /** 3-tier map display scale preserving native host DPI (adjusts logical map view/font size without breaking nav). */
    public static final int MAP_DISPLAY_SCALE_LARGE = 0;
    public static final int MAP_DISPLAY_SCALE_BALANCED = 1;
    public static final int MAP_DISPLAY_SCALE_COMPACT = 2;

    /** Resolves max pixel dimension cap for host-DPI-matched map displays by user scale tier. */
    public static int resolveHostDensitySurfaceCap(int mapDisplayScaleTier, boolean ultrawideFullscreen) {
        if (mapDisplayScaleTier == MAP_DISPLAY_SCALE_COMPACT) {
            return MAX_VIRTUAL_SURFACE_DIM;
        }
        if (mapDisplayScaleTier == MAP_DISPLAY_SCALE_BALANCED) {
            return ultrawideFullscreen ? MAX_VIRTUAL_SURFACE_DIM : 3904;
        }
        return ultrawideFullscreen ? MAX_THERMAL_FULLSCREEN_SURFACE_DIM : MAX_HOST_DENSITY_LARGE_SURFACE_DIM;
    }

    private static int resolveHostDensityBaseDpi(int requestedDpi, int mapDisplayScaleTier) {
        int base = requestedDpi > 0 ? requestedDpi : 200;
        if (mapDisplayScaleTier == MAP_DISPLAY_SCALE_COMPACT) {
            return Math.max(MIN_VIRTUAL_DENSITY_DPI, Math.min(base, 160));
        }
        if (mapDisplayScaleTier == MAP_DISPLAY_SCALE_BALANCED) {
            return Math.max(MIN_VIRTUAL_DENSITY_DPI, Math.min(base, 176));
        }
        return base;
    }

    /** Returns true when a split toggle may resize the background primary map display (avoid shrinking map while viewing appDisplay). */
    public static boolean shouldResizePrimaryMapOnSplitToggle(boolean showingAppDisplay) {
        return !showingAppDisplay;
    }

    /** Returns true when returning to a map app on the primary display should restore split mode. */
    public static boolean shouldRestoreSplitWhenReturningToMap(
            boolean wasShowingAppDisplay,
            boolean splitPrefEnabled,
            boolean currentlySplitMode,
            boolean supportsSplit) {
        return wasShowingAppDisplay && splitPrefEnabled && !currentlySplitMode && supportsSplit;
    }
    /** Maximum logical aspect ratio for the dedicated App Display so ultrawide head units never clip video controls/subtitles. */
    public static final float MAX_APP_DISPLAY_ASPECT_RATIO = 2.05f;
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
    /** Smooth low-FPS (~6.7 fps) cluster live-map cadence while main screen plays video after lock-on. */
    public static final long CLUSTER_VIDEO_BACKGROUND_INTERVAL_NS = 150_000_000L;
    /** Full (~24 fps) cluster live-map cadence while main screen displays another non-video app on appDisplay. */
    public static final long CLUSTER_APP_BACKGROUND_INTERVAL_NS = CLUSTER_FRAME_INTERVAL_NS;
    /** Periodic IDR refresh interval during low-FPS video background cluster streaming. */
    public static final long CLUSTER_LOW_FPS_IDR_INTERVAL_MS = 2_500L;
    /** Warmup guard after cluster SETUP before allowing dynamic encoder bitrate changes. */
    public static final long CLUSTER_BITRATE_WARMUP_MS = 2_000L;
    /** Pacing delay after iAP2 0x5200 subscription before initial RouteGuidance burst. */
    public static final long INITIAL_ROUTE_GUIDANCE_PACING_MS = 250L;

    public static boolean shouldReportTurnByTurnActive(boolean navActiveNow, boolean routeGuidanceSubscribed) {
        return navActiveNow && routeGuidanceSubscribed;
    }

    public static boolean shouldDeferInitialRouteGuidance(
            boolean routeGuidanceInitialPending,
            boolean sentOtherIap2ThisTick,
            long elapsedSinceSubscribeMs) {
        if (!routeGuidanceInitialPending) {
            return false;
        }
        if (sentOtherIap2ThisTick) {
            return true;
        }
        return elapsedSinceSubscribeMs >= 0L && elapsedSinceSubscribeMs < INITIAL_ROUTE_GUIDANCE_PACING_MS;
    }

    public static long resolveClusterLiveMapIntervalNs(
            boolean showingAppDisplay,
            boolean mainVideoActive,
            boolean clusterBoostActive) {
        if (clusterBoostActive) {
            return CLUSTER_FRAME_INTERVAL_NS;
        }
        if (mainVideoActive) {
            return CLUSTER_VIDEO_BACKGROUND_INTERVAL_NS;
        }
        if (showingAppDisplay) {
            return CLUSTER_APP_BACKGROUND_INTERVAL_NS;
        }
        return CLUSTER_FRAME_INTERVAL_NS;
    }

    public static boolean shouldRequestPeriodicClusterKeyFrame(
            boolean mainVideoActive,
            boolean showUiReceived,
            boolean paused,
            long lastIdrSentMs,
            long nowMs) {
        return mainVideoActive && showUiReceived && !paused
            && lastIdrSentMs > 0L && nowMs >= lastIdrSentMs
            && (nowMs - lastIdrSentMs) >= CLUSTER_LOW_FPS_IDR_INTERVAL_MS;
    }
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
    public static final long DISCONNECT_MEDIA_QUIET_WAIT_MS = 600L;
    public static final long AUDIO_VOLUME_RESTORE_MAX_WAIT_MS = 2000L;
    public static final long ALT_SCREEN_NAV_END_TEARDOWN_DEBOUNCE_MS = 3_000L;
    public static final long NAV_RETURN_BACK_GUARD_MS = 1_800L;

    public static boolean shouldGuardBackPressOnActiveNav(
            boolean topIsMap,
            boolean turnByTurnActive,
            long returnedToMapAtMs,
            long nowMs) {
        return topIsMap && turnByTurnActive
            && returnedToMapAtMs > 0L
            && nowMs >= returnedToMapAtMs
            && (nowMs - returnedToMapAtMs) < NAV_RETURN_BACK_GUARD_MS;
    }

    public static boolean shouldTeardownClusterOnNavEnd(
            boolean altScreenActive,
            boolean turnByTurnActive,
            boolean navWasEverActive,
            long navEndedSinceMs,
            long nowMs) {
        return altScreenActive && !turnByTurnActive && navWasEverActive
            && navEndedSinceMs > 0L && (nowMs - navEndedSinceMs) >= ALT_SCREEN_NAV_END_TEARDOWN_DEBOUNCE_MS;
    }

    public static boolean shouldReopenClusterOnNavStart(
            boolean altScreenActive,
            boolean altScreenSetupAttempted,
            boolean altScreenTeardownPending,
            boolean altScreenEnabled,
            boolean altScreenFeatureNegotiated,
            boolean closedByStopUi,
            boolean tornDownOnNavEnd) {
        return !altScreenActive && altScreenSetupAttempted && !altScreenTeardownPending
            && altScreenEnabled && altScreenFeatureNegotiated
            && !closedByStopUi && tornDownOnNavEnd;
    }

    public static boolean shouldWaitForMediaBeforeVolumeRestore(boolean disconnected, boolean outputActive) {
        return shouldWaitForMediaBeforeVolumeRestore(disconnected, outputActive, 0L);
    }

    public static boolean shouldWaitForMediaBeforeVolumeRestore(
            boolean disconnected, boolean outputActive, long waitedMs) {
        return disconnected && outputActive && Math.max(0L, waitedMs) < AUDIO_VOLUME_RESTORE_MAX_WAIT_MS;
    }

    public static boolean shouldReuseCarTask(String pkg, int taskDisplay, int targetDisplay) {
        return !AppCatalog.PKG_NETEASE_MUSIC.equals(pkg) || taskDisplay == targetDisplay;
    }

    /** Routes non-map apps (video, music, social) to the dedicated 290dpi tablet-landscape App Display. */
    public static boolean shouldRoutePackageToAppDisplay(String pkg, int appDisplayId) {
        if (appDisplayId <= 0 || pkg == null) return false;
        String clean = pkg.trim();
        if (clean.isEmpty() || "dev.carbridge.probe".equals(clean)) return false;
        return !ClusterMapLayout.isNavigationMapPackage(clean);
    }

    /** Returns true when unlock-triggered MAP_LOCK_RECOVERY must be suppressed (e.g. head unit borrowed screen). */
    public static boolean shouldSuppressMapLockRecovery(boolean mainScreenBorrowed) {
        return mainScreenBorrowed;
    }

    /** Max aspect ratio (21:9) for video/generic apps in single-app fullscreen to widen view (+31%) without clipping bottom controls/subtitles. */
    public static final float FULLSCREEN_VIDEO_APP_MAX_ASPECT = 2.3333f;
    /** Max aspect ratio for audio apps in single-app fullscreen (fills BMW 3.28:1 ultrawide edge-to-edge). */
    public static final float FULLSCREEN_AUDIO_APP_MAX_ASPECT = 3.60f;

    public static VirtualSurfaceSpec sessionAppSpecForPresentation(
            CarDisplayLayout.SplitGeometry geometry,
            VirtualSurfaceSpec current,
            String appPackage,
            boolean appFullscreen,
            boolean compact) {
        if (geometry == null || !geometry.supportsAppSplit()) {
            return current;
        }
        int height = compact ? 900 : 1080;
        int dpi = (current != null && current.dpi >= MIN_VIRTUAL_DENSITY_DPI && current.dpi <= MAX_VIRTUAL_DENSITY_DPI)
            ? current.dpi
            : CarDisplayLayout.computeLargeScreenDpi(height, height * 160 / CarDisplayLayout.TARGET_LARGE_SCREEN_SW_DP);
        int width;
        CarDisplayLayout.CardRect targetCard;
        if (!appFullscreen) {
            targetCard = geometry.withSplitMode(true).withAppDisplaySplit(true).splitSecondaryCard;
            width = compact ? 1600 : 1920;
        } else {
            targetCard = geometry.withSplitMode(false).withAppDisplaySplit(false).activePrimaryCard();
            float cardAspect = targetCard.width / (float) Math.max(1, targetCard.height);
            boolean isAudioApp = AppCatalog.isEligibleMediaCardPackage(appPackage);
            float maxAspect = isAudioApp ? FULLSCREEN_AUDIO_APP_MAX_ASPECT : FULLSCREEN_VIDEO_APP_MAX_ASPECT;
            float targetAspect = Math.max(16f / 9f, Math.min(cardAspect, maxAspect));
            width = Math.min(MAX_VIRTUAL_SURFACE_DIM, Math.max(compact ? 1600 : 1920, Math.round(height * targetAspect))) & ~1;
        }
        if (current != null && current.width == width && current.height == height && current.dpi == dpi) {
            return current;
        }
        return new VirtualSurfaceSpec(width, height, dpi,
            width / (float) Math.max(1, targetCard.width),
            height / (float) Math.max(1, targetCard.height));
    }

    public static VirtualSurfaceSpec sessionAppSpec(CarDisplayLayout.SplitGeometry geometry,
            int hostDpi, boolean compact) {
        if (geometry.supportsAppSplit()) {
            CarDisplayLayout.CardRect media = geometry.withSplitMode(true).withAppDisplaySplit(true).splitSecondaryCard;
            int width = compact ? 1600 : 1920;
            int height = compact ? 900 : 1080;
            return new VirtualSurfaceSpec(width, height, CarDisplayLayout.computeLargeScreenDpi(height,
                height * 160 / CarDisplayLayout.TARGET_LARGE_SCREEN_SW_DP),
                width / (float) media.width, height / (float) media.height);
        }
        CarDisplayLayout.CardRect card = geometry.activePrimaryCard();
        return computeAppDisplaySurfaceSpec(card.width, card.height,
            CarDisplayLayout.computeLargeScreenDpi(card.height, 0), hostDpi, 0);
    }

    public static VirtualSurfaceSpec pairedMapSpec(CarDisplayLayout.SplitGeometry geometry,
            VirtualSurfaceSpec current, int mapScaleTier) {
        if (!geometry.appDisplaySplit || current == null) return current;
        CarDisplayLayout.CardRect map = geometry.splitPrimaryCard;
        float maxScale = mapScaleTier == MAP_DISPLAY_SCALE_LARGE ? 2.0f
            : mapScaleTier == MAP_DISPLAY_SCALE_COMPACT ? 3.25f : 2.68f;
        int cap = Math.min(resolveHostDensitySurfaceCap(mapScaleTier, false), Math.round(map.width * maxScale));
        int rawBaseDpi = CarDisplayLayout.computeLargeScreenDpi(map.height, 0);
        VirtualSurfaceSpec fitted;
        if (mapScaleTier == MAP_DISPLAY_SCALE_COMPACT) {
            int targetDpi = Math.min(rawBaseDpi, 138);
            if (current.dpi < MIN_VIRTUAL_DENSITY_DPI || current.dpi > MAX_VIRTUAL_DENSITY_DPI
                    || current.dpi <= targetDpi) {
                fitted = computeDensityMatchedSurface(map.width, map.height, rawBaseDpi, current.dpi, cap);
            } else {
                int safeW = Math.max(240, map.width) & ~1;
                int safeH = Math.max(240, map.height) & ~1;
                int effectiveCap = Math.max(Math.max(safeW, safeH), Math.min(MAX_VIRTUAL_SURFACE_DIM, cap));
                float ratio = (float) current.dpi / (float) targetDpi;
                float desiredW = safeW * ratio;
                float desiredH = safeH * ratio;
                float maxDim = Math.max(desiredW, desiredH);
                if (maxDim > effectiveCap) {
                    float clamp = (float) effectiveCap / maxDim;
                    desiredW *= clamp;
                    desiredH *= clamp;
                }
                int outW = Math.max(240, Math.round(desiredW)) & ~1;
                int outH = Math.max(240, Math.round(desiredH)) & ~1;
                fitted = new VirtualSurfaceSpec(outW, outH, current.dpi,
                    (float) outW / (float) safeW, (float) outH / (float) safeH);
            }
        } else {
            int baseDpi = mapScaleTier == MAP_DISPLAY_SCALE_LARGE
                ? resolveHostDensityBaseDpi(rawBaseDpi, mapScaleTier)
                : Math.min(rawBaseDpi, 168);
            fitted = computeDensityMatchedSurface(map.width, map.height, baseDpi, current.dpi, cap);
        }
        return fitted.width == current.width && fitted.height == current.height && fitted.dpi == current.dpi
            ? current : fitted;
    }

    public static boolean validReattach(boolean sameSessionAndBinder, boolean alive,
            int uid, int protocol, int createdId, int activeId, boolean needsApp, int appId) {
        return sameSessionAndBinder && isValidDaemonHandshake(alive, uid, protocol)
            && createdId > 0 && createdId == activeId && (!needsApp || (appId > 0 && appId != createdId));
    }

    /** Computes thermal-capped sw>=600dp tablet-landscape surface spec for the dedicated App Display. */
    public static VirtualSurfaceSpec computeAppDisplaySurfaceSpec(
            int cardWidth, int cardHeight, int requestedDpi, int hostDensityDpi, int lockedAppDpi) {
        int safeH = Math.max(240, cardHeight) & ~1;
        int maxLogicalW = Math.max(safeH, Math.round(safeH * MAX_APP_DISPLAY_ASPECT_RATIO)) & ~1;
        int effectiveW = Math.max(240, Math.min(Math.max(240, cardWidth), maxLogicalW)) & ~1;
        return computeThermalCappedSessionSurfaceSpec(
            AppCatalog.KNOWN_VIDEO_PACKAGES[0], effectiveW, safeH, requestedDpi, hostDensityDpi,
            false, lockedAppDpi, false, false);
    }

    public static boolean shouldMarkIdrSentAfterShowUi(int idrSent) { return idrSent > 0; }

    public static boolean shouldReanchorOnDrop(long lastReanchorNs, long nowNs, boolean firstFrame) {
        return firstFrame || lastReanchorNs <= 0L || nowNs - lastReanchorNs >= 2_500_000_000L;
    }

    public static boolean shouldIgnoreAltScreenEventUuid(String expectedUuid, String requestUuid) {
        return expectedUuid != null && !expectedUuid.trim().isEmpty()
            && requestUuid != null && !requestUuid.trim().isEmpty()
            && !expectedUuid.equalsIgnoreCase(requestUuid);
    }
    /** Delayed re-verification window after audio restore to catch late route-switch volume commits. */
    public static final long AUDIO_VOLUME_REVERIFY_DELAY_MS = 450L;
    /** Late safety re-verification window to catch delayed OEM AudioPolicyManager volume commits. */
    public static final long AUDIO_VOLUME_LATE_REVERIFY_DELAY_MS = 1200L;
    /** 30fps compositor cadence interval used for navigation cruise and low-FPS mode. */
    public static final long MIN_FRAME_INTERVAL_NS_30FPS = 31_000_000L;
    /** 60fps compositor cadence interval used during interaction and active video playback. */
    public static final long MIN_FRAME_INTERVAL_NS_60FPS = 14_000_000L;
    /** Eco-cruise VFR swap cadence (~20.8fps) for hands-off 3D map navigation after extended inactivity. */
    public static final long MIN_FRAME_INTERVAL_NS_CRUISE_LOW_20FPS = 48_000_000L;
    /** Deep-idle VFR swap cadence (~8.3fps) when neither user input nor display content is changing. */
    public static final long MIN_FRAME_INTERVAL_NS_IDLE_8FPS = 120_000_000L;
    /** Idle window after user input before adaptive cruise lowers navigation cadence to 30fps. */
    public static final long ADAPTIVE_HIGH_FPS_WINDOW_NS = 6_000_000_000L;
    /** Inactivity window (20s) before adaptive VFR steps down from cruise 30fps to deep-idle 8fps. */
    public static final long ADAPTIVE_IDLE_VFR_WINDOW_NS = 20_000_000_000L;
    /** Extended inactivity window (30s) before adaptive VFR steps live 3D navigation down to ~20fps eco-cruise. */
    public static final long ADAPTIVE_DEEP_CRUISE_WINDOW_NS = 30_000_000_000L;
    /** Content quiet window (1.5s without new virtual-display frames) required for deep-idle VFR. */
    public static final long ADAPTIVE_CONTENT_QUIET_WINDOW_NS = 1_500_000_000L;
    /** Maximum stale non-IDR output frames dropped per live MediaCodec drain to bound latency. */
    public static final int VIDEO_STALE_DRAIN_MAX_SKIP = 3;
    /** Consecutive dropped stale non-IDR frames that trigger a proactive IDR refresh. */
    public static final int VIDEO_STALE_IDR_RECOVERY_THRESHOLD = 4;
    /** Minimum interval between automatic Bluetooth ACL connect triggers (30s). */
    public static final long AUTO_CONNECT_ACL_DEBOUNCE_MS = 30_000L;
    /** Delay after encrypted video streaming begins before dispatching auto-resume MEDIA_PLAY. */
    public static final long AUTO_RESUME_MUSIC_DELAY_MS = 1_500L;
    /** TCP SO_SNDBUF for CarPlay encrypted video transport (sized for smooth burst absorption). */
    public static final int VIDEO_TCP_SEND_BUFFER_BYTES = 512 * 1024;
    /** Keyframe interval (seconds) over lossless CarPlay TCP transport to minimize IDR size spikes. */
    public static final int VIDEO_IFRAME_INTERVAL_SEC = 10;
    /** Shorter keyframe interval (seconds) for cluster altScreen (type=111) so static/card mode recovers promptly. */
    public static final int CLUSTER_IFRAME_INTERVAL_SEC = 2;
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
        return computeDensityMatchedSurface(
            cardWidth, cardHeight, baseDpi, hostDensityDpi, MAX_VIRTUAL_SURFACE_DIM, false);
    }

    /**
     * Computes a VirtualDisplay pixel surface matched to {@code hostDensityDpi} with an explicit
     * upper pixel cap {@code maxDimCap} to curb GPU fill-rate and thermal throttling.
     */
    public static VirtualSurfaceSpec computeDensityMatchedSurface(
            int cardWidth,
            int cardHeight,
            int baseDpi,
            int hostDensityDpi,
            int maxDimCap) {
        return computeDensityMatchedSurface(
            cardWidth, cardHeight, baseDpi, hostDensityDpi, maxDimCap, false);
    }

    /**
     * Computes a VirtualDisplay pixel surface matched to {@code hostDensityDpi} with an explicit
     * upper pixel cap {@code maxDimCap}. When {@code scaleDpiWhenCapped} is {@code true} and the
     * surface exceeds {@code maxDimCap}, {@code densityDpi} is scaled down proportionally so the
     * logical shortest width stays at or above the {@code sw600dp} large-screen threshold.
     */
    public static VirtualSurfaceSpec computeDensityMatchedSurface(
            int cardWidth,
            int cardHeight,
            int baseDpi,
            int hostDensityDpi,
            int maxDimCap,
            boolean scaleDpiWhenCapped) {
        int safeCardW = Math.max(240, cardWidth) & ~1;
        int safeCardH = Math.max(240, cardHeight) & ~1;
        int safeBaseDpi = Math.max(MIN_VIRTUAL_DENSITY_DPI, Math.min(MAX_VIRTUAL_DENSITY_DPI, baseDpi));
        int effectiveCap = Math.max(Math.max(safeCardW, safeCardH),
            Math.min(MAX_VIRTUAL_SURFACE_DIM, maxDimCap > 0 ? maxDimCap : MAX_VIRTUAL_SURFACE_DIM));
        if (hostDensityDpi < MIN_VIRTUAL_DENSITY_DPI
                || hostDensityDpi > MAX_VIRTUAL_DENSITY_DPI
                || hostDensityDpi == safeBaseDpi) {
            return new VirtualSurfaceSpec(safeCardW, safeCardH, safeBaseDpi, 1.0f, 1.0f);
        }
        float ratio = (float) hostDensityDpi / (float) safeBaseDpi;
        float desiredW = safeCardW * ratio;
        float desiredH = safeCardH * ratio;
        int effectiveDpi = hostDensityDpi;
        float maxDim = Math.max(desiredW, desiredH);
        if (maxDim > effectiveCap) {
            float cap = (float) effectiveCap / maxDim;
            if (scaleDpiWhenCapped) {
                int scaledDpi = (int) Math.floor(hostDensityDpi * (double) cap);
                effectiveDpi = Math.max(
                    Math.min(safeBaseDpi, hostDensityDpi),
                    Math.min(hostDensityDpi,
                        Math.max(MIN_VIRTUAL_DENSITY_DPI, Math.min(MAX_VIRTUAL_DENSITY_DPI, scaledDpi))));
                float finalRatio = (float) effectiveDpi / (float) safeBaseDpi;
                desiredW = safeCardW * finalRatio;
                desiredH = safeCardH * finalRatio;
                float recomputedMax = Math.max(desiredW, desiredH);
                if (recomputedMax > effectiveCap) {
                    float clamp = (float) effectiveCap / recomputedMax;
                    desiredW *= clamp;
                    desiredH *= clamp;
                }
            } else {
                desiredW *= cap;
                desiredH *= cap;
            }
        }
        int outW = Math.max(240, Math.round(desiredW)) & ~1;
        int outH = Math.max(240, Math.round(desiredH)) & ~1;
        float sx = (float) outW / (float) safeCardW;
        float sy = (float) outH / (float) safeCardH;
        return new VirtualSurfaceSpec(outW, outH, effectiveDpi, sx, sy);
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
     * Thermal-aware session-locked surface spec capped at {@link #MAX_THERMAL_VIRTUAL_SURFACE_DIM}
     * (2560px) on fresh creation with proportional {@code densityDpi} scaling so high-DPI devices
     * cut GPU fill-rate while preserving {@code sw >= 600dp} landscape layout. Live session
     * switches lock {@code lockedDisplayDpi} up to {@link #MAX_VIRTUAL_SURFACE_DIM} so both split
     * and fullscreen cards keep {@code sw >= 600dp} with zero {@code CONFIG_DENSITY} restarts.
     */
    public static VirtualSurfaceSpec computeThermalCappedSessionSurfaceSpec(
            String pkg,
            int cardWidth,
            int cardHeight,
            int requestedDpi,
            int hostDensityDpi,
            boolean carLargeMode,
            int lockedDisplayDpi) {
        return computeThermalCappedSessionSurfaceSpec(
            pkg, cardWidth, cardHeight, requestedDpi, hostDensityDpi, carLargeMode, lockedDisplayDpi,
            false, false);
    }

    public static VirtualSurfaceSpec computeThermalCappedSessionSurfaceSpec(
            String pkg,
            int cardWidth,
            int cardHeight,
            int requestedDpi,
            int hostDensityDpi,
            boolean carLargeMode,
            int lockedDisplayDpi,
            boolean preserveHostDensity) {
        return computeThermalCappedSessionSurfaceSpec(
            pkg, cardWidth, cardHeight, requestedDpi, hostDensityDpi, carLargeMode, lockedDisplayDpi,
            preserveHostDensity, false);
    }

    /**
     * Resolves the VirtualDisplay pixel geometry and DPI balancing anti-nav-drop host DPI matching,
     * 2560px thermal capping, and optional 1:1 native car-mode sizing (e.g. Amap UCar / Baidu HiCar).
     */
    public static VirtualSurfaceSpec computeThermalCappedSessionSurfaceSpec(
            String pkg,
            int cardWidth,
            int cardHeight,
            int requestedDpi,
            int hostDensityDpi,
            boolean carLargeMode,
            int lockedDisplayDpi,
            boolean preserveHostDensity,
            boolean useNativeCarMode) {
        return computeThermalCappedSessionSurfaceSpec(
            pkg, cardWidth, cardHeight, requestedDpi, hostDensityDpi,
            carLargeMode, lockedDisplayDpi, preserveHostDensity, useNativeCarMode,
            MAP_DISPLAY_SCALE_LARGE);
    }

    public static VirtualSurfaceSpec computeThermalCappedSessionSurfaceSpec(
            String pkg,
            int cardWidth,
            int cardHeight,
            int requestedDpi,
            int hostDensityDpi,
            boolean carLargeMode,
            int lockedDisplayDpi,
            boolean preserveHostDensity,
            boolean useNativeCarMode,
            int mapDisplayScaleTier) {
        VirtualSurfaceSpec spec = computeBaseSessionSurfaceSpec(pkg, cardWidth, cardHeight, requestedDpi,
            hostDensityDpi, carLargeMode, lockedDisplayDpi, preserveHostDensity, useNativeCarMode,
            mapDisplayScaleTier);
        if (!AppCatalog.PKG_NETEASE_MUSIC.equals(pkg)) return spec;
        int shortSide = Math.min(spec.width, spec.height);
        int maxShortSide = spec.dpi * 540 / 160;
        if (shortSide <= maxShortSide) return spec;
        int width = (spec.width * maxShortSide / shortSide) & ~1;
        int height = (spec.height * maxShortSide / shortSide) & ~1;
        return new VirtualSurfaceSpec(width, height, spec.dpi,
            (float) width / Math.max(1, cardWidth), (float) height / Math.max(1, cardHeight));
    }

    private static VirtualSurfaceSpec computeBaseSessionSurfaceSpec(
            String pkg,
            int cardWidth,
            int cardHeight,
            int requestedDpi,
            int hostDensityDpi,
            boolean carLargeMode,
            int lockedDisplayDpi,
            boolean preserveHostDensity,
            boolean useNativeCarMode,
            int mapDisplayScaleTier) {
        if (useNativeCarMode && (!preserveHostDensity || CarDisplayLayout.PKG_AMAP_PHONE.equals(pkg))) {
            return computeVirtualSurfaceSpec(cardWidth, cardHeight, requestedDpi, hostDensityDpi, true);
        }
        int hostCap = resolveHostDensitySurfaceCap(mapDisplayScaleTier, cardWidth > cardHeight * 2.6f);
        int hostBaseDpi = preserveHostDensity ? resolveHostDensityBaseDpi(requestedDpi, mapDisplayScaleTier) : requestedDpi;
        if (lockedDisplayDpi >= MIN_VIRTUAL_DENSITY_DPI
                && lockedDisplayDpi <= MAX_VIRTUAL_DENSITY_DPI) {
            int effectiveLockedDpi = (preserveHostDensity
                    && hostDensityDpi >= MIN_VIRTUAL_DENSITY_DPI
                    && hostDensityDpi <= MAX_VIRTUAL_DENSITY_DPI)
                ? hostDensityDpi
                : lockedDisplayDpi;
            int maxCap = preserveHostDensity ? hostCap : MAX_VIRTUAL_SURFACE_DIM;
            return computeDensityMatchedSurface(
                cardWidth, cardHeight, hostBaseDpi, effectiveLockedDpi, maxCap, false);
        }
        if (!CarDisplayLayout.isNativeAutoHeadunitPackage(pkg)) {
            if (preserveHostDensity) {
                return computeDensityMatchedSurface(
                    cardWidth, cardHeight, hostBaseDpi, hostDensityDpi, hostCap, false);
            }
            return computeDensityMatchedSurface(
                cardWidth, cardHeight, requestedDpi, hostDensityDpi, MAX_THERMAL_VIRTUAL_SURFACE_DIM, true);
        }
        return computeVirtualSurfaceSpec(cardWidth, cardHeight, requestedDpi, hostDensityDpi, carLargeMode);
    }

    /**
     * Returns true when a {@code TX_INSPECT_DISPLAY_TOP_ACTIVITY} summary proves {@code pkg} is
     * currently foregrounded on physical Display #0, preventing unlock recovery from pulling it back.
     */
    public static boolean isPackageRunningOnPhysicalDisplay0(String inspectSummary, String pkg) {
        if (inspectSummary == null || pkg == null) return false;
        String cleanPkg = pkg.trim();
        if (cleanPkg.isEmpty()) return false;
        boolean onDisp0 = inspectSummary.contains("taskDisp=0 ") || inspectSummary.endsWith("taskDisp=0");
        return onDisp0 && inspectSummary.contains("top=" + cleanPkg + "/");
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

    /**
     * Three-tier adaptive VFR swap cadence: 60fps active -> 30fps cruise -> ~8fps deep-idle when
     * both user interaction and virtual-display content have been quiet (never throttles video).
     */
    public static long resolveCompositorFrameIntervalNs(
            boolean highFpsMode,
            boolean adaptiveCruiseFps,
            long sinceInteractionNs,
            long sinceContentChangeNs,
            boolean activeVideoPlayback) {
        if (activeVideoPlayback) {
            return highFpsMode ? MIN_FRAME_INTERVAL_NS_60FPS : MIN_FRAME_INTERVAL_NS_30FPS;
        }
        if (adaptiveCruiseFps
                && sinceInteractionNs >= ADAPTIVE_IDLE_VFR_WINDOW_NS
                && sinceContentChangeNs >= ADAPTIVE_CONTENT_QUIET_WINDOW_NS) {
            return MIN_FRAME_INTERVAL_NS_IDLE_8FPS;
        }
        return resolveCompositorFrameIntervalNs(
            highFpsMode, adaptiveCruiseFps, sinceInteractionNs, false);
    }

    /**
     * Thermal-aware 4-tier adaptive VFR swap cadence: 60fps active -> 30fps cruise -> ~20fps
     * eco-cruise when hands-off for 30s+ (even when 3D map apps continuously redraw frames) ->
     * ~8fps deep-idle when content itself is quiet. Never throttles active video playback.
     */
    public static long resolveThermalCompositorFrameIntervalNs(
            boolean highFpsMode,
            boolean adaptiveCruiseFps,
            long sinceInteractionNs,
            long sinceContentChangeNs,
            boolean activeVideoPlayback) {
        long base = resolveCompositorFrameIntervalNs(
            highFpsMode, adaptiveCruiseFps, sinceInteractionNs, sinceContentChangeNs, activeVideoPlayback);
        if (!activeVideoPlayback
                && adaptiveCruiseFps
                && base < MIN_FRAME_INTERVAL_NS_IDLE_8FPS
                && sinceInteractionNs >= ADAPTIVE_DEEP_CRUISE_WINDOW_NS) {
            return MIN_FRAME_INTERVAL_NS_CRUISE_LOW_20FPS;
        }
        return base;
    }

    /** Returns a compact human-readable VFR tier label for logging (e.g. {@code ACTIVE/60fps}). */
    public static String describeCompositorVfrTier(long intervalNs) {
        if (intervalNs >= MIN_FRAME_INTERVAL_NS_IDLE_8FPS) {
            return "IDLE/8fps";
        }
        if (intervalNs >= MIN_FRAME_INTERVAL_NS_CRUISE_LOW_20FPS) {
            return "CRUISE_ECO/20fps";
        }
        if (intervalNs >= MIN_FRAME_INTERVAL_NS_30FPS) {
            return "CRUISE/30fps";
        }
        return "ACTIVE/60fps";
    }

    /**
     * Returns true only when the daemon IBinder is alive AND has completed a valid {@code TX_PING}
     * handshake returning a non-negative UID (e.g. 2000/0) and positive protocol version.
     * Prevents stale/failed {@code UID -1 (v0)} binders from deadlocking Wireless ADB activation.
     */
    public static boolean isValidDaemonHandshake(boolean binderAlive, int daemonUid, int daemonProtocolVersion) {
        return binderAlive && daemonUid >= 0 && daemonProtocolVersion > 0;
    }

    /**
     * Returns true when a running daemon can reliably execute zero-Wi-Fi Binder self-upgrade.
     * Daemons on protocol v19..v23 (v0.7.6–v0.8.9) hit a ProcessBuilder.Redirect.DISCARD
     * NoSuchFieldError inside runShellCmd and would exit without respawning; route those
     * through Wireless ADB / Shizuku upgrade instead.
     */
    public static boolean supportsReliableDaemonSelfUpgrade(int daemonProtocolVersion) {
        return daemonProtocolVersion >= 8
            && !(daemonProtocolVersion >= 19 && daemonProtocolVersion <= 23);
    }

    /** Returns true when enough consecutive stale non-IDR frames were skipped to warrant an IDR. */
    public static boolean shouldRequestIdrAfterStaleDrop(int consecutiveDroppedNonIdr) {
        return consecutiveDroppedNonIdr >= VIDEO_STALE_IDR_RECOVERY_THRESHOLD;
    }

    /**
     * Returns true when one or more intermediate non-IDR frames were dropped during an encoder drain
     * and the latest retained frame is not an IDR keyframe, requiring non-IDR output to be gated
     * until a fresh live sync frame restores the H.264/HEVC decoder reference chain.
     */
    public static boolean shouldGateNonIdrUntilSyncAfterDrop(
            int skippedNonIdrThisPoll,
            boolean retainedIsKeyFrame) {
        return skippedNonIdrThisPoll > 0 && !retainedIsKeyFrame;
    }

    /**
     * Returns true when a live non-blocking encoder drain should peek ahead to skip stale queued
     * P-frames. Disabled on {@code altScreenMode} ({@code type=111} cluster over lossless TCP),
     * where {@code burst=3} draining sends micro-bursts in order without triggering orphaned
     * P-frame cascades or IDR/GL-readback loops.
     */
    public static boolean shouldPeekSkipStaleFrame(
            boolean liveSurface,
            boolean accessUnitIsKeyFrame,
            long firstPollTimeoutUs,
            int staleSkippedThisPoll,
            boolean altScreenMode) {
        return !altScreenMode
            && liveSurface
            && !accessUnitIsKeyFrame
            && firstPollTimeoutUs <= 0L
            && staleSkippedThisPoll < VIDEO_STALE_DRAIN_MAX_SKIP;
    }

    /** Returns true when a Classic Bluetooth ACL_CONNECTED event should trigger auto-connect. */
    public static boolean shouldTriggerAutoConnectOnAcl(
            boolean autoConnectEnabled,
            boolean classicAllowed,
            boolean matchedSelected,
            boolean sessionBusy,
            long lastManualDisconnectMs,
            long lastAutoTriggerMs,
            long nowMs) {
        if (!autoConnectEnabled || !classicAllowed || !matchedSelected || sessionBusy) {
            return false;
        }
        if (isAutoConnectCoolingDown(lastManualDisconnectMs, nowMs)) {
            return false;
        }
        if (lastAutoTriggerMs > 0L && nowMs >= lastAutoTriggerMs
                && (nowMs - lastAutoTriggerMs) < AUTO_CONNECT_ACL_DEBOUNCE_MS) {
            return false;
        }
        return true;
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

    /** Returns true only when the daemon actually altered brightness/auto-brightness and must restore it. */
    public static boolean shouldRestoreBrightnessOnRelease(
            boolean brightnessModifiedByDaemon, String savedOriginalBrightnessMode) {
        return brightnessModifiedByDaemon
            || (savedOriginalBrightnessMode != null && !savedOriginalBrightnessMode.trim().isEmpty());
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

    /**
     * Validates stdout/stderr from {@code cmd display power-off/power-reset 0} fallback invocations.
     * On some OEM ROMs (e.g. Samsung One UI 9.0 / Android 17), {@code cmd display} lacks those
     * subcommands yet still prints usage/help text and exits with status 0.
     */
    public static boolean isDisplayPowerShellOutputValid(String rawOutput) {
        if (rawOutput == null) {
            return false;
        }
        String trimmed = rawOutput.trim();
        if (trimmed.isEmpty()) {
            return true;
        }
        if (trimmed.length() > 120) {
            return false;
        }
        String lower = trimmed.toLowerCase(java.util.Locale.US);
        return !lower.contains("unknown command")
            && !lower.contains("display manager")
            && !lower.contains("usage")
            && !lower.contains("error")
            && !lower.contains("exception")
            && !lower.contains("invalid")
            && !lower.contains("not found")
            && !lower.contains("denied")
            && !lower.contains("failed");
    }

    /** Remaining auto-connect cooldown in whole rounded-up seconds, or {@code 0} when expired. */
    public static long remainingAutoConnectCooldownSec(long lastManualDisconnectMs, long nowMs) {
        if (!isAutoConnectCoolingDown(lastManualDisconnectMs, nowMs)) {
            return 0L;
        }
        long remMs = MANUAL_DISCONNECT_COOLDOWN_MS - (nowMs - lastManualDisconnectMs);
        return (remMs + 999L) / 1000L;
    }

    /**
     * Returns true when a closed RTSP control session should fall back to pre-RECORD Stream SETUP.
     * Skips the fallback if the user canceled, the failure was not {@code RTSP_CONTROL_CLOSED}, or
     * a real session had already been established and ran for at least 15 seconds (e.g. ignition off).
     */
    public static boolean shouldRetryPreRecordFallback(
            String attemptResult, boolean canceled, boolean sessionEstablished, long attemptElapsedMs) {
        if (canceled || !"RTSP_CONTROL_CLOSED".equals(attemptResult)) {
            return false;
        }
        return !(sessionEstablished && attemptElapsedMs >= 15_000L);
    }

    /**
     * Computes bounded exponential backoff delay (ms) before reopening a peer-closed secondary
     * cluster map stream ({@code type=111}) while the main screen remains active.
     * Returns {@code 3000ms -> 6000ms -> 12000ms}, or {@code -1L} once 3 consecutive attempts
     * have been exhausted so a head unit that declines alt-screen is never spammed.
     */
    public static long computeAltScreenReconnectDelayMs(int consecutiveAttempts) {
        int n = Math.max(0, consecutiveAttempts);
        if (n >= 3) {
            return -1L;
        }
        return 3_000L << n;
    }

    /** Android {@code AudioManager.MODE_NORMAL} mirrored here so domain stays pure Java. */
    public static final int AUDIO_MODE_NORMAL = 0;
    public static final int AUDIO_MODE_RINGTONE = 1;
    public static final int AUDIO_MODE_IN_CALL = 2;
    public static final int AUDIO_MODE_IN_COMMUNICATION = 3;
    public static final int AUDIO_MODE_CALL_REDIRECT = 5;

    /**
     * Returns true when exiting this audio mode warrants forcing a mute-protected
     * {@code REMOTE_SUBMIX} capture refresh so post-call AudioFlinger routing recovers cleanly.
     */
    public static boolean shouldForceRefreshAfterCallMode(int mode) {
        return mode == AUDIO_MODE_IN_CALL
            || mode == AUDIO_MODE_CALL_REDIRECT
            || mode == AUDIO_MODE_IN_COMMUNICATION;
    }

    /**
     * Returns true when entering this audio mode should arm the post-call silent-capture
     * watch window (includes {@code MODE_RINGTONE} for rejected incoming calls).
     */
    public static boolean shouldArmPostCallSilentWatch(int mode) {
        return mode == AUDIO_MODE_RINGTONE || shouldForceRefreshAfterCallMode(mode);
    }
    /** Settle delay after {@code MODE_NORMAL} before re-registering post-call {@code AudioPolicy} loopbacks. */
    public static final long POST_TELEPHONY_MODE_NORMAL_SETTLE_MS = 350L;
    /** Post-call watch window during which continuous digital-zero submix triggers capture hot-swap. */
    public static final long POST_CALL_SILENT_WATCH_WINDOW_MS = 30_000L;
    /** Continuous digital-zero duration during active playback required before refreshing capture. */
    public static final long POST_CALL_SILENT_REFRESH_THRESHOLD_MS = 2_500L;
    /** Maximum silent-capture hot-swaps allowed per post-call watch window. */
    public static final int POST_CALL_SILENT_MAX_REFRESHES = 2;

    public static boolean isPostCallCaptureStalled(long nowMs, long lastFrameMs, int attempts) {
        return lastFrameMs > 0L && nowMs - lastFrameMs >= POST_CALL_SILENT_REFRESH_THRESHOLD_MS
            && attempts < POST_CALL_SILENT_MAX_REFRESHES;
    }

    /**
     * Returns true when post-telephony {@code type=102}/{@code type=101} audio restore must wait
     * for Android Telecom to finish transitioning back to {@code MODE_NORMAL} and settle briefly.
     */
    public static boolean shouldDeferPostTelephonyAudioRestore(
            int currentAudioMode,
            long modeNormalSinceMs,
            long teardownDoneMs,
            long nowMs) {
        if (currentAudioMode != AUDIO_MODE_NORMAL) {
            return true;
        }
        return modeNormalSinceMs <= 0L
            || nowMs - Math.max(teardownDoneMs, modeNormalSinceMs) < POST_TELEPHONY_MODE_NORMAL_SETTLE_MS;
    }

    public static final long STALE_FRAME_DROP_REPORT_STEP = 50L;

    /**
     * Returns {@code true} when accumulated stale video frame drops should be emitted as
     * {@code VIDEO_STALE_FRAMES_DROPPED}. Suppresses disconnect/teardown flushes so post-EOF
     * cleanup never inflates live session health metrics.
     */
    public static boolean shouldReportStaleFrameDrops(
            long droppedStaleFrames, long reportedDrops, boolean isReleasing) {
        if (isReleasing || droppedStaleFrames <= reportedDrops) {
            return false;
        }
        return reportedDrops == 0L
            || (droppedStaleFrames - reportedDrops) >= STALE_FRAME_DROP_REPORT_STEP;
    }

    /**
     * Returns true when the daemon should hot-swap its loopback {@code AudioPolicy + AudioRecord}
     * pair during the post-call watch window because active media is capturing digital-zero PCM.
     */
    public static boolean shouldTriggerPostCallSilentCaptureRefresh(
            int currentAudioMode,
            boolean mediaPlaybackActive,
            long consecutiveSilentMs,
            long nowMs,
            long watchUntilMs,
            int refreshCount) {
        return currentAudioMode == AUDIO_MODE_NORMAL
            && mediaPlaybackActive
            && watchUntilMs > 0L
            && nowMs < watchUntilMs
            && consecutiveSilentMs >= POST_CALL_SILENT_REFRESH_THRESHOLD_MS
            && refreshCount < POST_CALL_SILENT_MAX_REFRESHES;
    }
}
