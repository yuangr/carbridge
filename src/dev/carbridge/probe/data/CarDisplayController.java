// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Display;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import dev.carbridge.probe.CarPlayHomeActivity;
import dev.carbridge.probe.CarPlayMediaCardActivity;
import dev.carbridge.probe.domain.CarDisplayLayout;
import dev.carbridge.probe.domain.CarPlayHidDecoder;
import dev.carbridge.probe.domain.CarPlayTouchMapper;
import dev.carbridge.probe.domain.ClusterMapLayout;
import dev.carbridge.probe.domain.Iap2MediaHidHelper;
import dev.carbridge.probe.domain.DaemonRecoveryPolicy;
import dev.carbridge.probe.domain.IpcSecurityPolicy;
import dev.carbridge.probe.domain.KnobFocusNavigator;
import dev.carbridge.probe.domain.MapLockRecoveryPolicy;
import dev.carbridge.probe.domain.ProbeSession;
import dev.carbridge.probe.domain.StreamSetupProbe;

/**
 * In-app coordinator for the Route 1 independent CarPlay {@code VirtualDisplay}s (supports both
 * single fullscreen and CarPlay/Coolwalk dual-card split screen).
 *
 * <p>Talks over Binder IPC to {@link CarDisplayDaemon} (running at UID 2000 via Shizuku or ADB),
 * maintains the user's app whitelist and session font scale, creates/releases the landscape virtual
 * screens during RTSP video setup, and translates CarPlay touch/iDrive HID reports directly into
 * multi-display {@link MotionEvent}/{@link KeyEvent} injections.
 */
public final class CarDisplayController {

    public interface StateListener {
        void onCarDisplayStateChanged();
    }

    public static final class AppEntry {
        public final String packageName;
        public final String activityName;
        public final String label;

        public AppEntry(String packageName, String activityName, String label) {
            this.packageName = packageName;
            this.activityName = activityName;
            this.label = label;
        }
    }

    private static final String PREFS_NAME = "carbridge_device_prefs";
    private static final String PREF_VDISPLAY_ENABLED = "carplay_vdisplay_enabled";
    private static final String PREF_VDISPLAY_DPI = "carplay_vdisplay_dpi";
    private static final String PREF_WHITELIST_PKGS = "carplay_whitelist_pkgs";
    private static final String PREF_WHITELIST_SEEDED = "carplay_whitelist_seeded";
    private static final int MAX_HID_LOGS = 64;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService VOIP_HINT_EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "CarBridge-VoIP-Hint");
        t.setDaemon(true);
        return t;
    });
    private static final CopyOnWriteArrayList<StateListener> LISTENERS = new CopyOnWriteArrayList<>();
    private static final CarPlayTouchMapper.TouchStrokeTracker HARDKEY_TRACKER =
        new CarPlayTouchMapper.TouchStrokeTracker();
    private static final AtomicInteger HID_LOG_COUNT = new AtomicInteger(0);
    private static final Object SPLIT_LOCK = new Object();
    private static final Object DOCK_CACHE_LOCK = new Object();
    private static final Object APPS_CACHE_LOCK = new Object();
    private static final Object AUDIO_VOL_LOCK = new Object();
    private static final Object DAEMON_STATE_LOCK = new Object();
    private static IBinder.DeathRecipient activeDaemonDeathRecipient;
    private static boolean audioVolumeLocked = false;
    private static int savedMusicVolume = -1;
    private static final long IPC_CACHE_TTL_MS = 30_000L;
    private static final long APPS_CACHE_TTL_MS = 300_000L;

    private static final ExecutorService HID_INPUT_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "CarBridge-Hid-Input");
        t.setPriority(Math.min(Thread.MAX_PRIORITY, Thread.NORM_PRIORITY + 2));
        t.setDaemon(true);
        return t;
    });
    private static final ExecutorService HID_ACTION_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "CarBridge-Hid-Action");
        t.setPriority(Math.min(Thread.MAX_PRIORITY, Thread.NORM_PRIORITY + 1));
        t.setDaemon(true);
        return t;
    });
    private static final ExecutorService RECOVERY_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "CarBridge-Daemon-Recovery");
        t.setDaemon(true);
        return t;
    });

    private static volatile Context appContext;
    private static volatile IBinder daemonBinder;
    private static volatile int daemonUid = -1;
    private static volatile int daemonProtocolVersion = 0;
    private static volatile int daemonBuildRevision = 0;
    private static volatile int activeDisplayId = Display.INVALID_DISPLAY;
    private static volatile int secondaryDisplayId = Display.INVALID_DISPLAY;
    private static volatile CarDisplayLayout.Geometry activeGeometry;
    private static volatile CarDisplayLayout.SplitGeometry activeSplitGeometry;
    private static volatile DaemonRecoveryPolicy.VirtualSurfaceSpec activePrimarySurfaceSpec;
    private static volatile CarDisplayGlCompositor activeCompositor;
    private static volatile int lastFocusedSlot = CarDisplayLayout.SLOT_PRIMARY;
    private static volatile boolean secondaryHasAppLaunched = false;
    private static volatile boolean physicalScreenOffCached = false;
    private static volatile long lastMediaScreenPowerToggleMs = 0L;
    private static volatile long lastDisconnectPauseMs = 0L;
    private static volatile long lastVoiceAssistDispatchMs = 0L;
    private static volatile long lastAmapNavAutoPullMs = 0L;
    private static volatile boolean carNightMode = true;
    private static volatile Runnable stopSessionCallback;

    // Live mount snapshot for zero-disconnect mid-session hot recovery when adbd recycles the daemon.
    private static volatile boolean sessionMounted = false;
    private static final AtomicInteger SESSION_GENERATION = new AtomicInteger(0);
    private static volatile Surface mountedPrimarySurface;
    private static volatile Surface mountedSecondarySurface;
    private static volatile CarDisplayLayout.SplitGeometry mountedSplitGeometry;
    private static volatile CarDisplayGlCompositor mountedCompositor;
    private static volatile ProbeSession.Log mountedLog;
    private static volatile int pendingClusterSafeX = 0;
    private static volatile int pendingClusterSafeY = 0;
    private static volatile int pendingClusterSafeW = 0;
    private static volatile int pendingClusterSafeH = 0;
    private static volatile boolean pendingClusterShowEta = true;
    private static volatile String lastPrimaryPackage;
    private static volatile String lastSecondaryPackage;
    private static volatile boolean primaryShowingHome = false;
    private static volatile boolean clusterCardOnlyMode = true;
    private static volatile boolean activeDisplayCarModeStarted = false;
    private static volatile String activeDisplayCarModePkg = null;
    private static volatile int displayScaleMode = CarDisplayLayout.DISPLAY_SCALE_MODE_CAR_LARGE;
    private static volatile boolean preserveHostDensity = true;
    private static volatile boolean amapUcarModeEnabled = false;
    private static volatile int[] mainSafeArea = new int[] { 0, 0, 0, 0 };
    private static volatile Runnable videoSyncFrameRequester;
    private static final MapLockRecoveryPolicy MAP_LOCK_RECOVERY = new MapLockRecoveryPolicy();
    private static final AtomicBoolean SELF_UPGRADE_IN_FLIGHT = new AtomicBoolean(false);
    private static volatile long lastSelfUpgradeAttemptMs = 0L;

    public static void setPreserveHostDensity(boolean preserve) {
        preserveHostDensity = preserve;
    }

    public static boolean isPreserveHostDensity() {
        return preserveHostDensity;
    }

    public static void setAmapUcarModeEnabled(boolean enabled) {
        amapUcarModeEnabled = enabled;
    }

    public static boolean isAmapUcarModeEnabled() {
        return amapUcarModeEnabled;
    }

    public static void setDisplayScaleMode(int mode) {
        displayScaleMode = (mode == CarDisplayLayout.DISPLAY_SCALE_MODE_TABLET_WIDE)
            ? CarDisplayLayout.DISPLAY_SCALE_MODE_TABLET_WIDE
            : CarDisplayLayout.DISPLAY_SCALE_MODE_CAR_LARGE;
    }

    public static int getDisplayScaleMode() {
        return displayScaleMode;
    }

    public static void setMainSafeArea(int safeX, int safeY, int safeW, int safeH) {
        if (safeW >= 480 && safeH >= 240 && safeX >= 0 && safeY >= 0) {
            mainSafeArea = new int[] { safeX, safeY, safeW, safeH };
        } else {
            mainSafeArea = new int[] { 0, 0, 0, 0 };
        }
    }

    public static int[] getMainSafeArea() {
        int[] copy = mainSafeArea;
        return copy != null && copy.length == 4
            ? new int[] { copy[0], copy[1], copy[2], copy[3] }
            : new int[] { 0, 0, 0, 0 };
    }

    public static void setVideoSyncFrameRequester(Runnable requester) {
        videoSyncFrameRequester = requester;
    }

    public static void clearVideoSyncFrameRequester(Runnable expected) {
        if (expected == null || videoSyncFrameRequester == expected) {
            videoSyncFrameRequester = null;
        }
    }

    public static void requestVideoSyncFrame(String reason) {
        Runnable req = videoSyncFrameRequester;
        if (req != null) {
            try {
                req.run();
            } catch (Throwable ignored) {}
        }
    }

    public static void onScreenLockedForFrameRecovery() {
        MAP_LOCK_RECOVERY.onScreenLocked(SystemClock.elapsedRealtime());
    }

    public static void onVirtualDisplayFrameArrived(long nowElapsedMs) {
        MAP_LOCK_RECOVERY.onFrameArrived(nowElapsedMs);
    }

    public static void onUserUnlockedForFrameRecovery() {
        if (!sessionMounted || !isVirtualDisplayActive()) {
            return;
        }
        long nowMs = SystemClock.elapsedRealtime();
        final int gen = MAP_LOCK_RECOVERY.onUserUnlocked(nowMs, isVirtualDisplayActive());
        if (gen <= 0) {
            return;
        }
        for (int step = 0; step < MapLockRecoveryPolicy.STEP_DELAYS_MS.length; step++) {
            final int stepIdx = step;
            MAIN.postDelayed(() -> executeLockRecoveryStep(gen, stepIdx),
                MapLockRecoveryPolicy.STEP_DELAYS_MS[stepIdx]);
        }
    }

    private static void executeLockRecoveryStep(int gen, int stepIdx) {
        if (!sessionMounted || !isVirtualDisplayActive()) {
            return;
        }
        MapLockRecoveryPolicy.RecoveryAction act =
            MAP_LOCK_RECOVERY.actionForStep(gen, stepIdx, SystemClock.elapsedRealtime());
        if (act == MapLockRecoveryPolicy.RecoveryAction.NONE) {
            return;
        }
        ProbeSession.Log log = mountedLog;
        if (log != null) {
            log.event("MAP_LOCK_RECOVERY", "gen=" + gen + " step=" + stepIdx + " action=" + act.name());
        }
        CarDisplayGlCompositor comp = activeCompositor;
        if (comp != null) {
            comp.requestImmediateRepaint();
        }
        if (act == MapLockRecoveryPolicy.RecoveryAction.WAKE_VDISPLAY_AND_IDR) {
            HID_ACTION_EXECUTOR.execute(() -> {
                wakeUpVirtualDisplay();
                requestVideoSyncFrame("lock_recovery_wake");
            });
        } else if (act == MapLockRecoveryPolicy.RecoveryAction.RELAUNCH_TOP_APP_AND_IDR) {
            final String pkg = lastPrimaryPackage;
            HID_ACTION_EXECUTOR.execute(() -> {
                if (pkg != null && !pkg.isEmpty()) {
                    if (daemonProtocolVersion >= CarDisplayProtocol.PROTOCOL_VERSION_FREEFORM_LANDSCAPE_DIAG) {
                        String disp0Summary = inspectDisplayTopActivitySync(daemonBinder, 0, pkg);
                        if (DaemonRecoveryPolicy.isPackageRunningOnPhysicalDisplay0(disp0Summary, pkg)) {
                            ProbeSession.Log curLog = mountedLog;
                            if (curLog != null) {
                                curLog.event("MAP_LOCK_RECOVERY_SKIP_PHONE_FOREGROUND",
                                    "pkg=" + pkg + " display0=true");
                            }
                            wakeUpVirtualDisplay();
                            requestVideoSyncFrame("lock_recovery_phone_fg");
                            return;
                        }
                    }
                    launchPackageOnSlot(pkg, CarDisplayLayout.SLOT_PRIMARY, mountedLog);
                } else {
                    launchCarHomeOnDisplay(mountedLog);
                }
                requestVideoSyncFrame("lock_recovery_relaunch");
            });
        } else {
            requestVideoSyncFrame("lock_recovery_repaint");
        }
    }

    /** Controls whether the secondary cluster stays on the lightweight Style A nav card even when Amap is active. */
    public static void setClusterCardOnlyMode(boolean cardOnly) {
        clusterCardOnlyMode = cardOnly;
        CarDisplayGlCompositor comp = activeCompositor;
        if (comp != null) {
            comp.setClusterCardOnlyMode(cardOnly);
        }
    }

    /** Updates secondary {@code type=111} cluster safeArea and {@code showETA} flags. */
    public static void setClusterConfig(int safeX, int safeY, int safeW, int safeH, boolean showEta) {
        pendingClusterSafeX = safeX;
        pendingClusterSafeY = safeY;
        pendingClusterSafeW = safeW;
        pendingClusterSafeH = safeH;
        pendingClusterShowEta = showEta;
        CarDisplayGlCompositor comp = activeCompositor;
        if (comp != null) {
            comp.updateClusterConfig(safeX, safeY, safeW, safeH, showEta);
        }
    }

    /** Returns the latest negotiated cluster {@code safeArea} as {@code [x, y, w, h]}. */
    public static int[] getPendingClusterSafeArea() {
        return new int[] {
            pendingClusterSafeX, pendingClusterSafeY, pendingClusterSafeW, pendingClusterSafeH
        };
    }

    /** Attaches the secondary {@code type=111} cluster encoder input Surface to the live GL compositor. */
    public static boolean attachClusterOutputSurface(
            Surface surface,
            int width,
            int height,
            ProbeSession.Log log) {
        CarDisplayGlCompositor comp = activeCompositor;
        if (comp == null || surface == null || !surface.isValid()) {
            return false;
        }
        comp.syncClusterStateImmediate(
            clusterCardOnlyMode,
            !primaryShowingHome && ClusterMapLayout.isNavigationMapPackage(lastPrimaryPackage),
            primaryShowingHome ? "" : (lastPrimaryPackage != null ? lastPrimaryPackage : ""));
        boolean ok = comp.attachClusterOutputSurface(
            surface, width, height,
            pendingClusterSafeX, pendingClusterSafeY,
            pendingClusterSafeW, pendingClusterSafeH,
            pendingClusterShowEta);
        if (log != null) {
            boolean isMap = !primaryShowingHome && ClusterMapLayout.isNavigationMapPackage(lastPrimaryPackage);
            log.event("VDISPLAY_CLUSTER_OUTPUT_ATTACH",
                "ok=" + ok + " size=" + width + "x" + height
                    + " safe=" + pendingClusterSafeW + "x" + pendingClusterSafeH
                    + "+" + pendingClusterSafeX + "+" + pendingClusterSafeY
                    + " cardOnly=" + clusterCardOnlyMode
                    + " isMap=" + isMap
                    + " home=" + primaryShowingHome
                    + " pkg=" + (lastPrimaryPackage != null ? lastPrimaryPackage : "none"));
        }
        return ok;
    }

    /** Detaches the secondary {@code type=111} cluster encoder input Surface when altScreen stops. */
    public static void detachClusterOutputSurface(Surface surface) {
        CarDisplayGlCompositor comp = activeCompositor;
        if (comp != null && surface != null) {
            comp.detachClusterOutputSurface(surface);
        }
    }

    /** Triggers an immediate cluster GL redraw so sync-frame requests emit a real IDR immediately. */
    public static void requestClusterRedraw() {
        CarDisplayGlCompositor comp = activeCompositor;
        if (comp != null) {
            comp.requestClusterRedraw();
        }
    }

    /** Launches Amap navigation/POI search onto the CarPlay virtual display without logging the query text. */
    public static boolean launchAmapVoiceNavigation(String query, ProbeSession.Log log) {
        Context ctx = appContext;
        if (ctx == null || query == null || query.trim().isEmpty()) return false;
        try {
            Intent intent = new Intent(
                Intent.ACTION_VIEW,
                Uri.parse("androidamap://poi?sourceApplication=carbridge&keywords=" + Uri.encode(query.trim()) + "&dev=0"));
            intent.setPackage(dev.carbridge.probe.domain.AppCatalog.PKG_AMAP_PHONE);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            int targetDisp = activeDisplayId;
            if (targetDisp > 0 && android.os.Build.VERSION.SDK_INT >= 26) {
                android.app.ActivityOptions opts = android.app.ActivityOptions.makeBasic();
                opts.setLaunchDisplayId(targetDisp);
                ctx.startActivity(intent, opts.toBundle());
            } else {
                ctx.startActivity(intent);
            }
            if (log != null) {
                log.event("MIC_AMAP_INTENT_SENT",
                    "dispId=" + targetDisp + " queryLen=" + query.trim().length());
            }
            return true;
        } catch (Throwable ex) {
            if (log != null) {
                log.event("MIC_AMAP_INTENT_FAILED", "class=" + ex.getClass().getSimpleName());
            }
            return false;
        }
    }

    /** Returns the most recently launched/restored primary VirtualDisplay app package, or null. */
    public static String getLastPrimaryPackage() {
        return lastPrimaryPackage;
    }
    private static final AtomicBoolean RECOVERY_IN_FLIGHT = new AtomicBoolean(false);
    private static volatile long lastRecoveryEndMs = 0L;

    private static final Bitmap[] CACHED_DOCK_BITMAPS = new Bitmap[2];
    private static String cachedDockPkg0 = "";
    private static String cachedDockPkg1 = "";
    private static int cachedDockBmpSize = 0;
    private static List<String> cachedInstalledWhitelist;
    private static long cachedInstalledWhitelistMs = 0L;
    private static String[] cachedDockLabels;
    private static long cachedDockLabelsMs = 0L;
    private static volatile int cachedBatteryPct = -1;
    private static volatile long cachedBatteryReadMs = 0L;
    private static List<AppEntry> cachedLaunchableApps;
    private static long cachedLaunchableAppsMs = 0L;
    private static List<AppEntry> cachedWhitelistEntries;
    private static long cachedWhitelistEntriesMs = 0L;
    private static final Map<String, Drawable> CACHED_APP_ICONS = new LinkedHashMap<>();
    private static final Map<String, Bitmap> CACHED_APP_ICON_BITMAPS = new LinkedHashMap<>();

    private static final Object TOUCH_LOCK = new Object();
    private static boolean touchActive;
    private static int activeTouchDisplayId = Display.INVALID_DISPLAY;
    private static boolean dockGestureActive;
    private static int pendingDockSlot = CarDisplayLayout.DOCK_SLOT_NONE;
    private static boolean mediaCardGestureActive;
    private static int pendingMediaCardBtn = CarDisplayLayout.MEDIA_BTN_NONE;
    private static boolean homeOverlayGestureActive;
    private static int pendingHomeOverlayHit = CarDisplayLayout.HOME_HIT_NONE;
    private static long touchDownTimeMs;
    private static float lastTouchX;
    private static float lastTouchY;

    private static void onDaemonBinderDied(IBinder deadBinder) {
        final boolean wasMounted;
        final ProbeSession.Log log;
        final String lastPkg;
        synchronized (DAEMON_STATE_LOCK) {
            if (daemonBinder != deadBinder) {
                return;
            }
            wasMounted = sessionMounted;
            log = mountedLog;
            lastPkg = lastPrimaryPackage;
            daemonBinder = null;
            activeDaemonDeathRecipient = null;
            daemonUid = -1;
            daemonProtocolVersion = 0;
            daemonBuildRevision = 0;
            activeDisplayId = Display.INVALID_DISPLAY;
            secondaryDisplayId = Display.INVALID_DISPLAY;
            if (!wasMounted) {
                activeSplitGeometry = null;
                activePrimarySurfaceSpec = null;
                activeCompositor = null;
            }
            physicalScreenOffCached = false;
        }
        resetInputState();
        if (wasMounted) {
            if (log != null) {
                log.event("VDISPLAY_DAEMON_DIED_RECOVERING",
                    "lastPkg=" + (lastPkg != null ? lastPkg : "home"));
            }
            triggerRecoveryIfNeeded();
        }
        notifyListeners();
    }

    private CarDisplayController() {}

    public static void addListener(StateListener l) {
        if (l != null) LISTENERS.addIfAbsent(l);
    }

    public static void removeListener(StateListener l) {
        if (l != null) LISTENERS.remove(l);
    }

    /** Returns the current display/audio session generation counter. */
    public static int currentSessionGeneration() {
        return SESSION_GENERATION.get();
    }

    /** Returns true while a CarPlay display session is mounted. */
    public static boolean isSessionMounted() {
        return sessionMounted;
    }

    public static Context getAppContext() {
        return appContext;
    }

    public static void init(Context ctx) {
        if (ctx == null) return;
        appContext = ctx.getApplicationContext();
        SharedPreferences sp = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        if (!sp.getBoolean(PREF_WHITELIST_SEEDED, false)) {
            seedDefaultWhitelist(appContext);
        }
    }

    private static final Object REG_TOKEN_LOCK = new Object();
    private static String pendingDaemonRegToken = null;
    private static long pendingDaemonRegTokenExpiryMs = 0L;

    /** Issues a 128-bit one-time registration token for an upcoming in-app daemon spawn. */
    public static String issueDaemonRegistrationToken() {
        String tok = IpcSecurityPolicy.generateOneTimeToken();
        synchronized (REG_TOKEN_LOCK) {
            pendingDaemonRegToken = tok;
            pendingDaemonRegTokenExpiryMs = SystemClock.elapsedRealtime() + IpcSecurityPolicy.TOKEN_TTL_MS;
        }
        return tok;
    }

    /**
     * Validates a daemon's {@code EXTRA_REG_TOKEN} against any unexpired in-app spawn token.
     * External manual ADB launches (no pending spawn token) continue to rely on UID 0/2000 checks.
     */
    public static boolean validateDaemonRegistrationToken(String providedToken) {
        synchronized (REG_TOKEN_LOCK) {
            if (pendingDaemonRegToken == null) {
                return true;
            }
            if (SystemClock.elapsedRealtime() > pendingDaemonRegTokenExpiryMs) {
                pendingDaemonRegToken = null;
                pendingDaemonRegTokenExpiryMs = 0L;
                return true;
            }
            boolean ok = IpcSecurityPolicy.isValidRegistrationToken(pendingDaemonRegToken, providedToken, true);
            if (ok) {
                pendingDaemonRegToken = null;
                pendingDaemonRegTokenExpiryMs = 0L;
            }
            return ok;
        }
    }

    public static boolean onDaemonBinderReceived(IBinder binder) {
        if (binder == null || !binder.pingBinder()) return false;
        int[] hs = pingBinderHandshake(binder);
        if (!DaemonRecoveryPolicy.isValidDaemonHandshake(binder.pingBinder(), hs[0], hs[1])) {
            try {
                Thread.sleep(80L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
            hs = pingBinderHandshake(binder);
        }
        if (!DaemonRecoveryPolicy.isValidDaemonHandshake(binder.pingBinder(), hs[0], hs[1])) {
            return false;
        }
        final IBinder.DeathRecipient newRecipient = () -> onDaemonBinderDied(binder);
        IBinder prevBinder;
        IBinder.DeathRecipient prevRecipient;
        synchronized (DAEMON_STATE_LOCK) {
            if (!binder.pingBinder()) {
                return false;
            }
            try {
                binder.linkToDeath(newRecipient, 0);
            } catch (Throwable ignored) {
                return false;
            }
            prevBinder = daemonBinder;
            prevRecipient = activeDaemonDeathRecipient;
            daemonBinder = binder;
            activeDaemonDeathRecipient = newRecipient;
            daemonUid = hs[0];
            daemonProtocolVersion = hs[1];
            daemonBuildRevision = hs.length >= 3 ? hs[2] : 0;
        }
        if (prevBinder != null && prevRecipient != null) {
            try { prevBinder.unlinkToDeath(prevRecipient, 0); } catch (Throwable ignored) {}
        }
        if (sessionMounted && activeDisplayId <= 0) {
            grantWriteSecureSettingsIfNeeded(appContext);
            final int gen = SESSION_GENERATION.get();
            HID_ACTION_EXECUTOR.execute(() -> reattachMountedSession(gen));
        } else if (!sessionMounted && isDaemonProtocolOutdated() && appContext != null) {
            final Context ctx = appContext;
            HID_ACTION_EXECUTOR.execute(() -> {
                grantWriteSecureSettingsBlocking(ctx);
                if (supportsDaemonSelfUpgrade() && selfUpgradeDaemonBlocking(ctx, false)) {
                    return;
                }
                if (BuiltinAdbEngine.isPaired(ctx)) {
                    BuiltinAdbEngine.maybeAutoActivateInBackground(ctx, true);
                } else if (ShizukuClient.isBinderAlive() && ShizukuClient.isPermissionGranted()) {
                    shutdownDaemon();
                    try { Thread.sleep(150L); } catch (InterruptedException ignored) {}
                    ShizukuClient.spawnCarDisplayDaemon(ctx);
                }
            });
        } else {
            grantWriteSecureSettingsIfNeeded(appContext);
            autoDetectBtMacIfNeeded(appContext);
        }
        notifyListeners();
        return true;
    }

    public static void autoDetectBtMacIfNeeded(Context ctx) {
        final Context target = ctx != null ? ctx.getApplicationContext() : appContext;
        if (target == null || !isDaemonConnected()
                || daemonProtocolVersion < CarDisplayProtocol.PROTOCOL_VERSION_ONE_CLICK_GRANT) {
            return;
        }
        if (!AppPreferences.loadControllerBtMac(target).trim().isEmpty()) {
            return;
        }
        HID_ACTION_EXECUTOR.execute(() -> {
            String mac = fetchLocalBtMacBlocking();
            if (mac != null && !mac.isEmpty()
                    && AppPreferences.loadControllerBtMac(target).trim().isEmpty()) {
                AppPreferences.saveAutoDetectedControllerBtMac(target, mac);
                notifyListeners();
            }
        });
    }

    public static void grantWriteSecureSettingsIfNeeded(Context ctx) {
        final Context target = ctx != null ? ctx.getApplicationContext() : appContext;
        if (target == null || !isDaemonConnected()) return;
        try {
            if (target.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                return;
            }
            HID_ACTION_EXECUTOR.execute(() -> {
                grantWriteSecureSettingsBlocking(target);
            });
        } catch (Throwable ignored) {}
    }

    private static void grantWriteSecureSettingsBlocking(Context target) {
        if (target == null || !isDaemonConnected()) return;
        try {
            if (target.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                return;
            }
            boolean ok = grantWriteSecureSettings();
            if (ok || target.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                notifyListeners();
            }
        } catch (Throwable ignored) {}
    }

    public static boolean isDaemonConnected() {
        IBinder b;
        int uid;
        int proto;
        synchronized (DAEMON_STATE_LOCK) {
            b = daemonBinder;
            uid = daemonUid;
            proto = daemonProtocolVersion;
        }
        return DaemonRecoveryPolicy.isValidDaemonHandshake(
            b != null && b.pingBinder(), uid, proto);
    }

    public static int getDaemonUid() {
        return daemonUid;
    }

    public static int getDaemonProtocolVersion() {
        return daemonProtocolVersion;
    }

    public static boolean isDaemonProtocolOutdated() {
        IBinder b;
        int uid;
        int proto;
        int buildRev;
        synchronized (DAEMON_STATE_LOCK) {
            b = daemonBinder;
            uid = daemonUid;
            proto = daemonProtocolVersion;
            buildRev = daemonBuildRevision;
        }
        return DaemonRecoveryPolicy.isValidDaemonHandshake(b != null && b.pingBinder(), uid, proto)
            && (proto < CarDisplayProtocol.PROTOCOL_VERSION
                || buildRev < CarDisplayProtocol.DAEMON_BUILD_REVISION);
    }

    /** Returns true when the running daemon supports zero-Wi-Fi Binder self-upgrade ({@code v8+}). */
    public static boolean supportsDaemonSelfUpgrade() {
        IBinder b;
        int uid;
        int proto;
        synchronized (DAEMON_STATE_LOCK) {
            b = daemonBinder;
            uid = daemonUid;
            proto = daemonProtocolVersion;
        }
        return DaemonRecoveryPolicy.isValidDaemonHandshake(b != null && b.pingBinder(), uid, proto)
            && DaemonRecoveryPolicy.supportsReliableDaemonSelfUpgrade(proto);
    }

    /**
     * Asks a {@code v8+} UID 2000 daemon to respawn itself from the current APK path without
     * requiring Wi-Fi, Wireless ADB, or Shizuku.
     */
    public static void selfUpgradeDaemonAsync(Context ctx, boolean userTriggered, Consumer<Boolean> onComplete) {
        final Context target = ctx != null ? ctx.getApplicationContext() : appContext;
        HID_ACTION_EXECUTOR.execute(() -> {
            boolean ok = selfUpgradeDaemonBlocking(target, userTriggered);
            notifyListeners();
            if (onComplete != null) {
                MAIN.post(() -> onComplete.accept(ok));
            }
        });
    }

    public static boolean selfUpgradeDaemonBlocking(Context ctx, boolean userTriggered) {
        final Context target = ctx != null ? ctx.getApplicationContext() : appContext;
        if (target == null || sessionMounted || !isDaemonProtocolOutdated() || !supportsDaemonSelfUpgrade()) {
            return isDaemonConnected() && !isDaemonProtocolOutdated();
        }
        long now = System.currentTimeMillis();
        if (!userTriggered && (now - lastSelfUpgradeAttemptMs) < 12_000L) {
            return false;
        }
        if (!SELF_UPGRADE_IN_FLIGHT.compareAndSet(false, true)) {
            return false;
        }
        try {
            lastSelfUpgradeAttemptMs = now;
            String apkPath = target.getPackageCodePath();
            String pkg = target.getPackageName();
            IBinder b = daemonBinder;
            if (b == null || !b.pingBinder() || apkPath == null || apkPath.isEmpty() || pkg == null || pkg.isEmpty()) {
                return false;
            }
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            boolean accepted;
            try {
                data.writeInterfaceToken(CarDisplayProtocol.DESCRIPTOR);
                data.writeString(apkPath);
                data.writeString(pkg);
                b.transact(CarDisplayProtocol.TX_SELF_UPGRADE, data, reply, 0);
                reply.readException();
                accepted = reply.readInt() != 0;
            } catch (Throwable t) {
                accepted = false;
            } finally {
                reply.recycle();
                data.recycle();
            }
            if (!accepted) {
                return false;
            }
            IBinder.DeathRecipient prevRecipient = null;
            synchronized (DAEMON_STATE_LOCK) {
                if (daemonBinder == b) {
                    prevRecipient = activeDaemonDeathRecipient;
                    daemonBinder = null;
                    activeDaemonDeathRecipient = null;
                    daemonUid = -1;
                    daemonProtocolVersion = 0;
                    daemonBuildRevision = 0;
                    activeDisplayId = Display.INVALID_DISPLAY;
                    secondaryDisplayId = Display.INVALID_DISPLAY;
                }
            }
            if (prevRecipient != null) {
                try { b.unlinkToDeath(prevRecipient, 0); } catch (Throwable ignored) {}
            }

            long deadline = System.currentTimeMillis() + 3500L;
            while (System.currentTimeMillis() < deadline) {
                if (isDaemonConnected() && !isDaemonProtocolOutdated()) {
                    return true;
                }
                try {
                    Thread.sleep(100L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            return isDaemonConnected() && !isDaemonProtocolOutdated();
        } finally {
            SELF_UPGRADE_IN_FLIGHT.set(false);
        }
    }

    public static void logSessionEvent(String event, String detail) {
        ProbeSession.Log log = mountedLog;
        if (log != null && event != null) {
            log.event(event, detail != null ? detail : "");
        }
    }

    public static int getActiveDisplayId() {
        return activeDisplayId;
    }

    public static int getSecondaryDisplayId() {
        return secondaryDisplayId;
    }

    public static CarDisplayLayout.Geometry getActiveGeometry() {
        return activeGeometry;
    }

    public static CarDisplayLayout.SplitGeometry getActiveSplitGeometry() {
        return activeSplitGeometry;
    }

    public static int getLastFocusedSlot() {
        return lastFocusedSlot;
    }

    public static boolean isPhysicalScreenOff() {
        return physicalScreenOffCached;
    }

    public static int getSessionGeneration() {
        return SESSION_GENERATION.get();
    }

    public static boolean isVirtualDisplayModeEnabled() {
        Context ctx = appContext;
        if (ctx == null) return true;
        return ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(PREF_VDISPLAY_ENABLED, true);
    }

    public static void setVirtualDisplayModeEnabled(boolean enabled) {
        Context ctx = appContext;
        if (ctx == null) return;
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(PREF_VDISPLAY_ENABLED, enabled)
            .apply();
        notifyListeners();
    }

    public static boolean isSplitScreenPrefEnabled() {
        return AppPreferences.loadSplitScreenEnabled(appContext);
    }

    public static boolean isSplitModeActive() {
        CarDisplayLayout.SplitGeometry sg = activeSplitGeometry;
        return sg != null && sg.splitMode && activeDisplayId > 0;
    }

    public static int getVirtualDisplayDpi() {
        return CarDisplayLayout.DEFAULT_VIRTUAL_DPI;
    }

    /**
     * Reads the phone's physical Display #0 density (dpi) so the CarPlay VirtualDisplay can match
     * it exactly and prevent {@code CONFIG_DENSITY} Activity recreation on live app migration.
     */
    private static int getHostDisplayDensityDpi() {
        Context ctx = appContext;
        if (ctx == null) return CarDisplayLayout.DEFAULT_VIRTUAL_DPI;
        try {
            android.hardware.display.DisplayManager dm =
                (android.hardware.display.DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
            if (dm != null) {
                Display def = dm.getDisplay(Display.DEFAULT_DISPLAY);
                if (def != null) {
                    int dpi = ctx.createDisplayContext(def).getResources().getDisplayMetrics().densityDpi;
                    if (dpi >= DaemonRecoveryPolicy.MIN_VIRTUAL_DENSITY_DPI
                            && dpi <= DaemonRecoveryPolicy.MAX_VIRTUAL_DENSITY_DPI) {
                        return dpi;
                    }
                }
            }
        } catch (Throwable ignored) {}
        try {
            int dpi = ctx.getResources().getDisplayMetrics().densityDpi;
            if (dpi >= DaemonRecoveryPolicy.MIN_VIRTUAL_DENSITY_DPI
                    && dpi <= DaemonRecoveryPolicy.MAX_VIRTUAL_DENSITY_DPI) {
                return dpi;
            }
        } catch (Throwable ignored) {}
        return CarDisplayLayout.DEFAULT_VIRTUAL_DPI;
    }

    public static void setVirtualDisplayDpi(Context ctx, int dpi) {
        Context target = ctx != null ? ctx.getApplicationContext() : appContext;
        if (target == null) return;
        target.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(PREF_VDISPLAY_DPI, CarDisplayLayout.DEFAULT_VIRTUAL_DPI)
            .apply();
        notifyListeners();
    }

    public static float getPrimaryCardZoom() {
        return AppPreferences.loadPrimaryCardZoom(appContext);
    }

    public static void setPrimaryCardZoom(float zoom) {
        CarDisplayGlCompositor comp = activeCompositor;
        if (comp != null) {
            comp.setPrimaryZoom(zoom);
        }
    }

    public static boolean shouldUseVirtualDisplay() {
        return isVirtualDisplayModeEnabled() && isDaemonConnected();
    }

    public static boolean isVirtualDisplayActive() {
        return activeDisplayId > 0 && isDaemonConnected();
    }

    /** Returns true while a CarPlay virtual display session is mounted (including during brief hot recovery). */
    public static boolean isVirtualDisplaySessionMounted() {
        return sessionMounted;
    }

    /**
     * Debounced trigger for mid-session in-place {@link CarDisplayDaemon} recovery.
     * Safe to invoke from death recipients, HID suppression paths, and screen-state receivers.
     */
    public static void triggerRecoveryIfNeeded() {
        final long nowMs = SystemClock.elapsedRealtime();
        if (!DaemonRecoveryPolicy.shouldStartRecovery(
                sessionMounted, isDaemonConnected(), RECOVERY_IN_FLIGHT.get(), nowMs, lastRecoveryEndMs)) {
            return;
        }
        if (!RECOVERY_IN_FLIGHT.compareAndSet(false, true)) {
            return;
        }
        final int gen = SESSION_GENERATION.get();
        RECOVERY_EXECUTOR.execute(() -> runDaemonRecoveryLoop(gen));
    }

    private static void runDaemonRecoveryLoop(int gen) {
        try {
            for (int attempt = 0; attempt < DaemonRecoveryPolicy.MAX_RECOVERY_ATTEMPTS; attempt++) {
                if (!sessionMounted || SESSION_GENERATION.get() != gen || isDaemonConnected()) {
                    return;
                }
                long delayMs = DaemonRecoveryPolicy.recoveryDelayMs(attempt);
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (!sessionMounted || SESSION_GENERATION.get() != gen || isDaemonConnected()) {
                    return;
                }
                Context ctx = appContext;
                if (ctx == null) return;
                ProbeSession.Log log = mountedLog;
                if (log != null) {
                    log.event("VDISPLAY_RECOVERY_ATTEMPT", "attempt=" + (attempt + 1)
                        + " shizuku=" + ShizukuClient.isPermissionGranted()
                        + " paired=" + BuiltinAdbEngine.isPaired(ctx));
                }
                if (ShizukuClient.isPermissionGranted()) {
                    boolean spawned = ShizukuClient.spawnCarDisplayDaemon(ctx);
                    if (spawned) {
                        long waitUntil = SystemClock.elapsedRealtime() + 2500L;
                        while (SystemClock.elapsedRealtime() < waitUntil && !isDaemonConnected()) {
                            if (!sessionMounted || SESSION_GENERATION.get() != gen) return;
                            try {
                                Thread.sleep(100L);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                return;
                            }
                        }
                    }
                }
                if (!isDaemonConnected() && BuiltinAdbEngine.isPaired(ctx)) {
                    BuiltinAdbEngine.Result res = BuiltinAdbEngine.autoActivateDaemonBlocking(ctx, false);
                    if (log != null && (res == null || !res.daemonConnected)) {
                        log.event("VDISPLAY_RECOVERY_STEP_INFO",
                            "attempt=" + (attempt + 1)
                                + " msg=" + (res != null ? res.message : "null"));
                    }
                }
                if (isDaemonConnected()) {
                    return;
                }
            }
            ProbeSession.Log log = mountedLog;
            if (sessionMounted && SESSION_GENERATION.get() == gen && !isDaemonConnected() && log != null) {
                log.event("VDISPLAY_RECOVERY_EXHAUSTED",
                    "attempts=" + DaemonRecoveryPolicy.MAX_RECOVERY_ATTEMPTS);
            }
        } finally {
            lastRecoveryEndMs = SystemClock.elapsedRealtime();
            RECOVERY_IN_FLIGHT.set(false);
        }
    }

    private static void reattachMountedSession(int gen) {
        boolean recovered = false;
        synchronized (SPLIT_LOCK) {
            if (!sessionMounted || SESSION_GENERATION.get() != gen || activeDisplayId > 0) {
                return;
            }
            IBinder b = daemonBinder;
            Surface primarySurf = mountedPrimarySurface;
            CarDisplayLayout.SplitGeometry splitGeo = mountedSplitGeometry;
            if (b == null || !b.pingBinder() || primarySurf == null || !primarySurf.isValid() || splitGeo == null) {
                return;
            }
            Surface secSurf = mountedSecondarySurface;
            CarDisplayGlCompositor compositor = mountedCompositor;
            ProbeSession.Log log = mountedLog;
            CarDisplayLayout.CardRect primaryCard = splitGeo.activePrimaryCard();
            String reattachTargetPkg = DaemonRecoveryPolicy.shouldPreserveExistingTask(lastPrimaryPackage)
                ? lastPrimaryPackage
                : resolveAutoSplitPrimaryPackage(splitGeo);
            boolean reattachNativeCar = CarDisplayLayout.shouldUseNativeCarMode(reattachTargetPkg, amapUcarModeEnabled);
            int reattachDpi = CarDisplayLayout.computeOptimalDpiForPackage(
                reattachTargetPkg, primaryCard.width, primaryCard.height, displayScaleMode, amapUcarModeEnabled);
            int lockedDpi = activePrimarySurfaceSpec != null ? activePrimarySurfaceSpec.dpi : 0;
            DaemonRecoveryPolicy.VirtualSurfaceSpec surfaceSpec = DaemonRecoveryPolicy.computeThermalCappedSessionSurfaceSpec(
                reattachTargetPkg, primaryCard.width, primaryCard.height, reattachDpi, getHostDisplayDensityDpi(),
                displayScaleMode == CarDisplayLayout.DISPLAY_SCALE_MODE_CAR_LARGE, lockedDpi,
                preserveHostDensity, reattachNativeCar);
            if (compositor != null) {
                compositor.setPrimarySurfaceBufferSize(surfaceSpec.width, surfaceSpec.height);
            }
            int displayId = Display.INVALID_DISPLAY;
            String tier = "unknown";
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(CarDisplayProtocol.DESCRIPTOR);
                data.writeInt(surfaceSpec.width);
                data.writeInt(surfaceSpec.height);
                data.writeInt(surfaceSpec.dpi);
                data.writeInt(1);
                primarySurf.writeToParcel(data, 0);
                b.transact(CarDisplayProtocol.TX_CREATE_VIRTUAL_DISPLAY, data, reply, 0);
                reply.readException();
                displayId = reply.readInt();
                tier = reply.readString();
            } catch (Throwable t) {
                if (log != null) {
                    log.event("VDISPLAY_HOT_RECOVERY_FAILED", "class=" + t.getClass().getSimpleName());
                }
                return;
            } finally {
                reply.recycle();
                data.recycle();
            }
            if (displayId <= 0) {
                if (log != null) {
                    log.event("VDISPLAY_HOT_RECOVERY_FAILED", "displayId=" + displayId + " tier=" + tier);
                }
                return;
            }

            activeDisplayId = displayId;
            secondaryDisplayId = Display.INVALID_DISPLAY;
            activeDisplayCarModeStarted = false;
            activeDisplayCarModePkg = null;
            activeCompositor = compositor;
            activePrimarySurfaceSpec = surfaceSpec;
            CarDisplayLayout.SplitGeometry effectiveGeo = splitGeo;
            activeGeometry = new CarDisplayLayout.Geometry(
                splitGeo.outW, splitGeo.outH, splitGeo.dockWidth,
                primaryCard.width, primaryCard.height, splitGeo.dpi, splitGeo.dockRightNdc());

            if (secSurf != null && secSurf.isValid() && splitGeo.supportsSplit() && splitGeo.splitSecondaryCard != null) {
                CarDisplayLayout.CardRect secCard = splitGeo.splitSecondaryCard;
                int[] secRes = createSecondaryDisplayOnDaemon(b, secCard.width, secCard.height, splitGeo.dpi, secSurf);
                if (secRes[0] > 0) {
                    secondaryDisplayId = secRes[0];
                } else {
                    effectiveGeo = splitGeo.withSplitMode(false);
                    if (compositor != null) {
                        compositor.setSplitMode(false);
                    }
                }
            }
            activeSplitGeometry = effectiveGeo;
            mountedSplitGeometry = effectiveGeo;
            setDaemonFontScale(b, 0f);
            if (compositor != null) {
                compositor.setPrimaryZoom(getPrimaryCardZoom());
                compositor.setNightMode(carNightMode);
                compositor.invalidateDock();
                compositor.invalidateMediaCard();
            }

            String restoredPkg = lastPrimaryPackage;
            boolean primaryRestored = false;
            if (DaemonRecoveryPolicy.shouldPreserveExistingTask(restoredPkg)) {
                primaryRestored = launchPackageOnDisplayId(activeDisplayId, restoredPkg, log);
            }
            if (!primaryRestored) {
                if (effectiveGeo.splitMode && AppPreferences.loadAutoLaunchSplitApps(appContext)) {
                    String[] pair = CarDisplayLayout.resolveDefaultSplitPair(loadInstalledWhitelistPackages(appContext));
                    if (pair[0] != null) {
                        primaryRestored = launchPackageOnDisplayId(activeDisplayId, pair[0], log);
                        if (primaryRestored) restoredPkg = pair[0];
                    }
                }
                if (!primaryRestored) {
                    launchCarHomeOnDisplay(log);
                    restoredPkg = "home";
                }
            }
            if (secondaryDisplayId > 0) {
                String secPkg = lastSecondaryPackage;
                if (DaemonRecoveryPolicy.shouldPreserveExistingTask(secPkg)) {
                    secondaryHasAppLaunched = launchPackageOnDisplayId(secondaryDisplayId, secPkg, log);
                } else {
                    secondaryHasAppLaunched = launchCarMediaCardOnSecondary(log);
                }
            }

            boolean asleepWake = false;
            try {
                Context ctx = appContext;
                PowerManager pm = ctx != null ? (PowerManager) ctx.getSystemService(Context.POWER_SERVICE) : null;
                boolean nonInteractive = pm != null && !pm.isInteractive();
                if (nonInteractive || CarPlaySessionService.isPhysicalScreenOff()) {
                    asleepWake = nonInteractive;
                    setHeadlessWakeLock(true);
                    setPhysicalScreenOff(true);
                    if (nonInteractive) {
                        wakeUpDevice();
                        try {
                            Thread.sleep(DaemonRecoveryPolicy.HEADLESS_POWER_OFF_PRE_ASSERT_DELAY_MS);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        }
                        setPhysicalScreenOff(true);
                        try {
                            Thread.sleep(DaemonRecoveryPolicy.HEADLESS_POWER_OFF_FIRST_DELAY_MS);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        }
                        setPhysicalScreenOff(true);
                        try {
                            Thread.sleep(DaemonRecoveryPolicy.HEADLESS_POWER_OFF_SECOND_DELAY_MS);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        }
                        setPhysicalScreenOff(true);
                        try {
                            Thread.sleep(DaemonRecoveryPolicy.HEADLESS_POWER_OFF_FINAL_DELAY_MS);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        }
                        setPhysicalScreenOff(true);
                    }
                }
            } catch (Throwable ignored) {}

            if (log != null) {
                log.event("VDISPLAY_HOT_RECOVERED", String.format(Locale.ROOT,
                    "displayId=%d secId=%d tier=%s surface=%dx%d@%ddpi restoredPkg=%s asleepWake=%s uid=%d",
                    activeDisplayId, secondaryDisplayId, tier,
                    surfaceSpec.width, surfaceSpec.height, surfaceSpec.dpi,
                    restoredPkg != null ? restoredPkg : "home", asleepWake, daemonUid));
            }
            recovered = true;
        }
        if (recovered) {
            notifyListeners();
        }
    }

    public static void setStopSessionCallback(Runnable cb) {
        stopSessionCallback = cb;
    }

    public static void requestStopSession() {
        Runnable cb = stopSessionCallback;
        if (cb != null) {
            MAIN.post(cb);
        } else {
            detachAndRelease(null);
        }
    }

    private static int[] pingBinderHandshake(IBinder target) {
        if (target == null || !target.pingBinder()) {
            return new int[] { -1, 0, 0 };
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CarDisplayProtocol.DESCRIPTOR);
            target.transact(CarDisplayProtocol.TX_PING, data, reply, 0);
            reply.readException();
            int uid = reply.readInt();
            int proto = reply.dataAvail() >= 4 ? reply.readInt() : 1;
            int buildRev = reply.dataAvail() >= 4 ? reply.readInt() : 0;
            return new int[] { uid, proto, buildRev };
        } catch (Throwable t) {
            return new int[] { -1, 0, 0 };
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    public static int pingDaemonUid() {
        IBinder b = daemonBinder;
        if (b == null || !b.pingBinder()) return -1;
        int[] hs = pingBinderHandshake(b);
        if (!DaemonRecoveryPolicy.isValidDaemonHandshake(b.pingBinder(), hs[0], hs[1])) {
            return -1;
        }
        synchronized (DAEMON_STATE_LOCK) {
            if (daemonBinder == b) {
                daemonUid = hs[0];
                daemonProtocolVersion = hs[1];
                daemonBuildRevision = hs[2];
            }
        }
        return hs[0];
    }

    /**
     * Gracefully shuts down the currently connected {@link CarDisplayDaemon} via
     * {@link CarDisplayProtocol#TX_SHUTDOWN} and clears local binder state.
     */
    public static boolean shutdownDaemon() {
        IBinder b = daemonBinder;
        if (b == null || !b.pingBinder()) return false;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CarDisplayProtocol.DESCRIPTOR);
            b.transact(CarDisplayProtocol.TX_SHUTDOWN, data, reply, 0);
            reply.readException();
            IBinder.DeathRecipient prevRecipient = null;
            synchronized (DAEMON_STATE_LOCK) {
                if (daemonBinder == b) {
                    prevRecipient = activeDaemonDeathRecipient;
                    daemonBinder = null;
                    activeDaemonDeathRecipient = null;
                    daemonUid = -1;
                    daemonProtocolVersion = 0;
                    daemonBuildRevision = 0;
                    activeDisplayId = Display.INVALID_DISPLAY;
                    secondaryDisplayId = Display.INVALID_DISPLAY;
                }
            }
            if (prevRecipient != null) {
                try { b.unlinkToDeath(prevRecipient, 0); } catch (Throwable ignored) {}
            }
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    public static boolean attachVirtualDisplay(
            Surface targetSurface,
            CarDisplayLayout.Geometry geo,
            ProbeSession.Log log) {
        if (targetSurface == null || geo == null) return false;
        CarDisplayLayout.CardRect full = new CarDisplayLayout.CardRect(
            geo.dockWidth, 0, geo.virtualWidth, geo.virtualHeight);
        CarDisplayLayout.SplitGeometry sg = new CarDisplayLayout.SplitGeometry(
            geo.outW, geo.outH, geo.dockWidth, geo.dpi, false, full, null, full);
        return attachVirtualDisplaySplit(targetSurface, null, sg, null, log);
    }

    public static boolean attachVirtualDisplaySplit(
            Surface primarySurface,
            Surface secondarySurface,
            CarDisplayLayout.SplitGeometry splitGeo,
            CarDisplayGlCompositor compositor,
            ProbeSession.Log log) {
        IBinder b = daemonBinder;
        if (b == null || !b.pingBinder() || primarySurface == null || splitGeo == null) {
            return false;
        }
        resetInputState();
        synchronized (SPLIT_LOCK) {
            secondaryDisplayId = Display.INVALID_DISPLAY;
            secondaryHasAppLaunched = false;
            lastFocusedSlot = CarDisplayLayout.SLOT_PRIMARY;
            activeCompositor = compositor;

            CarDisplayLayout.CardRect primaryCard = splitGeo.activePrimaryCard();
            boolean rebindInPlace = sessionMounted && activeDisplayId > 0
                && secondarySurface == null && secondaryDisplayId <= 0;
            String initialPkg = (rebindInPlace && DaemonRecoveryPolicy.shouldPreserveExistingTask(lastPrimaryPackage))
                ? lastPrimaryPackage
                : resolveAutoSplitPrimaryPackage(splitGeo);
            boolean initialNativeCar = CarDisplayLayout.shouldUseNativeCarMode(initialPkg, amapUcarModeEnabled);
            int initialDpi = CarDisplayLayout.computeOptimalDpiForPackage(
                initialPkg, primaryCard.width, primaryCard.height, displayScaleMode, amapUcarModeEnabled);
            int lockedDpi = (rebindInPlace && activePrimarySurfaceSpec != null) ? activePrimarySurfaceSpec.dpi : 0;
            DaemonRecoveryPolicy.VirtualSurfaceSpec surfaceSpec = DaemonRecoveryPolicy.computeThermalCappedSessionSurfaceSpec(
                initialPkg, primaryCard.width, primaryCard.height, initialDpi, getHostDisplayDensityDpi(),
                displayScaleMode == CarDisplayLayout.DISPLAY_SCALE_MODE_CAR_LARGE, lockedDpi,
                preserveHostDensity, initialNativeCar);
            if (compositor != null) {
                compositor.setPrimarySurfaceBufferSize(surfaceSpec.width, surfaceSpec.height);
            }
            if (rebindInPlace) {
                DaemonRecoveryPolicy.VirtualSurfaceSpec curSpec = activePrimarySurfaceSpec;
                if (curSpec == null || curSpec.width != surfaceSpec.width
                        || curSpec.height != surfaceSpec.height || curSpec.dpi != surfaceSpec.dpi) {
                    resizePrimaryDisplayOnDaemon(b, surfaceSpec.width, surfaceSpec.height, surfaceSpec.dpi);
                }
                if (setPrimaryDisplaySurfaceOnDaemon(b, primarySurface)) {
                    activeCompositor = compositor;
                    activePrimarySurfaceSpec = surfaceSpec;
                    activeSplitGeometry = splitGeo;
                    activeGeometry = new CarDisplayLayout.Geometry(
                        splitGeo.outW, splitGeo.outH, splitGeo.dockWidth,
                        primaryCard.width, primaryCard.height, surfaceSpec.dpi, splitGeo.dockRightNdc());
                    SESSION_GENERATION.incrementAndGet();
                    mountedPrimarySurface = primarySurface;
                    mountedSecondarySurface = null;
                    mountedSplitGeometry = splitGeo;
                    mountedCompositor = compositor;
                    mountedLog = log;
                    setDaemonFontScale(b, 0f);
                    if (compositor != null) {
                        compositor.setSplitMode(splitGeo.splitMode);
                        compositor.setPrimaryZoom(getPrimaryCardZoom());
                        compositor.setNightMode(carNightMode);
                        compositor.setClusterCardOnlyMode(clusterCardOnlyMode);
                        boolean rebindIsMap = !primaryShowingHome && ClusterMapLayout.isNavigationMapPackage(lastPrimaryPackage);
                        compositor.setClusterPrimaryMapState(
                            rebindIsMap, primaryShowingHome ? "" : (lastPrimaryPackage != null ? lastPrimaryPackage : ""));
                        StreamSetupProbe.notifyPrimaryMapForeground(rebindIsMap);
                        compositor.invalidateDock();
                        compositor.invalidateMediaCard();
                    }
                    if (log != null) {
                        log.event("VDISPLAY_SURFACE_REBOUND", String.format(Locale.ROOT,
                            "displayId=%d virtual=%dx%d surface=%dx%d@%ddpi split=%s pkg=%s",
                            activeDisplayId, primaryCard.width, primaryCard.height,
                            surfaceSpec.width, surfaceSpec.height, surfaceSpec.dpi,
                            splitGeo.splitMode, lastPrimaryPackage != null ? lastPrimaryPackage : "none"));
                    }
                    notifyListeners();
                    return true;
                }
            }
            int displayId = Display.INVALID_DISPLAY;
            String tier = "unknown";
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(CarDisplayProtocol.DESCRIPTOR);
                data.writeInt(surfaceSpec.width);
                data.writeInt(surfaceSpec.height);
                data.writeInt(surfaceSpec.dpi);
                data.writeInt(1);
                primarySurface.writeToParcel(data, 0);
                b.transact(CarDisplayProtocol.TX_CREATE_VIRTUAL_DISPLAY, data, reply, 0);
                reply.readException();
                displayId = reply.readInt();
                tier = reply.readString();
            } catch (Throwable t) {
                if (log != null) {
                    log.event("VDISPLAY_CREATE_FAILED", "class=" + t.getClass().getSimpleName());
                }
                return false;
            } finally {
                reply.recycle();
                data.recycle();
            }
            if (displayId <= 0) {
                if (log != null) {
                    log.event("VDISPLAY_CREATE_FAILED", "displayId=" + displayId + " tier=" + tier);
                }
                return false;
            }

            activeDisplayId = displayId;
            activePrimarySurfaceSpec = surfaceSpec;
            CarDisplayLayout.SplitGeometry effectiveGeo = splitGeo;
            activeGeometry = new CarDisplayLayout.Geometry(
                splitGeo.outW, splitGeo.outH, splitGeo.dockWidth,
                primaryCard.width, primaryCard.height, splitGeo.dpi, splitGeo.dockRightNdc());

            if (secondarySurface != null && splitGeo.supportsSplit() && splitGeo.splitSecondaryCard != null) {
                CarDisplayLayout.CardRect secCard = splitGeo.splitSecondaryCard;
                int[] secRes = createSecondaryDisplayOnDaemon(b, secCard.width, secCard.height, splitGeo.dpi, secondarySurface);
                if (secRes[0] > 0) {
                    secondaryDisplayId = secRes[0];
                    if (log != null) {
                        log.event("VDISPLAY_SECONDARY_CREATED", String.format(Locale.ROOT,
                            "displayId=%d virtual=%dx%d dpi=%d",
                            secondaryDisplayId, secCard.width, secCard.height, splitGeo.dpi));
                    }
                } else {
                    effectiveGeo = splitGeo.withSplitMode(false);
                    if (compositor != null) {
                        compositor.setSplitMode(false);
                    }
                }
            }
            activeSplitGeometry = effectiveGeo;
            SESSION_GENERATION.incrementAndGet();
            sessionMounted = true;
            mountedPrimarySurface = primarySurface;
            mountedSecondarySurface = secondarySurface;
            mountedSplitGeometry = effectiveGeo;
            mountedCompositor = compositor;
            mountedLog = log;
            lastPrimaryPackage = null;
            lastSecondaryPackage = null;
            primaryShowingHome = false;
            activeDisplayCarModeStarted = false;
            activeDisplayCarModePkg = null;

            if (log != null) {
                int[] sa = mainSafeArea;
                log.event("VDISPLAY_CREATED", String.format(Locale.ROOT,
                    "displayId=%d tier=%s virtual=%dx%d surface=%dx%d@%ddpi dockW=%d out=%dx%d dpi=%d uid=%d split=%s secId=%d scaleMode=%d hostDpiMatch=%s amapUcar=%s safe=%dx%d+%d+%d",
                    displayId, tier, primaryCard.width, primaryCard.height,
                    surfaceSpec.width, surfaceSpec.height, surfaceSpec.dpi,
                    effectiveGeo.dockWidth, effectiveGeo.outW, effectiveGeo.outH, effectiveGeo.dpi, daemonUid,
                    effectiveGeo.splitMode, secondaryDisplayId, displayScaleMode,
                    preserveHostDensity, amapUcarModeEnabled, sa[2], sa[3], sa[0], sa[1]));
                log.event("DIAG_SESSION_SNAPSHOT", String.format(Locale.ROOT,
                    "daemonProto=%d notifAccess=%s amapLink=(%s) scaleMode=%d",
                    daemonProtocolVersion,
                    CarMediaSessionTracker.isNotificationAccessEnabled(appContext),
                    AmapLinkNavTracker.getDiagnosticSummary(),
                    displayScaleMode));
            }
            probePstnCallAudioAsync(b, log);

            // Never modify global system font_scale (restores any prior daemon scale to clean phone default).
            setDaemonFontScale(b, 0f);
            if (compositor != null) {
                compositor.setPrimaryZoom(getPrimaryCardZoom());
                compositor.setNightMode(carNightMode);
            }

            // Initial UI population: single VirtualDisplay Left Navigation (Right Card is GL-rendered).
            boolean launchedPrimary = false;
            if (effectiveGeo.splitMode && AppPreferences.loadAutoLaunchSplitApps(appContext)) {
                String[] pair = CarDisplayLayout.resolveDefaultSplitPair(loadInstalledWhitelistPackages(appContext));
                if (pair[0] != null) {
                    launchedPrimary = launchPackageOnDisplayId(activeDisplayId, pair[0], log);
                }
                if (!launchedPrimary) {
                    launchedPrimary = launchCarHomeOnDisplay(log);
                }
                if (secondaryDisplayId > 0) {
                    secondaryHasAppLaunched = launchCarMediaCardOnSecondary(log);
                }
            } else {
                launchedPrimary = launchCarHomeOnDisplay(log);
                if (secondaryDisplayId > 0) {
                    secondaryHasAppLaunched = launchCarMediaCardOnSecondary(log);
                }
            }

            if (log != null) {
                log.event("VDISPLAY_HOME_LAUNCHED",
                    "displayId=" + displayId + " secId=" + secondaryDisplayId + " ok=" + launchedPrimary);
            }
        }
        warmWhitelistCacheAsync(appContext);
        notifyListeners();
        return true;
    }

    private static int[] createSecondaryDisplayOnDaemon(
            IBinder b, int width, int height, int dpi, Surface surf) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CarDisplayProtocol.DESCRIPTOR);
            data.writeInt(width);
            data.writeInt(height);
            data.writeInt(dpi);
            data.writeInt(1);
            surf.writeToParcel(data, 0);
            b.transact(CarDisplayProtocol.TX_CREATE_SECONDARY_DISPLAY, data, reply, 0);
            reply.readException();
            int secId = reply.readInt();
            reply.readString();
            return new int[] { secId };
        } catch (Throwable t) {
            return new int[] { Display.INVALID_DISPLAY };
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static boolean setDaemonFontScale(IBinder b, float scale) {
        if (b == null || !b.pingBinder()) return false;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CarDisplayProtocol.DESCRIPTOR);
            data.writeFloat(scale);
            b.transact(CarDisplayProtocol.TX_SET_FONT_SCALE, data, reply, 0);
            reply.readException();
            return reply.readInt() != 0;
        } catch (Throwable t) {
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static boolean setPrimaryDisplaySurfaceOnDaemon(IBinder b, Surface surf) {
        if (b == null || !b.pingBinder() || surf == null || !surf.isValid()) return false;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CarDisplayProtocol.DESCRIPTOR);
            data.writeInt(1);
            surf.writeToParcel(data, 0);
            b.transact(CarDisplayProtocol.TX_SET_SURFACE, data, reply, 0);
            reply.readException();
            return reply.readInt() != 0;
        } catch (Throwable t) {
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static boolean resizePrimaryDisplayOnDaemon(IBinder b, int width, int height, int dpi) {
        if (b == null || !b.pingBinder()) return false;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CarDisplayProtocol.DESCRIPTOR);
            data.writeInt(width);
            data.writeInt(height);
            data.writeInt(dpi);
            b.transact(CarDisplayProtocol.TX_RESIZE_DISPLAY, data, reply, 0);
            reply.readException();
            return reply.readInt() != 0;
        } catch (Throwable t) {
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** Toggles live between Dual-Card Split Mode and Fullscreen Mode without killing apps. */
    public static boolean toggleSplitMode(ProbeSession.Log log) {
        synchronized (SPLIT_LOCK) {
            IBinder b = daemonBinder;
            CarDisplayLayout.SplitGeometry sg = activeSplitGeometry;
            if (b == null || !b.pingBinder() || sg == null || !sg.supportsSplit()
                    || activeDisplayId <= 0) {
                return false;
            }
            boolean nextSplit = !sg.splitMode;
            CarDisplayLayout.SplitGeometry nextGeo = sg.withSplitMode(nextSplit);
            CarDisplayLayout.CardRect primaryCard = nextGeo.activePrimaryCard();
            boolean toggleNativeCar = CarDisplayLayout.shouldUseNativeCarMode(lastPrimaryPackage, amapUcarModeEnabled);
            int targetDpi = CarDisplayLayout.computeOptimalDpiForPackage(
                lastPrimaryPackage, primaryCard.width, primaryCard.height, displayScaleMode, amapUcarModeEnabled);
            int lockedDpi = activePrimarySurfaceSpec != null ? activePrimarySurfaceSpec.dpi : 0;
            DaemonRecoveryPolicy.VirtualSurfaceSpec surfaceSpec = DaemonRecoveryPolicy.computeThermalCappedSessionSurfaceSpec(
                lastPrimaryPackage, primaryCard.width, primaryCard.height, targetDpi, getHostDisplayDensityDpi(),
                displayScaleMode == CarDisplayLayout.DISPLAY_SCALE_MODE_CAR_LARGE, lockedDpi,
                preserveHostDensity, toggleNativeCar);
            if (activeCompositor != null) {
                activeCompositor.setPrimarySurfaceBufferSize(surfaceSpec.width, surfaceSpec.height);
            }
            resizePrimaryDisplayOnDaemon(b, surfaceSpec.width, surfaceSpec.height, surfaceSpec.dpi);
            activePrimarySurfaceSpec = surfaceSpec;
            activeSplitGeometry = nextGeo;
            mountedSplitGeometry = nextGeo;
            activeGeometry = new CarDisplayLayout.Geometry(
                nextGeo.outW, nextGeo.outH, nextGeo.dockWidth,
                primaryCard.width, primaryCard.height, targetDpi, nextGeo.dockRightNdc());
            if (!nextSplit) {
                lastFocusedSlot = CarDisplayLayout.SLOT_PRIMARY;
            }
            if (activeCompositor != null) {
                activeCompositor.setSplitMode(nextSplit);
            }
            if (activeDisplayCarModeStarted
                    && CarDisplayLayout.shouldUseNativeCarMode(lastPrimaryPackage, amapUcarModeEnabled)
                    && daemonProtocolVersion >= CarDisplayProtocol.PROTOCOL_VERSION_V5) {
                launchCarModeAppOnDaemon(b, activeDisplayId, lastPrimaryPackage, nextSplit, false);
            }
            if (nextSplit && secondaryDisplayId > 0 && !secondaryHasAppLaunched) {
                secondaryHasAppLaunched = launchCarMediaCardOnSecondary(log);
            }
            if (log != null) {
                log.event("VDISPLAY_SPLIT_TOGGLED",
                    "split=" + nextSplit + " primary=" + primaryCard.width + "x" + primaryCard.height
                        + " surface=" + surfaceSpec.width + "x" + surfaceSpec.height + "@" + surfaceSpec.dpi + "dpi");
            }
            MAIN.postDelayed(() -> requestVideoSyncFrame("split_toggle"), 120L);
        }
        notifyListeners();
        return true;
    }

    /** Ensures Split Mode is active and opens Left Map (plus Secondary App if a 2nd display exists). */
    public static boolean launchSplitDashboardPair(ProbeSession.Log log) {
        synchronized (SPLIT_LOCK) {
            CarDisplayLayout.SplitGeometry sg = activeSplitGeometry;
            if (sg != null && sg.supportsSplit() && !sg.splitMode) {
                toggleSplitMode(log);
            }
            String[] pair = CarDisplayLayout.resolveDefaultSplitPair(loadInstalledWhitelistPackages(appContext));
            boolean ok = false;
            if (pair[0] != null) {
                ok = launchPackageOnSlot(pair[0], CarDisplayLayout.SLOT_PRIMARY, log);
            }
            if (secondaryDisplayId > 0) {
                if (pair[1] != null) {
                    launchPackageOnSlot(pair[1], CarDisplayLayout.SLOT_SECONDARY, log);
                } else {
                    secondaryHasAppLaunched = launchCarMediaCardOnSecondary(log);
                }
            }
            return ok;
        }
    }

    /** Launches an app explicitly onto Primary Left Card or Secondary Right Card (or main VirtualDisplay when single-display). */
    public static boolean launchPackageOnSlot(String pkg, int slot, ProbeSession.Log log) {
        if (pkg == null || pkg.trim().isEmpty()) return false;
        synchronized (SPLIT_LOCK) {
            int targetDid = activeDisplayId;
            if (slot == CarDisplayLayout.SLOT_SECONDARY && secondaryDisplayId > 0) {
                CarDisplayLayout.SplitGeometry sg = activeSplitGeometry;
                if (sg != null && sg.supportsSplit() && !sg.splitMode) {
                    toggleSplitMode(log);
                }
                targetDid = secondaryDisplayId;
                lastFocusedSlot = CarDisplayLayout.SLOT_SECONDARY;
                secondaryHasAppLaunched = true;
            } else {
                lastFocusedSlot = CarDisplayLayout.SLOT_PRIMARY;
            }
            if (activeCompositor != null) {
                activeCompositor.invalidateDock();
            }
            return launchPackageOnDisplayId(targetDid, pkg, log);
        }
    }

    public static boolean launchCarMediaCardOnSecondary(ProbeSession.Log log) {
        int secId = secondaryDisplayId;
        if (secId <= 0) return false;
        Context ctx = appContext;
        String pkg = ctx != null ? ctx.getPackageName() : "dev.carbridge.probe";
        boolean ok = launchActivityOnDisplayId(secId, pkg, CarPlayMediaCardActivity.class.getName(), false, log);
        if (ok) {
            secondaryHasAppLaunched = true;
        }
        return ok;
    }

    public static boolean setPhysicalScreenOff(boolean off) {
        if (!off && !physicalScreenOffCached) {
            return true;
        }
        boolean prevCached = physicalScreenOffCached;
        boolean ok = transactBoolean(CarDisplayProtocol.TX_SET_PHYSICAL_SCREEN_POWER, off ? 0 : 1, true);
        if (off) {
            if (ok) physicalScreenOffCached = true;
        } else {
            physicalScreenOffCached = false;
        }
        if (prevCached != physicalScreenOffCached) {
            if (activeCompositor != null) {
                activeCompositor.invalidateMediaCard();
            }
            notifyListeners();
        }
        return ok;
    }

    public static boolean wakeUpDevice() {
        return transactBoolean(CarDisplayProtocol.TX_WAKE_UP_DEVICE, 0, false);
    }

    public static boolean setHeadlessWakeLock(boolean enable) {
        if (daemonProtocolVersion < CarDisplayProtocol.PROTOCOL_VERSION_V3) return false;
        return transactBoolean(CarDisplayProtocol.TX_SET_HEADLESS_WAKE_LOCK, enable ? 1 : 0, true);
    }

    public static int getLastSleepReason() {
        if (daemonProtocolVersion < CarDisplayProtocol.PROTOCOL_VERSION_V3) {
            return dev.carbridge.probe.domain.HeadlessScreenState.SLEEP_REASON_UNKNOWN;
        }
        return transactInt(CarDisplayProtocol.TX_GET_LAST_SLEEP_REASON,
            dev.carbridge.probe.domain.HeadlessScreenState.SLEEP_REASON_UNKNOWN);
    }

    public static int wakeUpVirtualDisplay() {
        if (daemonProtocolVersion >= CarDisplayProtocol.PROTOCOL_VERSION_V3) {
            int mode = transactInt(CarDisplayProtocol.TX_WAKE_UP_VIRTUAL_DISPLAY,
                CarDisplayProtocol.WAKE_MODE_FAILED);
            if (mode != CarDisplayProtocol.WAKE_MODE_FAILED) {
                if (mode == CarDisplayProtocol.WAKE_MODE_SHARED_GROUP0) {
                    physicalScreenOffCached = true;
                }
                return mode;
            }
        }
        setPhysicalScreenOff(true);
        return wakeUpDevice() ? CarDisplayProtocol.WAKE_MODE_SHARED_GROUP0 : CarDisplayProtocol.WAKE_MODE_FAILED;
    }

    private static int transactInt(int txCode, int fallback) {
        IBinder b = daemonBinder;
        if (b == null || !b.pingBinder()) return fallback;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CarDisplayProtocol.DESCRIPTOR);
            b.transact(txCode, data, reply, 0);
            reply.readException();
            return reply.readInt();
        } catch (Throwable t) {
            return fallback;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** Grants {@code WRITE_SECURE_SETTINGS} to CarBridge itself via UID 2000 daemon. */
    public static boolean grantWriteSecureSettings() {
        return transactBoolean(CarDisplayProtocol.TX_GRANT_WRITE_SECURE_SETTINGS, 0, false);
    }

    /** Grants {@code android:mock_location} appop to CarBridge via UID 2000 daemon (opt-in GNSS Phase B). */
    public static boolean grantMockLocation() {
        if (daemonProtocolVersion < CarDisplayProtocol.PROTOCOL_VERSION_V7) {
            return false;
        }
        return transactBoolean(CarDisplayProtocol.TX_GRANT_MOCK_LOCATION, 0, false);
    }

    public static final class OneClickGrantResult {
        public final boolean supported;
        public final int mask;
        public final boolean writeSecureOk;
        public final boolean runtimePermsOk;
        public final boolean batteryOk;
        public final boolean notificationListenerOk;
        public final boolean accessibilityOk;
        public final String detectedBtMac;

        public OneClickGrantResult(boolean supported, int mask, String detectedBtMac) {
            this.supported = supported;
            this.mask = mask;
            this.writeSecureOk = (mask & (1 << 0)) != 0;
            this.runtimePermsOk = (mask & (1 << 1)) != 0;
            this.batteryOk = (mask & (1 << 2)) != 0;
            this.notificationListenerOk = (mask & (1 << 3)) != 0;
            this.accessibilityOk = (mask & (1 << 4)) != 0;
            this.detectedBtMac = detectedBtMac != null ? detectedBtMac : "";
        }

        public int grantedCount() {
            int c = 0;
            if (writeSecureOk) c++;
            if (runtimePermsOk) c++;
            if (batteryOk) c++;
            if (notificationListenerOk) c++;
            if (accessibilityOk) c++;
            return c;
        }
    }

    public static boolean supportsOneClickGrant() {
        return isDaemonConnected()
            && daemonProtocolVersion >= CarDisplayProtocol.PROTOCOL_VERSION_ONE_CLICK_GRANT;
    }

    public static String fetchLocalBtMacBlocking() {
        IBinder b = daemonBinder;
        if (b == null || !b.pingBinder()
                || daemonProtocolVersion < CarDisplayProtocol.PROTOCOL_VERSION_ONE_CLICK_GRANT) {
            return "";
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CarDisplayProtocol.DESCRIPTOR);
            b.transact(CarDisplayProtocol.TX_GET_LOCAL_BT_MAC, data, reply, 0);
            reply.readException();
            String mac = reply.readString();
            return mac != null ? mac.trim() : "";
        } catch (Throwable t) {
            return "";
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    public static OneClickGrantResult grantAllAppPermissionsAndDetectMacBlocking(Context ctx) {
        IBinder b = daemonBinder;
        if (b == null || !b.pingBinder()
                || daemonProtocolVersion < CarDisplayProtocol.PROTOCOL_VERSION_ONE_CLICK_GRANT) {
            return new OneClickGrantResult(false, 0, "");
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CarDisplayProtocol.DESCRIPTOR);
            b.transact(CarDisplayProtocol.TX_GRANT_ALL_APP_PERMS, data, reply, 0);
            reply.readException();
            int mask = reply.readInt();
            String mac = reply.readString();
            if (mac == null) mac = "";
            mac = mac.trim();
            Context target = ctx != null ? ctx.getApplicationContext() : appContext;
            if (target != null && !mac.isEmpty()
                    && AppPreferences.loadControllerBtMac(target).trim().isEmpty()) {
                AppPreferences.saveAutoDetectedControllerBtMac(target, mac);
            }
            return new OneClickGrantResult(true, mask, mac);
        } catch (Throwable t) {
            return new OneClickGrantResult(false, 0, "");
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    public static void grantAllAppPermissionsAndDetectMacAsync(
            Context ctx, Consumer<OneClickGrantResult> onComplete) {
        final Context target = ctx != null ? ctx.getApplicationContext() : appContext;
        HID_ACTION_EXECUTOR.execute(() -> {
            OneClickGrantResult res = grantAllAppPermissionsAndDetectMacBlocking(target);
            notifyListeners();
            if (onComplete != null) {
                MAIN.post(() -> onComplete.accept(res));
            }
        });
    }

    /** Triggers the UID 2000 read-only PSTN call audio capability probe against the active daemon. */
    /** Holds daemon-side UID 2000 PSTN downlink/uplink PCM pipe descriptors. */
    public static final class PstnCallAudioSession {
        public final boolean dlOk;
        public final boolean ulOk;
        public final ParcelFileDescriptor dlReadPfd;
        public final ParcelFileDescriptor ulWritePfd;
        public final String detail;

        public PstnCallAudioSession(
                boolean dlOk,
                boolean ulOk,
                ParcelFileDescriptor dlReadPfd,
                ParcelFileDescriptor ulWritePfd,
                String detail) {
            this.dlOk = dlOk;
            this.ulOk = ulOk;
            this.dlReadPfd = dlReadPfd;
            this.ulWritePfd = ulWritePfd;
            this.detail = detail != null ? detail : "";
        }

        public void close() {
            if (dlReadPfd != null) {
                try { dlReadPfd.close(); } catch (Throwable ignored) {}
            }
            if (ulWritePfd != null) {
                try { ulWritePfd.close(); } catch (Throwable ignored) {}
            }
        }
    }

    /** Opens UID 2000 PSTN downlink/uplink audio pipes on a v9+ daemon. */
    public static PstnCallAudioSession startPstnCallAudio(int sampleRate, ProbeSession.Log log) {
        IBinder b = daemonBinder;
        if (b == null || !b.pingBinder()
                || daemonProtocolVersion < CarDisplayProtocol.PROTOCOL_VERSION_TELEPHONY_IPC) {
            return new PstnCallAudioSession(false, false, null, null,
                "daemon_proto=" + daemonProtocolVersion);
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CarDisplayProtocol.DESCRIPTOR);
            data.writeInt(sampleRate);
            b.transact(CarDisplayProtocol.TX_START_PSTN_CALL_AUDIO, data, reply, 0);
            reply.readException();
            boolean dlOk = reply.readInt() != 0;
            boolean ulOk = reply.readInt() != 0;
            String detail = reply.readString();
            ParcelFileDescriptor dlPfd = reply.readInt() != 0
                ? ParcelFileDescriptor.CREATOR.createFromParcel(reply) : null;
            ParcelFileDescriptor ulPfd = reply.readInt() != 0
                ? ParcelFileDescriptor.CREATOR.createFromParcel(reply) : null;
            if (log != null) {
                log.event("TELEPHONY_PSTN_PIPE_RESULT",
                    "dlOk=" + dlOk + " ulOk=" + ulOk + " " + (detail != null ? detail : ""));
            }
            return new PstnCallAudioSession(dlOk, ulOk, dlPfd, ulPfd, detail);
        } catch (Throwable t) {
            return new PstnCallAudioSession(false, false, null, null,
                "ipcErr=" + t.getClass().getSimpleName());
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** Closes any active daemon PSTN call audio pipes. */
    public static void stopPstnCallAudio() {
        IBinder b = daemonBinder;
        if (b == null || !b.pingBinder()
                || daemonProtocolVersion < CarDisplayProtocol.PROTOCOL_VERSION_TELEPHONY_IPC) {
            return;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CarDisplayProtocol.DESCRIPTOR);
            b.transact(CarDisplayProtocol.TX_STOP_PSTN_CALL_AUDIO, data, reply, 0);
            reply.readException();
        } catch (Throwable ignored) {
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** Configures daemon-side Android 17+ WeChat VoIP duplex redirection on a v25+ daemon. */
    public static boolean configureVoipCallBridge(
            boolean enabled, int sampleRateHz, ProbeSession.Log log) {
        IBinder b = daemonBinder;
        if (b == null || !b.pingBinder()
                || daemonProtocolVersion < CarDisplayProtocol.PROTOCOL_VERSION_VOIP_CALL_BRIDGE) {
            return false;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CarDisplayProtocol.DESCRIPTOR);
            data.writeInt(enabled ? 1 : 0);
            data.writeInt(sampleRateHz);
            b.transact(CarDisplayProtocol.TX_CONFIGURE_VOIP_CALL_BRIDGE, data, reply, 0);
            reply.readException();
            boolean active = reply.readInt() != 0;
            String status = reply.readString();
            if (log != null) {
                log.event("VOIP_CALL_BRIDGE_CONFIG",
                    "enabled=" + enabled + " active=" + active
                        + " rate=" + sampleRateHz
                        + " status=" + (status != null ? status : ""));
            }
            return active;
        } catch (Throwable t) {
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** Sends WeChat call notification hints asynchronously so NotificationListener never blocks. */
    public static void setWechatCallHintAsync(final boolean incoming, final boolean ongoing) {
        VOIP_HINT_EXEC.execute(() -> {
            IBinder b = daemonBinder;
            if (b == null || !b.pingBinder()
                    || daemonProtocolVersion < CarDisplayProtocol.PROTOCOL_VERSION_VOIP_CALL_BRIDGE) {
                return;
            }
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(CarDisplayProtocol.DESCRIPTOR);
                data.writeInt(incoming ? 1 : 0);
                data.writeInt(ongoing ? 1 : 0);
                b.transact(CarDisplayProtocol.TX_SET_WECHAT_CALL_HINT, data, reply, 0);
                reply.readException();
            } catch (Throwable ignored) {
            } finally {
                reply.recycle();
                data.recycle();
            }
        });
    }

    /** Queries whether the daemon has matched a full-duplex WeChat VoIP route ready to attach. */
    public static boolean queryVoipCallAudioReady(StringBuilder statusOut) {
        IBinder b = daemonBinder;
        if (b == null || !b.pingBinder()
                || daemonProtocolVersion < CarDisplayProtocol.PROTOCOL_VERSION_VOIP_CALL_BRIDGE) {
            if (statusOut != null) {
                statusOut.append("daemon_proto=").append(daemonProtocolVersion);
            }
            return false;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CarDisplayProtocol.DESCRIPTOR);
            b.transact(CarDisplayProtocol.TX_QUERY_VOIP_CALL_AUDIO_READY, data, reply, 0);
            reply.readException();
            boolean ready = reply.readInt() != 0;
            int activeRate = reply.readInt();
            String status = reply.readString();
            if (statusOut != null) {
                statusOut.append(status != null ? status : "")
                    .append(" activeRate=").append(activeRate);
            }
            return ready;
        } catch (Throwable t) {
            if (statusOut != null) {
                statusOut.append("ipcErr=").append(t.getClass().getSimpleName());
            }
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** Attaches full-duplex WeChat VoIP PCM pipes on a v25+ daemon. */
    public static PstnCallAudioSession attachVoipCallAudio(int sampleRateHz, ProbeSession.Log log) {
        IBinder b = daemonBinder;
        if (b == null || !b.pingBinder()
                || daemonProtocolVersion < CarDisplayProtocol.PROTOCOL_VERSION_VOIP_CALL_BRIDGE) {
            return new PstnCallAudioSession(false, false, null, null,
                "daemon_proto=" + daemonProtocolVersion);
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CarDisplayProtocol.DESCRIPTOR);
            data.writeInt(sampleRateHz);
            b.transact(CarDisplayProtocol.TX_ATTACH_VOIP_CALL_AUDIO, data, reply, 0);
            reply.readException();
            boolean dlOk = reply.readInt() != 0;
            boolean ulOk = reply.readInt() != 0;
            String detail = reply.readString();
            ParcelFileDescriptor dlPfd = reply.readInt() != 0
                ? ParcelFileDescriptor.CREATOR.createFromParcel(reply) : null;
            ParcelFileDescriptor ulPfd = reply.readInt() != 0
                ? ParcelFileDescriptor.CREATOR.createFromParcel(reply) : null;
            if (log != null) {
                log.event("TELEPHONY_VOIP_PIPE_RESULT",
                    "dlOk=" + dlOk + " ulOk=" + ulOk + " " + (detail != null ? detail : ""));
            }
            return new PstnCallAudioSession(dlOk, ulOk, dlPfd, ulPfd, detail);
        } catch (Throwable t) {
            return new PstnCallAudioSession(false, false, null, null,
                "ipcErr=" + t.getClass().getSimpleName());
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** Stops any active or armed daemon WeChat VoIP duplex redirection session. */
    public static void stopVoipCallAudio() {
        IBinder b = daemonBinder;
        if (b == null || !b.pingBinder()
                || daemonProtocolVersion < CarDisplayProtocol.PROTOCOL_VERSION_VOIP_CALL_BRIDGE) {
            return;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CarDisplayProtocol.DESCRIPTOR);
            b.transact(CarDisplayProtocol.TX_STOP_VOIP_CALL_AUDIO, data, reply, 0);
            reply.readException();
        } catch (Throwable ignored) {
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    public static void probePstnCallAudioNow(ProbeSession.Log log) {
        IBinder b = daemonBinder;
        if (b != null) {
            probePstnCallAudioAsync(b, log);
        } else if (log != null) {
            log.event("PSTN_CALL_AUDIO_PROBE", "daemon=offline");
        }
    }

    private static boolean transactBoolean(int txCode, int arg, boolean hasArg) {
        IBinder b = daemonBinder;
        if (b == null || !b.pingBinder()) return false;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CarDisplayProtocol.DESCRIPTOR);
            if (hasArg) {
                data.writeInt(arg);
            }
            b.transact(txCode, data, reply, 0);
            reply.readException();
            return reply.readInt() != 0;
        } catch (Throwable t) {
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /**
     * Pauses active phone media sessions once per disconnect (3000ms debounce) before
     * {@code REMOTE_SUBMIX} capture stops and phone speaker volume is restored.
     */
    public static void pauseActiveMediaForDisconnect(ProbeSession.Log log) {
        Context ctx = appContext;
        if (ctx == null) return;
        long now = SystemClock.elapsedRealtime();
        synchronized (AUDIO_VOL_LOCK) {
            if (lastDisconnectPauseMs > 0L && (now - lastDisconnectPauseMs) < 3000L) {
                return;
            }
            lastDisconnectPauseMs = now;
        }
        String paused = CarMediaSessionTracker.pauseAllPlaying(ctx);
        if (paused != null && !paused.isEmpty()) {
            ProbeSession.Log effLog = log != null ? log : mountedLog;
            if (effLog != null) {
                effLog.event("MEDIA_PAUSED_ON_DISCONNECT", paused);
            }
        }
        waitForMusicInactive(ctx, 180L, 25L);
    }

    private static void waitForMusicInactive(Context ctx, long maxWaitMs, long stepMs) {
        if (ctx == null || maxWaitMs <= 0L) return;
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            long deadline = SystemClock.elapsedRealtime() + maxWaitMs;
            while (am.isMusicActive() && SystemClock.elapsedRealtime() < deadline) {
                try {
                    Thread.sleep(stepMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Releases the active CarPlay virtual display only if its session generation still matches
     * {@code expectedGeneration}, preventing an outgoing encoder instance from tearing down a
     * replacement display created immediately before {@code old.release()}.
     */
    public static boolean detachAndReleaseIfGeneration(int expectedGeneration, ProbeSession.Log log) {
        int currentGen = SESSION_GENERATION.get();
        if (expectedGeneration > 0 && currentGen != expectedGeneration) {
            if (log != null) {
                log.event("VDISPLAY_DETACH_SKIPPED_STALE",
                    "expectedGen=" + expectedGeneration + " currentGen=" + currentGen);
            }
            return false;
        }
        detachAndRelease(log);
        return true;
    }

    public static void detachAndRelease(ProbeSession.Log log) {
        boolean hadActiveMediaRoute = sessionMounted || activeDisplayId > 0 || audioVolumeLocked;
        SESSION_GENERATION.incrementAndGet();
        sessionMounted = false;
        if (hadActiveMediaRoute) {
            pauseActiveMediaForDisconnect(log);
            silenceNonSessionAudioOnDisconnect(appContext);
            waitForMusicInactive(appContext, 120L, 25L);
        }
        stopExclusiveAudioCapture();
        restoreCarPlayVolume(log);
        setHeadlessWakeLock(false);
        setPhysicalScreenOff(false);
        resetInputState();
        MAP_LOCK_RECOVERY.reset();
        lastAmapNavAutoPullMs = 0L;
        mainSafeArea = new int[] { 0, 0, 0, 0 };
        int prevId = activeDisplayId;
        int prevSecId = secondaryDisplayId;
        synchronized (SPLIT_LOCK) {
            activeDisplayId = Display.INVALID_DISPLAY;
            secondaryDisplayId = Display.INVALID_DISPLAY;
            activeGeometry = null;
            activeSplitGeometry = null;
            activePrimarySurfaceSpec = null;
            activeCompositor = null;
            mountedPrimarySurface = null;
            mountedSecondarySurface = null;
            mountedSplitGeometry = null;
            mountedCompositor = null;
            mountedLog = null;
            lastPrimaryPackage = null;
            lastSecondaryPackage = null;
            primaryShowingHome = false;
            activeDisplayCarModeStarted = false;
            activeDisplayCarModePkg = null;
            lastFocusedSlot = CarDisplayLayout.SLOT_PRIMARY;
            secondaryHasAppLaunched = false;
        }
        IBinder b = daemonBinder;
        if (b != null && b.pingBinder()) {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(CarDisplayProtocol.DESCRIPTOR);
                b.transact(CarDisplayProtocol.TX_RELEASE_DISPLAY, data, reply, 0);
                reply.readException();
            } catch (Throwable ignored) {
            } finally {
                reply.recycle();
                data.recycle();
            }
        }
        if (prevId > 0 && log != null) {
            log.event("VDISPLAY_RELEASED", "displayId=" + prevId + " secDisplayId=" + prevSecId);
        }
        notifyListeners();
    }

    /**
     * Dispatches a global media transport KeyEvent via the UID-2000 {@link CarDisplayDaemon}
     * ({@code InputManager.injectInputEvent}), so Android routes it as a system hardware media key
     * ({@code asSystem=true}) accepted by strict AndroidX Media3 sessions such as Apple Music.
     */
    public static boolean dispatchSystemMediaKey(int keyCode) {
        if (keyCode <= 0) return false;
        IBinder b = daemonBinder;
        if (b == null || !b.pingBinder()) return false;
        boolean okDown = sendKeyLocked(b, 0, KeyEvent.ACTION_DOWN, keyCode);
        boolean okUp = sendKeyLocked(b, 0, KeyEvent.ACTION_UP, keyCode);
        return okDown && okUp;
    }

    /** Injects a Back KeyEvent onto the active CarPlay virtual display (used by Phone Remote). */
    public static boolean dispatchVirtualBackKey() {
        IBinder b = daemonBinder;
        if (b == null || !b.pingBinder()) return false;
        boolean okDown = sendKeyLocked(b, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK);
        boolean okUp = sendKeyLocked(b, 0, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK);
        return okDown && okUp;
    }

    /** Dispatches universal media transport KeyEvents (Play/Pause/Next/Previous). */
    public static void dispatchMediaKey(int keyCode) {
        Context ctx = appContext;
        if (ctx == null) return;
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            long now = SystemClock.uptimeMillis();
            am.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0));
            am.dispatchMediaKeyEvent(new KeyEvent(now, now + 10L, KeyEvent.ACTION_UP, keyCode, 0));
        } catch (Throwable ignored) {}
    }

    /**
     * Captures the phone's current {@code STREAM_MUSIC} volume BEFORE {@code REMOTE_SUBMIX} opens
     * (because opening {@code REMOTE_SUBMIX} immediately switches Android's active audio route to
     * {@code DEVICE_OUT_REMOTE_SUBMIX} which defaults to max volume 15/15).
     */
    @SuppressWarnings("deprecation")
    public static void snapshotPreCarPlayVolume(ProbeSession.Log log) {
        Context ctx = appContext;
        if (ctx == null) return;
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            int saved;
            synchronized (AUDIO_VOL_LOCK) {
                saved = DaemonRecoveryPolicy.resolvePreSubmixVolumeCapture(
                    audioVolumeLocked, savedMusicVolume, cur, max);
                if (saved >= 0 && !audioVolumeLocked) {
                    savedMusicVolume = saved;
                    audioVolumeLocked = true;
                }
            }
            if (saved >= 0) {
                boolean btA2dpOn = false;
                try { btA2dpOn = am.isBluetoothA2dpOn(); } catch (Throwable ignored) {}
                ProbeSession.Log effLog = log != null ? log : mountedLog;
                if (effLog != null) {
                    effLog.event("AUDIO_PRE_SUBMIX_VOLUME_SAVED",
                        "saved=" + saved + " max=" + max + " btA2dpOn=" + btA2dpOn);
                }
            }
        } catch (Throwable ignored) {}
    }

    /** Clears an unused pre-CarPlay volume snapshot if {@code REMOTE_SUBMIX} failed to open. */
    public static void clearPreCarPlayVolumeSnapshot() {
        synchronized (AUDIO_VOL_LOCK) {
            audioVolumeLocked = false;
            savedMusicVolume = -1;
        }
    }

    private static boolean isRemoteSubmixOutputActive(AudioManager am) {
        if (am == null) return false;
        try {
            AudioDeviceInfo[] outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
            if (outputs != null) {
                for (AudioDeviceInfo dev : outputs) {
                    if (dev != null && dev.getType() == AudioDeviceInfo.TYPE_REMOTE_SUBMIX) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static void silenceNonSessionAudioOnDisconnect(Context ctx) {
        if (ctx == null) return;
        final int disconnectGen = SESSION_GENERATION.get();
        try {
            final AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            // CRITICAL: Use permanent AUDIOFOCUS_GAIN (delivers AUDIOFOCUS_LOSS) rather than
            // AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE (delivers AUDIOFOCUS_LOSS_TRANSIENT), because
            // AndroidX Media3 apps like Apple Music automatically RESUME playback as soon as a
            // transient focus request is abandoned!
            final AudioFocusRequest req = new AudioFocusRequest.Builder(
                    AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build())
                .setOnAudioFocusChangeListener(change -> {})
                .build();
            int res = am.requestAudioFocus(req);
            if (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                MAIN.postDelayed(() -> {
                    try {
                        am.abandonAudioFocusRequest(req);
                    } catch (Throwable ignored) {}
                }, 1500L);
            }
            // Post-disconnect verification guard: if any player (e.g. Apple Music) is still active
            // 450ms after disconnect and no replacement CarPlay session started, fire an idempotent
            // system KEYCODE_MEDIA_PAUSE (never toggles paused playback back on).
            MAIN.postDelayed(() -> {
                if (sessionMounted || SESSION_GENERATION.get() != disconnectGen) {
                    return;
                }
                try {
                    if (am.isMusicActive()) {
                        if (!dispatchSystemMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)) {
                            dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE);
                        }
                    }
                } catch (Throwable ignored) {}
            }, 450L);
        } catch (Throwable ignored) {}
    }

    /**
     * Locks Android {@code STREAM_MUSIC} to full-scale digital output (100%) while exclusive
     * {@code REMOTE_SUBMIX} CarPlay Wi-Fi audio is streaming (phone speaker is muted), so cabin
     * loudness is controlled solely by the head-unit volume knob. Original volume is restored on stop.
     */
    @SuppressWarnings("deprecation")
    public static void lockFullScaleCarPlayVolume(ProbeSession.Log log) {
        Context ctx = appContext;
        if (ctx == null) return;
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            if (max <= 0) return;
            int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            boolean submixActive = isRemoteSubmixOutputActive(am);
            if (!DaemonRecoveryPolicy.shouldLockFullScaleVolume(sessionMounted, submixActive)) {
                ProbeSession.Log effLog = log != null ? log : mountedLog;
                if (effLog != null) {
                    effLog.event("AUDIO_FULL_SCALE_SKIPPED",
                        "mounted=" + sessionMounted + " submix=" + submixActive + " cur=" + cur);
                }
                return;
            }
            int prevSaved;
            synchronized (AUDIO_VOL_LOCK) {
                prevSaved = DaemonRecoveryPolicy.resolvePreSubmixVolumeCapture(
                    audioVolumeLocked, savedMusicVolume, cur, max);
                if (prevSaved >= 0 && !audioVolumeLocked) {
                    savedMusicVolume = prevSaved;
                    audioVolumeLocked = true;
                }
            }
            boolean wasMuted = false;
            try { wasMuted = am.isStreamMute(AudioManager.STREAM_MUSIC); } catch (Throwable ignored) {}
            if (wasMuted) {
                try { am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0); } catch (Throwable ignored) {}
            }
            if (cur != max || wasMuted) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, max, 0);
            }
            int after = cur;
            boolean afterMuted = false;
            try { after = am.getStreamVolume(AudioManager.STREAM_MUSIC); } catch (Throwable ignored) {}
            try { afterMuted = am.isStreamMute(AudioManager.STREAM_MUSIC); } catch (Throwable ignored) {}
            if (after != max || afterMuted) {
                try { am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0); } catch (Throwable ignored) {}
                try { am.setStreamVolume(AudioManager.STREAM_MUSIC, max, 0); } catch (Throwable ignored) {}
                try { after = am.getStreamVolume(AudioManager.STREAM_MUSIC); } catch (Throwable ignored) {}
                try { afterMuted = am.isStreamMute(AudioManager.STREAM_MUSIC); } catch (Throwable ignored) {}
            }
            boolean btA2dpOn = false;
            try { btA2dpOn = am.isBluetoothA2dpOn(); } catch (Throwable ignored) {}
            ProbeSession.Log effLog = log != null ? log : mountedLog;
            if (effLog != null) {
                effLog.event("AUDIO_FULL_SCALE_VOLUME_LOCKED",
                    "prev=" + prevSaved + " submixCur=" + after + " before=" + cur
                        + " muted=" + wasMuted + "->" + afterMuted
                        + " max=" + max + " btA2dpOn=" + btA2dpOn);
            }
        } catch (Throwable ignored) {}
    }

    /** Returns true if media playback was active right before a telephony handoff paused audio. */
    public static boolean wasMediaPlayingRecentlyForTelephony() {
        return CarMediaSessionTracker.isCurrentlyPlaying(appContext)
            || CarMediaSessionTracker.wasRecentlyPlaying(25_000L);
    }

    /** Schedules a bounded post-call media resume check once {@code type=102} audio is re-established. */
    public static void scheduleResumeMediaAfterTelephony(ProbeSession.Log log) {
        final Context ctx = appContext;
        if (ctx == null) return;
        final ProbeSession.Log effLog = log != null ? log : mountedLog;
        MAIN.postDelayed(() -> HID_ACTION_EXECUTOR.execute(() -> {
            if (!sessionMounted) return;
            try {
                AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
                if (am != null && am.getMode() != AudioManager.MODE_NORMAL) {
                    if (effLog != null) {
                        effLog.event("AUDIO_MEDIA_RESUME_AFTER_TELEPHONY",
                            "status=skipped_call_mode mode=" + am.getMode());
                    }
                    return;
                }
            } catch (Throwable ignored) {}
            if (CarMediaSessionTracker.isCurrentlyPlaying(ctx)) {
                if (effLog != null) {
                    effLog.event("AUDIO_MEDIA_RESUME_AFTER_TELEPHONY", "status=already_playing");
                }
                return;
            }
            String route = CarMediaSessionTracker.autoResumePlayback(ctx);
            if (effLog != null) {
                effLog.event("AUDIO_MEDIA_RESUME_AFTER_TELEPHONY", "status=dispatched route=" + route);
            }
        }), 900L);
    }

    /** Restores the user's pre-CarPlay {@code STREAM_MUSIC} volume after audio route settles back to speaker. */
    public static void restoreCarPlayVolume(ProbeSession.Log log) {
        final int target;
        synchronized (AUDIO_VOL_LOCK) {
            if (!audioVolumeLocked) return;
            target = savedMusicVolume;
            audioVolumeLocked = false;
            savedMusicVolume = -1;
        }
        final Context ctx = appContext;
        if (ctx == null || target < 0) return;
        final AudioManager am;
        final int max;
        try {
            am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            if (max <= 0) return;
        } catch (Throwable ignored) {
            return;
        }
        final int clamped = Math.max(0, Math.min(max, target));
        final ProbeSession.Log effLog = log != null ? log : mountedLog;
        HID_ACTION_EXECUTOR.execute(() -> {
            try {
                Thread.sleep(DaemonRecoveryPolicy.AUDIO_ROUTE_SETTLE_DELAY_MS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            synchronized (AUDIO_VOL_LOCK) {
                if (audioVolumeLocked) return;
            }
            try {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, clamped, 0);
                int actual = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                if (effLog != null) {
                    effLog.event("AUDIO_VOLUME_RESTORED",
                        "target=" + clamped + " actual=" + actual + " max=" + max);
                }
            } catch (Throwable ignored) {}
        });
        MAIN.postDelayed(() -> {
            synchronized (AUDIO_VOL_LOCK) {
                if (audioVolumeLocked) return;
            }
            if (sessionMounted) return;
            try {
                if (am.getStreamVolume(AudioManager.STREAM_MUSIC) != clamped) {
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, clamped, 0);
                }
            } catch (Throwable ignored) {}
        }, DaemonRecoveryPolicy.AUDIO_VOLUME_REVERIFY_DELAY_MS);
        MAIN.postDelayed(() -> {
            synchronized (AUDIO_VOL_LOCK) {
                if (audioVolumeLocked) return;
            }
            if (sessionMounted) return;
            try {
                if (am.getStreamVolume(AudioManager.STREAM_MUSIC) != clamped) {
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, clamped, 0);
                }
            } catch (Throwable ignored) {}
        }, DaemonRecoveryPolicy.AUDIO_VOLUME_LATE_REVERIFY_DELAY_MS);
    }

    /** Dispatches an iAP2 {@code 0x6802} steering-wheel Consumer media action off the RTSP thread. */
    public static void dispatchConsumerAction(final Iap2MediaHidHelper.ConsumerAction action) {
        if (action == null) return;
        final Context ctx = appContext;
        if (ctx == null) return;
        HID_ACTION_EXECUTOR.execute(() -> {
            try {
                switch (action) {
                    case NEXT_TRACK:
                        CarMediaSessionTracker.skipNext(ctx);
                        break;
                    case PREV_TRACK:
                        CarMediaSessionTracker.skipPrevious(ctx);
                        break;
                    case PLAY_PAUSE:
                        CarMediaSessionTracker.playPause(ctx);
                        break;
                    case PLAY:
                        CarMediaSessionTracker.play(ctx);
                        break;
                    case PAUSE:
                        CarMediaSessionTracker.pause(ctx);
                        break;
                    case MUTE:
                        dispatchMediaKey(KeyEvent.KEYCODE_VOLUME_MUTE);
                        break;
                    case VOLUME_UP:
                    case VOLUME_DOWN:
                        // When CarPlay exclusive audio locks phone STREAM_MUSIC to full-scale 0dB,
                        // cabin volume is controlled directly by the head-unit amplifier.
                        break;
                    case VOICE_ASSIST:
                        dispatchVoiceAssist(2);
                        break;
                    default:
                        break;
                }
                logSessionEvent("IAP2_CONSUMER_KEY_DISPATCHED", "action=" + action.name());
            } catch (Throwable ignored) {}
        });
    }

    /** Triggers the phone voice assistant from steering-wheel HID 0xCF or AirPlay requestSiri. */
    public static void dispatchVoiceAssist(int siriAction) {
        final Context ctx = appContext;
        if (ctx == null) return;
        long nowMs = SystemClock.elapsedRealtime();
        if (nowMs - lastVoiceAssistDispatchMs < 1500L) {
            return;
        }
        lastVoiceAssistDispatchMs = nowMs;
        HID_ACTION_EXECUTOR.execute(() -> {
            boolean sent = false;
            try {
                if (isDaemonConnected()) {
                    sent = dispatchSystemMediaKey(KeyEvent.KEYCODE_VOICE_ASSIST);
                }
                if (!sent) {
                    Intent voiceIntent = new Intent(Intent.ACTION_VOICE_COMMAND);
                    voiceIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(voiceIntent);
                    sent = true;
                }
            } catch (Throwable ignored) {}
            logSessionEvent("CARPLAY_VOICE_ASSIST_TRIGGERED",
                "siriAction=" + siriAction + " sent=" + sent);
        });
    }

    /** Returns Now Playing metadata plus per-track cached JPEG artwork for iAP2 {@code 0x5001}. */
    public static Iap2MediaHidHelper.NowPlayingInfo queryCurrentNowPlayingInfo() {
        Context ctx = appContext;
        if (ctx == null) return null;
        try {
            CarMediaSessionTracker.NowPlayingSnapshot snap =
                CarMediaSessionTracker.queryNowPlayingWithCachedArtwork(ctx);
            if (snap == null || !snap.hasSession) {
                return Iap2MediaHidHelper.NowPlayingInfo.stopped();
            }
            byte[] artJpeg = CarMediaSessionTracker.getCachedArtworkJpegForTrack(snap.trackKey);
            return new Iap2MediaHidHelper.NowPlayingInfo(
                true, snap.isPlaying, snap.title, snap.artist, snap.album,
                snap.appLabel, snap.packageName, snap.durationMs, snap.positionMs, artJpeg);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Reads current phone battery percentage [0..100] with 30s cache, or -1 if unavailable. */
    public static int getPhoneBatteryPercent() {
        long nowMs = SystemClock.elapsedRealtime();
        int cached = cachedBatteryPct;
        long lastRead = cachedBatteryReadMs;
        if (lastRead > 0L && (nowMs - lastRead) < IPC_CACHE_TTL_MS) {
            return cached;
        }
        Context ctx = appContext;
        if (ctx == null) return cached;
        try {
            BatteryManager bm = (BatteryManager) ctx.getSystemService(Context.BATTERY_SERVICE);
            if (bm == null) return cached;
            int cap = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
            if (cap >= 0 && cap <= 100) {
                cachedBatteryPct = cap;
                cachedBatteryReadMs = nowMs;
                return cap;
            }
        } catch (Throwable ignored) {}
        return cached;
    }

    private static volatile String lastDaemonCommPolicyStatus = "unknown";

    public static String getLastDaemonCommPolicyStatus() {
        return lastDaemonCommPolicyStatus;
    }

    /** Starts exclusive UID 2000 {@code REMOTE_SUBMIX} audio capture returning the PCM read pipe. */
    public static ParcelFileDescriptor startExclusiveAudioCapture(
            int sampleRate,
            int channels,
            ProbeSession.Log log) {
        IBinder b = daemonBinder;
        if (b == null || !b.pingBinder()) return null;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CarDisplayProtocol.DESCRIPTOR);
            data.writeInt(sampleRate);
            data.writeInt(channels);
            b.transact(CarDisplayProtocol.TX_START_AUDIO_CAPTURE, data, reply, 0);
            reply.readException();
            int hasPfd = reply.readInt();
            if (hasPfd == 0) {
                String commStatus = reply.dataAvail() > 0 ? reply.readString() : "legacy";
                lastDaemonCommPolicyStatus = commStatus != null ? commStatus : "unknown";
                if (log != null) {
                    log.event("AUDIO_DAEMON_SUBMIX_UNAVAILABLE", "reason=daemon_returned_null commPolicy=" + lastDaemonCommPolicyStatus);
                }
                return null;
            }
            ParcelFileDescriptor pfd = ParcelFileDescriptor.CREATOR.createFromParcel(reply);
            String commStatus = reply.dataAvail() > 0 ? reply.readString() : "legacy";
            lastDaemonCommPolicyStatus = commStatus != null ? commStatus : "unknown";
            return pfd;
        } catch (Throwable t) {
            if (log != null) {
                log.event("AUDIO_DAEMON_SUBMIX_WARN", "class=" + t.getClass().getSimpleName());
            }
            return null;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    public static void stopExclusiveAudioCapture() {
        IBinder b = daemonBinder;
        if (b == null || !b.pingBinder()) return;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CarDisplayProtocol.DESCRIPTOR);
            b.transact(CarDisplayProtocol.TX_STOP_AUDIO_CAPTURE, data, reply, 0);
            reply.readException();
        } catch (Throwable ignored) {
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** Attempts optional UID 2000 nav-filtered audio capture ({@code type=101}), returning null if unsupported. */
    public static ParcelFileDescriptor startNavAudioCapture(
            int sampleRate,
            int channels,
            ProbeSession.Log log) {
        IBinder b = daemonBinder;
        if (b == null || !b.pingBinder()) return null;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CarDisplayProtocol.DESCRIPTOR);
            data.writeInt(sampleRate);
            data.writeInt(channels);
            b.transact(CarDisplayProtocol.TX_START_NAV_AUDIO_CAPTURE, data, reply, 0);
            reply.readException();
            int hasPfd = reply.readInt();
            if (hasPfd == 0) {
                String navStatus = reply.dataAvail() > 0 ? reply.readString() : "legacy";
                if (log != null) {
                    log.event("AUDIO_NAV_POLICY_STATUS", "status=" + (navStatus != null ? navStatus : "null"));
                }
                return null;
            }
            return ParcelFileDescriptor.CREATOR.createFromParcel(reply);
        } catch (Throwable t) {
            if (log != null) {
                log.event("AUDIO_NAV_DAEMON_WARN", "class=" + t.getClass().getSimpleName());
            }
            return null;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    public static void stopNavAudioCapture() {
        IBinder b = daemonBinder;
        if (b == null || !b.pingBinder()) return;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CarDisplayProtocol.DESCRIPTOR);
            b.transact(CarDisplayProtocol.TX_STOP_NAV_AUDIO_CAPTURE, data, reply, 0);
            reply.readException();
        } catch (Throwable ignored) {
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static final KnobFocusNavigator KNOB_FOCUS = new KnobFocusNavigator();
    private static volatile int activeDockFocusSlot = CarDisplayLayout.DOCK_SLOT_NONE;
    private static volatile int lastDockFocusSlot = CarDisplayLayout.DOCK_SLOT_QUICK_1;
    private static volatile long lastDockFocusMs = 0L;

    private static void clearKnobFocusState() {
        KNOB_FOCUS.clear();
        activeDockFocusSlot = CarDisplayLayout.DOCK_SLOT_NONE;
        lastDockFocusMs = 0L;
        CarDisplayGlCompositor comp = activeCompositor;
        if (comp != null) {
            comp.clearKnobFocus();
        }
    }

    public static void resetInputState() {
        HARDKEY_TRACKER.reset();
        clearKnobFocusState();
        HID_LOG_COUNT.set(0);
        synchronized (TOUCH_LOCK) {
            touchActive = false;
            activeTouchDisplayId = Display.INVALID_DISPLAY;
            dockGestureActive = false;
            pendingDockSlot = CarDisplayLayout.DOCK_SLOT_NONE;
            mediaCardGestureActive = false;
            pendingMediaCardBtn = CarDisplayLayout.MEDIA_BTN_NONE;
            homeOverlayGestureActive = false;
            pendingHomeOverlayHit = CarDisplayLayout.HOME_HIT_NONE;
            touchDownTimeMs = 0L;
            lastTouchX = 0f;
            lastTouchY = 0f;
        }
    }

    public static boolean isCarNightMode() {
        return carNightMode;
    }

    /** Updates night/day appearance across the GL Dock, Right Media Card, and GL Home Overlay. */
    public static void setCarNightMode(boolean night) {
        carNightMode = night;
        CarDisplayGlCompositor comp = activeCompositor;
        if (comp != null) {
            comp.setNightMode(night);
        }
    }

    /** Stamps interactive touch/knob activity so adaptive cruise FPS boosts immediately to 60fps. */
    public static void notifyUserInteraction() {
        CarDisplayGlCompositor comp = activeCompositor;
        if (comp != null) {
            comp.noteUserInteraction();
        }
    }

    public static boolean isHomeOverlayVisible() {
        CarDisplayGlCompositor comp = activeCompositor;
        return comp != null && comp.isHomeOverlayVisible();
    }

    public static void setHomeOverlayVisible(boolean visible) {
        CarDisplayGlCompositor comp = activeCompositor;
        if (comp != null) {
            comp.setHomeOverlayVisible(visible);
        }
    }

    public static boolean toggleHomeOverlay(ProbeSession.Log log) {
        CarDisplayGlCompositor comp = activeCompositor;
        if (comp != null) {
            boolean next = !comp.isHomeOverlayVisible();
            comp.setHomeOverlayVisible(next);
            if (log != null) {
                log.event("VDISPLAY_HOME_OVERLAY", "visible=" + next);
            }
            return true;
        }
        return launchCarHomeOnDisplay(log);
    }

    public static boolean launchCarHomeOnDisplay(ProbeSession.Log log) {
        Context ctx = appContext;
        String pkg = ctx != null ? ctx.getPackageName() : "dev.carbridge.probe";
        int prevFocus = lastFocusedSlot;
        lastFocusedSlot = CarDisplayLayout.SLOT_PRIMARY;
        if (prevFocus != CarDisplayLayout.SLOT_PRIMARY && activeCompositor != null) {
            activeCompositor.invalidateDock();
        }
        primaryShowingHome = true;
        CarDisplayGlCompositor comp = activeCompositor;
        if (comp != null) {
            comp.setClusterPrimaryMapState(false, "");
        }
        StreamSetupProbe.notifyPrimaryMapForeground(false);
        return launchActivityOnDisplayId(activeDisplayId, pkg, CarPlayHomeActivity.class.getName(), false, log);
    }

    public static boolean launchPackageOnDisplay(String pkg, ProbeSession.Log log) {
        return launchPackageOnDisplayId(activeDisplayId, pkg, log);
    }

    public static boolean launchPackageOnDisplayId(int displayId, String pkg, ProbeSession.Log log) {
        Context ctx = appContext;
        if (ctx == null || pkg == null || pkg.trim().isEmpty() || displayId <= 0) return false;
        String cleanPkg = pkg.trim();

        if (displayId == activeDisplayId) {
            boolean useNativeCarMode = CarDisplayLayout.shouldUseNativeCarMode(cleanPkg, amapUcarModeEnabled);
            adaptPrimaryDisplaySurfaceForPackage(cleanPkg, useNativeCarMode, log);
            if (useNativeCarMode
                    && daemonProtocolVersion >= CarDisplayProtocol.PROTOCOL_VERSION_V5) {
                IBinder b = daemonBinder;
                boolean isInitial = !(activeDisplayCarModeStarted && cleanPkg.equals(activeDisplayCarModePkg));
                boolean carOk = launchCarModeAppOnDaemon(b, displayId, cleanPkg, isSplitModeActive(), isInitial);
                if (log != null) {
                    log.event("VDISPLAY_CAR_MODE_LAUNCH",
                        "displayId=" + displayId + " pkg=" + cleanPkg
                            + " split=" + isSplitModeActive()
                            + " initial=" + isInitial + " ok=" + carOk);
                }
                if (carOk) {
                    activeDisplayCarModeStarted = true;
                    activeDisplayCarModePkg = cleanPkg;
                    lastPrimaryPackage = cleanPkg;
                    primaryShowingHome = false;
                    boolean launchedIsMap = ClusterMapLayout.isNavigationMapPackage(cleanPkg);
                    CarDisplayGlCompositor comp = activeCompositor;
                    if (comp != null) {
                        comp.setClusterPrimaryMapState(launchedIsMap, cleanPkg);
                    }
                    StreamSetupProbe.notifyPrimaryMapForeground(launchedIsMap);
                    MAIN.postDelayed(() -> requestVideoSyncFrame("app_switch"), 120L);
                    return true;
                }
                // Fallback for older map APKs without UCar activity: ensure sw600dp landscape DPI before standard launch.
                adaptPrimaryDisplaySurfaceForPackage(cleanPkg, false, log);
            }
        }

        String cls = null;
        try {
            PackageManager pm = ctx.getPackageManager();
            Intent launch = pm.getLaunchIntentForPackage(cleanPkg);
            if (launch != null && launch.getComponent() != null) {
                cls = launch.getComponent().getClassName();
            }
        } catch (Throwable ignored) {}
        boolean ok = launchActivityOnDisplayId(displayId, cleanPkg, cls, true, log);
        if (ok && dev.carbridge.probe.domain.AppCatalog.isAmapPackage(cleanPkg)) {
            AmapLinkNavTracker.onAmapAppLaunched(ctx);
        }
        if (ok && displayId == activeDisplayId) {
            primaryShowingHome = false;
            if (DaemonRecoveryPolicy.shouldPreserveExistingTask(cleanPkg)) {
                lastPrimaryPackage = cleanPkg;
            }
            boolean launchedIsMap = DaemonRecoveryPolicy.shouldPreserveExistingTask(cleanPkg)
                && ClusterMapLayout.isNavigationMapPackage(cleanPkg);
            CarDisplayGlCompositor comp = activeCompositor;
            if (comp != null) {
                comp.setClusterPrimaryMapState(launchedIsMap, cleanPkg);
            }
            StreamSetupProbe.notifyPrimaryMapForeground(launchedIsMap);
        } else if (ok && displayId == secondaryDisplayId && DaemonRecoveryPolicy.shouldPreserveExistingTask(cleanPkg)) {
            lastSecondaryPackage = cleanPkg;
        }
        if (ok) {
            MAIN.postDelayed(() -> requestVideoSyncFrame("app_switch"), 120L);
            if (DaemonRecoveryPolicy.shouldPreserveExistingTask(cleanPkg)) {
                nudgeDisplayFocusHover(displayId);
            }
        }
        return ok;
    }

    private static void nudgeDisplayFocusHover(final int displayId) {
        if (displayId <= 0) return;
        MAIN.postDelayed(() -> HID_ACTION_EXECUTOR.execute(() -> {
            IBinder b = daemonBinder;
            if (b == null || !b.pingBinder() || displayId != activeDisplayId) {
                return;
            }
            long now = SystemClock.uptimeMillis();
            sendMotionLocked(b, displayId, now, MotionEvent.ACTION_HOVER_MOVE, 2f, 2f);
            requestVideoSyncFrame("app_launch_layout");
        }), DaemonRecoveryPolicy.APP_LAUNCH_FOCUS_NUDGE_DELAY_MS);
    }

    private static String resolveAutoSplitPrimaryPackage(CarDisplayLayout.SplitGeometry splitGeo) {
        if (splitGeo != null && splitGeo.splitMode && AppPreferences.loadAutoLaunchSplitApps(appContext)) {
            String[] pair = CarDisplayLayout.resolveDefaultSplitPair(loadInstalledWhitelistPackages(appContext));
            return pair[0];
        }
        return null;
    }

    private static void adaptPrimaryDisplaySurfaceForPackage(
            String pkg, boolean allowCarModeDpi, ProbeSession.Log log) {
        synchronized (SPLIT_LOCK) {
            IBinder b = daemonBinder;
            CarDisplayLayout.SplitGeometry sg = activeSplitGeometry;
            if (b == null || !b.pingBinder() || sg == null || activeDisplayId <= 0) {
                return;
            }
            CarDisplayLayout.CardRect primaryCard = sg.activePrimaryCard();
            int targetDpi = allowCarModeDpi
                ? CarDisplayLayout.computeOptimalDpiForPackage(
                    pkg, primaryCard.width, primaryCard.height, displayScaleMode, amapUcarModeEnabled)
                : CarDisplayLayout.computeLargeScreenDpi(primaryCard.height, 0);
            DaemonRecoveryPolicy.VirtualSurfaceSpec cur = activePrimarySurfaceSpec;
            int lockedDpi = cur != null ? cur.dpi : 0;
            DaemonRecoveryPolicy.VirtualSurfaceSpec desiredSpec = DaemonRecoveryPolicy.computeThermalCappedSessionSurfaceSpec(
                pkg, primaryCard.width, primaryCard.height, targetDpi, getHostDisplayDensityDpi(),
                displayScaleMode == CarDisplayLayout.DISPLAY_SCALE_MODE_CAR_LARGE, lockedDpi,
                preserveHostDensity, allowCarModeDpi);
            if (cur != null && cur.width == desiredSpec.width
                    && cur.height == desiredSpec.height && cur.dpi == desiredSpec.dpi) {
                return;
            }
            if (activeCompositor != null) {
                activeCompositor.setPrimarySurfaceBufferSize(desiredSpec.width, desiredSpec.height);
            }
            resizePrimaryDisplayOnDaemon(b, desiredSpec.width, desiredSpec.height, desiredSpec.dpi);
            activePrimarySurfaceSpec = desiredSpec;
            activeGeometry = new CarDisplayLayout.Geometry(
                sg.outW, sg.outH, sg.dockWidth,
                primaryCard.width, primaryCard.height, targetDpi, sg.dockRightNdc());
            if (log != null) {
                log.event("VDISPLAY_APP_DPI_ADAPTED",
                    "pkg=" + pkg + " surface=" + desiredSpec.width + "x" + desiredSpec.height
                        + "@" + desiredSpec.dpi + "dpi");
            }
        }
    }

    /**
     * Automatically pulls phone Amap's live {@code NewMapActivity} task onto the car primary
     * VirtualDisplay when active route guidance starts while a CarPlay session is mounted.
     */
    public static void onAmapNavigationBecameActive() {
        if (amapUcarModeEnabled) {
            return;
        }
        long nowMs = SystemClock.elapsedRealtime();
        if (!DaemonRecoveryPolicy.shouldAutoPullAmapOnNavStart(
                false, true, sessionMounted, isDaemonConnected(),
                lastPrimaryPackage, nowMs, lastAmapNavAutoPullMs)) {
            return;
        }
        lastAmapNavAutoPullMs = nowMs;
        ProbeSession.Log log = mountedLog;
        if (log != null) {
            log.event("AMAP_NAV_AUTO_HANDOFF",
                "pkg=" + CarDisplayLayout.PKG_AMAP_PHONE + " displayId=" + activeDisplayId);
        }
        MAIN.postDelayed(() -> HID_ACTION_EXECUTOR.execute(() -> {
            if (!sessionMounted || activeDisplayId <= 0) {
                return;
            }
            launchPackageOnSlot(CarDisplayLayout.PKG_AMAP_PHONE, CarDisplayLayout.SLOT_PRIMARY, mountedLog);
            requestVideoSyncFrame("amap_nav_start");
        }), 450L);
    }

    private static boolean launchCarModeAppOnDaemon(
            IBinder b, int displayId, String pkg, boolean splitCardMode, boolean initialLaunch) {
        if (b == null || !b.pingBinder() || displayId <= 0 || pkg == null) return false;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CarDisplayProtocol.DESCRIPTOR);
            data.writeInt(displayId);
            data.writeString(pkg);
            data.writeInt(splitCardMode ? 1 : 0);
            data.writeInt(initialLaunch ? 1 : 0);
            b.transact(CarDisplayProtocol.TX_LAUNCH_CAR_MODE_APP, data, reply, 0);
            reply.readException();
            return reply.readInt() != 0;
        } catch (Throwable t) {
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    public static boolean launchWhitelistSlot(int index, ProbeSession.Log log) {
        List<String> list = loadInstalledWhitelistPackages(appContext);
        if (index < 0 || index >= list.size()) {
            return launchCarHomeOnDisplay(log);
        }
        int targetSlot = (index == 1 && isSplitModeActive())
            ? CarDisplayLayout.SLOT_SECONDARY
            : CarDisplayLayout.SLOT_PRIMARY;
        return launchPackageOnSlot(list.get(index), targetSlot, log);
    }

    public static String[] getQuickDockLabels() {
        long nowMs = SystemClock.elapsedRealtime();
        Context ctx = appContext;
        synchronized (DOCK_CACHE_LOCK) {
            if (cachedDockLabels != null && (nowMs - cachedDockLabelsMs) < IPC_CACHE_TTL_MS) {
                return new String[] { cachedDockLabels[0], cachedDockLabels[1] };
            }
        }
        List<String> pkgs = loadInstalledWhitelistPackages(ctx);
        String[] labels = new String[] { "导航", "音乐" };
        if (ctx != null) {
            PackageManager pm = ctx.getPackageManager();
            for (int i = 0; i < Math.min(2, pkgs.size()); i++) {
                String pkg = pkgs.get(i);
                try {
                    CharSequence cs = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0));
                    if (cs != null && cs.length() > 0) {
                        labels[i] = shortenLabel(cs.toString(), 4);
                    }
                } catch (Throwable ignored) {}
            }
        }
        synchronized (DOCK_CACHE_LOCK) {
            cachedDockLabels = new String[] { labels[0], labels[1] };
            cachedDockLabelsMs = nowMs;
        }
        return labels;
    }

    /** Renders cached ARGB_8888 bitmaps for the top 2 quick-launch Dock app icons. */
    public static Bitmap[] getQuickDockBitmaps(int sizePx) {
        int safeSize = Math.max(48, Math.min(192, sizePx));
        Context ctx = appContext;
        List<String> pkgs = loadInstalledWhitelistPackages(ctx);
        String p0 = pkgs.size() > 0 ? pkgs.get(0) : "";
        String p1 = pkgs.size() > 1 ? pkgs.get(1) : "";
        synchronized (DOCK_CACHE_LOCK) {
            if (safeSize == cachedDockBmpSize
                    && p0.equals(cachedDockPkg0)
                    && p1.equals(cachedDockPkg1)) {
                return new Bitmap[] { CACHED_DOCK_BITMAPS[0], CACHED_DOCK_BITMAPS[1] };
            }
            if (ctx == null) {
                return new Bitmap[] { null, null };
            }
            PackageManager pm = ctx.getPackageManager();
            CACHED_DOCK_BITMAPS[0] = renderPkgIconBitmap(pm, p0, safeSize);
            CACHED_DOCK_BITMAPS[1] = renderPkgIconBitmap(pm, p1, safeSize);
            cachedDockPkg0 = p0;
            cachedDockPkg1 = p1;
            cachedDockBmpSize = safeSize;
            return new Bitmap[] { CACHED_DOCK_BITMAPS[0], CACHED_DOCK_BITMAPS[1] };
        }
    }

    private static Bitmap renderPkgIconBitmap(PackageManager pm, String pkg, int sizePx) {
        if (pm == null || pkg == null || pkg.isEmpty()) return null;
        try {
            Drawable d = pm.getApplicationIcon(pkg);
            if (d == null) return null;
            Bitmap bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            d.setBounds(0, 0, sizePx, sizePx);
            d.draw(c);
            return bmp;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String shortenLabel(String raw, int maxChars) {
        String s = raw == null ? "" : raw.trim();
        if (s.length() <= maxChars) return s;
        return s.substring(0, maxChars);
    }

    private static boolean launchActivityOnDisplayId(
            int displayId,
            String pkg,
            String cls,
            boolean launcherFlags,
            ProbeSession.Log log) {
        IBinder b = daemonBinder;
        if (b == null || !b.pingBinder() || displayId <= 0) {
            return false;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CarDisplayProtocol.DESCRIPTOR);
            data.writeInt(displayId);
            data.writeString(pkg);
            data.writeString(cls != null ? cls : "");
            data.writeInt(launcherFlags ? 1 : 0);
            b.transact(CarDisplayProtocol.TX_LAUNCH_ACTIVITY, data, reply, 0);
            reply.readException();
            boolean ok = reply.readInt() != 0;
            if (log != null) {
                log.event("VDISPLAY_LAUNCH_APP", "displayId=" + displayId + " pkg=" + pkg + " ok=" + ok);
            }
            if (ok && log != null
                    && daemonProtocolVersion >= CarDisplayProtocol.PROTOCOL_VERSION_FREEFORM_LANDSCAPE_DIAG
                    && !"dev.carbridge.probe".equals(pkg)) {
                inspectDisplayLayoutAsync(b, displayId, pkg, log);
            }
            return ok;
        } catch (Throwable t) {
            if (log != null) {
                log.event("VDISPLAY_LAUNCH_WARN", "displayId=" + displayId + " pkg=" + pkg
                    + " class=" + t.getClass().getSimpleName());
            }
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static String inspectDisplayTopActivitySync(IBinder b, int displayId, String pkg) {
        if (b == null || !b.pingBinder()) return null;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CarDisplayProtocol.DESCRIPTOR);
            data.writeInt(displayId);
            data.writeString(pkg != null ? pkg : "");
            b.transact(CarDisplayProtocol.TX_INSPECT_DISPLAY_TOP_ACTIVITY, data, reply, 0);
            reply.readException();
            return reply.readString();
        } catch (Throwable ignored) {
            return null;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static void inspectDisplayLayoutAsync(
            final IBinder b, final int displayId, final String pkg, final ProbeSession.Log log) {
        if (b == null || log == null || displayId <= 0) return;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Thread.sleep(350L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (!b.pingBinder()) return;
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(CarDisplayProtocol.DESCRIPTOR);
                    data.writeInt(displayId);
                    data.writeString(pkg != null ? pkg : "");
                    b.transact(CarDisplayProtocol.TX_INSPECT_DISPLAY_TOP_ACTIVITY, data, reply, 0);
                    reply.readException();
                    String diag = reply.readString();
                    if (diag != null && !diag.isEmpty()) {
                        log.event("VDISPLAY_APP_LAYOUT", "displayId=" + displayId + " pkg=" + pkg + " " + diag);
                    }
                } catch (Throwable ignored) {
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }
        }, "CarDisplayLayoutDiag");
        t.setDaemon(true);
        t.start();
    }

    public static void dispatchHidReport(CarPlayHidDecoder.DecodedReport report, ProbeSession.Log log) {
        if (report == null) return;
        final int primaryId = activeDisplayId;
        final int secId = secondaryDisplayId;
        final CarDisplayLayout.SplitGeometry sg = activeSplitGeometry;
        final CarDisplayLayout.Geometry geo = activeGeometry;
        final IBinder b = daemonBinder;
        if (primaryId <= 0 || (sg == null && geo == null) || b == null || !b.isBinderAlive()) {
            return;
        }

        if ("touch".equals(report.kind)) {
            final boolean isDockHit;
            final int dockSlotHit;
            final int targetSlotHit;
            final int mediaBtnHit;
            final float vxHit;
            final float vyHit;
            if (sg != null) {
                CarDisplayLayout.SplitTouchTarget st = CarDisplayLayout.mapCarTouchSplit(
                    report.x, report.y, report.maxX, report.maxY, sg, getPrimaryCardZoom());
                isDockHit = st.isDock;
                dockSlotHit = st.dockSlot;
                targetSlotHit = st.displaySlot;
                vxHit = st.virtualX;
                vyHit = st.virtualY;
                boolean mediaStandby = activeCompositor == null || !activeCompositor.hasActiveMediaSession();
                mediaBtnHit = (!isDockHit && targetSlotHit == CarDisplayLayout.SLOT_SECONDARY
                        && secId <= 0 && sg.splitSecondaryCard != null)
                    ? CarDisplayLayout.mapRightMediaCardTouch(
                        vxHit, vyHit, sg.splitSecondaryCard.width, sg.splitSecondaryCard.height, mediaStandby)
                    : CarDisplayLayout.MEDIA_BTN_NONE;
            } else {
                CarDisplayLayout.TouchTarget lt = CarDisplayLayout.mapCarTouch(
                    report.x, report.y, report.maxX, report.maxY, geo);
                isDockHit = lt.isDock;
                dockSlotHit = lt.dockSlot;
                targetSlotHit = CarDisplayLayout.SLOT_PRIMARY;
                vxHit = lt.virtualX;
                vyHit = lt.virtualY;
                mediaBtnHit = CarDisplayLayout.MEDIA_BTN_NONE;
            }
            HID_INPUT_EXECUTOR.execute(() -> dispatchTouchOnWorker(
                report, b, primaryId, secId, isDockHit, dockSlotHit, targetSlotHit, mediaBtnHit, vxHit, vyHit, log));
            return;
        }

        if ("hardkey".equals(report.kind)) {
            HID_INPUT_EXECUTOR.execute(() -> dispatchHardKeyOnWorker(report, b, primaryId, secId, log));
        }
    }

    private static void dispatchTouchOnWorker(
            CarPlayHidDecoder.DecodedReport report,
            IBinder b,
            int primaryId,
            int secId,
            boolean isDockHit,
            int dockSlotHit,
            int targetSlotHit,
            int mediaBtnHit,
            float vxHit,
            float vyHit,
            ProbeSession.Log log) {
        if (activeDisplayId != primaryId || !b.isBinderAlive()) {
            return;
        }
        notifyUserInteraction();
        if (report.touchDown) {
            clearKnobFocusState();
        }
        synchronized (TOUCH_LOCK) {
            if (isDockHit) {
                if (report.touchDown && !dockGestureActive) {
                    if (touchActive) {
                        int upDid = activeTouchDisplayId > 0 ? activeTouchDisplayId : primaryId;
                        sendMotionLocked(b, upDid, touchDownTimeMs, MotionEvent.ACTION_UP, lastTouchX, lastTouchY);
                        touchActive = false;
                        activeTouchDisplayId = Display.INVALID_DISPLAY;
                    }
                    mediaCardGestureActive = false;
                    pendingMediaCardBtn = CarDisplayLayout.MEDIA_BTN_NONE;
                    homeOverlayGestureActive = false;
                    pendingHomeOverlayHit = CarDisplayLayout.HOME_HIT_NONE;
                    dockGestureActive = true;
                    pendingDockSlot = dockSlotHit;
                    return;
                }
                if (!report.touchDown && dockGestureActive) {
                    int slot = pendingDockSlot;
                    dockGestureActive = false;
                    pendingDockSlot = CarDisplayLayout.DOCK_SLOT_NONE;
                    HID_ACTION_EXECUTOR.execute(() -> performDockAction(slot, log));
                    return;
                }
                if (report.touchDown) {
                    return;
                }
            } else if (dockGestureActive) {
                if (!report.touchDown) {
                    int slot = pendingDockSlot;
                    dockGestureActive = false;
                    pendingDockSlot = CarDisplayLayout.DOCK_SLOT_NONE;
                    HID_ACTION_EXECUTOR.execute(() -> performDockAction(slot, log));
                }
                return;
            }

            if (!touchActive && targetSlotHit == CarDisplayLayout.SLOT_SECONDARY && secId <= 0) {
                if (report.touchDown && !mediaCardGestureActive) {
                    mediaCardGestureActive = true;
                    pendingMediaCardBtn = mediaBtnHit;
                    if (mediaBtnHit != CarDisplayLayout.MEDIA_BTN_NONE && activeCompositor != null) {
                        activeCompositor.flashMediaCardPress(mediaBtnHit);
                    }
                    return;
                }
                if (!report.touchDown && mediaCardGestureActive) {
                    int btn = pendingMediaCardBtn;
                    mediaCardGestureActive = false;
                    pendingMediaCardBtn = CarDisplayLayout.MEDIA_BTN_NONE;
                    HID_ACTION_EXECUTOR.execute(() -> performMediaCardAction(btn, log));
                    return;
                }
                if (report.touchDown) {
                    return;
                }
            } else if (mediaCardGestureActive) {
                if (!report.touchDown) {
                    int btn = pendingMediaCardBtn;
                    mediaCardGestureActive = false;
                    pendingMediaCardBtn = CarDisplayLayout.MEDIA_BTN_NONE;
                    HID_ACTION_EXECUTOR.execute(() -> performMediaCardAction(btn, log));
                }
                return;
            }

            if (!touchActive && targetSlotHit == CarDisplayLayout.SLOT_PRIMARY && isHomeOverlayVisible()) {
                CarDisplayLayout.SplitGeometry sg = activeSplitGeometry;
                int appCount = getWhitelistAppEntries(appContext).size();
                final int hit;
                if (sg != null) {
                    CarDisplayLayout.SplitTouchTarget unzoomed = CarDisplayLayout.mapCarTouchSplit(
                        report.x, report.y, report.maxX, report.maxY, sg, 1.0f);
                    CarDisplayLayout.CardRect pCard = sg.activePrimaryCard();
                    hit = CarDisplayLayout.mapHomeOverlayTouch(
                        unzoomed.virtualX, unzoomed.virtualY, pCard.width, pCard.height, appCount);
                } else if (activeGeometry != null) {
                    hit = CarDisplayLayout.mapHomeOverlayTouch(
                        vxHit, vyHit, activeGeometry.virtualWidth, activeGeometry.virtualHeight, appCount);
                } else {
                    hit = CarDisplayLayout.HOME_HIT_NONE;
                }
                if (report.touchDown && !homeOverlayGestureActive) {
                    homeOverlayGestureActive = true;
                    pendingHomeOverlayHit = hit;
                    if (activeCompositor != null) {
                        activeCompositor.setHomePressedHit(hit);
                    }
                    return;
                }
                if (report.touchDown && homeOverlayGestureActive) {
                    if (activeCompositor != null) {
                        activeCompositor.setHomePressedHit(
                            (pendingHomeOverlayHit != CarDisplayLayout.HOME_HIT_NONE && hit == pendingHomeOverlayHit)
                                ? pendingHomeOverlayHit
                                : CarDisplayLayout.HOME_HIT_NONE);
                    }
                    return;
                }
                if (!report.touchDown && homeOverlayGestureActive) {
                    int actionHit = pendingHomeOverlayHit;
                    homeOverlayGestureActive = false;
                    pendingHomeOverlayHit = CarDisplayLayout.HOME_HIT_NONE;
                    if (activeCompositor != null) {
                        activeCompositor.setHomePressedHit(CarDisplayLayout.HOME_HIT_NONE);
                    }
                    if (actionHit != CarDisplayLayout.HOME_HIT_NONE && hit == actionHit) {
                        HID_ACTION_EXECUTOR.execute(() -> performHomeOverlayAction(actionHit, log));
                    }
                    return;
                }
                if (report.touchDown) {
                    return;
                }
            } else if (homeOverlayGestureActive) {
                if (!report.touchDown) {
                    homeOverlayGestureActive = false;
                    pendingHomeOverlayHit = CarDisplayLayout.HOME_HIT_NONE;
                    if (activeCompositor != null) {
                        activeCompositor.setHomePressedHit(CarDisplayLayout.HOME_HIT_NONE);
                    }
                } else if (activeCompositor != null) {
                    activeCompositor.setHomePressedHit(CarDisplayLayout.HOME_HIT_NONE);
                }
                return;
            }

            int mappedDisplayId = (targetSlotHit == CarDisplayLayout.SLOT_SECONDARY && secId > 0)
                ? secId : primaryId;
            float injectX = vxHit;
            float injectY = vyHit;
            if (mappedDisplayId == primaryId) {
                DaemonRecoveryPolicy.VirtualSurfaceSpec spec = activePrimarySurfaceSpec;
                if (spec != null && spec.width > 0 && spec.height > 0) {
                    injectX = Math.max(0f, Math.min(spec.width - 1f, vxHit * spec.scaleX));
                    injectY = Math.max(0f, Math.min(spec.height - 1f, vyHit * spec.scaleY));
                }
            }

            if (report.touchDown) {
                if (!touchActive) {
                    touchDownTimeMs = SystemClock.uptimeMillis();
                    touchActive = true;
                    activeTouchDisplayId = mappedDisplayId;
                    lastTouchX = injectX;
                    lastTouchY = injectY;
                    int nextFocus = (mappedDisplayId == secId)
                        ? CarDisplayLayout.SLOT_SECONDARY : CarDisplayLayout.SLOT_PRIMARY;
                    if (lastFocusedSlot != nextFocus) {
                        lastFocusedSlot = nextFocus;
                        if (activeCompositor != null) {
                            activeCompositor.invalidateDock();
                        }
                    }
                    boolean ok = sendMotionLocked(
                        b, activeTouchDisplayId, touchDownTimeMs, MotionEvent.ACTION_DOWN, lastTouchX, lastTouchY);
                    logBounded(log, String.format(Locale.ROOT,
                        "kind=touch display=%d action=DOWN x=%.0f y=%.0f ok=%s",
                        activeTouchDisplayId, lastTouchX, lastTouchY, ok));
                } else if (mappedDisplayId == activeTouchDisplayId
                        && (Math.abs(injectX - lastTouchX) >= 0.5f || Math.abs(injectY - lastTouchY) >= 0.5f)) {
                    lastTouchX = injectX;
                    lastTouchY = injectY;
                    sendMotionLocked(
                        b, activeTouchDisplayId, touchDownTimeMs, MotionEvent.ACTION_MOVE, lastTouchX, lastTouchY);
                }
            } else if (touchActive) {
                int upDid = activeTouchDisplayId > 0 ? activeTouchDisplayId : mappedDisplayId;
                float upX = (mappedDisplayId == upDid) ? injectX : lastTouchX;
                float upY = (mappedDisplayId == upDid) ? injectY : lastTouchY;
                touchActive = false;
                activeTouchDisplayId = Display.INVALID_DISPLAY;
                boolean ok = sendMotionLocked(
                    b, upDid, touchDownTimeMs, MotionEvent.ACTION_UP, upX, upY);
                logBounded(log, String.format(Locale.ROOT,
                    "kind=touch display=%d action=UP x=%.0f y=%.0f ok=%s",
                    upDid, upX, upY, ok));
            }
        }
    }

    private static void dispatchHardKeyOnWorker(
            CarPlayHidDecoder.DecodedReport report,
            IBinder b,
            int primaryId,
            int secId,
            ProbeSession.Log log) {
        if (activeDisplayId != primaryId || !b.isBinderAlive()) {
            return;
        }
        notifyUserInteraction();
        List<CarPlayTouchMapper.HardKeyAction> actions = HARDKEY_TRACKER.onHardKey(report);
        CarDisplayGlCompositor comp = activeCompositor;
        if (comp != null && comp.isHomeOverlayVisible()) {
            List<AppEntry> entries = getWhitelistAppEntries(appContext);
            int curFocus = comp.getHomeFocusIndex();
            boolean focusChanged = false;
            for (CarPlayTouchMapper.HardKeyAction action : actions) {
                if (action.type == CarPlayTouchMapper.HardKeyAction.Type.BACK) {
                    comp.setHomeOverlayVisible(false);
                    logBounded(log, "kind=hardkey action=HOME_CLOSE");
                    return;
                }
                if (action.type == CarPlayTouchMapper.HardKeyAction.Type.SELECT) {
                    int launchIdx = (curFocus >= 0 && curFocus < entries.size()) ? curFocus : 0;
                    comp.setHomeOverlayVisible(false);
                    if (launchIdx < entries.size()) {
                        String pkg = entries.get(launchIdx).packageName;
                        HID_ACTION_EXECUTOR.execute(() -> launchPackageOnSlot(pkg, CarDisplayLayout.SLOT_PRIMARY, log));
                        logBounded(log, "kind=hardkey action=HOME_LAUNCH pkg=" + pkg);
                    }
                    return;
                }
                int repeat = (action.type == CarPlayTouchMapper.HardKeyAction.Type.SCROLL_UP
                        || action.type == CarPlayTouchMapper.HardKeyAction.Type.SCROLL_DOWN)
                    ? Math.max(1, Math.min(4, action.magnitude))
                    : 1;
                for (int i = 0; i < repeat; i++) {
                    int nextFocus = CarDisplayLayout.advanceHomeOverlayFocus(curFocus, action.type, entries.size());
                    if (nextFocus != curFocus) {
                        curFocus = nextFocus;
                        focusChanged = true;
                    }
                }
            }
            if (focusChanged) {
                comp.setHomeFocusIndex(curFocus);
                logBounded(log, "kind=hardkey action=HOME_FOCUS idx=" + curFocus);
            }
            return;
        }

        int focusedDisplayId = (lastFocusedSlot == CarDisplayLayout.SLOT_SECONDARY
                && secId > 0 && isSplitModeActive())
            ? secId : primaryId;
        int focusedSlot = (focusedDisplayId == secId && secId > 0)
            ? CarDisplayLayout.SLOT_SECONDARY : CarDisplayLayout.SLOT_PRIMARY;
        int surfW = 0;
        int surfH = 0;
        CarDisplayLayout.SplitGeometry sg = activeSplitGeometry;
        if (focusedSlot == CarDisplayLayout.SLOT_SECONDARY) {
            if (sg != null && sg.splitSecondaryCard != null) {
                surfW = sg.splitSecondaryCard.width;
                surfH = sg.splitSecondaryCard.height;
            }
        } else {
            DaemonRecoveryPolicy.VirtualSurfaceSpec spec = activePrimarySurfaceSpec;
            if (spec != null && spec.width > 0 && spec.height > 0) {
                surfW = spec.width;
                surfH = spec.height;
            } else if (sg != null) {
                CarDisplayLayout.CardRect primaryCard = sg.activePrimaryCard();
                surfW = primaryCard.width;
                surfH = primaryCard.height;
            }
        }
        if (surfW <= 0 || surfH <= 0) {
            CarDisplayLayout.Geometry geo = activeGeometry;
            surfW = geo != null ? geo.virtualWidth : 0;
            surfH = geo != null ? geo.virtualHeight : 0;
        }

        long nowMs = SystemClock.elapsedRealtime();
        if (activeDockFocusSlot != CarDisplayLayout.DOCK_SLOT_NONE
                && lastDockFocusMs > 0L
                && (nowMs - lastDockFocusMs) > KnobFocusNavigator.DEFAULT_TIMEOUT_MS) {
            activeDockFocusSlot = CarDisplayLayout.DOCK_SLOT_NONE;
            lastDockFocusMs = 0L;
            if (comp != null) {
                comp.setDockKnobFocusSlot(CarDisplayLayout.DOCK_SLOT_NONE);
            }
        }

        for (CarPlayTouchMapper.HardKeyAction action : actions) {
            if (action.type == CarPlayTouchMapper.HardKeyAction.Type.BACK) {
                boolean hadFocus = (activeDockFocusSlot != CarDisplayLayout.DOCK_SLOT_NONE)
                    || (KNOB_FOCUS.currentNode(nowMs) != null);
                if (hadFocus) {
                    clearKnobFocusState();
                    logBounded(log, "kind=knob_focus action=DISMISS");
                    continue;
                }
                boolean okDown = sendKeyLocked(b, focusedDisplayId, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK);
                boolean okUp = sendKeyLocked(b, focusedDisplayId, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK);
                logBounded(log, "kind=hardkey display=" + focusedDisplayId
                    + " type=BACK keyCode=4 ok=" + (okDown && okUp));
                continue;
            }

            if (activeDockFocusSlot != CarDisplayLayout.DOCK_SLOT_NONE) {
                if (action.type == CarPlayTouchMapper.HardKeyAction.Type.SELECT) {
                    final int chosenSlot = activeDockFocusSlot;
                    clearKnobFocusState();
                    if (chosenSlot == CarDisplayLayout.DOCK_SLOT_HOME && comp != null) {
                        comp.setHomeFocusIndex(0);
                        comp.setHomeOverlayVisible(true);
                        logBounded(log, "kind=dock_focus action=SELECT slot=HOME open_overlay=true");
                    } else {
                        HID_ACTION_EXECUTOR.execute(() -> performDockAction(chosenSlot, log));
                        logBounded(log, "kind=dock_focus action=SELECT slot=" + chosenSlot);
                    }
                    continue;
                }
                if (action.type == CarPlayTouchMapper.HardKeyAction.Type.SCROLL_UP
                        || action.type == CarPlayTouchMapper.HardKeyAction.Type.SCROLL_DOWN
                        || action.type == CarPlayTouchMapper.HardKeyAction.Type.SWIPE_UP
                        || action.type == CarPlayTouchMapper.HardKeyAction.Type.SWIPE_DOWN) {
                    int nextSlot = CarDisplayLayout.advanceDockFocusSlot(activeDockFocusSlot, action.type);
                    activeDockFocusSlot = nextSlot;
                    lastDockFocusMs = nowMs;
                    if (comp != null) {
                        comp.setDockKnobFocusSlot(nextSlot);
                    }
                    logBounded(log, "kind=dock_focus action=" + action.type + " slot=" + nextSlot);
                    continue;
                }
                if (action.type == CarPlayTouchMapper.HardKeyAction.Type.SWIPE_RIGHT) {
                    if (surfW > 0 && surfH > 0 && CarPlayAccessibilityService.isServiceEnabled()) {
                        List<KnobFocusNavigator.FocusNode> nodes =
                            CarPlayAccessibilityService.collectFocusableNodesOnDisplay(focusedDisplayId, surfW, surfH);
                        if (!nodes.isEmpty()) {
                            lastDockFocusSlot = activeDockFocusSlot;
                            activeDockFocusSlot = CarDisplayLayout.DOCK_SLOT_NONE;
                            lastDockFocusMs = 0L;
                            KnobFocusNavigator.FocusNode target = KNOB_FOCUS.move(
                                focusedDisplayId, nodes, CarPlayTouchMapper.HardKeyAction.Type.SWIPE_RIGHT, 1, nowMs);
                            if (target != null && comp != null) {
                                comp.setKnobFocusNormalized(
                                    focusedSlot,
                                    target.left / (float) surfW,
                                    target.top / (float) surfH,
                                    target.right / (float) surfW,
                                    target.bottom / (float) surfH);
                                logBounded(log, "kind=knob_focus action=DOCK_TO_APP display=" + focusedDisplayId
                                    + " idx=" + KNOB_FOCUS.getActiveIndex() + "/" + KNOB_FOCUS.getNodeCount()
                                    + " surf=" + surfW + "x" + surfH);
                                continue;
                            }
                        }
                    }
                    lastDockFocusMs = nowMs;
                    continue;
                }
                if (action.type == CarPlayTouchMapper.HardKeyAction.Type.SWIPE_LEFT) {
                    lastDockFocusMs = nowMs;
                    continue;
                }
                continue;
            }

            KnobFocusNavigator.FocusNode activeAppNode = KNOB_FOCUS.currentNode(nowMs);
            if (activeAppNode != null && KNOB_FOCUS.getActiveDisplayId() == focusedDisplayId) {
                if (action.type == CarPlayTouchMapper.HardKeyAction.Type.SELECT) {
                    boolean clicked = CarPlayAccessibilityService.performClickOnNode(focusedDisplayId, activeAppNode);
                    if (!clicked) {
                        long downTs = SystemClock.uptimeMillis();
                        float cx = activeAppNode.centerX();
                        float cy = activeAppNode.centerY();
                        boolean dOk = sendMotionLocked(b, focusedDisplayId, downTs, MotionEvent.ACTION_DOWN, cx, cy);
                        boolean uOk = sendMotionLocked(b, focusedDisplayId, downTs, MotionEvent.ACTION_UP, cx, cy);
                        clicked = dOk && uOk;
                    }
                    logBounded(log, "kind=knob_focus action=SELECT display=" + focusedDisplayId
                        + " x=" + Math.round(activeAppNode.centerX()) + " y=" + Math.round(activeAppNode.centerY())
                        + " ok=" + clicked);
                    continue;
                }
                if (action.type == CarPlayTouchMapper.HardKeyAction.Type.SCROLL_UP
                        || action.type == CarPlayTouchMapper.HardKeyAction.Type.SCROLL_DOWN
                        || action.type == CarPlayTouchMapper.HardKeyAction.Type.SWIPE_LEFT
                        || action.type == CarPlayTouchMapper.HardKeyAction.Type.SWIPE_RIGHT
                        || action.type == CarPlayTouchMapper.HardKeyAction.Type.SWIPE_UP
                        || action.type == CarPlayTouchMapper.HardKeyAction.Type.SWIPE_DOWN) {
                    int prevAppIdx = KNOB_FOCUS.getActiveIndex();
                    if (KnobFocusNavigator.shouldExitToLeftDockOnScrollUp(prevAppIdx, action.type)) {
                        int returnSlot = (lastDockFocusSlot != CarDisplayLayout.DOCK_SLOT_NONE)
                            ? lastDockFocusSlot : CarDisplayLayout.DOCK_SLOT_QUICK_1;
                        KNOB_FOCUS.clear();
                        activeDockFocusSlot = returnSlot;
                        lastDockFocusMs = nowMs;
                        if (comp != null) {
                            comp.setDockKnobFocusSlot(activeDockFocusSlot);
                        }
                        logBounded(log, "kind=dock_focus action=APP_TO_DOCK reason=scroll_up_start slot=" + activeDockFocusSlot);
                        continue;
                    }
                    if (surfW > 0 && surfH > 0 && CarPlayAccessibilityService.isServiceEnabled()) {
                        List<KnobFocusNavigator.FocusNode> nodes =
                            CarPlayAccessibilityService.collectFocusableNodesOnDisplay(focusedDisplayId, surfW, surfH);
                        if (!nodes.isEmpty()) {
                            int steps = (action.type == CarPlayTouchMapper.HardKeyAction.Type.SCROLL_UP
                                    || action.type == CarPlayTouchMapper.HardKeyAction.Type.SCROLL_DOWN)
                                ? Math.max(1, Math.min(4, action.magnitude))
                                : 1;
                            KnobFocusNavigator.FocusNode target = KNOB_FOCUS.move(
                                focusedDisplayId, nodes, action.type, steps, nowMs);
                            if (action.type == CarPlayTouchMapper.HardKeyAction.Type.SWIPE_LEFT
                                    && (target == null || target.nearlySameBounds(activeAppNode))) {
                                int returnSlot = (lastDockFocusSlot != CarDisplayLayout.DOCK_SLOT_NONE)
                                    ? lastDockFocusSlot : CarDisplayLayout.DOCK_SLOT_QUICK_1;
                                KNOB_FOCUS.clear();
                                activeDockFocusSlot = returnSlot;
                                lastDockFocusMs = nowMs;
                                if (comp != null) {
                                    comp.setDockKnobFocusSlot(activeDockFocusSlot);
                                }
                                logBounded(log, "kind=dock_focus action=APP_TO_DOCK reason=swipe_left_edge slot=" + activeDockFocusSlot);
                                continue;
                            }
                            if (target != null && comp != null) {
                                comp.setKnobFocusNormalized(
                                    focusedSlot,
                                    target.left / (float) surfW,
                                    target.top / (float) surfH,
                                    target.right / (float) surfW,
                                    target.bottom / (float) surfH);
                                logBounded(log, "kind=knob_focus action=" + action.type
                                    + " display=" + focusedDisplayId
                                    + " idx=" + KNOB_FOCUS.getActiveIndex() + "/" + KNOB_FOCUS.getNodeCount()
                                    + " bounds=" + target.left + "," + target.top + "-" + target.right + "," + target.bottom);
                                continue;
                            }
                        }
                    }
                    // If app nodes disappeared on SWIPE_LEFT, jump straight to Left Dock.
                    if (action.type == CarPlayTouchMapper.HardKeyAction.Type.SWIPE_LEFT) {
                        int returnSlot = (lastDockFocusSlot != CarDisplayLayout.DOCK_SLOT_NONE)
                            ? lastDockFocusSlot : CarDisplayLayout.DOCK_SLOT_QUICK_1;
                        KNOB_FOCUS.clear();
                        activeDockFocusSlot = returnSlot;
                        lastDockFocusMs = nowMs;
                        if (comp != null) {
                            comp.setDockKnobFocusSlot(activeDockFocusSlot);
                        }
                        logBounded(log, "kind=dock_focus action=APP_TO_DOCK reason=no_nodes slot=" + activeDockFocusSlot);
                    }
                    continue;
                }
                continue;
            }

            // No focus active yet: never inject raw TAB/DPAD keys (which paint ugly Android
            // native focus rectangles across every container). Enter clean Left Dock focus by
            // default, or enter App Content focus when tilting RIGHT.
            if (action.type == CarPlayTouchMapper.HardKeyAction.Type.SWIPE_RIGHT) {
                if (surfW > 0 && surfH > 0 && CarPlayAccessibilityService.isServiceEnabled()) {
                    List<KnobFocusNavigator.FocusNode> nodes =
                        CarPlayAccessibilityService.collectFocusableNodesOnDisplay(focusedDisplayId, surfW, surfH);
                    if (!nodes.isEmpty()) {
                        KnobFocusNavigator.FocusNode target = KNOB_FOCUS.move(
                            focusedDisplayId, nodes, action.type, 1, nowMs);
                        if (target != null && comp != null) {
                            comp.setKnobFocusNormalized(
                                focusedSlot,
                                target.left / (float) surfW,
                                target.top / (float) surfH,
                                target.right / (float) surfW,
                                target.bottom / (float) surfH);
                            logBounded(log, "kind=knob_focus action=ENTER_APP display=" + focusedDisplayId
                                + " idx=" + KNOB_FOCUS.getActiveIndex() + "/" + KNOB_FOCUS.getNodeCount()
                                + " surf=" + surfW + "x" + surfH);
                            continue;
                        }
                    }
                }
                activeDockFocusSlot = CarDisplayLayout.DOCK_SLOT_QUICK_1;
                lastDockFocusMs = nowMs;
                if (comp != null) {
                    comp.setDockKnobFocusSlot(activeDockFocusSlot);
                }
                logBounded(log, "kind=dock_focus action=ENTER_DOCK_FALLBACK slot=" + activeDockFocusSlot);
                continue;
            }

            if (action.type == CarPlayTouchMapper.HardKeyAction.Type.SCROLL_UP
                    || action.type == CarPlayTouchMapper.HardKeyAction.Type.SCROLL_DOWN
                    || action.type == CarPlayTouchMapper.HardKeyAction.Type.SWIPE_LEFT
                    || action.type == CarPlayTouchMapper.HardKeyAction.Type.SWIPE_UP
                    || action.type == CarPlayTouchMapper.HardKeyAction.Type.SWIPE_DOWN
                    || action.type == CarPlayTouchMapper.HardKeyAction.Type.SELECT) {
                int initSlot = (action.type == CarPlayTouchMapper.HardKeyAction.Type.SELECT)
                    ? CarDisplayLayout.DOCK_SLOT_HOME
                    : CarDisplayLayout.advanceDockFocusSlot(CarDisplayLayout.DOCK_SLOT_NONE, action.type);
                activeDockFocusSlot = initSlot;
                lastDockFocusMs = nowMs;
                if (comp != null) {
                    comp.setDockKnobFocusSlot(initSlot);
                }
                logBounded(log, "kind=dock_focus action=ENTER_" + action.type + " slot=" + initSlot);
            }
        }
    }

    private static void performDockAction(int slot, ProbeSession.Log log) {
        notifyUserInteraction();
        if (slot == CarDisplayLayout.DOCK_SLOT_HOME) {
            toggleHomeOverlay(log);
        } else if (slot == CarDisplayLayout.DOCK_SLOT_QUICK_1) {
            setHomeOverlayVisible(false);
            launchWhitelistSlot(0, log);
        } else if (slot == CarDisplayLayout.DOCK_SLOT_QUICK_2) {
            setHomeOverlayVisible(false);
            launchWhitelistSlot(1, log);
        } else if (slot == CarDisplayLayout.DOCK_SLOT_SPLIT_TOGGLE) {
            toggleSplitMode(log);
        } else if (slot == CarDisplayLayout.DOCK_SLOT_BACK) {
            if (isHomeOverlayVisible()) {
                setHomeOverlayVisible(false);
                logBounded(log, "kind=dock action=HOME_CLOSE");
                return;
            }
            IBinder b = daemonBinder;
            int id = (lastFocusedSlot == CarDisplayLayout.SLOT_SECONDARY
                    && secondaryDisplayId > 0 && isSplitModeActive())
                ? secondaryDisplayId : activeDisplayId;
            if (b != null && b.pingBinder() && id > 0) {
                boolean okDown = sendKeyLocked(b, id, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK);
                boolean okUp = sendKeyLocked(b, id, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK);
                logBounded(log, "kind=dock action=BACK display=" + id + " ok=" + (okDown && okUp));
            }
        }
    }

    private static void performHomeOverlayAction(int hit, ProbeSession.Log log) {
        if (hit == CarDisplayLayout.HOME_HIT_CLOSE) {
            setHomeOverlayVisible(false);
            logBounded(log, "kind=home_overlay action=CLOSE");
            return;
        }
        if (hit == CarDisplayLayout.HOME_HIT_SPLIT_TOGGLE) {
            toggleSplitMode(log);
            logBounded(log, "kind=home_overlay action=SPLIT_TOGGLE");
            return;
        }
        if (hit == CarDisplayLayout.HOME_HIT_STOP_SESSION) {
            setHomeOverlayVisible(false);
            requestStopSession();
            return;
        }
        if (hit >= 0) {
            List<AppEntry> entries = getWhitelistAppEntries(appContext);
            setHomeOverlayVisible(false);
            if (hit < entries.size()) {
                String pkg = entries.get(hit).packageName;
                launchPackageOnSlot(pkg, CarDisplayLayout.SLOT_PRIMARY, log);
                logBounded(log, "kind=home_overlay action=LAUNCH pkg=" + pkg);
            }
        }
    }

    /** Returns up to 2 installed whitelisted audio/music apps for standby Right Media Card quick launch. */
    public static List<AppEntry> getStandbyQuickMusicApps(Context context) {
        List<AppEntry> result = new ArrayList<>();
        Context ctx = context != null ? context.getApplicationContext() : appContext;
        if (ctx == null) return result;
        List<AppEntry> entries = getWhitelistAppEntries(ctx);
        for (AppEntry e : entries) {
            if (CarDisplayLayout.classifyAppSlot(e.packageName) == CarDisplayLayout.SLOT_SECONDARY) {
                result.add(e);
                if (result.size() >= 2) break;
            }
        }
        return result;
    }

    private static void performMediaCardAction(int btn, ProbeSession.Log log) {
        Context ctx = appContext;
        if (btn == CarDisplayLayout.MEDIA_BTN_QUICK_MUSIC_1
                || btn == CarDisplayLayout.MEDIA_BTN_QUICK_MUSIC_2) {
            List<AppEntry> quick = getStandbyQuickMusicApps(ctx);
            int idx = (btn == CarDisplayLayout.MEDIA_BTN_QUICK_MUSIC_2 && quick.size() >= 2) ? 1 : 0;
            if (idx < quick.size()) {
                String pkg = quick.get(idx).packageName;
                setHomeOverlayVisible(false);
                launchPackageOnSlot(pkg, CarDisplayLayout.SLOT_PRIMARY, log);
                logBounded(log, "kind=media_card action=QUICK_MUSIC pkg=" + pkg);
            }
            return;
        }
        if (btn == CarDisplayLayout.MEDIA_BTN_PREV) {
            String route = CarMediaSessionTracker.skipPreviousWithRoute(ctx);
            if (activeCompositor != null) activeCompositor.invalidateMediaCard();
            logBounded(log, "kind=media_card action=PREV route=" + route);
        } else if (btn == CarDisplayLayout.MEDIA_BTN_TOGGLE_LYRICS) {
            boolean expanded = activeCompositor != null && activeCompositor.toggleLyricsExpanded();
            logBounded(log, "kind=media_card action=TOGGLE_LYRICS expanded=" + expanded);
        } else if (btn == CarDisplayLayout.MEDIA_BTN_PLAY_PAUSE) {
            String route = CarMediaSessionTracker.playPauseWithRoute(ctx);
            if (activeCompositor != null) activeCompositor.invalidateMediaCard();
            logBounded(log, "kind=media_card action=PLAY_PAUSE route=" + route);
        } else if (btn == CarDisplayLayout.MEDIA_BTN_NEXT) {
            String route = CarMediaSessionTracker.skipNextWithRoute(ctx);
            if (activeCompositor != null) activeCompositor.invalidateMediaCard();
            logBounded(log, "kind=media_card action=NEXT route=" + route);
        } else if (btn == CarDisplayLayout.MEDIA_BTN_SCREEN_POWER) {
            long nowMs = SystemClock.elapsedRealtime();
            if (nowMs - lastMediaScreenPowerToggleMs < DaemonRecoveryPolicy.MEDIA_SCREEN_POWER_DEBOUNCE_MS) {
                logBounded(log, "kind=media_card action=SCREEN_POWER debounced=true");
                return;
            }
            lastMediaScreenPowerToggleMs = nowMs;
            boolean nextOff = !(CarPlaySessionService.isPhysicalScreenOff() || isPhysicalScreenOff());
            if (ctx != null) {
                CarPlaySessionService.togglePhoneScreenOff(ctx);
            } else {
                setPhysicalScreenOff(nextOff);
            }
            logBounded(log, "kind=media_card action=SCREEN_POWER off=" + nextOff);
        } else if (btn == CarDisplayLayout.MEDIA_BTN_EXPAND_APP) {
            String targetPkg = "";
            if (ctx != null) {
                CarMediaSessionTracker.NowPlayingSnapshot snap = CarMediaSessionTracker.queryNowPlaying(ctx);
                if (snap.hasSession && !snap.packageName.isEmpty()) {
                    targetPkg = snap.packageName;
                } else {
                    String[] pair = CarDisplayLayout.resolveDefaultSplitPair(loadInstalledWhitelistPackages(ctx));
                    if (pair[1] != null) targetPkg = pair[1];
                }
            }
            setHomeOverlayVisible(false);
            if (!targetPkg.isEmpty()) {
                launchPackageOnSlot(targetPkg, CarDisplayLayout.SLOT_PRIMARY, log);
            } else {
                launchWhitelistSlot(1, log);
            }
        }
    }

    private static boolean sendMotionLocked(
            IBinder b,
            int displayId,
            long downTime,
            int action,
            float x,
            float y) {
        Parcel data = Parcel.obtain();
        boolean asyncMove = (action == MotionEvent.ACTION_MOVE);
        Parcel reply = asyncMove ? null : Parcel.obtain();
        try {
            data.writeInterfaceToken(CarDisplayProtocol.DESCRIPTOR);
            data.writeInt(displayId);
            data.writeLong(downTime);
            data.writeInt(action);
            data.writeFloat(x);
            data.writeFloat(y);
            if (asyncMove) {
                return b.transact(CarDisplayProtocol.TX_INJECT_MOTION, data, null, IBinder.FLAG_ONEWAY);
            }
            b.transact(CarDisplayProtocol.TX_INJECT_MOTION, data, reply, 0);
            reply.readException();
            return reply.readInt() != 0;
        } catch (Throwable t) {
            return false;
        } finally {
            if (reply != null) reply.recycle();
            data.recycle();
        }
    }

    private static boolean sendKeyWithMetaLocked(
            IBinder b, int displayId, int action, int keyCode, int metaState) {
        if (metaState == 0 || daemonProtocolVersion < CarDisplayProtocol.PROTOCOL_VERSION_V4) {
            return sendKeyLocked(b, displayId, action, keyCode);
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CarDisplayProtocol.DESCRIPTOR);
            data.writeInt(displayId);
            data.writeInt(action);
            data.writeInt(keyCode);
            data.writeInt(metaState);
            b.transact(CarDisplayProtocol.TX_INJECT_KEY_META, data, reply, 0);
            reply.readException();
            return reply.readInt() != 0;
        } catch (Throwable t) {
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static void probePstnCallAudioAsync(final IBinder b, final ProbeSession.Log log) {
        if (b == null || log == null || daemonProtocolVersion < CarDisplayProtocol.PROTOCOL_VERSION_V4) {
            return;
        }
        HID_ACTION_EXECUTOR.execute(() -> {
            if (!b.pingBinder()) return;
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(CarDisplayProtocol.DESCRIPTOR);
                b.transact(CarDisplayProtocol.TX_PROBE_PSTN_CALL_AUDIO, data, reply, 0);
                reply.readException();
                String summary = reply.readString();
                log.event("PSTN_CALL_AUDIO_PROBE", summary != null ? summary : "empty");
            } catch (Throwable t) {
                log.event("PSTN_CALL_AUDIO_PROBE", "err=" + t.getClass().getSimpleName());
            } finally {
                reply.recycle();
                data.recycle();
            }
        });
    }

    private static boolean sendKeyLocked(IBinder b, int displayId, int action, int keyCode) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CarDisplayProtocol.DESCRIPTOR);
            data.writeInt(displayId);
            data.writeInt(action);
            data.writeInt(keyCode);
            b.transact(CarDisplayProtocol.TX_INJECT_KEY, data, reply, 0);
            reply.readException();
            return reply.readInt() != 0;
        } catch (Throwable t) {
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static void logBounded(ProbeSession.Log log, String detail) {
        if (log != null && HID_LOG_COUNT.getAndIncrement() < MAX_HID_LOGS) {
            log.event("VDISPLAY_HID_INJECT", detail);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // App Whitelist Management
    // ---------------------------------------------------------------------------------------------

    public static List<AppEntry> getInstalledLaunchableApps(Context ctx) {
        if (ctx == null) return Collections.emptyList();
        long nowMs = SystemClock.elapsedRealtime();
        synchronized (APPS_CACHE_LOCK) {
            if (cachedLaunchableApps != null && (nowMs - cachedLaunchableAppsMs) < APPS_CACHE_TTL_MS) {
                return new ArrayList<>(cachedLaunchableApps);
            }
            PackageManager pm = ctx.getPackageManager();
            String selfPkg = ctx.getPackageName();
            Intent query = new Intent(Intent.ACTION_MAIN, null);
            query.addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> resolved = pm.queryIntentActivities(query, 0);
            Map<String, AppEntry> dedup = new LinkedHashMap<>();
            for (ResolveInfo ri : resolved) {
                if (ri == null || ri.activityInfo == null) continue;
                String pkg = ri.activityInfo.packageName;
                String act = ri.activityInfo.name;
                if (pkg == null || pkg.isEmpty() || pkg.equals(selfPkg)) continue;
                if (dedup.containsKey(pkg)) continue;
                CharSequence cs = ri.loadLabel(pm);
                String label = (cs != null && cs.length() > 0) ? cs.toString().trim() : pkg;
                dedup.put(pkg, new AppEntry(pkg, act, label));
            }
            List<AppEntry> result = new ArrayList<>(dedup.values());
            Collections.sort(result, Comparator.comparing(a -> a.label.toLowerCase(Locale.ROOT)));
            cachedLaunchableApps = Collections.unmodifiableList(new ArrayList<>(result));
            cachedLaunchableAppsMs = nowMs;
            return result;
        }
    }

    /**
     * Resolves only the user's whitelisted launchable apps using an O(1) memory cache instead of
     * enumerating all 200+ installed launcher activities on the Main Thread.
     */
    public static List<AppEntry> getWhitelistAppEntries(Context ctx) {
        Context target = ctx != null ? ctx : appContext;
        if (target == null) return Collections.emptyList();
        long nowMs = SystemClock.elapsedRealtime();
        synchronized (APPS_CACHE_LOCK) {
            if (cachedWhitelistEntries != null && (nowMs - cachedWhitelistEntriesMs) < APPS_CACHE_TTL_MS) {
                return new ArrayList<>(cachedWhitelistEntries);
            }
            List<String> whitelist = loadWhitelistPackages(target);
            PackageManager pm = target.getPackageManager();
            String selfPkg = target.getPackageName();
            List<AppEntry> entries = new ArrayList<>(whitelist.size());
            for (String pkg : whitelist) {
                if (pkg == null || pkg.isEmpty() || pkg.equals(selfPkg)) continue;
                try {
                    Intent launch = pm.getLaunchIntentForPackage(pkg);
                    if (launch == null || launch.getComponent() == null) continue;
                    String act = launch.getComponent().getClassName();
                    CharSequence cs = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0));
                    String label = (cs != null && cs.length() > 0) ? cs.toString().trim() : pkg;
                    entries.add(new AppEntry(pkg, act, label));
                } catch (Throwable ignored) {}
            }
            cachedWhitelistEntries = Collections.unmodifiableList(new ArrayList<>(entries));
            cachedWhitelistEntriesMs = nowMs;
            return entries;
        }
    }

    /** Returns a cached launcher icon {@link Drawable} for the given package to avoid Main Thread decoding. */
    public static Drawable getCachedAppIcon(Context ctx, String pkg) {
        if (pkg == null || pkg.isEmpty()) return null;
        synchronized (APPS_CACHE_LOCK) {
            Drawable cached = CACHED_APP_ICONS.get(pkg);
            if (cached != null) return cached;
        }
        Context target = ctx != null ? ctx : appContext;
        if (target == null) return null;
        try {
            Drawable d = target.getPackageManager().getApplicationIcon(pkg);
            if (d != null) {
                synchronized (APPS_CACHE_LOCK) {
                    CACHED_APP_ICONS.put(pkg, d);
                }
            }
            return d;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Returns a cached {@link Bitmap} icon for off-thread GL Home Overlay rendering. */
    public static Bitmap getCachedAppIconBitmap(Context ctx, String pkg, int sizePx) {
        if (pkg == null || pkg.isEmpty()) return null;
        int safeSize = Math.max(64, Math.min(160, sizePx));
        synchronized (APPS_CACHE_LOCK) {
            Bitmap cached = CACHED_APP_ICON_BITMAPS.get(pkg);
            if (cached != null && !cached.isRecycled()) {
                return cached;
            }
        }
        Drawable d = getCachedAppIcon(ctx, pkg);
        if (d == null) return null;
        try {
            Bitmap bmp = Bitmap.createBitmap(safeSize, safeSize, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            d.setBounds(0, 0, safeSize, safeSize);
            d.draw(c);
            synchronized (APPS_CACHE_LOCK) {
                Bitmap existing = CACHED_APP_ICON_BITMAPS.get(pkg);
                if (existing != null && !existing.isRecycled()) {
                    bmp.recycle();
                    return existing;
                }
                CACHED_APP_ICON_BITMAPS.put(pkg, bmp);
            }
            return bmp;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Pre-warms whitelist entries, icons, Dock labels/bitmaps, and battery off the Main Thread. */
    public static void warmWhitelistCacheAsync(Context ctx) {
        final Context target = ctx != null ? ctx.getApplicationContext() : appContext;
        if (target == null) return;
        HID_ACTION_EXECUTOR.execute(() -> {
            try {
                List<AppEntry> entries = getWhitelistAppEntries(target);
                for (AppEntry e : entries) {
                    getCachedAppIconBitmap(target, e.packageName, 112);
                }
                getQuickDockLabels();
                getQuickDockBitmaps(96);
                getPhoneBatteryPercent();
                CarDisplayGlCompositor comp = activeCompositor;
                if (comp != null) {
                    comp.invalidateHomeOverlay();
                }
            } catch (Throwable ignored) {}
        });
    }

    public static List<String> loadWhitelistPackages(Context ctx) {
        Context target = ctx != null ? ctx : appContext;
        if (target == null) return Collections.emptyList();
        SharedPreferences sp = target.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        if (!sp.getBoolean(PREF_WHITELIST_SEEDED, false)) {
            seedDefaultWhitelist(target);
        }
        String raw = sp.getString(PREF_WHITELIST_PKGS, "");
        if (raw == null || raw.trim().isEmpty()) return Collections.emptyList();
        List<String> list = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String part : raw.split(",")) {
            String clean = part.trim();
            if (!clean.isEmpty() && seen.add(clean)) {
                list.add(clean);
            }
        }
        return list;
    }

    public static List<String> loadInstalledWhitelistPackages(Context ctx) {
        long nowMs = SystemClock.elapsedRealtime();
        synchronized (DOCK_CACHE_LOCK) {
            if (cachedInstalledWhitelist != null && (nowMs - cachedInstalledWhitelistMs) < IPC_CACHE_TTL_MS) {
                return new ArrayList<>(cachedInstalledWhitelist);
            }
        }
        Context target = ctx != null ? ctx : appContext;
        List<String> raw = loadWhitelistPackages(target);
        if (target == null || raw.isEmpty()) return raw;
        PackageManager pm = target.getPackageManager();
        List<String> installed = new ArrayList<>(raw.size());
        for (String pkg : raw) {
            try {
                if (pm.getLaunchIntentForPackage(pkg) != null) {
                    installed.add(pkg);
                }
            } catch (Throwable ignored) {}
        }
        synchronized (DOCK_CACHE_LOCK) {
            cachedInstalledWhitelist = Collections.unmodifiableList(new ArrayList<>(installed));
            cachedInstalledWhitelistMs = nowMs;
        }
        return installed;
    }

    public static void saveWhitelistPackages(Context ctx, List<String> packages) {
        Context target = ctx != null ? ctx : appContext;
        if (target == null) return;
        Set<String> seen = new LinkedHashSet<>();
        StringBuilder sb = new StringBuilder();
        if (packages != null) {
            for (String p : packages) {
                if (p == null) continue;
                String clean = p.trim();
                if (!clean.isEmpty() && seen.add(clean)) {
                    if (sb.length() > 0) sb.append(',');
                    sb.append(clean);
                }
            }
        }
        target.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_WHITELIST_PKGS, sb.toString())
            .putBoolean(PREF_WHITELIST_SEEDED, true)
            .apply();
        synchronized (DOCK_CACHE_LOCK) {
            cachedDockPkg0 = "";
            cachedDockPkg1 = "";
            cachedInstalledWhitelist = null;
            cachedInstalledWhitelistMs = 0L;
            cachedDockLabels = null;
            cachedDockLabelsMs = 0L;
        }
        synchronized (APPS_CACHE_LOCK) {
            cachedWhitelistEntries = null;
            cachedWhitelistEntriesMs = 0L;
        }
        warmWhitelistCacheAsync(target);
        if (activeCompositor != null) {
            activeCompositor.invalidateDock();
            activeCompositor.invalidateHomeOverlay();
        }
        notifyListeners();
    }

    private static void seedDefaultWhitelist(Context ctx) {
        List<AppEntry> apps = getInstalledLaunchableApps(ctx);
        List<String> installed = new ArrayList<>(apps.size());
        for (AppEntry e : apps) {
            installed.add(e.packageName);
        }
        List<String> defaults = CarDisplayLayout.resolveDefaultWhitelist(installed);
        saveWhitelistPackages(ctx, defaults);
    }

    public static void notifyExternalStateChanged() {
        notifyListeners();
    }

    private static void notifyListeners() {
        MAIN.post(() -> {
            for (StateListener l : LISTENERS) {
                try {
                    l.onCarDisplayStateChanged();
                } catch (Throwable ignored) {}
            }
        });
    }
}
