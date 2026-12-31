// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.app.ActivityOptions;
import android.app.Application;
import android.app.Instrumentation;
import android.content.AttributionSource;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.media.AudioRecord;
import android.media.AudioRecordingConfiguration;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Looper;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Parcelable;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Display;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import dev.carbridge.probe.domain.AppCatalog;
import dev.carbridge.probe.domain.AudioPcmProcessor;
import dev.carbridge.probe.domain.CarDisplayLayout;
import dev.carbridge.probe.domain.CarPlayTelephonyProtocol;
import dev.carbridge.probe.domain.AdbPairingParser;
import dev.carbridge.probe.domain.DaemonRecoveryPolicy;
import dev.carbridge.probe.domain.HeadlessScreenState;
import dev.carbridge.probe.domain.IpcSecurityPolicy;
import dev.carbridge.probe.domain.VoipCallAudioPolicy;

/**
 * Standalone privileged daemon started via Shizuku ({@code newProcess}) or ADB ({@code app_process})
 * running with UID 2000 ({@code com.android.shell}) or UID 0.
 *
 * <p>Creates and manages an independent landscape {@link VirtualDisplay}, injects multi-display
 * touch/key {@link InputEvent}s via {@code InputManager}, and launches whitelisted apps directly
 * onto that display without touching the phone's physical screen.
 */
public final class CarDisplayDaemon {

    private static final String SHELL_PACKAGE = "com.android.shell";
    private static final File DEV_NULL = new File("/dev/null");

    private static final int VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH = 1 << 6;
    private static final int VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 << 8;
    private static final int VIRTUAL_DISPLAY_FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS = 1 << 9;
    private static final int VIRTUAL_DISPLAY_FLAG_TRUSTED = 1 << 10;
    private static final int VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP = 1 << 11;
    private static final int VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED = 1 << 12;
    private static final int VIRTUAL_DISPLAY_FLAG_TOUCH_FEEDBACK_DISABLED = 1 << 13;
    private static final int VIRTUAL_DISPLAY_FLAG_OWN_FOCUS = 1 << 14;
    private static final int VIRTUAL_DISPLAY_FLAG_DEVICE_DISPLAY_GROUP = 1 << 15;

    private static final int INJECT_INPUT_EVENT_MODE_ASYNC = 0;
    private static final int INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH = 2;
    private static final int VDM_LOCK_STATE_ALWAYS_UNLOCKED = 1;

    private static final int MAX_DISPLAY_CONTROL_LOAD_ATTEMPTS = 3;
    private static volatile Class<?> cachedDisplayControlClass = null;
    private static volatile boolean displayControlLoadAttempted = false;
    private static volatile int displayControlLoadAttempts = 0;
    private static final Object DISPLAY_CONTROL_LOCK = new Object();

    private final Object displayLock = new Object();
    private final String authority;
    private final String registrationToken;
    private volatile int allowedAppUid = -1;
    private volatile long lastAllowedAppUidRefreshMs = 0L;
    private final Context shellContext;
    private final IInterface activityManager;
    private final DisplayManager displayManager;
    private final Object inputInjector;
    private final Method injectInputEventMethod;
    private final Method setDisplayIdMethod;
    private final CarDisplayBinder binder = new CarDisplayBinder();
    private final Set<String> compatOverriddenPackages = Collections.synchronizedSet(new LinkedHashSet<>());
    private final Set<String> prewarmedOnlyCompatPackages = Collections.synchronizedSet(new LinkedHashSet<>());
    private final Set<Integer> freeformLandscapeTaskIds = Collections.synchronizedSet(new LinkedHashSet<>());
    private final java.util.concurrent.ConcurrentHashMap<String, Boolean> manifestCompatCache =
        new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, String> manifestCompatReasonCache =
        new java.util.concurrent.ConcurrentHashMap<>();
    private volatile String lastCompatDiag = "none";

    private VirtualDisplay activeVirtualDisplay;
    private Object activeVirtualDevice;
    private int activeDisplayId = Display.INVALID_DISPLAY;
    private int activeDisplayGroupId = 0;
    private int activeVirtualDisplayWidth = 0;
    private int activeVirtualDisplayHeight = 0;
    private int activeVirtualDisplayDpi = 0;
    private VirtualDisplay secondaryVirtualDisplay;
    private int secondaryDisplayId = Display.INVALID_DISPLAY;
    private VirtualDisplay appVirtualDisplay;
    private int appDisplayId = Display.INVALID_DISPLAY;
    private int appVirtualDisplayWidth = 0;
    private int appVirtualDisplayHeight = 0;
    private int appVirtualDisplayDpi = 0;
    private String savedOriginalFontScale = null;
    private String savedOriginalBrightnessMode = null;
    private boolean brightnessModifiedByDaemon = false;
    private String savedOriginalBrightnessValue = null;
    private String savedOriginalBrightnessFloat = null;
    private volatile boolean physicalDisplayForcedOff = false;
    private final Object powerLock = new Object();
    private PowerManager.WakeLock headlessDisplayWakeLock;

    private final Object audioLock = new Object();
    private volatile AudioRecord activeAudioRecord;
    private Object activeMainAudioPolicy;
    private ParcelFileDescriptor audioPipeWriteEnd;
    private volatile FileOutputStream activeAudioPipeOut;
    private Thread audioCaptureThread;
    private volatile boolean audioStopRequested;
    private volatile boolean audioCaptureActive = false;
    private boolean audioCaptureStrictExcludeNav = false;
    private int audioCaptureSampleRate = 48_000;
    private int audioCaptureChannels = 2;
    private int audioCaptureFrameBytes = 1024 * 2 * 2;
    private volatile boolean voipSuppressCommOverlay = false;
    private Object activeCommAudioPolicy;
    private AudioRecord activeCommAudioRecord;
    private Thread commAudioCaptureThread;
    private final Object commQueueLock = new Object();
    private final ArrayDeque<byte[]> commPcmQueue = new ArrayDeque<>();
    private volatile long lastCommAudioActiveMs = 0L;
    private volatile String lastCommPolicyStatus = "uninit";

    private final Object voipMonitorLock = new Object();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService voipEvalExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "CarBridge-VoIP-Eval");
        t.setDaemon(true);
        return t;
    });
    private AudioManager.AudioPlaybackCallback voipPlaybackCallback;
    private AudioManager.AudioRecordingCallback voipRecordingCallback;
    private AudioManager.OnModeChangedListener voipModeListener;
    private boolean voipMonitorRegistered = false;
    private volatile boolean voipDuplexLatched = false;
    private volatile long lastVoipRecordingSeenMs = 0L;
    private volatile boolean postCallCaptureRefreshNeeded = false;
    private volatile long postCallWatchUntilMs = 0L;
    private volatile int postCallSilentRefreshCount = 0;
    private volatile int postCallNavRefreshCount;
    private volatile AudioRecord preCallMainRecord;
    private volatile AudioRecord preCallNavRecord;
    private volatile long lastMainFrameMs;
    private volatile long lastMainSignalMs;
    private volatile boolean postCallMainSignalConfirmed = false;
    private volatile long lastNavFrameMs;
    private long mediaActiveSinceMs;
    private final Runnable voipDelayedRecheckTask = () -> scheduleVoipEval("grace_timer");
    private final Runnable postCallCaptureRefreshTask = () -> {
        try {
            long window = postCallWatchUntilMs;
            voipEvalExecutor.execute(() -> runPostCallCaptureRefresh(window));
        } catch (Exception ignored) {}
    };
    private final ProVoipDuplexBridge voipBridge = new ProVoipDuplexBridge(new ProVoipDuplexBridge.Host() {
        @Override public Context getShellContext() { return shellContext; }
        @Override public AudioManager getShellAudioManager() { return CarDisplayDaemon.this.getShellAudioManager(); }
        @Override public void applyCommOverlayVoipSuspension(boolean suspend) { CarDisplayDaemon.this.applyCommOverlayVoipSuspension(suspend); }
        @Override public void scheduleVoipEval(String reason) { CarDisplayDaemon.this.scheduleVoipEval(reason); }
        @Override public void unregisterAudioPolicySyncQuiet(Object audioPolicy) { CarDisplayDaemon.this.unregisterAudioPolicySyncQuiet(audioPolicy); }
        @Override public int[] resolveInstalledPackageUids(String... pkgs) { return CarDisplayDaemon.this.resolveInstalledPackageUids(pkgs); }
        @Override public int getPlaybackConfigUid(AudioPlaybackConfiguration cfg) { return CarDisplayDaemon.getPlaybackConfigUid(cfg); }
        @Override public boolean isPlaybackConfigActive(AudioPlaybackConfiguration cfg) { return CarDisplayDaemon.isPlaybackConfigActive(cfg); }
        @Override public AudioDeviceInfo getPlaybackConfigDevice(AudioPlaybackConfiguration cfg) { return CarDisplayDaemon.getPlaybackConfigDevice(cfg); }
        @Override public int getRecordingConfigUid(AudioRecordingConfiguration cfg) { return CarDisplayDaemon.getRecordingConfigUid(cfg); }
        @Override public String inspectClassMethodCount(String className, String methodName) { return CarDisplayDaemon.inspectClassMethodCount(className, methodName); }
    });

    private final Object navAudioLock = new Object();
    private volatile AudioRecord activeNavAudioRecord;
    private Object activeNavAudioPolicy;
    private ParcelFileDescriptor navAudioPipeWriteEnd;
    private volatile FileOutputStream activeNavAudioPipeOut;
    private int navAudioCaptureSampleRate = 48_000;
    private int navAudioCaptureChannels = 2;
    private Thread navAudioCaptureThread;
    private volatile boolean navAudioStopRequested;
    private volatile String lastNavCaptureStatus = "uninit";

    private final Object pstnLock = new Object();
    private AudioRecord activePstnDownlinkRecord;
    private AudioTrack activePstnUplinkTrack;
    private ParcelFileDescriptor pstnDlWriteEnd;
    private ParcelFileDescriptor pstnUlReadEnd;
    private Thread pstnDlThread;
    private Thread pstnUlThread;
    private Thread pstnWatchdogThread;
    private final IBinder pstnModeToken = new Binder();
    private volatile boolean pstnStopRequested;
    private volatile boolean pstnModeRedirectApplied;
    private volatile boolean pstnModeSetViaBinder;
    private volatile int savedVoiceCallVolume = -1;
    private volatile boolean incallMusicParamApplied;
    private volatile boolean voiceTxControlParamApplied = false;
    private volatile boolean pstnMicMutedByUs;
    private volatile boolean savedMicMuteState;

    public static void main(String[] args) {
        String auth = (args != null && args.length > 0 && args[0] != null && !args[0].trim().isEmpty())
            ? args[0].trim()
            : CarDisplayProtocol.AUTHORITY;
        String regToken = IpcSecurityPolicy.extractTokenArg(args);
        Looper.prepareMainLooper();
        try {
            CarDisplayDaemon daemon = new CarDisplayDaemon(auth, regToken);
            daemon.startRegistrationLoop();
            System.out.println("CARBRIDGE_DAEMON_READY uid=" + Process.myUid() + " auth=" + auth);
            System.out.flush();
            Looper.loop();
        } catch (Throwable t) {
            System.err.println("CARBRIDGE_DAEMON_FATAL " + t.getClass().getName() + ": " + t.getMessage());
            t.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private CarDisplayDaemon(String authority, String registrationToken) throws Exception {
        this.authority = authority;
        this.registrationToken = registrationToken;
        this.shellContext = initShellEnvironment();
        this.allowedAppUid = resolveAppUid(shellContext);
        this.activityManager = obtainActivityManager();
        this.displayManager = createDisplayManager(shellContext);

        Object inj = null;
        Method injMethod = null;
        try {
            Object svc = shellContext.getSystemService(Context.INPUT_SERVICE);
            if (svc != null) {
                injMethod = svc.getClass().getMethod("injectInputEvent", InputEvent.class, int.class);
                inj = svc;
            }
        } catch (Throwable ignored) {}
        if (inj == null) {
            try {
                Class<?> imgClass = Class.forName("android.hardware.input.InputManagerGlobal");
                Object img = imgClass.getMethod("getInstance").invoke(null);
                if (img != null) {
                    injMethod = img.getClass().getMethod("injectInputEvent", InputEvent.class, int.class);
                    inj = img;
                }
            } catch (Throwable ignored) {}
        }
        this.inputInjector = inj;
        this.injectInputEventMethod = injMethod;
        this.setDisplayIdMethod = InputEvent.class.getMethod("setDisplayId", int.class);
    }

    private static Context initShellEnvironment() throws Exception {
        Class<?> atClass = Class.forName("android.app.ActivityThread");
        Constructor<?> atCtor = atClass.getDeclaredConstructor();
        atCtor.setAccessible(true);
        Object at = atCtor.newInstance();

        Field sCurrentAtField = atClass.getDeclaredField("sCurrentActivityThread");
        sCurrentAtField.setAccessible(true);
        sCurrentAtField.set(null, at);

        Field mSystemThreadField = atClass.getDeclaredField("mSystemThread");
        mSystemThreadField.setAccessible(true);
        mSystemThreadField.setBoolean(at, true);

        try {
            Class<?> ccClass = Class.forName("android.app.ConfigurationController");
            Class<?> atiClass = Class.forName("android.app.ActivityThreadInternal");
            Constructor<?> ccCtor = ccClass.getDeclaredConstructor(atiClass);
            ccCtor.setAccessible(true);
            Object cc = ccCtor.newInstance(at);
            Field ccField = atClass.getDeclaredField("mConfigurationController");
            ccField.setAccessible(true);
            ccField.set(at, cc);
        } catch (Throwable ignored) {}

        try {
            Class<?> bindDataClass = Class.forName("android.app.ActivityThread$AppBindData");
            Constructor<?> bindCtor = bindDataClass.getDeclaredConstructor();
            bindCtor.setAccessible(true);
            Object bindData = bindCtor.newInstance();
            ApplicationInfo appInfo = new ApplicationInfo();
            appInfo.packageName = SHELL_PACKAGE;
            Field appInfoField = bindDataClass.getDeclaredField("appInfo");
            appInfoField.setAccessible(true);
            appInfoField.set(bindData, appInfo);
            Field mBoundField = atClass.getDeclaredField("mBoundApplication");
            mBoundField.setAccessible(true);
            mBoundField.set(at, bindData);
        } catch (Throwable ignored) {}

        Method getSysCtxMethod = atClass.getDeclaredMethod("getSystemContext");
        Context baseCtx = (Context) getSysCtxMethod.invoke(at);
        Context fakeCtx = new ShellContext(baseCtx);

        try {
            Application app = Instrumentation.newApplication(Application.class, fakeCtx);
            Field mInitAppField = atClass.getDeclaredField("mInitialApplication");
            mInitAppField.setAccessible(true);
            mInitAppField.set(at, app);
        } catch (Throwable ignored) {}

        return fakeCtx;
    }

    private static IInterface obtainActivityManager() throws Exception {
        Class<?> amNative = Class.forName("android.app.ActivityManagerNative");
        Method getDefault = amNative.getDeclaredMethod("getDefault");
        return (IInterface) getDefault.invoke(null);
    }

    private static DisplayManager createDisplayManager(Context ctx) throws Exception {
        Constructor<DisplayManager> ctor = DisplayManager.class.getDeclaredConstructor(Context.class);
        ctor.setAccessible(true);
        return ctor.newInstance(ctx);
    }

    private static final class ShellContext extends ContextWrapper {
        ShellContext(Context base) {
            super(base);
        }

        @Override
        public String getPackageName() {
            return SHELL_PACKAGE;
        }

        @Override
        public String getOpPackageName() {
            return SHELL_PACKAGE;
        }

        @Override
        public AttributionSource getAttributionSource() {
            return new AttributionSource.Builder(Process.myUid())
                .setPackageName(SHELL_PACKAGE)
                .build();
        }

        @Override
        public Context getApplicationContext() {
            return this;
        }

        @Override
        public Context createPackageContext(String packageName, int flags) {
            return this;
        }

        @Override
        public Object getSystemService(String name) {
            Object svc = super.getSystemService(name);
            if (svc != null && (Context.CLIPBOARD_SERVICE.equals(name)
                    || "semclipboard".equals(name)
                    || Context.ACTIVITY_SERVICE.equals(name)
                    || Context.AUDIO_SERVICE.equals(name)
                    || Context.TELEPHONY_SERVICE.equals(name)
                    || Context.TELECOM_SERVICE.equals(name))) {
                patchServiceContextFields(svc, this);
            }
            return svc;
        }

        private static void patchServiceContextFields(Object svc, Context target) {
            String[] fieldNames = new String[] { "mContext", "mApplicationContext", "mOriginalContext" };
            for (Class<?> cls = svc.getClass(); cls != null && cls != Object.class; cls = cls.getSuperclass()) {
                for (String fname : fieldNames) {
                    try {
                        Field f = cls.getDeclaredField(fname);
                        if (Context.class.isAssignableFrom(f.getType())) {
                            f.setAccessible(true);
                            f.set(svc, target);
                        }
                    } catch (Throwable ignored) {}
                }
            }
        }
    }

    private void startRegistrationLoop() {
        Thread t = new Thread(() -> {
            final IBinder token = new Binder();
            while (true) {
                try {
                    IBinder appToken = registerWithAppOnce(token);
                    if (appToken != null && appToken.pingBinder()) {
                        final Object disconnectSignal = new Object();
                        final AtomicBoolean dead = new AtomicBoolean(false);
                        IBinder.DeathRecipient dr = () -> {
                            dead.set(true);
                            synchronized (disconnectSignal) {
                                disconnectSignal.notifyAll();
                            }
                        };
                        appToken.linkToDeath(dr, 0);
                        while (!dead.get() && appToken.pingBinder()) {
                            synchronized (disconnectSignal) {
                                disconnectSignal.wait(5000L);
                            }
                        }
                        try { appToken.unlinkToDeath(dr, 0); } catch (Throwable ignored) {}
                        releaseActiveDisplay();
                    }
                } catch (Throwable ignored) {}
                try {
                    Thread.sleep(2000L);
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }, "CarBridge-Daemon-Registrar");
        t.setDaemon(true);
        t.start();
    }

    private IBinder registerWithAppOnce(IBinder token) {
        Object provider = null;
        try {
            Method getProv;
            boolean newVer = true;
            try {
                getProv = activityManager.getClass().getMethod(
                    "getContentProviderExternal", String.class, int.class, IBinder.class, String.class);
            } catch (NoSuchMethodException e) {
                getProv = activityManager.getClass().getMethod(
                    "getContentProviderExternal", String.class, int.class, IBinder.class);
                newVer = false;
            }
            Object holder = newVer
                ? getProv.invoke(activityManager, authority, 0, token, "carbridge_daemon")
                : getProv.invoke(activityManager, authority, 0, token);
            if (holder == null) return null;
            Field provField = holder.getClass().getDeclaredField("provider");
            provField.setAccessible(true);
            provider = provField.get(holder);
            if (provider == null) return null;

            Bundle extras = new Bundle();
            extras.putBinder(CarDisplayProtocol.EXTRA_DAEMON_BINDER, binder);
            if (registrationToken != null && !registrationToken.isEmpty()) {
                extras.putString(CarDisplayProtocol.EXTRA_REG_TOKEN, registrationToken);
            }
            AttributionSource attr = new AttributionSource.Builder(Process.myUid())
                .setPackageName(SHELL_PACKAGE)
                .build();
            Method callMethod = provider.getClass().getMethod(
                "call", AttributionSource.class, String.class, String.class, String.class, Bundle.class);
            Bundle reply = (Bundle) callMethod.invoke(
                provider, attr, authority, CarDisplayProtocol.METHOD_REGISTER_DISPLAY_DAEMON, null, extras);
            return reply != null ? reply.getBinder(CarDisplayProtocol.EXTRA_APP_TOKEN) : null;
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (provider != null) {
                try {
                    Method remProv = activityManager.getClass().getMethod(
                        "removeContentProviderExternal", String.class, IBinder.class);
                    remProv.invoke(activityManager, authority, token);
                } catch (Throwable ignored) {}
            }
        }
    }

    private String createVirtualDisplay(int width, int height, int dpi, Surface surface, int[] outDisplayId) {
        synchronized (displayLock) {
            releaseActiveDisplayLocked();
            VirtualDisplay[] outVd = new VirtualDisplay[1];
            String tier = createVirtualDisplayWithTiers(
                "CarBridge-CarDisplay", width, height, dpi, surface, outDisplayId, outVd);
            if (outVd[0] != null) {
                activeVirtualDisplay = outVd[0];
                activeDisplayId = outDisplayId[0];
                activeVirtualDisplayWidth = Math.max(240, width) & ~1;
                activeVirtualDisplayHeight = Math.max(240, height) & ~1;
                activeVirtualDisplayDpi = Math.max(160, Math.min(640, dpi));
                activeDisplayGroupId = detectDisplayGroupId(outVd[0].getDisplay(), activeDisplayId);
                try {
                    PowerManager pm = shellContext != null
                        ? (PowerManager) shellContext.getSystemService(Context.POWER_SERVICE) : null;
                    if (pm != null && !pm.isInteractive()) {
                        wakeUpVirtualDisplay();
                    }
                } catch (Throwable ignored) {}
            }
            return tier;
        }
    }

    private String createSecondaryVirtualDisplay(int width, int height, int dpi, Surface surface, int[] outDisplayId) {
        synchronized (displayLock) {
            releaseSecondaryDisplayLocked();
            VirtualDisplay[] outVd = new VirtualDisplay[1];
            String tier = createVirtualDisplayWithTiers(
                "CarBridge-CarDisplay-Right", width, height, dpi, surface, outDisplayId, outVd);
            if (outVd[0] != null) {
                secondaryVirtualDisplay = outVd[0];
                secondaryDisplayId = outDisplayId[0];
            }
            return tier;
        }
    }

    private String createAppVirtualDisplay(int width, int height, int dpi, Surface surface, int[] outDisplayId) {
        synchronized (displayLock) {
            releaseAppDisplayLocked();
            VirtualDisplay[] outVd = new VirtualDisplay[1];
            String tier = createVirtualDisplayWithTiers(
                "CarBridge-AppDisplay", width, height, dpi, surface, outDisplayId, outVd);
            if (outVd[0] != null) {
                appVirtualDisplay = outVd[0];
                appDisplayId = outDisplayId[0];
                appVirtualDisplayWidth = Math.max(240, width) & ~1;
                appVirtualDisplayHeight = Math.max(240, height) & ~1;
                appVirtualDisplayDpi = Math.max(160, Math.min(640, dpi));
            }
            return tier;
        }
    }

    private boolean resizeAppDisplay(int width, int height, int dpi) {
        synchronized (displayLock) {
            if (appVirtualDisplay == null) return false;
            try {
                int safeW = Math.max(240, width) & ~1;
                int safeH = Math.max(240, height) & ~1;
                int safeDpi = Math.max(160, Math.min(640, dpi));
                appVirtualDisplay.resize(safeW, safeH, safeDpi);
                appVirtualDisplayWidth = safeW;
                appVirtualDisplayHeight = safeH;
                appVirtualDisplayDpi = safeDpi;
                return true;
            } catch (Throwable t) {
                return false;
            }
        }
    }

    private boolean setAppDisplaySurface(Surface surface) {
        synchronized (displayLock) {
            if (appVirtualDisplay == null) return false;
            try {
                appVirtualDisplay.setSurface(surface);
                return true;
            } catch (Throwable t) {
                return false;
            }
        }
    }

    private String createVirtualDisplayWithTiers(
            String name,
            int width,
            int height,
            int dpi,
            Surface surface,
            int[] outDisplayId,
            VirtualDisplay[] outVd) {
        int safeW = Math.max(240, width) & ~1;
        int safeH = Math.max(240, height) & ~1;
        int safeDpi = Math.max(160, Math.min(640, dpi));

        // Tier 0 (Android 14+): attempt VirtualDeviceManager with LOCK_STATE_ALWAYS_UNLOCKED
        // so the virtual display bypasses Keyguard natively across OEMs when permitted.
        if (Build.VERSION.SDK_INT >= 34 && "CarBridge-CarDisplay".equals(name)) {
            VirtualDisplay vdmVd = tryCreateVdmAlwaysUnlockedDisplay(name, safeW, safeH, safeDpi, surface);
            if (vdmVd != null && vdmVd.getDisplay() != null) {
                int did = vdmVd.getDisplay().getDisplayId();
                outVd[0] = vdmVd;
                outDisplayId[0] = did;
                configureDisplayLandscapePolicy(did);
                return "tier0_vdm_always_unlocked";
            }
        }

        boolean isSamsung = isSamsungDevice();
        // Intentionally omit VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL so living user apps
        // (e.g. Amap navigation, music players) migrate smoothly back to Display #0 instead of
        // being destroyed when the virtual display disconnects or hot-recovers.
        // Also omit VIRTUAL_DISPLAY_FLAG_DEVICE_DISPLAY_GROUP (1<<15): on Android 14+, setting it
        // overrides OWN_DISPLAY_GROUP and forces the virtual display into shell's DisplayGroup 0,
        // preventing independent display-group power sleep.
        // On Samsung One UI, omit VIRTUAL_DISPLAY_FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS because
        // One UI Keyguard attaches a lockscreen overlay onto displays carrying that flag.
        int tier1Flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
            | DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
            | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
            | VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH
            | (isSamsung ? 0 : VIRTUAL_DISPLAY_FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS)
            | VIRTUAL_DISPLAY_FLAG_TRUSTED
            | VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP
            | VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED
            | VIRTUAL_DISPLAY_FLAG_TOUCH_FEEDBACK_DISABLED;
        if (Build.VERSION.SDK_INT >= 34) {
            tier1Flags |= VIRTUAL_DISPLAY_FLAG_OWN_FOCUS;
        }
        int tier2OwnGroupFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
            | DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
            | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
            | VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH
            | VIRTUAL_DISPLAY_FLAG_TRUSTED
            | VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP
            | VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED;
        if (Build.VERSION.SDK_INT >= 34) {
            tier2OwnGroupFlags |= VIRTUAL_DISPLAY_FLAG_OWN_FOCUS;
        }
        int tier3Flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
            | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
            | VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH
            | VIRTUAL_DISPLAY_FLAG_TRUSTED
            | VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP
            | VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED;
        int tier4Flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
            | DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
            | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
            | VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH;

        int[] tiers = new int[] { tier1Flags, tier2OwnGroupFlags, tier3Flags, tier4Flags };
        String[] names = new String[] {
            isSamsung ? "tier1_trusted_samsung_unlocked" : "tier1_trusted_decor",
            "tier2_trusted_own_group",
            "tier3_trusted_core",
            "tier4_public_presentation"
        };

        for (int i = 0; i < tiers.length; i++) {
            try {
                VirtualDisplay vd = displayManager.createVirtualDisplay(
                    name, safeW, safeH, safeDpi, surface, tiers[i]);
                if (vd != null && vd.getDisplay() != null) {
                    int did = vd.getDisplay().getDisplayId();
                    outVd[0] = vd;
                    outDisplayId[0] = did;
                    configureDisplayLandscapePolicy(did);
                    return names[i];
                }
                if (vd != null) {
                    try { vd.release(); } catch (Throwable ignored) {}
                }
            } catch (Throwable t) {
                // Try progressively less privileged flags if device blocks trusted flags.
            }
        }
        outVd[0] = null;
        outDisplayId[0] = Display.INVALID_DISPLAY;
        return "failed";
    }

    private static boolean isSamsungDevice() {
        return HeadlessScreenState.requiresTouchBlanking(Build.MANUFACTURER);
    }

    private VirtualDisplay tryCreateVdmAlwaysUnlockedDisplay(
            String name, int w, int h, int dpi, Surface surface) {
        try {
            Object vdm = shellContext.getSystemService("virtualdevice");
            if (vdm == null) return null;
            Class<?> paramsBuilderCls = Class.forName("android.companion.virtual.VirtualDeviceParams$Builder");
            Object builder = paramsBuilderCls.getConstructor().newInstance();
            paramsBuilderCls.getMethod("setName", String.class).invoke(builder, "CarBridgeVDM");
            paramsBuilderCls.getMethod("setLockState", int.class).invoke(builder, VDM_LOCK_STATE_ALWAYS_UNLOCKED);
            Object params = paramsBuilderCls.getMethod("build").invoke(builder);
            Class<?> paramsCls = Class.forName("android.companion.virtual.VirtualDeviceParams");
            Method createVd = vdm.getClass().getMethod("createVirtualDevice", int.class, paramsCls);
            Object vdev = createVd.invoke(vdm, 0, params);
            if (vdev == null) return null;
            Class<?> cfgBuilderCls = Class.forName("android.hardware.display.VirtualDisplayConfig$Builder");
            Object cfgBuilder = cfgBuilderCls.getConstructor(String.class, int.class, int.class, int.class)
                .newInstance(name, w, h, dpi);
            int vdmFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                | VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH
                | VIRTUAL_DISPLAY_FLAG_TRUSTED
                | VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED;
            cfgBuilderCls.getMethod("setFlags", int.class).invoke(cfgBuilder, vdmFlags);
            if (surface != null) {
                cfgBuilderCls.getMethod("setSurface", Surface.class).invoke(cfgBuilder, surface);
            }
            Object cfg = cfgBuilderCls.getMethod("build").invoke(cfgBuilder);
            Class<?> cfgCls = Class.forName("android.hardware.display.VirtualDisplayConfig");
            Method createDisplay = vdev.getClass().getMethod(
                "createVirtualDisplay", cfgCls, java.util.concurrent.Executor.class, VirtualDisplay.Callback.class);
            VirtualDisplay vd = (VirtualDisplay) createDisplay.invoke(vdev, cfg, null, null);
            if (vd != null && vd.getDisplay() != null) {
                closeActiveVirtualDeviceLocked();
                activeVirtualDevice = vdev;
                return vd;
            }
            try { vdev.getClass().getMethod("close").invoke(vdev); } catch (Throwable ignored) {}
        } catch (Throwable ignored) {
        }
        return null;
    }

    private void closeActiveVirtualDeviceLocked() {
        if (activeVirtualDevice != null) {
            try {
                activeVirtualDevice.getClass().getMethod("close").invoke(activeVirtualDevice);
            } catch (Throwable ignored) {}
            activeVirtualDevice = null;
        }
    }

    private boolean setDisplaySurface(Surface surface) {
        synchronized (displayLock) {
            if (activeVirtualDisplay == null) return false;
            try {
                activeVirtualDisplay.setSurface(surface);
                return true;
            } catch (Throwable t) {
                return false;
            }
        }
    }

    private boolean resizeDisplay(int width, int height, int dpi) {
        synchronized (displayLock) {
            if (activeVirtualDisplay == null) return false;
            try {
                int safeW = Math.max(240, width) & ~1;
                int safeH = Math.max(240, height) & ~1;
                int safeDpi = Math.max(160, Math.min(640, dpi));
                activeVirtualDisplay.resize(safeW, safeH, safeDpi);
                activeVirtualDisplayWidth = safeW;
                activeVirtualDisplayHeight = safeH;
                activeVirtualDisplayDpi = safeDpi;
                return true;
            } catch (Throwable t) {
                return false;
            }
        }
    }

    private void releaseActiveDisplay() {
        synchronized (displayLock) {
            releaseActiveDisplayLocked();
        }
    }

    private void releaseActiveDisplayLocked() {
        stopAudioCapture();
        setHeadlessWakeLock(false);
        restoreOriginalFontScaleLocked();
        if (physicalDisplayForcedOff) {
            setPhysicalDisplayPowerInternal(true, true);
        }
        synchronized (powerLock) {
            restoreOriginalBrightnessModeLocked();
        }
        releaseAppDisplayLocked();
        releaseSecondaryDisplayLocked();
        int releasingPrimaryId = activeDisplayId;
        if (releasingPrimaryId > 0) {
            // Reset per-display ignore-orientation-request BEFORE releasing the virtual display
            // so Display 0 apps never inherit stale orientation state.
            runShellCmd(800L, "/system/bin/cmd", "window", "set-ignore-orientation-request",
                "-d", String.valueOf(releasingPrimaryId), "false");
        }
        if (activeVirtualDisplay != null) {
            try { activeVirtualDisplay.setSurface(null); } catch (Throwable ignored) {}
            try { activeVirtualDisplay.release(); } catch (Throwable ignored) {}
            activeVirtualDisplay = null;
        }
        closeActiveVirtualDeviceLocked();
        activeDisplayId = Display.INVALID_DISPLAY;
        activeDisplayGroupId = 0;
        // Offload shell-based compat/windowing restores so TX_RELEASE_DISPLAY returns immediately.
        Thread cleanupThread = new Thread(() -> {
            try { restoreFreeformLandscapeTasks(); } catch (Throwable ignored) {}
            try { resetAllCompatOverrides(); } catch (Throwable ignored) {}
        }, "carbridge-release-cleanup");
        cleanupThread.setDaemon(true);
        cleanupThread.start();
    }

    private void releaseSecondaryDisplayLocked() {
        int releasingSecId = secondaryDisplayId;
        if (releasingSecId > 0) {
            runShellCmd(600L, "/system/bin/cmd", "window", "set-ignore-orientation-request",
                "-d", String.valueOf(releasingSecId), "false");
        }
        if (secondaryVirtualDisplay != null) {
            try { secondaryVirtualDisplay.setSurface(null); } catch (Throwable ignored) {}
            try { secondaryVirtualDisplay.release(); } catch (Throwable ignored) {}
            secondaryVirtualDisplay = null;
        }
        secondaryDisplayId = Display.INVALID_DISPLAY;
    }

    private void releaseAppDisplayLocked() {
        int releasingAppId = appDisplayId;
        if (releasingAppId > 0) {
            runShellCmd(600L, "/system/bin/cmd", "window", "set-ignore-orientation-request",
                "-d", String.valueOf(releasingAppId), "false");
        }
        if (appVirtualDisplay != null) {
            try { appVirtualDisplay.setSurface(null); } catch (Throwable ignored) {}
            try { appVirtualDisplay.release(); } catch (Throwable ignored) {}
            appVirtualDisplay = null;
        }
        appDisplayId = Display.INVALID_DISPLAY;
        appVirtualDisplayWidth = 0;
        appVirtualDisplayHeight = 0;
        appVirtualDisplayDpi = 0;
    }

    private boolean setSessionFontScaleLocked(float scale) {
        if (scale <= 0f) {
            restoreOriginalFontScaleLocked();
            return true;
        }
        float clamped = Math.max(0.85f, Math.min(1.8f, scale));
        if (savedOriginalFontScale == null) {
            String raw = readShellOutput(1500L, "/system/bin/settings", "get", "system", "font_scale");
            String normalized = "1.0";
            if (raw != null) {
                try {
                    float parsed = Float.parseFloat(raw.trim());
                    if (parsed >= 0.5f && parsed <= 2.5f) {
                        normalized = String.format(Locale.US, "%.2f", parsed);
                    }
                } catch (Throwable ignored) {}
            }
            savedOriginalFontScale = normalized;
        }
        String formatted = String.format(Locale.US, "%.2f", clamped);
        return runShellCmd(1500L, "/system/bin/settings", "put", "system", "font_scale", formatted);
    }

    private void restoreOriginalFontScaleLocked() {
        String orig = savedOriginalFontScale;
        if (orig != null) {
            savedOriginalFontScale = null;
            runShellCmd(1500L, "/system/bin/settings", "put", "system", "font_scale", orig);
        }
    }

    /**
     * Temporarily pauses automatic adaptive brightness ({@code screen_brightness_mode 1 -> 0}) while
     * Display 0 is hardware-blanked. On high-API OEM devices (e.g. Android 17), any {@code setDisplayBrightness}
     * update from the ambient light sensor immediately flips SurfaceFlinger Display 0 from
     * {@code powerMode=OFF} back to {@code powerMode=ON}.
     */
    private void saveCurrentBrightnessValueLocked() {
        if (savedOriginalBrightnessFloat == null) {
            try {
                String flt = Settings.System.getString(
                    shellContext.getContentResolver(), "screen_brightness_float");
                if (flt != null) {
                    float f = Float.parseFloat(flt.trim());
                    if (f >= 0.08f && f <= 1.0f) {
                        savedOriginalBrightnessFloat = String.valueOf(f);
                    }
                }
            } catch (Throwable ignored) {}
            if (savedOriginalBrightnessFloat == null) {
                String rawFlt = readShellOutput(1200L, "/system/bin/settings", "get", "system", "screen_brightness_float");
                if (rawFlt != null) {
                    try {
                        float f = Float.parseFloat(rawFlt.trim());
                        if (f >= 0.08f && f <= 1.0f) {
                            savedOriginalBrightnessFloat = String.valueOf(f);
                        }
                    } catch (Throwable ignored) {}
                }
            }
        }
        if (savedOriginalBrightnessValue != null) {
            return;
        }
        try {
            int val = Settings.System.getInt(
                shellContext.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, -1);
            if (val >= 20) {
                savedOriginalBrightnessValue = String.valueOf(val);
                return;
            }
        } catch (Throwable ignored) {}
        String raw = readShellOutput(1200L, "/system/bin/settings", "get", "system", "screen_brightness");
        if (raw != null) {
            String trimmed = raw.trim();
            try {
                int val = Integer.parseInt(trimmed);
                if (val >= 20) {
                    savedOriginalBrightnessValue = String.valueOf(val);
                }
            } catch (Throwable ignored) {}
        }
    }

    private boolean pauseAutoBrightnessLocked() {
        if (savedOriginalBrightnessMode != null) {
            return false;
        }
        saveCurrentBrightnessValueLocked();
        try {
            int mode = Settings.System.getInt(
                shellContext.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS_MODE, -1);
            if (mode == 0) {
                return false;
            }
            if (mode == 1) {
                boolean ok = Settings.System.putInt(
                    shellContext.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS_MODE, 0);
                if (ok) {
                    savedOriginalBrightnessMode = "1";
                    brightnessModifiedByDaemon = true;
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        String raw = readShellOutput(1200L, "/system/bin/settings", "get", "system", "screen_brightness_mode");
        if (!DaemonRecoveryPolicy.shouldPauseAutoBrightnessForScreenOff(raw)) {
            return false;
        }
        if (runShellCmd(1500L, "/system/bin/settings", "put", "system", "screen_brightness_mode", "0")) {
            savedOriginalBrightnessMode = "1";
            brightnessModifiedByDaemon = true;
            return true;
        }
        return false;
    }

    private void restoreOriginalBrightnessModeLocked() {
        if (!DaemonRecoveryPolicy.shouldRestoreBrightnessOnRelease(
                brightnessModifiedByDaemon, savedOriginalBrightnessMode)) {
            savedOriginalBrightnessFloat = null;
            savedOriginalBrightnessValue = null;
            return;
        }
        brightnessModifiedByDaemon = false;
        String origMode = savedOriginalBrightnessMode;
        savedOriginalBrightnessMode = null;
        String origFloat = savedOriginalBrightnessFloat;
        savedOriginalBrightnessFloat = null;
        savedOriginalBrightnessValue = null;

        boolean wasAuto = "1".equals(origMode != null ? origMode.trim() : null);
        if (wasAuto) {
            boolean modeOk = false;
            try {
                modeOk = Settings.System.putInt(
                    shellContext.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS_MODE, 1);
            } catch (Throwable ignored) {}
            if (!modeOk) {
                runShellCmd(1500L, "/system/bin/settings", "put", "system", "screen_brightness_mode", "1");
            }
            if (origFloat != null) {
                try {
                    if (!Settings.System.putString(
                            shellContext.getContentResolver(), "screen_brightness_float", origFloat)) {
                        runShellCmd(1500L, "/system/bin/settings", "put", "system", "screen_brightness_float", origFloat);
                    }
                } catch (Throwable ignored) {
                    runShellCmd(1500L, "/system/bin/settings", "put", "system", "screen_brightness_float", origFloat);
                }
            }
            return;
        }
        if (origFloat != null) {
            try {
                if (!Settings.System.putString(
                        shellContext.getContentResolver(), "screen_brightness_float", origFloat)) {
                    runShellCmd(1500L, "/system/bin/settings", "put", "system", "screen_brightness_float", origFloat);
                }
            } catch (Throwable ignored) {
                runShellCmd(1500L, "/system/bin/settings", "put", "system", "screen_brightness_float", origFloat);
            }
        }
        if (origMode != null) {
            try {
                int mode = Integer.parseInt(origMode.trim());
                if (Settings.System.putInt(
                        shellContext.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS_MODE, mode)) {
                    return;
                }
            } catch (Throwable ignored) {}
            runShellCmd(1500L, "/system/bin/settings", "put", "system", "screen_brightness_mode", origMode);
        }
    }

    /** Cuts or restores hardware power to Display 0 without sleeping PowerGroup 0. */
    private boolean setPhysicalDisplayPower(boolean on) {
        return setPhysicalDisplayPowerInternal(on, false);
    }

    private boolean setPhysicalDisplayPowerInternal(boolean on, boolean skipBrightnessSettle) {
        synchronized (powerLock) {
            if (!on) {
                boolean pausedAuto = pauseAutoBrightnessLocked();
                if (pausedAuto && !skipBrightnessSettle) {
                    try {
                        Thread.sleep(DaemonRecoveryPolicy.HEADLESS_BRIGHTNESS_SETTLE_DELAY_MS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
                boolean ok = setPhysicalDisplayPowerViaReflection(false);
                if (!ok) {
                    ok = runValidatedDisplayPowerCmd(2000L, "/system/bin/cmd", "display", "power-off", "0");
                }
                if (ok) {
                    physicalDisplayForcedOff = true;
                } else {
                    restoreOriginalBrightnessModeLocked();
                }
                return ok;
            }
            boolean ok = setPhysicalDisplayPowerViaReflection(true);
            if (!ok) {
                ok = runValidatedDisplayPowerCmd(2000L, "/system/bin/cmd", "display", "power-reset", "0");
            }
            if (ok) physicalDisplayForcedOff = false;
            restoreOriginalBrightnessModeLocked();
            if (!skipBrightnessSettle) {
                wakeUpDevice();
                nudgePhysicalDisplayBacklightAsync();
            }
            return ok;
        }
    }

    /**
     * Nudges Display 0 temporary brightness briefly (60ms) then clears with {@link Float#NaN}
     * so Android 14-17 / Samsung One UI DisplayPowerController never leaves the panel stuck at
     * 0 backlight after restoring {@code POWER_MODE_NORMAL} or unlocking.
     */
    private void nudgePhysicalDisplayBacklightAsync() {
        Thread t = new Thread(() -> {
            try {
                Class<?> smClass = Class.forName("android.os.ServiceManager");
                IBinder dmBinder = (IBinder) smClass.getMethod("getService", String.class).invoke(null, "display");
                if (dmBinder != null) {
                    Class<?> stubCls = Class.forName("android.hardware.display.IDisplayManager$Stub");
                    Object dm = stubCls.getMethod("asInterface", IBinder.class).invoke(null, dmBinder);
                    if (dm != null) {
                        Method setTemp = null;
                        try {
                            setTemp = dm.getClass().getMethod("setTemporaryBrightness", int.class, float.class);
                        } catch (Throwable ignored) {}
                        if (setTemp != null) {
                            setTemp.invoke(dm, 0, 0.35f);
                            try { Thread.sleep(60L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                            setTemp.invoke(dm, 0, Float.NaN);
                            return;
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }, "CarBridge-BacklightNudge");
        t.setDaemon(true);
        t.start();
    }

    private static boolean runValidatedDisplayPowerCmd(long timeoutMs, String... cmd) {
        java.lang.Process p = null;
        Thread readerThread = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            p = pb.start();
            final java.lang.Process proc = p;
            final StringBuffer sb = new StringBuffer();
            readerThread = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream()))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (sb.length() < 4096) {
                            if (sb.length() > 0) sb.append('\n');
                            sb.append(line);
                        }
                    }
                } catch (Throwable ignored) {}
            }, "CarBridge-DisplayPowerCmd");
            readerThread.setDaemon(true);
            readerThread.start();
            boolean finished = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            if (!finished) {
                try { p.destroyForcibly(); } catch (Throwable ignored) {}
                try { readerThread.join(200L); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                return false;
            }
            try { readerThread.join(200L); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            return p.exitValue() == 0 && DaemonRecoveryPolicy.isDisplayPowerShellOutputValid(sb.toString());
        } catch (Throwable t) {
            return false;
        } finally {
            if (p != null) {
                try { p.destroyForcibly(); } catch (Throwable ignored) {}
            }
        }
    }

    /**
     * Loads {@code com.android.server.display.DisplayControl} from {@code SYSTEMSERVERCLASSPATH}
     * and binds its JNI library {@code libandroid_servers.so} (required on Android 14–17 where
     * {@code SurfaceControl.getInternalDisplayToken()} was removed).
     */
    private static Class<?> loadDisplayControlClass() {
        if (Build.VERSION.SDK_INT < 34) {
            return null;
        }
        if (displayControlLoadAttempted) {
            return cachedDisplayControlClass;
        }
        synchronized (DISPLAY_CONTROL_LOCK) {
            if (displayControlLoadAttempted) {
                return cachedDisplayControlClass;
            }
            try {
                String classpath = System.getenv("SYSTEMSERVERCLASSPATH");
                if (classpath == null || classpath.isEmpty()) {
                    displayControlLoadAttempted = true;
                    return null;
                }
                Class<?> factory = Class.forName("com.android.internal.os.ClassLoaderFactory");
                Method create = factory.getDeclaredMethod(
                    "createClassLoader",
                    String.class,
                    String.class,
                    String.class,
                    ClassLoader.class,
                    int.class,
                    boolean.class,
                    String.class);
                ClassLoader loader = (ClassLoader) create.invoke(
                    null,
                    classpath,
                    null,
                    null,
                    ClassLoader.getSystemClassLoader(),
                    0,
                    true,
                    null);
                if (loader == null) {
                    if (++displayControlLoadAttempts >= MAX_DISPLAY_CONTROL_LOAD_ATTEMPTS) {
                        displayControlLoadAttempted = true;
                    }
                    return null;
                }
                Class<?> cls = loader.loadClass("com.android.server.display.DisplayControl");
                Method loadLibrary0 = Runtime.class.getDeclaredMethod(
                    "loadLibrary0", Class.class, String.class);
                loadLibrary0.setAccessible(true);
                loadLibrary0.invoke(Runtime.getRuntime(), cls, "android_servers");
                cachedDisplayControlClass = cls;
                displayControlLoadAttempted = true;
                return cls;
            } catch (ClassNotFoundException ignored) {
                displayControlLoadAttempted = true;
                return null;
            } catch (Throwable ignored) {
                if (++displayControlLoadAttempts >= MAX_DISPLAY_CONTROL_LOAD_ATTEMPTS) {
                    displayControlLoadAttempted = true;
                }
                return null;
            }
        }
    }

    private static boolean setPhysicalDisplayPowerViaReflection(boolean on) {
        java.util.List<IBinder> tokens = new java.util.ArrayList<>();
        try {
            Class<?> dcClass = loadDisplayControlClass();
            if (dcClass == null) {
                dcClass = Class.forName("com.android.server.display.DisplayControl");
            }
            long[] ids = (long[]) dcClass.getMethod("getPhysicalDisplayIds").invoke(null);
            if (ids != null && ids.length > 0) {
                Method getToken = dcClass.getMethod("getPhysicalDisplayToken", long.class);
                for (long id : ids) {
                    IBinder t = (IBinder) getToken.invoke(null, id);
                    if (t != null && !tokens.contains(t)) {
                        tokens.add(t);
                    }
                }
            }
        } catch (Throwable ignored) {}

        Class<?> scClass;
        try {
            scClass = Class.forName("android.view.SurfaceControl");
        } catch (Throwable t) {
            return false;
        }
        if (tokens.isEmpty()) {
            try {
                long[] ids = (long[]) scClass.getMethod("getPhysicalDisplayIds").invoke(null);
                if (ids != null && ids.length > 0) {
                    Method getToken = scClass.getMethod("getPhysicalDisplayToken", long.class);
                    for (long id : ids) {
                        IBinder t = (IBinder) getToken.invoke(null, id);
                        if (t != null && !tokens.contains(t)) {
                            tokens.add(t);
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }
        if (tokens.isEmpty()) {
            try {
                IBinder t = (IBinder) scClass.getMethod("getInternalDisplayToken").invoke(null);
                if (t != null) {
                    tokens.add(t);
                }
            } catch (Throwable ignored) {}
        }
        if (tokens.isEmpty()) {
            try {
                IBinder t = (IBinder) scClass.getMethod("getBuiltInDisplay", int.class).invoke(null, 0);
                if (t != null) {
                    tokens.add(t);
                }
            } catch (Throwable ignored) {}
        }
        if (tokens.isEmpty()) return false;
        Method setMode;
        try {
            setMode = scClass.getMethod("setDisplayPowerMode", IBinder.class, int.class);
        } catch (Throwable t) {
            return false;
        }
        // POWER_MODE_OFF = 0, POWER_MODE_NORMAL = 2
        int mode = on ? 2 : 0;
        boolean anyOk = false;
        for (IBinder token : tokens) {
            try {
                setMode.invoke(null, token, mode);
                anyOk = true;
            } catch (Throwable ignored) {}
        }
        return anyOk;
    }

    /** Wakes PowerGroup 0 so virtual displays in Group 0 stay State=ON after power-button sleep. */
    private boolean wakeUpDevice() {
        long now = SystemClock.uptimeMillis();
        try {
            PowerManager pm = (PowerManager) shellContext.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                try {
                    Method wake3 = PowerManager.class.getMethod("wakeUp", long.class, int.class, String.class);
                    wake3.invoke(pm, now, 2 /* WAKE_REASON_APPLICATION */, "carbridge:headless_wake");
                    return true;
                } catch (NoSuchMethodException ignored) {
                    Method wake1 = PowerManager.class.getMethod("wakeUp", long.class);
                    wake1.invoke(pm, now);
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return runShellCmd(2000L, "/system/bin/cmd", "power", "wakeup");
    }

    /**
     * Acquires or releases a UID 2000 ({@code com.android.shell}) display-scoped
     * {@code SCREEN_BRIGHT_WAKE_LOCK} bound to {@code activeDisplayId}. Unlike an unprivileged app
     * wakelock, a UID 2000 screen wakelock is honored by {@code PowerManagerService} even while
     * Keyguard is active, preventing Samsung's 6-second lockscreen timeout with zero polling; using
     * {@code SCREEN_BRIGHT_WAKE_LOCK} also prevents the 30-second BRIGHT->DIM brightness ramp from
     * waking SurfaceFlinger Display 0 out of {@code powerMode=OFF} while OLED stays off (0 mW).
     */
    @SuppressWarnings("deprecation")
    private boolean setHeadlessWakeLock(boolean enable) {
        synchronized (powerLock) {
            if (!enable) {
                if (headlessDisplayWakeLock != null) {
                    try {
                        if (headlessDisplayWakeLock.isHeld()) {
                            headlessDisplayWakeLock.release();
                        }
                    } catch (Throwable ignored) {}
                    headlessDisplayWakeLock = null;
                }
                return true;
            }
            try {
                PowerManager pm = (PowerManager) shellContext.getSystemService(Context.POWER_SERVICE);
                if (pm == null) return false;
                if (headlessDisplayWakeLock != null && headlessDisplayWakeLock.isHeld()) {
                    return true;
                }
                int targetDid = activeDisplayId > 0 ? activeDisplayId : Display.DEFAULT_DISPLAY;
                PowerManager.WakeLock wl = null;
                try {
                    Method newWl3 = PowerManager.class.getMethod(
                        "newWakeLock", int.class, String.class, int.class);
                    wl = (PowerManager.WakeLock) newWl3.invoke(
                        pm, PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "CarBridge:HeadlessDisplay", targetDid);
                } catch (Throwable ignored) {}
                if (wl == null) {
                    wl = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "CarBridge:HeadlessDisplay");
                }
                if (wl == null) return false;
                wl.setReferenceCounted(false);
                wl.acquire();
                headlessDisplayWakeLock = wl;
                return wl.isHeld();
            } catch (Throwable t) {
                return false;
            }
        }
    }

    /**
     * Wakes the active virtual display cleanly after a power-button sleep:
     * <ul>
     *   <li>If the virtual display resides in an independent {@code DisplayGroup}
     *       ({@code groupId > 0}), wakes ONLY {@code activeDisplayId} so physical Display 0 stays
     *       natively asleep with zero flicker.</li>
     *   <li>If the OS grouped the virtual display into {@code DisplayGroup 0} (e.g. Samsung
     *       Android 17 / One UI), acquires the UID 2000 display wakelock first, blanks Display 0
     *       at HWC level, and wakes Group 0 once so lockscreen timeout never fires.</li>
     * </ul>
     */
    private int wakeUpVirtualDisplay() {
        int vdId;
        int groupId;
        synchronized (displayLock) {
            vdId = activeDisplayId;
            groupId = activeDisplayGroupId;
        }
        if (vdId > 0 && groupId > 0) {
            setHeadlessWakeLock(true);
            boolean woke = false;
            try {
                PowerManager pm = (PowerManager) shellContext.getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    Method wake4 = PowerManager.class.getMethod(
                        "wakeUp", long.class, int.class, String.class, int.class);
                    wake4.invoke(pm, SystemClock.uptimeMillis(), 2, "carbridge:vd_only_wake", vdId);
                    woke = true;
                }
            } catch (Throwable ignored) {}
            if (!woke) {
                woke = runShellCmd(2000L, "/system/bin/cmd", "power", "wakeup",
                    "--display-id", String.valueOf(vdId));
            }
            if (woke) {
                return CarDisplayProtocol.WAKE_MODE_INDEPENDENT_GROUP;
            }
        }
        if (isSamsungDevice()) {
            return CarDisplayProtocol.WAKE_MODE_SHARED_TOUCH_REQUIRED;
        }
        setHeadlessWakeLock(true);
        synchronized (powerLock) {
            pauseAutoBrightnessLocked();
        }
        boolean woke = wakeUpDevice();
        boolean earlyBlankOk = setPhysicalDisplayPowerViaReflection(false);
        try {
            Thread.sleep(DaemonRecoveryPolicy.HEADLESS_FAST_REASSERT_DELAY_1_MS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        boolean finalBlankOk = setPhysicalDisplayPowerInternal(false, true);
        return (woke && (earlyBlankOk || finalBlankOk))
            ? CarDisplayProtocol.WAKE_MODE_SHARED_GROUP0
            : CarDisplayProtocol.WAKE_MODE_FAILED;
    }

    private int getLastSleepReason(long eventUptimeMs) {
        String out = readShellOutput(1200L, "/system/bin/sh", "-c",
            "dumpsys power | grep -m 2 -E 'mLastSleep(Time|Reason)='");
        return HeadlessScreenState.parseRecentSleepReason(out, eventUptimeMs);
    }

    private static int detectDisplayGroupId(Display display, int displayId) {
        if (display != null) {
            try {
                Class<?> diCls = Class.forName("android.view.DisplayInfo");
                Object di = diCls.getDeclaredConstructor().newInstance();
                Method getDi = Display.class.getMethod("getDisplayInfo", diCls);
                boolean ok = (Boolean) getDi.invoke(display, di);
                if (ok) {
                    Field f = diCls.getField("displayGroupId");
                    int gid = f.getInt(di);
                    if (gid >= 0) return gid;
                }
            } catch (Throwable ignored) {}
        }
        if (displayId > 0) {
            String out = readShellOutput(1500L, "/system/bin/sh", "-c",
                "dumpsys display | grep -m 1 'displayId " + displayId + ",'");
            if (out != null) {
                int idx = out.indexOf("displayGroupId ");
                if (idx >= 0) {
                    String rest = out.substring(idx + "displayGroupId ".length()).trim();
                    int comma = rest.indexOf(',');
                    if (comma > 0) rest = rest.substring(0, comma).trim();
                    try {
                        int gid = Integer.parseInt(rest);
                        if (gid >= 0) return gid;
                    } catch (Throwable ignored) {}
                }
            }
        }
        return 0;
    }

    private ParcelFileDescriptor startAudioCapture(int sampleRate, int channels, boolean strictExcludeNav) {
        ParcelFileDescriptor resultReadEnd = null;
        synchronized (audioLock) {
            int rate = sampleRate > 0 ? sampleRate : 48_000;
            int ch = (channels == 1) ? 1 : 2;
            int chMask = (ch == 1) ? AudioFormat.CHANNEL_IN_MONO : AudioFormat.CHANNEL_IN_STEREO;
            int frameBytes = 480 * ch * 2;
            if (activeAudioRecord != null
                    && activeAudioRecord.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING
                    && !audioStopRequested
                    && audioCaptureThread != null && audioCaptureThread.isAlive()
                    && audioCaptureSampleRate == rate
                    && audioCaptureChannels == ch
                    && audioCaptureFrameBytes == frameBytes
                    && audioCaptureStrictExcludeNav == strictExcludeNav) {
                ParcelFileDescriptor[] swapPipe = null;
                try {
                    swapPipe = ParcelFileDescriptor.createPipe();
                    FileOutputStream newFos = new FileOutputStream(swapPipe[1].getFileDescriptor());
                    ParcelFileDescriptor oldWrite = audioPipeWriteEnd;
                    FileOutputStream oldFos = activeAudioPipeOut;
                    audioPipeWriteEnd = swapPipe[1];
                    activeAudioPipeOut = newFos;
                    if (oldFos != null) {
                        try { oldFos.close(); } catch (Throwable ignored) {}
                    }
                    if (oldWrite != null) {
                        try { oldWrite.close(); } catch (Throwable ignored) {}
                    }
                    synchronized (commQueueLock) {
                        commPcmQueue.clear();
                    }
                    return swapPipe[0];
                } catch (Throwable t) {
                    if (swapPipe != null) {
                        try { if (swapPipe[0] != null) swapPipe[0].close(); } catch (Throwable ignored) {}
                        try { if (swapPipe[1] != null) swapPipe[1].close(); } catch (Throwable ignored) {}
                    }
                }
            }
            stopAudioCaptureLocked();
            AudioRecord record = null;
            Object strictPolicy = null;
            ParcelFileDescriptor[] pipe = null;
            try {
                Object[] policyHolder = new Object[1];
                record = openMainAudioRecordLocked(rate, ch, strictExcludeNav, policyHolder);
                strictPolicy = policyHolder[0];
                if (record == null || record.getState() != AudioRecord.STATE_INITIALIZED) {
                    if (record != null) {
                        record.release();
                    }
                    if (strictPolicy != null) {
                        unregisterAudioPolicySyncQuiet(strictPolicy);
                    }
                    return null;
                }
                pipe = ParcelFileDescriptor.createPipe();
                final ParcelFileDescriptor readEnd = pipe[0];
                final ParcelFileDescriptor writeEnd = pipe[1];
                FileOutputStream initialFos = new FileOutputStream(writeEnd.getFileDescriptor());
                record.startRecording();

                activeAudioRecord = record;
                activeMainAudioPolicy = strictPolicy;
                audioPipeWriteEnd = writeEnd;
                activeAudioPipeOut = initialFos;
                audioStopRequested = false;
                audioCaptureSampleRate = rate;
                audioCaptureChannels = ch;
                audioCaptureFrameBytes = frameBytes;
                audioCaptureStrictExcludeNav = strictExcludeNav;
                audioCaptureActive = true;
                if (voipSuppressCommOverlay && !voipBridge.isPrepRunning()) {
                    AudioManager modeCheckAm = getShellAudioManager();
                    try {
                        if (modeCheckAm != null && modeCheckAm.getMode() == AudioManager.MODE_NORMAL) {
                            voipSuppressCommOverlay = false;
                            voipDuplexLatched = false;
                        }
                    } catch (Throwable ignored) {}
                }
                if (!voipSuppressCommOverlay) {
                    startCommOverlayCaptureLocked(rate, ch, frameBytes);
                } else {
                    lastCommPolicyStatus = "suspended_voip";
                }

                spawnMainAudioCaptureThreadLocked(record, writeEnd, frameBytes, rate, ch);
                resultReadEnd = readEnd;
            } catch (Throwable t) {
                if (record != null) {
                    try { record.release(); } catch (Throwable ignored) {}
                }
                if (strictPolicy != null) {
                    unregisterAudioPolicySyncQuiet(strictPolicy);
                }
                if (pipe != null) {
                    try { if (pipe[0] != null) pipe[0].close(); } catch (Throwable ignored) {}
                    try { if (pipe[1] != null) pipe[1].close(); } catch (Throwable ignored) {}
                }
                return null;
            }
        }
        syncVoipMonitorState();
        scheduleVoipEval("audio_capture_start");
        return resultReadEnd;
    }

    /**
     * Opt-in strict main-media capture excluding installed Amap UIDs via AudioPolicy loopback
     * {@code excludeMixRule}, returning null on any failure so callers fall back to REMOTE_SUBMIX.
     */
    private AudioRecord openMainAudioRecordLocked(
            int rate,
            int ch,
            boolean strictExcludeNav,
            Object[] policyOut) {
        AudioRecord record = null;
        Object strictPolicy = null;
        if (strictExcludeNav) {
            Object[] strictHolder = new Object[1];
            record = openStrictExcludeNavAudioRecordLocked(rate, ch, strictHolder);
            if (record != null) {
                strictPolicy = strictHolder[0];
            }
        }
        if (record == null) {
            int chMask = (ch == 1) ? AudioFormat.CHANNEL_IN_MONO : AudioFormat.CHANNEL_IN_STEREO;
            int minBuf = AudioRecord.getMinBufferSize(rate, chMask, AudioFormat.ENCODING_PCM_16BIT);
            int bufSize = Math.max(minBuf, 1024 * ch * 2 * 4);
            AudioFormat af = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(rate)
                .setChannelMask(chMask)
                .build();
            record = new AudioRecord.Builder()
                .setContext(shellContext)
                .setAudioSource(MediaRecorder.AudioSource.REMOTE_SUBMIX)
                .setAudioFormat(af)
                .setBufferSizeInBytes(bufSize)
                .build();
        }
        if (policyOut != null && policyOut.length > 0) {
            policyOut[0] = strictPolicy;
        }
        return record;
    }

    private void spawnMainAudioCaptureThreadLocked(
            final AudioRecord capturedRec,
            final ParcelFileDescriptor writeEnd,
            final int frameBytes,
            final int rate,
            final int ch) {
        lastMainFrameMs = lastMainSignalMs = SystemClock.elapsedRealtime();
        Thread t = new Thread(() -> {
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
            } catch (Throwable ignored) {}
            byte[] pcm = new byte[frameBytes];
            long brokenPipeSinceMs = 0L;
            try {
                while (!audioStopRequested && activeAudioRecord == capturedRec) {
                    int filled = 0;
                    while (!audioStopRequested && activeAudioRecord == capturedRec && filled < frameBytes) {
                        int n = capturedRec.read(
                            pcm, filled, frameBytes - filled, AudioRecord.READ_BLOCKING);
                        if (n < 0) {
                            filled = -1;
                            break;
                        }
                        if (n == 0) {
                            continue;
                        }
                        filled += n;
                    }
                    if (filled < 0 || activeAudioRecord != capturedRec) {
                        break;
                    }
                    if (filled == frameBytes) {
                        long watchUntil = postCallWatchUntilMs;
                        if (watchUntil > 0L) {
                            long nowMs = SystemClock.elapsedRealtime();
                            lastMainFrameMs = nowMs;
                            if (!AudioPcmProcessor.isAllZeroPcm(pcm, frameBytes)) {
                                lastMainSignalMs = nowMs;
                                postCallMainSignalConfirmed = true;
                            }
                        }
                        byte[] commFrame;
                        synchronized (commQueueLock) {
                            commFrame = commPcmQueue.pollFirst();
                        }
                        if (commFrame != null) {
                            AudioPcmProcessor.mixCommOverlayPcm16Le(pcm, commFrame, frameBytes, 2);
                        } else {
                            long commTs = lastCommAudioActiveMs;
                            if (commTs > 0L && (SystemClock.elapsedRealtime() - commTs) < 350L) {
                                AudioPcmProcessor.attenuatePcm16Le(pcm, 0, frameBytes, 2);
                            }
                        }
                        FileOutputStream fos = activeAudioPipeOut;
                        if (fos != null) {
                            try {
                                fos.write(pcm, 0, frameBytes);
                                brokenPipeSinceMs = 0L;
                            } catch (IOException ioe) {
                                if (audioStopRequested) {
                                    break;
                                }
                                if (activeAudioPipeOut != fos) {
                                    brokenPipeSinceMs = 0L;
                                    continue;
                                }
                                long nowMs = SystemClock.elapsedRealtime();
                                if (brokenPipeSinceMs == 0L) {
                                    brokenPipeSinceMs = nowMs;
                                } else if (nowMs - brokenPipeSinceMs > 3_000L) {
                                    break;
                                }
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                stopAudioCaptureIfMatches(capturedRec, writeEnd);
            }
        }, "CarBridge-Audio-Submix");
        t.setDaemon(true);
        audioCaptureThread = t;
        t.start();
    }

    private void refreshMainAudioCaptureInPlace(AudioRecord expected, long window) {
        synchronized (audioLock) {
            if (activeAudioRecord != expected || !normalCallWindow(window)) return;
            if (!audioCaptureActive || audioStopRequested
                    || activeAudioPipeOut == null || audioPipeWriteEnd == null) {
                return;
            }
            AudioRecord oldRec = activeAudioRecord;
            Object oldPolicy = activeMainAudioPolicy;
            int rate = audioCaptureSampleRate;
            int ch = audioCaptureChannels;
            int frameBytes = audioCaptureFrameBytes;
            boolean strict = audioCaptureStrictExcludeNav;
            ParcelFileDescriptor writeEnd = audioPipeWriteEnd;

            // Mute STREAM_MUSIC synchronously BEFORE tearing down the old AudioPolicy so
            // AudioFlinger never leaks a full-scale burst to the phone speaker during handoff.
            AudioManager muteAm = getShellAudioManager();
            boolean mutedByRefresh = false;
            if (muteAm != null) {
                try {
                    if (!muteAm.isStreamMute(AudioManager.STREAM_MUSIC)) {
                        muteAm.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0);
                        mutedByRefresh = true;
                    }
                } catch (Throwable ignored) {}
            }
            try {
            // Release old AudioRecord and AudioPolicy synchronously BEFORE registering the
            // replacement policy while keeping the app-facing write pipe open (zero EOF).
            activeAudioRecord = null;
            activeMainAudioPolicy = null;
            if (oldRec != null) {
                try {
                    if (oldRec.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                        oldRec.stop();
                    }
                } catch (Throwable ignored) {}
                try { oldRec.release(); } catch (Throwable ignored) {}
            }
            if (oldPolicy != null) {
                unregisterAudioPolicySyncQuiet(oldPolicy);
            }

            AudioRecord newRec = null;
            Object newPolicy = null;
            try {
                Object[] policyHolder = new Object[1];
                newRec = openMainAudioRecordLocked(rate, ch, strict, policyHolder);
                newPolicy = policyHolder[0];
                if (newRec == null || newRec.getState() != AudioRecord.STATE_INITIALIZED) {
                    if (newRec != null) {
                        try { newRec.release(); } catch (Throwable ignored) {}
                    }
                    if (newPolicy != null) {
                        unregisterAudioPolicySyncQuiet(newPolicy);
                    }
                    audioStopRequested = true;
                    audioCaptureActive = false;
                    stopCommOverlayCaptureLocked();
                    if (activeAudioPipeOut != null) {
                        try { activeAudioPipeOut.close(); } catch (Throwable ignored) {}
                        activeAudioPipeOut = null;
                    }
                    if (audioPipeWriteEnd != null) {
                        try { audioPipeWriteEnd.close(); } catch (Throwable ignored) {}
                        audioPipeWriteEnd = null;
                    }
                    audioCaptureThread = null;
                    return;
                }
                newRec.startRecording();
                activeAudioRecord = newRec;
                activeMainAudioPolicy = newPolicy;
                if (voipSuppressCommOverlay && !voipBridge.isPrepRunning()) {
                    AudioManager modeCheckAm = getShellAudioManager();
                    try {
                        if (modeCheckAm != null && modeCheckAm.getMode() == AudioManager.MODE_NORMAL) {
                            voipSuppressCommOverlay = false;
                            voipDuplexLatched = false;
                        }
                    } catch (Throwable ignored) {}
                }
                if (!voipSuppressCommOverlay) {
                    startCommOverlayCaptureLocked(rate, ch, frameBytes);
                } else {
                    lastCommPolicyStatus = "suspended_voip";
                }
                spawnMainAudioCaptureThreadLocked(newRec, writeEnd, frameBytes, rate, ch);
                if (mutedByRefresh) {
                    try { Thread.sleep(50L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                }
            } catch (Throwable ignored) {
                if (newRec != null) {
                    try { newRec.release(); } catch (Throwable ignored2) {}
                }
                if (newPolicy != null) {
                    unregisterAudioPolicySyncQuiet(newPolicy);
                }
                audioStopRequested = true;
                audioCaptureActive = false;
                stopCommOverlayCaptureLocked();
                if (activeAudioPipeOut != null) {
                    try { activeAudioPipeOut.close(); } catch (Throwable ignored2) {}
                    activeAudioPipeOut = null;
                }
                if (audioPipeWriteEnd != null) {
                    try { audioPipeWriteEnd.close(); } catch (Throwable ignored2) {}
                    audioPipeWriteEnd = null;
                }
                audioCaptureThread = null;
            }
            } finally {
                if (mutedByRefresh && muteAm != null) {
                    try {
                        muteAm.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0);
                    } catch (Throwable ignored) {}
                }
            }
        }
    }

    private AudioRecord openStrictExcludeNavAudioRecordLocked(
            int sampleRate,
            int channels,
            Object[] policyOut) {
        int[] navUids = resolveInstalledPackageUids(dev.carbridge.probe.domain.AppCatalog.AMAP_PACKAGES);
        if (navUids.length == 0) {
            return null;
        }
        Object audioPolicy = null;
        AudioRecord record = null;
        try {
            Class<?> apClass = Class.forName("android.media.audiopolicy.AudioPolicy");
            Class<?> apBuilderClass = Class.forName("android.media.audiopolicy.AudioPolicy$Builder");
            Class<?> mixClass = Class.forName("android.media.audiopolicy.AudioMix");
            Class<?> mixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix$Builder");
            Class<?> ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule");
            Class<?> ruleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule$Builder");

            Object ruleBuilder = ruleBuilderClass.getDeclaredConstructor().newInstance();
            try {
                ruleBuilderClass.getMethod("setTargetMixRole", int.class).invoke(ruleBuilder, 0);
            } catch (Throwable ignored) {}
            try {
                ruleBuilderClass.getMethod("allowPrivilegedMediaPlaybackCapture", boolean.class)
                    .invoke(ruleBuilder, Boolean.TRUE);
            } catch (Throwable ignored) {}
            Method excludeMixRule = ruleBuilderClass.getMethod("excludeMixRule", int.class, Object.class);
            final int ruleMatchUid = 4;
            for (int uid : navUids) {
                excludeMixRule.invoke(ruleBuilder, ruleMatchUid, Integer.valueOf(uid));
            }
            try {
                int byUsage = ruleClass.getField("RULE_MATCH_ATTRIBUTE_USAGE").getInt(null);
                int[] commUsages;
                try {
                    int virtualUsage = AudioAttributes.class.getField("USAGE_VIRTUAL_SOURCE").getInt(null);
                    commUsages = new int[] {
                        AudioAttributes.USAGE_VOICE_COMMUNICATION,
                        AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING,
                        virtualUsage
                    };
                } catch (Throwable noVirtual) {
                    commUsages = new int[] {
                        AudioAttributes.USAGE_VOICE_COMMUNICATION,
                        AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING
                    };
                }
                for (int u : commUsages) {
                    AudioAttributes attr = new AudioAttributes.Builder().setUsage(u).build();
                    if (attr.getUsage() == u) {
                        excludeMixRule.invoke(ruleBuilder, byUsage, attr);
                    }
                }
            } catch (Throwable ignored) {}
            Object mixingRule = ruleBuilderClass.getMethod("build").invoke(ruleBuilder);

            AudioFormat mixFmt = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO)
                .build();
            Object mixBuilder = mixBuilderClass.getDeclaredConstructor(ruleClass).newInstance(mixingRule);
            mixBuilderClass.getMethod("setFormat", AudioFormat.class).invoke(mixBuilder, mixFmt);
            mixBuilderClass.getMethod("setRouteFlags", int.class).invoke(mixBuilder, 2 /* ROUTE_FLAG_LOOP_BACK */);
            Object audioMix = mixBuilderClass.getMethod("build").invoke(mixBuilder);

            Object apBuilder = apBuilderClass.getDeclaredConstructor(Context.class).newInstance(shellContext);
            try {
                apBuilderClass.getMethod("setLooper", Looper.class).invoke(apBuilder, Looper.getMainLooper());
            } catch (Throwable ignored) {}
            apBuilderClass.getMethod("addMix", mixClass).invoke(apBuilder, audioMix);
            audioPolicy = apBuilderClass.getMethod("build").invoke(apBuilder);

            Object audioManager = shellContext.getSystemService(Context.AUDIO_SERVICE);
            if (audioManager == null) {
                return null;
            }
            int regRes = (Integer) audioManager.getClass()
                .getMethod("registerAudioPolicy", apClass)
                .invoke(audioManager, audioPolicy);
            if (regRes != 0) {
                return null;
            }
            record = createContextBoundAudioRecordSink(audioPolicy, audioMix, sampleRate, channels, null);
            if (record == null || record.getState() != AudioRecord.STATE_INITIALIZED) {
                unregisterAudioPolicySyncQuiet(audioPolicy);
                if (record != null) record.release();
                return null;
            }
            if (policyOut != null && policyOut.length > 0) {
                policyOut[0] = audioPolicy;
            }
            return record;
        } catch (Throwable ignored) {
            if (audioPolicy != null) {
                unregisterAudioPolicySyncQuiet(audioPolicy);
            }
            if (record != null) {
                try { record.release(); } catch (Throwable ignored2) {}
            }
            return null;
        }
    }

    private void startCommOverlayCaptureLocked(int sampleRate, int channels, int frameBytes) {
        stopCommOverlayCaptureLocked();
        Object audioPolicy = null;
        AudioRecord commRecord = null;
        try {
            Class<?> apClass = Class.forName("android.media.audiopolicy.AudioPolicy");
            Class<?> apBuilderClass = Class.forName("android.media.audiopolicy.AudioPolicy$Builder");
            Class<?> mixClass = Class.forName("android.media.audiopolicy.AudioMix");
            Class<?> mixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix$Builder");
            Class<?> ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule");
            Class<?> ruleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule$Builder");

            Object ruleBuilder = ruleBuilderClass.getDeclaredConstructor().newInstance();
            try {
                ruleBuilderClass.getMethod("setTargetMixRole", int.class).invoke(ruleBuilder, 0);
            } catch (Throwable ignored) {}
            try {
                ruleBuilderClass.getMethod("voiceCommunicationCaptureAllowed", boolean.class)
                    .invoke(ruleBuilder, Boolean.TRUE);
            } catch (Throwable ignored) {}
            try {
                ruleBuilderClass.getMethod("allowPrivilegedMediaPlaybackCapture", boolean.class)
                    .invoke(ruleBuilder, Boolean.TRUE);
            } catch (Throwable ignored) {}

            Method addRule = ruleBuilderClass.getMethod("addRule", AudioAttributes.class, int.class);
            AudioAttributes voiceComm = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .build();
            AudioAttributes voiceSig = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING)
                .build();
            addRule.invoke(ruleBuilder, voiceComm, 1 /* RULE_MATCH_ATTRIBUTE_USAGE */);
            addRule.invoke(ruleBuilder, voiceSig, 1 /* RULE_MATCH_ATTRIBUTE_USAGE */);
            Object mixingRule = ruleBuilderClass.getMethod("build").invoke(ruleBuilder);

            AudioFormat mixFmt = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO)
                .build();
            Object mixBuilder = mixBuilderClass.getDeclaredConstructor(ruleClass).newInstance(mixingRule);
            mixBuilderClass.getMethod("setFormat", AudioFormat.class).invoke(mixBuilder, mixFmt);
            mixBuilderClass.getMethod("setRouteFlags", int.class).invoke(mixBuilder, 2 /* ROUTE_FLAG_LOOP_BACK */);
            Object audioMix = mixBuilderClass.getMethod("build").invoke(mixBuilder);

            Object apBuilder = apBuilderClass.getDeclaredConstructor(Context.class).newInstance(shellContext);
            try {
                apBuilderClass.getMethod("setLooper", Looper.class).invoke(apBuilder, Looper.getMainLooper());
            } catch (Throwable ignored) {}
            apBuilderClass.getMethod("addMix", mixClass).invoke(apBuilder, audioMix);
            audioPolicy = apBuilderClass.getMethod("build").invoke(apBuilder);

            Object audioManager = shellContext.getSystemService(Context.AUDIO_SERVICE);
            if (audioManager == null) {
                lastCommPolicyStatus = "no_am";
                return;
            }
            int regRes = (Integer) audioManager.getClass()
                .getMethod("registerAudioPolicy", apClass)
                .invoke(audioManager, audioPolicy);
            if (regRes != 0) {
                lastCommPolicyStatus = "reg_err_" + regRes;
                return;
            }
            StringBuilder sinkStatus = new StringBuilder();
            commRecord = createContextBoundAudioRecordSink(audioPolicy, audioMix, sampleRate, channels, sinkStatus);
            if (commRecord == null || commRecord.getState() != AudioRecord.STATE_INITIALIZED) {
                unregisterAudioPolicyQuiet(audioPolicy);
                if (commRecord != null) {
                    try { commRecord.release(); } catch (Throwable ignored) {}
                }
                lastCommPolicyStatus = sinkStatus.length() > 0 ? sinkStatus.toString() : "sink_uninit";
                return;
            }
            activeCommAudioPolicy = audioPolicy;
            activeCommAudioRecord = commRecord;
            final AudioRecord commRecRef = commRecord;
            commRecRef.startRecording();
            lastCommPolicyStatus = sinkStatus.length() > 0 ? ("ok:" + sinkStatus) : "ok";

            Thread ct = new Thread(() -> {
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
                } catch (Throwable ignored) {}
                byte[] buf = new byte[frameBytes];
                int commAudibleStreak = 0;
                try {
                    while (!audioStopRequested && activeCommAudioRecord == commRecRef) {
                        int filled = 0;
                        while (!audioStopRequested && filled < frameBytes && activeCommAudioRecord == commRecRef) {
                            int n = commRecRef.read(buf, filled, frameBytes - filled, AudioRecord.READ_BLOCKING);
                            if (n < 0) {
                                filled = -1;
                                break;
                            }
                            if (n == 0) continue;
                            filled += n;
                        }
                        if (filled < 0) break;
                        if (filled == frameBytes && AudioPcmProcessor.hasAudiblePcm16Le(buf, 0, frameBytes, 128)) {
                            commAudibleStreak++;
                            if (commAudibleStreak >= 2) {
                                lastCommAudioActiveMs = SystemClock.elapsedRealtime();
                                byte[] copy = new byte[frameBytes];
                                System.arraycopy(buf, 0, copy, 0, frameBytes);
                                synchronized (commQueueLock) {
                                    while (commPcmQueue.size() >= 4) {
                                        commPcmQueue.pollFirst();
                                    }
                                    commPcmQueue.addLast(copy);
                                }
                            }
                        } else {
                            commAudibleStreak = 0;
                        }
                    }
                } catch (Throwable ignored) {}
            }, "CarBridge-Audio-Comm");
            ct.setDaemon(true);
            commAudioCaptureThread = ct;
            ct.start();
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            String msg = cause.getMessage();
            String cleaned = (msg != null && !msg.isEmpty()) ? msg.replaceAll("[^A-Za-z0-9_.:/-]", "_") : "";
            String safeMsg = cleaned.isEmpty() ? "" : cleaned.substring(0, Math.min(cleaned.length(), 48));
            lastCommPolicyStatus = "err_" + cause.getClass().getSimpleName()
                + (safeMsg.isEmpty() ? "" : (":" + safeMsg));
            unregisterAudioPolicyQuiet(audioPolicy);
            if (commRecord != null) {
                try { commRecord.release(); } catch (Throwable ignored) {}
            }
        }
    }

    /**
     * Creates an {@link AudioRecord} sink bound to a registered {@code AudioPolicy} loopback
     * {@code AudioMix} WITH {@link AudioRecord.Builder#setContext(Context)} set to
     * {@link #shellContext}.
     *
     * <p>The framework's {@code AudioPolicy.createAudioRecordSink(mix)} calls the legacy
     * {@code new AudioRecord(attrs, fmt, ...)} constructor without a context, which fails with
     * {@code STATE_UNINITIALIZED} inside bare {@code app_process} because AudioFlinger rejects
     * a null {@code AttributionSource} package name. Building directly via {@code mix.getRegistration()}
     * and {@code setContext(shellContext)} supplies {@code com.android.shell} attribution.
     */
    private AudioRecord createContextBoundAudioRecordSink(
            Object audioPolicy,
            Object audioMix,
            int sampleRate,
            int channels,
            StringBuilder statusOut) {
        try {
            String reg = (String) audioMix.getClass().getMethod("getRegistration").invoke(audioMix);
            if (reg != null && !reg.isEmpty()) {
                AudioAttributes.Builder ab = new AudioAttributes.Builder();
                AudioAttributes.Builder.class
                    .getMethod("setInternalCapturePreset", int.class)
                    .invoke(ab, MediaRecorder.AudioSource.REMOTE_SUBMIX);
                Method addTag = AudioAttributes.Builder.class.getMethod("addTag", String.class);
                addTag.invoke(ab, "addr=" + reg);
                try {
                    addTag.invoke(ab, "fixedVolume");
                } catch (Throwable ignored) {}
                AudioAttributes attrs = ab.build();

                int chInMask = (channels == 1) ? AudioFormat.CHANNEL_IN_MONO : AudioFormat.CHANNEL_IN_STEREO;
                int frameBytes = 1024 * Math.max(1, channels) * 2;
                int minBuf = AudioRecord.getMinBufferSize(sampleRate, chInMask, AudioFormat.ENCODING_PCM_16BIT);
                int bufSize = Math.max(Math.max(minBuf, 8192), frameBytes * 4);
                AudioFormat recFmt = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(chInMask)
                    .build();
                AudioRecord.Builder rb = new AudioRecord.Builder()
                    .setContext(shellContext)
                    .setAudioFormat(recFmt)
                    .setBufferSizeInBytes(bufSize);
                AudioRecord.Builder.class
                    .getMethod("setAudioAttributes", AudioAttributes.class)
                    .invoke(rb, attrs);
                AudioRecord rec = rb.build();
                if (rec != null && rec.getState() == AudioRecord.STATE_INITIALIZED) {
                    if (statusOut != null) statusOut.append("ctx_sink");
                    return rec;
                }
                if (rec != null) {
                    try { rec.release(); } catch (Throwable ignored) {}
                }
                if (statusOut != null) statusOut.append("ctx_uninit");
            } else if (statusOut != null) {
                statusOut.append("empty_reg");
            }
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            if (statusOut != null) {
                statusOut.append("ctx_err_").append(cause.getClass().getSimpleName());
            }
        }
        try {
            Object fallback = audioPolicy.getClass()
                .getMethod("createAudioRecordSink", audioMix.getClass())
                .invoke(audioPolicy, audioMix);
            if (fallback instanceof AudioRecord && ((AudioRecord) fallback).getState() == AudioRecord.STATE_INITIALIZED) {
                if (statusOut != null) {
                    statusOut.setLength(0);
                    statusOut.append("fw_sink");
                }
                return (AudioRecord) fallback;
            }
            if (fallback instanceof AudioRecord) {
                try { ((AudioRecord) fallback).release(); } catch (Throwable ignored) {}
            }
            if (statusOut != null && statusOut.length() == 0) {
                statusOut.append("sink_uninit");
            }
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            if (statusOut != null && statusOut.length() == 0) {
                statusOut.append("fw_err_").append(cause.getClass().getSimpleName());
            }
        }
        return null;
    }

    private void stopCommOverlayCaptureLocked() {
        if (activeCommAudioRecord != null) {
            try {
                if (activeCommAudioRecord.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                    activeCommAudioRecord.stop();
                }
            } catch (Throwable ignored) {}
            try { activeCommAudioRecord.release(); } catch (Throwable ignored) {}
            activeCommAudioRecord = null;
        }
        if (activeCommAudioPolicy != null) {
            unregisterAudioPolicySyncQuiet(activeCommAudioPolicy);
            activeCommAudioPolicy = null;
        }
        if (commAudioCaptureThread != null) {
            commAudioCaptureThread.interrupt();
            commAudioCaptureThread = null;
        }
        synchronized (commQueueLock) {
            commPcmQueue.clear();
        }
        lastCommAudioActiveMs = 0L;
    }

    private void stopAudioCaptureIfMatches(AudioRecord rec, ParcelFileDescriptor writeEnd) {
        boolean clearedActive = false;
        synchronized (audioLock) {
            if (activeAudioRecord == rec) {
                activeAudioRecord = null;
                audioStopRequested = true;
                audioCaptureActive = false;
                clearedActive = true;
                stopCommOverlayCaptureLocked();
                try {
                    if (rec.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                        rec.stop();
                    }
                } catch (Throwable ignored) {}
                try { rec.release(); } catch (Throwable ignored) {}
                if (activeMainAudioPolicy != null) {
                    unregisterAudioPolicySyncQuiet(activeMainAudioPolicy);
                    activeMainAudioPolicy = null;
                }
            }
            if (clearedActive) {
                if (activeAudioPipeOut != null) {
                    try { activeAudioPipeOut.close(); } catch (Throwable ignored) {}
                    activeAudioPipeOut = null;
                }
                if (audioPipeWriteEnd != null) {
                    ParcelFileDescriptor toClose = audioPipeWriteEnd;
                    audioPipeWriteEnd = null;
                    try { toClose.close(); } catch (Throwable ignored) {}
                }
            }
        }
        if (clearedActive) {
            syncVoipMonitorState();
        }
    }

    private void stopAudioCapture() {
        Thread joinTarget;
        synchronized (audioLock) {
            joinTarget = audioCaptureThread;
            stopAudioCaptureLocked();
        }
        if (joinTarget != null && joinTarget != Thread.currentThread()) {
            try {
                joinTarget.join(300L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
        syncVoipMonitorState();
    }

    private void stopAudioCaptureLocked() {
        audioStopRequested = true;
        audioCaptureActive = false;
        stopCommOverlayCaptureLocked();
        if (activeAudioRecord != null) {
            try {
                if (activeAudioRecord.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                    activeAudioRecord.stop();
                }
            } catch (Throwable ignored) {}
            try { activeAudioRecord.release(); } catch (Throwable ignored) {}
            activeAudioRecord = null;
        }
        if (activeMainAudioPolicy != null) {
            unregisterAudioPolicySyncQuiet(activeMainAudioPolicy);
            activeMainAudioPolicy = null;
        }
        audioCaptureStrictExcludeNav = false;
        if (activeAudioPipeOut != null) {
            try { activeAudioPipeOut.close(); } catch (Throwable ignored) {}
            activeAudioPipeOut = null;
        }
        if (audioPipeWriteEnd != null) {
            try { audioPipeWriteEnd.close(); } catch (Throwable ignored) {}
            audioPipeWriteEnd = null;
        }
        audioCaptureThread = null;
    }

    /**
     * Attempts best-effort UID-filtered navigation audio capture ({@code type=101}) for Amap
     * packages via {@code android.media.audiopolicy.AudioPolicy} reflection, returning null
     * gracefully on ROMs that deny shell {@code AudioPolicy} registration.
     */
    private ParcelFileDescriptor startNavAudioCapture(int sampleRate, int channels) {
        // Tear down any prior capture & join outside navAudioLock so an exiting
        // CarBridge-NavAudio-Submix thread cannot block waiting for the lock.
        stopNavAudioCapture();
        synchronized (navAudioLock) {
            stopNavAudioCaptureLocked();
            Object[] policyHolder = new Object[1];
            AudioRecord record = null;
            Object audioPolicy = null;
            ParcelFileDescriptor[] pipe = null;
            try {
                StringBuilder sinkStatus = new StringBuilder();
                record = openNavAudioRecordLocked(sampleRate, channels, policyHolder, sinkStatus);
                audioPolicy = policyHolder[0];
                if (record == null || record.getState() != AudioRecord.STATE_INITIALIZED) {
                    if (audioPolicy != null) {
                        unregisterAudioPolicySyncQuiet(audioPolicy);
                    }
                    if (record != null) {
                        record.release();
                    }
                    if (lastNavCaptureStatus == null || lastNavCaptureStatus.isEmpty()
                            || "uninit".equals(lastNavCaptureStatus)) {
                        lastNavCaptureStatus = sinkStatus.length() > 0 ? sinkStatus.toString() : "sink_uninit";
                    }
                    return null;
                }

                pipe = ParcelFileDescriptor.createPipe();
                final ParcelFileDescriptor readEnd = pipe[0];
                final ParcelFileDescriptor writeEnd = pipe[1];
                FileOutputStream initialFos = new FileOutputStream(writeEnd.getFileDescriptor());
                final int frameBytes = 1024 * Math.max(1, channels) * 2;
                activeNavAudioPolicy = audioPolicy;
                activeNavAudioRecord = record;
                navAudioPipeWriteEnd = writeEnd;
                activeNavAudioPipeOut = initialFos;
                navAudioCaptureSampleRate = sampleRate;
                navAudioCaptureChannels = channels;
                navAudioStopRequested = false;
                record.startRecording();
                lastNavCaptureStatus = sinkStatus.length() > 0 ? ("ok:" + sinkStatus) : "ok";

                spawnNavAudioCaptureThreadLocked(record, writeEnd, frameBytes);
                return readEnd;
            } catch (Throwable t) {
                Throwable cause = t.getCause() != null ? t.getCause() : t;
                String msg = cause.getMessage();
                String cleaned = (msg != null && !msg.isEmpty()) ? msg.replaceAll("[^A-Za-z0-9_.:/-]", "_") : "";
                String safeMsg = cleaned.isEmpty() ? "" : cleaned.substring(0, Math.min(cleaned.length(), 48));
                lastNavCaptureStatus = "err_" + cause.getClass().getSimpleName()
                    + (safeMsg.isEmpty() ? "" : (":" + safeMsg));
                unregisterAudioPolicySyncQuiet(audioPolicy);
                if (record != null) { try { record.release(); } catch (Throwable ignored2) {} }
                if (pipe != null) {
                    try { if (pipe[0] != null) pipe[0].close(); } catch (Throwable ignored2) {}
                    try { if (pipe[1] != null) pipe[1].close(); } catch (Throwable ignored2) {}
                }
                return null;
            }
        }
    }

    private AudioRecord openNavAudioRecordLocked(
            int sampleRate,
            int channels,
            Object[] policyOut,
            StringBuilder sinkStatus) {
        int[] navUids = resolveInstalledPackageUids(dev.carbridge.probe.domain.AppCatalog.AMAP_PACKAGES);
        if (navUids.length == 0) {
            lastNavCaptureStatus = "no_nav_uids";
            return null;
        }
        Object audioPolicy = null;
        AudioRecord record = null;
        try {
            Class<?> apClass = Class.forName("android.media.audiopolicy.AudioPolicy");
            Class<?> apBuilderClass = Class.forName("android.media.audiopolicy.AudioPolicy$Builder");
            Class<?> mixClass = Class.forName("android.media.audiopolicy.AudioMix");
            Class<?> mixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix$Builder");
            Class<?> ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule");
            Class<?> ruleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule$Builder");

            Object ruleBuilder = ruleBuilderClass.getDeclaredConstructor().newInstance();
            try {
                ruleBuilderClass.getMethod("setTargetMixRole", int.class).invoke(ruleBuilder, 0);
            } catch (Throwable ignored) {}
            try {
                ruleBuilderClass.getMethod("allowPrivilegedMediaPlaybackCapture", boolean.class)
                    .invoke(ruleBuilder, Boolean.TRUE);
            } catch (Throwable ignored) {}
            final int ruleMatchUid = 4; // AudioMixingRule.RULE_MATCH_UID
            Method addMixRule = ruleBuilderClass.getMethod("addMixRule", int.class, Object.class);
            for (int uid : navUids) {
                addMixRule.invoke(ruleBuilder, ruleMatchUid, Integer.valueOf(uid));
            }
            Object mixingRule = ruleBuilderClass.getMethod("build").invoke(ruleBuilder);

            AudioFormat mixFmt = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO)
                .build();

            Object mixBuilder = mixBuilderClass.getDeclaredConstructor(ruleClass).newInstance(mixingRule);
            mixBuilderClass.getMethod("setFormat", AudioFormat.class).invoke(mixBuilder, mixFmt);
            mixBuilderClass.getMethod("setRouteFlags", int.class).invoke(mixBuilder, 2 /* ROUTE_FLAG_LOOP_BACK */);
            Object audioMix = mixBuilderClass.getMethod("build").invoke(mixBuilder);

            Object apBuilder = apBuilderClass.getDeclaredConstructor(Context.class).newInstance(shellContext);
            try {
                apBuilderClass.getMethod("setLooper", Looper.class).invoke(apBuilder, Looper.getMainLooper());
            } catch (Throwable ignored) {}
            apBuilderClass.getMethod("addMix", mixClass).invoke(apBuilder, audioMix);
            audioPolicy = apBuilderClass.getMethod("build").invoke(apBuilder);

            Object audioManager = shellContext.getSystemService(Context.AUDIO_SERVICE);
            if (audioManager == null) {
                lastNavCaptureStatus = "no_am";
                return null;
            }
            int regRes = (Integer) audioManager.getClass()
                .getMethod("registerAudioPolicy", apClass)
                .invoke(audioManager, audioPolicy);
            if (regRes != 0) {
                lastNavCaptureStatus = "reg_err_" + regRes;
                return null;
            }
            record = createContextBoundAudioRecordSink(audioPolicy, audioMix, sampleRate, channels, sinkStatus);
            if (record == null || record.getState() != AudioRecord.STATE_INITIALIZED) {
                unregisterAudioPolicySyncQuiet(audioPolicy);
                if (record != null) {
                    record.release();
                }
                lastNavCaptureStatus = (sinkStatus != null && sinkStatus.length() > 0)
                    ? sinkStatus.toString() : "sink_uninit";
                return null;
            }
            if (policyOut != null && policyOut.length > 0) {
                policyOut[0] = audioPolicy;
            }
            return record;
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            String msg = cause.getMessage();
            String cleaned = (msg != null && !msg.isEmpty()) ? msg.replaceAll("[^A-Za-z0-9_.:/-]", "_") : "";
            String safeMsg = cleaned.isEmpty() ? "" : cleaned.substring(0, Math.min(cleaned.length(), 48));
            lastNavCaptureStatus = "err_" + cause.getClass().getSimpleName()
                + (safeMsg.isEmpty() ? "" : (":" + safeMsg));
            unregisterAudioPolicySyncQuiet(audioPolicy);
            if (record != null) {
                try { record.release(); } catch (Throwable ignored2) {}
            }
            return null;
        }
    }

    private void spawnNavAudioCaptureThreadLocked(
            final AudioRecord capturedRec,
            final ParcelFileDescriptor writeEnd,
            final int frameBytes) {
        lastNavFrameMs = SystemClock.elapsedRealtime();
        Thread t = new Thread(() -> {
            byte[] pcm = new byte[frameBytes];
            long brokenPipeSinceMs = 0L;
            try {
                while (!navAudioStopRequested && activeNavAudioRecord == capturedRec) {
                    int filled = 0;
                    while (filled < frameBytes && !navAudioStopRequested && activeNavAudioRecord == capturedRec) {
                        int n = capturedRec.read(pcm, filled, frameBytes - filled);
                        if (n < 0) { filled = -1; break; }
                        if (n == 0) continue;
                        filled += n;
                    }
                    if (filled < 0 || activeNavAudioRecord != capturedRec) break;
                    if (filled == frameBytes) {
                        if (postCallWatchUntilMs > 0L) lastNavFrameMs = SystemClock.elapsedRealtime();
                        long commTs = lastCommAudioActiveMs;
                        if (commTs > 0L && (SystemClock.elapsedRealtime() - commTs) < 600L) {
                            AudioPcmProcessor.attenuatePcm16Le(pcm, 0, frameBytes, 2);
                        }
                        FileOutputStream fos = activeNavAudioPipeOut;
                        if (fos != null) {
                            try {
                                fos.write(pcm, 0, frameBytes);
                                brokenPipeSinceMs = 0L;
                            } catch (IOException ioe) {
                                if (navAudioStopRequested) {
                                    break;
                                }
                                if (activeNavAudioPipeOut != fos) {
                                    brokenPipeSinceMs = 0L;
                                    continue;
                                }
                                long nowMs = SystemClock.elapsedRealtime();
                                if (brokenPipeSinceMs == 0L) {
                                    brokenPipeSinceMs = nowMs;
                                } else if (nowMs - brokenPipeSinceMs > 3_000L) {
                                    break;
                                }
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                stopNavAudioCaptureIfMatches(capturedRec, writeEnd);
            }
        }, "CarBridge-NavAudio-Submix");
        t.setDaemon(true);
        navAudioCaptureThread = t;
        t.start();
    }

    private void refreshNavAudioCaptureInPlace(AudioRecord expected, long window) {
        synchronized (navAudioLock) {
            if (activeNavAudioRecord != expected || !normalCallWindow(window)) return;
            if (navAudioStopRequested || activeNavAudioRecord == null
                    || activeNavAudioPipeOut == null || navAudioPipeWriteEnd == null) {
                return;
            }
            AudioRecord oldRec = activeNavAudioRecord;
            Object oldPolicy = activeNavAudioPolicy;
            int rate = navAudioCaptureSampleRate;
            int ch = navAudioCaptureChannels;
            ParcelFileDescriptor writeEnd = navAudioPipeWriteEnd;

            // Release old nav AudioRecord + AudioPolicy synchronously while keeping the pipe open.
            activeNavAudioRecord = null;
            activeNavAudioPolicy = null;
            try {
                if (oldRec.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                    oldRec.stop();
                }
            } catch (Throwable ignored) {}
            try { oldRec.release(); } catch (Throwable ignored) {}
            if (oldPolicy != null) {
                unregisterAudioPolicySyncQuiet(oldPolicy);
            }

            Object[] policyHolder = new Object[1];
            StringBuilder sinkStatus = new StringBuilder();
            AudioRecord newRec = null;
            Object newPolicy = null;
            try {
                newRec = openNavAudioRecordLocked(rate, ch, policyHolder, sinkStatus);
                newPolicy = policyHolder[0];
                if (newRec == null || newRec.getState() != AudioRecord.STATE_INITIALIZED) {
                    if (newRec != null) {
                        try { newRec.release(); } catch (Throwable ignored) {}
                    }
                    if (newPolicy != null) {
                        unregisterAudioPolicySyncQuiet(newPolicy);
                    }
                    navAudioStopRequested = true;
                    if (activeNavAudioPipeOut != null) {
                        try { activeNavAudioPipeOut.close(); } catch (Throwable ignored) {}
                        activeNavAudioPipeOut = null;
                    }
                    if (navAudioPipeWriteEnd != null) {
                        try { navAudioPipeWriteEnd.close(); } catch (Throwable ignored) {}
                        navAudioPipeWriteEnd = null;
                    }
                    navAudioCaptureThread = null;
                    return;
                }
                newRec.startRecording();
                activeNavAudioRecord = newRec;
                activeNavAudioPolicy = newPolicy;
                lastNavCaptureStatus = sinkStatus.length() > 0 ? ("ok:" + sinkStatus) : "ok";
                spawnNavAudioCaptureThreadLocked(newRec, writeEnd, 1024 * Math.max(1, ch) * 2);
            } catch (Throwable ignored) {
                if (newRec != null) {
                    try { newRec.release(); } catch (Throwable ignored2) {}
                }
                if (newPolicy != null) {
                    unregisterAudioPolicySyncQuiet(newPolicy);
                }
                navAudioStopRequested = true;
                if (activeNavAudioPipeOut != null) {
                    try { activeNavAudioPipeOut.close(); } catch (Throwable ignored2) {}
                    activeNavAudioPipeOut = null;
                }
                if (navAudioPipeWriteEnd != null) {
                    try { navAudioPipeWriteEnd.close(); } catch (Throwable ignored2) {}
                    navAudioPipeWriteEnd = null;
                }
                navAudioCaptureThread = null;
            }
        }
    }

    private int[] resolveInstalledPackageUids(String... pkgs) {
        if (pkgs == null || pkgs.length == 0 || shellContext == null) return new int[0];
        java.util.List<Integer> uids = new java.util.ArrayList<>();
        android.content.pm.PackageManager pm = shellContext.getPackageManager();
        if (pm == null) return new int[0];
        for (String pkg : pkgs) {
            try {
                ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
                if (ai != null && ai.uid > 0 && !uids.contains(Integer.valueOf(ai.uid))) {
                    uids.add(Integer.valueOf(ai.uid));
                }
            } catch (Throwable ignored) {}
        }
        int[] arr = new int[uids.size()];
        for (int i = 0; i < uids.size(); i++) arr[i] = uids.get(i).intValue();
        return arr;
    }

    private void unregisterAudioPolicyQuiet(Object audioPolicy) {
        if (audioPolicy == null || shellContext == null) return;
        try {
            Object audioManager = shellContext.getSystemService(Context.AUDIO_SERVICE);
            if (audioManager != null) {
                Class<?> apClass = Class.forName("android.media.audiopolicy.AudioPolicy");
                audioManager.getClass().getMethod("unregisterAudioPolicyAsync", apClass)
                    .invoke(audioManager, audioPolicy);
            }
        } catch (Throwable ignored) {}
    }

    private void unregisterAudioPolicySyncQuiet(Object audioPolicy) {
        if (audioPolicy == null || shellContext == null) return;
        try {
            Object audioManager = shellContext.getSystemService(Context.AUDIO_SERVICE);
            if (audioManager != null) {
                Class<?> apClass = Class.forName("android.media.audiopolicy.AudioPolicy");
                audioManager.getClass().getMethod("unregisterAudioPolicy", apClass)
                    .invoke(audioManager, audioPolicy);
                return;
            }
        } catch (Exception ignored) {
        } catch (Throwable ignored) {}
        unregisterAudioPolicyQuiet(audioPolicy);
    }

    private AudioManager getShellAudioManager() {
        if (shellContext == null) return null;
        try {
            return (AudioManager) shellContext.getSystemService(Context.AUDIO_SERVICE);
        } catch (Exception ignored) {
            return null;
        }
    }

    private void applyCommOverlayVoipSuspension(boolean suspend) {
        voipSuppressCommOverlay = suspend;
        synchronized (audioLock) {
            if (activeAudioRecord == null || audioStopRequested) {
                return;
            }
            if (suspend) {
                if (activeCommAudioPolicy != null || activeCommAudioRecord != null) {
                    stopCommOverlayCaptureLocked();
                    lastCommPolicyStatus = "suspended_voip";
                }
            } else {
                if (activeCommAudioPolicy == null && activeCommAudioRecord == null) {
                    startCommOverlayCaptureLocked(
                        audioCaptureSampleRate, audioCaptureChannels, audioCaptureFrameBytes);
                }
            }
        }
    }

    private void scheduleVoipEval(String reason) {
        try {
            voipEvalExecutor.execute(() -> evaluateVoipAudioState(reason));
        } catch (Exception ignored) {}
    }

    private void syncVoipMonitorState() {
        boolean want = audioCaptureActive || voipBridge.isEnabled();
        synchronized (voipMonitorLock) {
            if (want && !voipMonitorRegistered) {
                AudioManager am = getShellAudioManager();
                if (am == null) return;
                try {
                    voipPlaybackCallback = new AudioManager.AudioPlaybackCallback() {
                        @Override
                        public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> configs) {
                            scheduleVoipEval("playback");
                        }
                    };
                    am.registerAudioPlaybackCallback(voipPlaybackCallback, mainHandler);
                } catch (Exception ignored) {
                    voipPlaybackCallback = null;
                }
                try {
                    voipRecordingCallback = new AudioManager.AudioRecordingCallback() {
                        @Override
                        public void onRecordingConfigChanged(List<AudioRecordingConfiguration> configs) {
                            scheduleVoipEval("recording");
                        }
                    };
                    am.registerAudioRecordingCallback(voipRecordingCallback, mainHandler);
                } catch (Exception ignored) {
                    voipRecordingCallback = null;
                }
                try {
                    voipModeListener = mode -> scheduleVoipEval("mode_" + mode);
                    am.addOnModeChangedListener(voipEvalExecutor, voipModeListener);
                } catch (Exception ignored) {
                    voipModeListener = null;
                }
                voipMonitorRegistered = true;
            } else if (!want && voipMonitorRegistered) {
                stopVoipMonitorLocked();
            }
        }
    }

    private void stopVoipMonitor() {
        synchronized (voipMonitorLock) {
            if (voipMonitorRegistered) {
                stopVoipMonitorLocked();
            }
        }
    }

    private void stopVoipMonitorLocked() {
        mainHandler.removeCallbacks(voipDelayedRecheckTask);
        mainHandler.removeCallbacks(postCallCaptureRefreshTask);
        postCallCaptureRefreshNeeded = false;
        preCallMainRecord = null;
        preCallNavRecord = null;
        postCallWatchUntilMs = 0L;
        postCallSilentRefreshCount = 0;
        postCallMainSignalConfirmed = false;
        AudioManager am = getShellAudioManager();
        if (am != null) {
            if (voipPlaybackCallback != null) {
                try { am.unregisterAudioPlaybackCallback(voipPlaybackCallback); } catch (Exception ignored) {}
            }
            if (voipRecordingCallback != null) {
                try { am.unregisterAudioRecordingCallback(voipRecordingCallback); } catch (Exception ignored) {}
            }
            if (voipModeListener != null) {
                try { am.removeOnModeChangedListener(voipModeListener); } catch (Exception ignored) {}
            }
        }
        voipPlaybackCallback = null;
        voipRecordingCallback = null;
        voipModeListener = null;
        voipMonitorRegistered = false;
        voipDuplexLatched = false;
        lastVoipRecordingSeenMs = 0L;
        voipBridge.onMonitorStopped();
        voipSuppressCommOverlay = false;
    }

    private static int getPlaybackConfigUid(AudioPlaybackConfiguration cfg) {
        if (cfg == null) return -1;
        try {
            Object v = AudioPlaybackConfiguration.class.getMethod("getClientUid").invoke(cfg);
            return v instanceof Number ? ((Number) v).intValue() : -1;
        } catch (Exception ignored) {
            return -1;
        }
    }

    private static boolean isPlaybackConfigActive(AudioPlaybackConfiguration cfg) {
        if (cfg == null) return false;
        try {
            Object v = AudioPlaybackConfiguration.class.getMethod("isActive").invoke(cfg);
            return Boolean.TRUE.equals(v);
        } catch (Exception ignored) {
            return false;
        }
    }

    private static AudioDeviceInfo getPlaybackConfigDevice(AudioPlaybackConfiguration cfg) {
        if (cfg == null) return null;
        try {
            Object v = AudioPlaybackConfiguration.class.getMethod("getAudioDeviceInfo").invoke(cfg);
            return v instanceof AudioDeviceInfo ? (AudioDeviceInfo) v : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static int getRecordingConfigUid(AudioRecordingConfiguration cfg) {
        if (cfg == null) return -1;
        try {
            Object v = AudioRecordingConfiguration.class.getMethod("getClientUid").invoke(cfg);
            return v instanceof Number ? ((Number) v).intValue() : -1;
        } catch (Exception ignored) {
            return -1;
        }
    }

    private void evaluateVoipAudioState(String reason) {
        AudioManager am = getShellAudioManager();
        if (am == null) return;
        int mode;
        try {
            mode = am.getMode();
        } catch (Exception ignored) {
            return;
        }
        if (DaemonRecoveryPolicy.shouldArmPostCallSilentWatch(mode)) {
            postCallWatchUntilMs = 0L;
            postCallCaptureRefreshNeeded = true;
            postCallMainSignalConfirmed = false;
            if (DaemonRecoveryPolicy.shouldForceRefreshAfterCallMode(mode)) {
                preCallMainRecord = activeAudioRecord;
                preCallNavRecord = activeNavAudioRecord;
            } else {
                preCallMainRecord = null;
                preCallNavRecord = null;
            }
            mainHandler.removeCallbacks(postCallCaptureRefreshTask);
        } else if (mode == AudioManager.MODE_NORMAL) {
            voipBridge.onModeNormal();
            if (postCallCaptureRefreshNeeded) {
                postCallCaptureRefreshNeeded = false;
                postCallWatchUntilMs = SystemClock.elapsedRealtime()
                    + DaemonRecoveryPolicy.POST_CALL_SILENT_WATCH_WINDOW_MS;
                postCallSilentRefreshCount = 0;
                postCallNavRefreshCount = 0;
                postCallMainSignalConfirmed = false;
                mediaActiveSinceMs = 0L;
                lastMainFrameMs = lastMainSignalMs = lastNavFrameMs = SystemClock.elapsedRealtime();
                mainHandler.removeCallbacks(postCallCaptureRefreshTask);
                mainHandler.postDelayed(
                    postCallCaptureRefreshTask,
                    DaemonRecoveryPolicy.POST_TELEPHONY_MODE_NORMAL_SETTLE_MS);
            }
        }
        long nowMs = SystemClock.elapsedRealtime();

        boolean hasAnyVoipRec = false;
        List<AudioRecordingConfiguration> recs = null;
        try {
            recs = am.getActiveRecordingConfigurations();
            if (recs != null) {
                for (AudioRecordingConfiguration cfg : recs) {
                    if (cfg == null) continue;
                    boolean silenced = false;
                    try { silenced = cfg.isClientSilenced(); } catch (Exception ignored) {}
                    if (silenced) continue;
                    int src = cfg.getClientAudioSource();
                    if (VoipCallAudioPolicy.isVoipEchoRiskRecordingSource(src)) {
                        hasAnyVoipRec = true;
                        break;
                    }
                }
            }
        } catch (Exception ignored) {}
        if (hasAnyVoipRec) {
            lastVoipRecordingSeenMs = nowMs;
        }

        voipDuplexLatched = VoipCallAudioPolicy.shouldUpdateVoipDuplexLatch(
            mode, hasAnyVoipRec, voipDuplexLatched, nowMs, lastVoipRecordingSeenMs);
        if (voipDuplexLatched && !hasAnyVoipRec && mode == AudioManager.MODE_IN_COMMUNICATION) {
            mainHandler.removeCallbacks(voipDelayedRecheckTask);
            mainHandler.postDelayed(
                voipDelayedRecheckTask, VoipCallAudioPolicy.RECORDING_RELEASE_GRACE_MS + 100L);
        }

        voipBridge.evaluateAndTrigger(am, mode, hasAnyVoipRec, recs);

        boolean suspend = VoipCallAudioPolicy.shouldSuspendCommOverlay(
            mode, hasAnyVoipRec, voipDuplexLatched, voipBridge.isPrepRunning(), nowMs, lastVoipRecordingSeenMs);
        applyCommOverlayVoipSuspension(suspend);
        if (VoipCallAudioPolicy.shouldScheduleCallEndRecheck(mode, suspend)) {
            mainHandler.removeCallbacks(voipDelayedRecheckTask);
            mainHandler.postDelayed(
                voipDelayedRecheckTask, VoipCallAudioPolicy.CALL_END_SETTLE_RECHECK_DELAY_MS);
        }
    }

    private boolean normalCallWindow(long window) {
        if (window <= SystemClock.elapsedRealtime() || window != postCallWatchUntilMs) return false;
        AudioManager manager = getShellAudioManager();
        try {
            return manager != null && manager.getMode() == AudioManager.MODE_NORMAL;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private void runPostCallCaptureRefresh(long window) {
        if (window == 0L || window != postCallWatchUntilMs) return;
        long now = SystemClock.elapsedRealtime();
        if (now >= window) {
            postCallWatchUntilMs = 0L;
            return;
        }
        mainHandler.removeCallbacks(postCallCaptureRefreshTask);
        if (!normalCallWindow(window)) {
            mediaActiveSinceMs = 0L;
            if (postCallWatchUntilMs == window && SystemClock.elapsedRealtime() < window) {
                mainHandler.postDelayed(postCallCaptureRefreshTask, 500L);
            }
            return;
        }
        voipSuppressCommOverlay = false;
        voipDuplexLatched = false;
        AudioRecord main = activeAudioRecord;
        AudioRecord nav = activeNavAudioRecord;
        if (main != null && main == preCallMainRecord) {
            refreshMainAudioCaptureInPlace(main, window);
            preCallMainRecord = null;
        }
        if (nav != null && nav == preCallNavRecord) {
            refreshNavAudioCaptureInPlace(nav, window);
            preCallNavRecord = null;
        }
        if (postCallMainSignalConfirmed && preCallMainRecord == null && preCallNavRecord == null
                && (nav == null || (now - lastNavFrameMs) < 1_000L)) {
            postCallWatchUntilMs = 0L;
            mainHandler.removeCallbacks(postCallCaptureRefreshTask);
            return;
        }
        boolean playing = isNonVoiceMediaPlaybackActive(getShellAudioManager());
        if (!playing) mediaActiveSinceMs = 0L;
        else if (mediaActiveSinceMs == 0L) mediaActiveSinceMs = now;
        long silentMs = now - Math.max(lastMainSignalMs, mediaActiveSinceMs);
        if (main != null && main == activeAudioRecord && (DaemonRecoveryPolicy.shouldTriggerPostCallSilentCaptureRefresh(
                AudioManager.MODE_NORMAL, playing, silentMs, now, window, postCallSilentRefreshCount)
                || DaemonRecoveryPolicy.isPostCallCaptureStalled(now, lastMainFrameMs, postCallSilentRefreshCount))) {
            postCallSilentRefreshCount++;
            refreshMainAudioCaptureInPlace(main, window);
        }
        if (nav != null && nav == activeNavAudioRecord
                && DaemonRecoveryPolicy.isPostCallCaptureStalled(now, lastNavFrameMs, postCallNavRefreshCount)) {
            postCallNavRefreshCount++;
            refreshNavAudioCaptureInPlace(nav, window);
        }
        if (postCallWatchUntilMs == window && SystemClock.elapsedRealtime() < window) {
            mainHandler.postDelayed(postCallCaptureRefreshTask, 500L);
        }
    }

    private boolean isNonVoiceMediaPlaybackActive(AudioManager am) {
        if (am == null) {
            return false;
        }
        try {
            if (am.isMusicActive()) {
                return true;
            }
        } catch (Exception ignored) {}
        try {
            List<AudioPlaybackConfiguration> configs = am.getActivePlaybackConfigurations();
            if (configs != null) {
                for (AudioPlaybackConfiguration cfg : configs) {
                    if (cfg == null || !isPlaybackConfigActive(cfg)) {
                        continue;
                    }
                    AudioAttributes attrs = cfg.getAudioAttributes();
                    if (attrs == null) {
                        continue;
                    }
                    int usage = attrs.getUsage();
                    if (usage == AudioAttributes.USAGE_MEDIA
                            || usage == AudioAttributes.USAGE_GAME
                            || usage == AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
                            || usage == AudioAttributes.USAGE_ASSISTANT) {
                        return true;
                    }
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    private void stopNavAudioCaptureIfMatches(AudioRecord rec, ParcelFileDescriptor writeEnd) {
        synchronized (navAudioLock) {
            boolean clearedActive = false;
            if (activeNavAudioRecord == rec) {
                activeNavAudioRecord = null;
                navAudioStopRequested = true;
                clearedActive = true;
                try {
                    if (rec.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) rec.stop();
                } catch (Throwable ignored) {}
                try { rec.release(); } catch (Throwable ignored) {}
                if (activeNavAudioPolicy != null) {
                    unregisterAudioPolicySyncQuiet(activeNavAudioPolicy);
                    activeNavAudioPolicy = null;
                }
            }
            if (clearedActive) {
                if (activeNavAudioPipeOut != null) {
                    try { activeNavAudioPipeOut.close(); } catch (Throwable ignored) {}
                    activeNavAudioPipeOut = null;
                }
                if (navAudioPipeWriteEnd != null) {
                    ParcelFileDescriptor toClose = navAudioPipeWriteEnd;
                    navAudioPipeWriteEnd = null;
                    try { toClose.close(); } catch (Throwable ignored) {}
                }
            }
        }
    }

    private void stopNavAudioCapture() {
        Thread joinTarget;
        synchronized (navAudioLock) {
            joinTarget = navAudioCaptureThread;
            stopNavAudioCaptureLocked();
        }
        if (joinTarget != null && joinTarget != Thread.currentThread()) {
            try {
                joinTarget.join(300L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void stopNavAudioCaptureLocked() {
        navAudioStopRequested = true;
        if (activeNavAudioRecord != null) {
            try {
                if (activeNavAudioRecord.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                    activeNavAudioRecord.stop();
                }
            } catch (Throwable ignored) {}
            try { activeNavAudioRecord.release(); } catch (Throwable ignored) {}
            activeNavAudioRecord = null;
        }
        if (activeNavAudioPolicy != null) {
            unregisterAudioPolicySyncQuiet(activeNavAudioPolicy);
            activeNavAudioPolicy = null;
        }
        if (activeNavAudioPipeOut != null) {
            try { activeNavAudioPipeOut.close(); } catch (Throwable ignored) {}
            activeNavAudioPipeOut = null;
        }
        if (navAudioPipeWriteEnd != null) {
            try { navAudioPipeWriteEnd.close(); } catch (Throwable ignored) {}
            navAudioPipeWriteEnd = null;
        }
        navAudioCaptureThread = null;
    }

    private void configureDisplayLandscapePolicy(int displayId) {
        if (displayId <= 0) return;
        String script = "cmd window set-ignore-orientation-request -d " + displayId + " true;"
            + " cmd window fixed-to-user-rotation -d " + displayId + " enabled;"
            + " cmd window user-rotation -d " + displayId + " lock 0;"
            + " cmd window set-multi-window-config --supportsNonResizable 1 --respectsActivityMinWidthHeight -1";
        runShellCmd(3500L, "/system/bin/sh", "-c", script);
        setDisplayImeLocalLocked(displayId);
    }

    private static void setDisplayImeLocalLocked(int displayId) {
        if (displayId <= 0) return;
        try {
            Class<?> smClass = Class.forName("android.os.ServiceManager");
            IBinder wmBinder = (IBinder) smClass.getMethod("getService", String.class).invoke(null, "window");
            if (wmBinder == null) return;
            Class<?> stubClass = Class.forName("android.view.IWindowManager$Stub");
            Object wm = stubClass.getMethod("asInterface", IBinder.class).invoke(null, wmBinder);
            if (wm == null) return;
            Class<?> wmClass = Class.forName("android.view.IWindowManager");
            wmClass.getMethod("setDisplayImePolicy", int.class, int.class).invoke(wm, displayId, 0);
        } catch (Throwable ignored) {}
    }

    /**
     * Launches a map package supporting native UCar/HiCar car UI directly on {@code displayId}
     * without calling {@code am compat} force-kill overrides.
     */
    private boolean launchCarModeApp(int displayId, String pkg, boolean splitCardMode, boolean initialLaunch) {
        int targetDisplay = displayId > 0 ? displayId : activeDisplayId;
        if (targetDisplay <= 0 || !isSafePackageName(pkg)) return false;
        String[] args = CarDisplayLayout.buildCarModeShellArgs(pkg, targetDisplay, splitCardMode, initialLaunch);
        if (args == null) return false;
        String out = readShellOutput(3000L, args);
        if (out == null) return false;
        String lower = out.toLowerCase(Locale.ROOT);
        if (lower.contains("error") || lower.contains("exception") || lower.contains("does not exist")
                || lower.contains("unable to resolve")) {
            return false;
        }
        return true;
    }

    /**
     * Applies package-wide PlatformCompat orientation overrides only to curated navigation and video allowlists.
     *
     * <p>PlatformCompat state outlives both this daemon and the CarPlay session, so writing it for
     * ordinary apps can keep altered orientation behavior after CarBridge is stopped. Keep these
     * changes restricted to apps that need landscape compatibility on the vehicle display.</p>
     */
    private static int readActivityResizeMode(android.content.pm.ActivityInfo ai) {
        if (ai == null) return -1;
        try {
            return ai.getClass().getField("resizeMode").getInt(ai);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static float readActivityMaxAspectRatio(android.content.pm.ActivityInfo ai) {
        if (ai == null) return 0f;
        try {
            return ai.getClass().getField("maxAspectRatio").getFloat(ai);
        } catch (Throwable ignored) {
            return 0f;
        }
    }

    private boolean probeManifestNeedsLightweightCompat(String pkg, String cls) {
        Boolean cached = manifestCompatCache.get(pkg);
        if (cached != null) return cached.booleanValue();
        Context ctx = shellContext;
        if (ctx == null) return false;
        try {
            android.content.pm.PackageManager pm = ctx.getPackageManager();
            if (pm == null) return false;
            android.content.pm.ActivityInfo launcherAi = null;
            if (cls != null && !cls.isEmpty()) {
                try {
                    launcherAi = pm.getActivityInfo(new ComponentName(pkg, cls), 0);
                } catch (Throwable ignored) {}
            }
            if (launcherAi == null) {
                try {
                    Intent launch = pm.getLaunchIntentForPackage(pkg);
                    if (launch != null && launch.getComponent() != null) {
                        launcherAi = pm.getActivityInfo(launch.getComponent(), 0);
                    }
                } catch (Throwable ignored) {}
            }
            if (launcherAi != null && launcherAi.targetActivity != null && !launcherAi.targetActivity.isEmpty()) {
                try {
                    launcherAi = pm.getActivityInfo(new ComponentName(pkg, launcherAi.targetActivity), 0);
                } catch (Throwable ignored) {}
            }
            int launcherOrient = launcherAi != null ? launcherAi.screenOrientation : -1;
            int launcherResize = readActivityResizeMode(launcherAi);
            float launcherMaxAr = readActivityMaxAspectRatio(launcherAi);
            int total = 0;
            int restrictive = 0;
            int nonResizeable = 0;
            android.content.pm.PackageInfo pi = pm.getPackageInfo(
                pkg, android.content.pm.PackageManager.GET_ACTIVITIES);
            if (pi != null && pi.activities != null) {
                for (android.content.pm.ActivityInfo ai : pi.activities) {
                    if (ai == null) continue;
                    total++;
                    if (CarDisplayLayout.isRestrictiveCarOrientation(ai.screenOrientation)) {
                        restrictive++;
                    }
                    if (CarDisplayLayout.isNonResizeableActivityMode(readActivityResizeMode(ai))) {
                        nonResizeable++;
                    }
                }
            }
            boolean needed = CarDisplayLayout.shouldAutoApplyLightweightCompatFromManifest(
                launcherOrient, launcherResize, launcherMaxAr, total, restrictive, nonResizeable);
            String reason = "o=" + launcherOrient + ",r=" + launcherResize
                + ",ar=" + launcherMaxAr + ",p=" + restrictive + "/" + total
                + ",nr=" + nonResizeable;
            manifestCompatCache.put(pkg, Boolean.valueOf(needed));
            manifestCompatReasonCache.put(pkg, reason);
            return needed;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean needsLightweightLandscapeCompat(String pkg, String cls) {
        if (pkg == null || pkg.isEmpty() || "dev.carbridge.probe".equals(pkg)) return false;
        if (CarDisplayLayout.shouldApplyLandscapeCompatOverrides(pkg)) return false;
        return probeManifestNeedsLightweightCompat(pkg, cls)
            || CarDisplayLayout.shouldApplyLightweightLandscapeCompatOverrides(pkg);
    }

    private boolean applyLandscapeCompatOverrides(String pkg, boolean allowKill) {
        return applyLandscapeCompatOverrides(pkg, null, allowKill);
    }

    private boolean applyLandscapeCompatOverrides(String pkg, String cls, boolean allowKill) {
        if (pkg == null || pkg.isEmpty() || "dev.carbridge.probe".equals(pkg)) return false;
        boolean isNav = CarDisplayLayout.shouldApplyLandscapeCompatOverrides(pkg);
        boolean isLightweight = !isNav && needsLightweightLandscapeCompat(pkg, cls);
        String reason = manifestCompatReasonCache.get(pkg);
        if (!isNav && !isLightweight) {
            lastCompatDiag = reason != null ? ("skip:" + pkg + "(" + reason + ")") : ("skip:" + pkg);
            return false;
        }
        if (!isSafePackageName(pkg)) return false;
        if (compatOverriddenPackages.contains(pkg)) {
            lastCompatDiag = "cached:" + pkg;
            return false;
        }
        String[] changes;
        if (isLightweight) {
            changes = (Build.VERSION.SDK_INT >= 36)
                ? new String[] {
                    "OVERRIDE_ANY_ORIENTATION",
                    "OVERRIDE_ANY_ORIENTATION_TO_USER",
                    "OVERRIDE_USE_DISPLAY_LANDSCAPE_NATURAL_ORIENTATION",
                    "UNIVERSAL_RESIZABLE_BY_DEFAULT",
                    "OVERRIDE_ENABLE_COMPAT_IGNORE_REQUESTED_ORIENTATION",
                    "ENABLE_FLUID_RESIZING",
                    "FORCE_RESIZE_APP"
                }
                : new String[] {
                    "OVERRIDE_ANY_ORIENTATION",
                    "OVERRIDE_ANY_ORIENTATION_TO_USER",
                    "OVERRIDE_ENABLE_COMPAT_IGNORE_REQUESTED_ORIENTATION",
                    "ENABLE_FLUID_RESIZING",
                    "FORCE_RESIZE_APP"
                };
        } else {
            changes = (Build.VERSION.SDK_INT >= 36)
                ? new String[] {
                    "OVERRIDE_UNDEFINED_ORIENTATION_TO_NOSENSOR",
                    "OVERRIDE_ANY_ORIENTATION",
                    "OVERRIDE_ANY_ORIENTATION_TO_USER",
                    "OVERRIDE_USE_DISPLAY_LANDSCAPE_NATURAL_ORIENTATION",
                    "FORCE_RESIZE_APP",
                    "ENABLE_FLUID_RESIZING",
                    "UNIVERSAL_RESIZABLE_BY_DEFAULT"
                }
                : new String[] {
                    "OVERRIDE_UNDEFINED_ORIENTATION_TO_NOSENSOR",
                    "OVERRIDE_ANY_ORIENTATION",
                    "OVERRIDE_ANY_ORIENTATION_TO_USER",
                    "FORCE_RESIZE_APP",
                    "OVERRIDE_ENABLE_COMPAT_IGNORE_REQUESTED_ORIENTATION",
                    "ENABLE_FLUID_RESIZING"
                };
        }
        String cmdPrefix = allowKill ? " cmd activity compat enable " : " cmd activity compat enable --no-kill ";
        StringBuilder script = new StringBuilder("ok=0; err='';");
        for (String change : changes) {
            script.append(" out=$(").append(cmdPrefix)
                .append(change).append(' ').append(pkg)
                .append(" 2>&1) && ok=$((ok+1)) || err=\"$out\";");
        }
        script.append(" echo \"COMPAT_APPLIED=$ok $err\"");
        String out = readShellOutput(5000L, "/system/bin/sh", "-c", script.toString());
        int okCount = 0;
        String errMsg = "";
        if (out != null) {
            String trimmed = out.trim();
            int idx = trimmed.indexOf("COMPAT_APPLIED=");
            if (idx >= 0) {
                String rest = trimmed.substring(idx + "COMPAT_APPLIED=".length()).trim();
                int sp = rest.indexOf(' ');
                String numPart = sp >= 0 ? rest.substring(0, sp) : rest;
                errMsg = sp >= 0 ? rest.substring(sp + 1).trim() : "";
                try {
                    okCount = Integer.parseInt(numPart);
                } catch (Throwable ignored) {}
            } else {
                errMsg = trimmed;
            }
        }
        String diagSummary = CarDisplayLayout.summarizeCompatShellOutput(errMsg, okCount, changes.length);
        lastCompatDiag = (reason != null && Boolean.TRUE.equals(manifestCompatCache.get(pkg)))
            ? (pkg + ":manifest_auto(" + reason + "):" + diagSummary)
            : (pkg + ":" + diagSummary);
        boolean applied = okCount > 0;
        if (applied) {
            compatOverriddenPackages.add(pkg);
            if (allowKill) {
                prewarmedOnlyCompatPackages.remove(pkg);
            } else {
                prewarmedOnlyCompatPackages.add(pkg);
            }
            if (allowKill && CarDisplayLayout.shouldUseFreeformLandscape(pkg)) {
                try {
                    Thread.sleep(120L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        return applied;
    }

    private void resetAllCompatOverrides() {
        String[] pkgs;
        synchronized (compatOverriddenPackages) {
            pkgs = compatOverriddenPackages.toArray(new String[0]);
            compatOverriddenPackages.clear();
            prewarmedOnlyCompatPackages.clear();
        }
        manifestCompatCache.clear();
        manifestCompatReasonCache.clear();
        StringBuilder sb = new StringBuilder();
        for (String p : pkgs) {
            if (isSafePackageName(p)) {
                sb.append("cmd activity compat reset-all --no-kill ").append(p).append(';');
            }
        }
        sb.append("cmd window reset-multi-window-config");
        runShellCmd(2000L, "/system/bin/sh", "-c", sb.toString());
    }

    private void resetVideoCompatOverridesExcept(String keepPkg) {
        java.util.List<String> toReset = new java.util.ArrayList<>();
        synchronized (compatOverriddenPackages) {
            for (String p : compatOverriddenPackages) {
                if (p != null && !p.equals(keepPkg)
                        && CarDisplayLayout.shouldApplyVideoLandscapeCompatOverrides(p)
                        && isSafePackageName(p)) {
                    toReset.add(p);
                }
            }
            for (String p : toReset) {
                compatOverriddenPackages.remove(p);
                prewarmedOnlyCompatPackages.remove(p);
            }
        }
        if (toReset.isEmpty()) return;
        StringBuilder sb = new StringBuilder();
        for (String p : toReset) {
            sb.append("cmd activity compat reset-all --no-kill ").append(p).append(';');
        }
        runShellCmd(1500L, "/system/bin/sh", "-c", sb.toString());
    }

    private static boolean isSafePackageName(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        for (int i = 0; i < pkg.length(); i++) {
            char c = pkg.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9') || c == '.' || c == '_';
            if (!ok) return false;
        }
        return true;
    }

    private static int resolveAppUid(Context ctx) {
        if (ctx == null) return -1;
        try {
            return ctx.getPackageManager().getPackageUid(IpcSecurityPolicy.APP_PACKAGE, 0);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private int ensureAllowedAppUid() {
        int uid = allowedAppUid;
        if (uid <= 0) {
            uid = resolveAppUid(shellContext);
            if (uid > 0) {
                allowedAppUid = uid;
            }
        }
        return uid;
    }

    private int refreshAllowedAppUidIfNeeded(int callingUid) {
        int current = ensureAllowedAppUid();
        if (IpcSecurityPolicy.isAllowedDaemonCallerUid(callingUid, current) || callingUid <= 0) {
            return current;
        }
        long now = SystemClock.elapsedRealtime();
        if (lastAllowedAppUidRefreshMs > 0L && now - lastAllowedAppUidRefreshMs < 1500L) {
            return current;
        }
        lastAllowedAppUidRefreshMs = now;
        int fresh = resolveAppUid(shellContext);
        if (fresh > 0) {
            allowedAppUid = fresh;
            return fresh;
        }
        return current;
    }

    private boolean triggerSelfUpgrade(String newApkPath, String appPackage) {
        if (!AdbPairingParser.isValidSelfUpgradeApkPath(newApkPath)
                || !IpcSecurityPolicy.isSafeUpgradePackage(appPackage)) {
            return false;
        }
        if (!new File(newApkPath).isFile()) {
            return false;
        }
        final String shellCmd;
        try {
            shellCmd = AdbPairingParser.buildDetachedDaemonShellCmd(
                newApkPath, CarDisplayDaemon.class.getName(), CarDisplayProtocol.AUTHORITY, appPackage);
        } catch (Throwable t) {
            return false;
        }
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(60L);
            } catch (InterruptedException ignored) {}
            stopAudioCapture();
            stopNavAudioCapture();
            stopPstnCallAudio();
            voipBridge.stop();
            stopVoipMonitor();
            releaseActiveDisplay();
            runShellCmd(3000L, "/system/bin/sh", "-c", shellCmd);
            System.exit(0);
        }, "CarBridge-Daemon-SelfUpgrade");
        t.setDaemon(false);
        t.start();
        return true;
    }

    private static boolean runShellCmd(long timeoutMs, String... cmd) {
        java.lang.Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            // Android libcore lacks Java 9 ProcessBuilder.Redirect.DISCARD; redirect to /dev/null.
            pb.redirectOutput(DEV_NULL);
            p = pb.start();
            boolean finished = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            return finished && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        } finally {
            if (p != null) {
                try { p.destroyForcibly(); } catch (Exception ignored) {}
            }
        }
    }

    private static final Pattern BT_MAC_PATTERN = Pattern.compile(
        "(?i)\\b([0-9a-f]{2}(?::[0-9a-f]{2}){5})\\b");

    private static String extractValidBtMac(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        Matcher m = BT_MAC_PATTERN.matcher(raw);
        while (m.find()) {
            String candidate = m.group(1).toUpperCase(Locale.US);
            if (!"02:00:00:00:00:00".equals(candidate)
                    && !"00:00:00:00:00:00".equals(candidate)
                    && !"FF:FF:FF:FF:FF:FF".equals(candidate)) {
                return candidate;
            }
        }
        return "";
    }

    private static String readLocalBluetoothMac() {
        String direct = readShellOutput(1500L, "/system/bin/settings", "get", "secure", "bluetooth_address");
        String mac = extractValidBtMac(direct);
        if (!mac.isEmpty()) {
            return mac;
        }
        String dump = readShellOutput(2500L, "/system/bin/dumpsys", "bluetooth_manager");
        if (dump != null && !dump.isEmpty()) {
            String[] lines = dump.split("\\r?\\n");
            for (String line : lines) {
                String lower = line.toLowerCase(Locale.US);
                if (lower.contains("address:") && !lower.contains("bonded") && !lower.contains("connected")) {
                    String found = extractValidBtMac(line);
                    if (!found.isEmpty()) {
                        return found;
                    }
                }
            }
        }
        return "";
    }

    private static int grantAllAppPermissions() {
        final String pkg = "dev.carbridge.probe";
        int mask = 0;

        // Unlock Android 13-17 restricted settings & sensitive notifications so notification listener & accessibility succeed.
        runShellCmd(2000L, "/system/bin/appops", "set", pkg, "ACCESS_RESTRICTED_SETTINGS", "allow");
        runShellCmd(2000L, "/system/bin/appops", "set", pkg, "RECEIVE_SENSITIVE_NOTIFICATIONS", "allow");

        // Bit 0: WRITE_SECURE_SETTINGS (enables reboot-persistent auto-rebind & wireless ADB auto-enable)
        if (runShellCmd(2500L, "/system/bin/pm", "grant", pkg, "android.permission.WRITE_SECURE_SETTINGS")) {
            mask |= (1 << 0);
        }

        // Bit 1: Runtime Bluetooth / Notification / Mic / Location permissions
        String[] runtimePerms = new String[] {
            "android.permission.BLUETOOTH_CONNECT",
            "android.permission.BLUETOOTH_SCAN",
            "android.permission.BLUETOOTH_ADVERTISE",
            "android.permission.POST_NOTIFICATIONS",
            "android.permission.RECORD_AUDIO",
            "android.permission.ACCESS_COARSE_LOCATION",
            "android.permission.ACCESS_FINE_LOCATION"
        };
        int grantedRuntime = 0;
        for (String perm : runtimePerms) {
            if (runShellCmd(2000L, "/system/bin/pm", "grant", pkg, perm)) {
                grantedRuntime++;
            }
        }
        if (grantedRuntime >= 3) {
            mask |= (1 << 1);
        }

        // Bit 2: Battery optimization whitelist + unrestricted background execution
        boolean idleOk = runShellCmd(2500L, "/system/bin/cmd", "deviceidle", "whitelist", "+" + pkg);
        boolean bgOk = runShellCmd(2000L, "/system/bin/appops", "set", pkg, "RUN_ANY_IN_BACKGROUND", "allow");
        if (idleOk || bgOk) {
            mask |= (1 << 2);
        }

        // Bit 3: Notification listener for right-card media cover & navigation card sync
        String listenerComp = pkg + "/dev.carbridge.probe.data.CarMediaNotificationListener";
        if (runShellCmd(2500L, "/system/bin/cmd", "notification", "allow_listener", listenerComp)) {
            mask |= (1 << 3);
        }

        // Bit 4: Accessibility service (preserve all existing enabled services)
        String accComp = pkg + "/dev.carbridge.probe.data.CarPlayAccessibilityService";
        String existing = readShellOutput(1500L, "/system/bin/settings", "get", "secure", "enabled_accessibility_services");
        String nextVal;
        if (existing == null || existing.isEmpty() || "null".equalsIgnoreCase(existing)) {
            nextVal = accComp;
        } else if (existing.contains(accComp)) {
            nextVal = existing;
        } else {
            nextVal = existing + ":" + accComp;
        }
        boolean accPut = runShellCmd(2000L, "/system/bin/settings", "put", "secure", "enabled_accessibility_services", nextVal);
        boolean accOn = runShellCmd(1500L, "/system/bin/settings", "put", "secure", "accessibility_enabled", "1");
        if (accPut && accOn) {
            mask |= (1 << 4);
        }
        return mask;
    }

    private static String readShellOutput(long timeoutMs, String... cmd) {
        java.lang.Process p = null;
        Thread readerThread = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            p = pb.start();
            final java.lang.Process proc = p;
            final StringBuffer sb = new StringBuffer();
            readerThread = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream()))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (sb.length() < 131_072) {
                            if (sb.length() > 0) sb.append('\n');
                            sb.append(line);
                        }
                    }
                } catch (Throwable ignored) {}
            }, "CarBridge-ShellRead");
            readerThread.setDaemon(true);
            readerThread.start();
            boolean finished = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            if (!finished) {
                try { p.destroyForcibly(); } catch (Throwable ignored) {}
                try { readerThread.join(200L); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                return null;
            }
            try { readerThread.join(200L); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            return sb.toString().trim();
        } catch (Throwable t) {
            return null;
        } finally {
            if (p != null) {
                try { p.destroyForcibly(); } catch (Throwable ignored) {}
            }
        }
    }

    private boolean injectMotion(int displayId, long downTime, int action, float x, float y) {
        if (inputInjector == null || injectInputEventMethod == null || setDisplayIdMethod == null) {
            return false;
        }
        int targetDisplay = displayId > 0 ? displayId : activeDisplayId;
        if (targetDisplay <= 0) return false;
        long now = SystemClock.uptimeMillis();
        long safeDownTime = downTime > 0 ? downTime : now;
        boolean isHover = action == MotionEvent.ACTION_HOVER_MOVE
            || action == MotionEvent.ACTION_HOVER_ENTER
            || action == MotionEvent.ACTION_HOVER_EXIT;

        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[] {
            new MotionEvent.PointerProperties()
        };
        props[0].id = 0;
        props[0].toolType = isHover ? MotionEvent.TOOL_TYPE_MOUSE : MotionEvent.TOOL_TYPE_FINGER;

        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[] {
            new MotionEvent.PointerCoords()
        };
        coords[0].x = x;
        coords[0].y = y;
        coords[0].pressure = (isHover || action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)
            ? 0f : 1f;
        coords[0].size = 1f;

        int source = isHover ? InputDevice.SOURCE_MOUSE : InputDevice.SOURCE_TOUCHSCREEN;
        MotionEvent ev = MotionEvent.obtain(
            safeDownTime, now, action, 1, props, coords,
            0, 0, 1f, 1f, 0, 0, source, 0);
        if (ev == null) return false;
        try {
            setDisplayIdMethod.invoke(ev, targetDisplay);
            return (Boolean) injectInputEventMethod.invoke(inputInjector, ev, INJECT_INPUT_EVENT_MODE_ASYNC);
        } catch (Throwable t) {
            return false;
        } finally {
            ev.recycle();
        }
    }

    private boolean injectScroll(int displayId, float x, float y, float vScroll) {
        if (inputInjector == null || injectInputEventMethod == null || setDisplayIdMethod == null) {
            return false;
        }
        int targetDisplay = displayId > 0 ? displayId : activeDisplayId;
        if (targetDisplay <= 0) return false;
        long now = SystemClock.uptimeMillis();
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[] {
            new MotionEvent.PointerProperties()
        };
        props[0].id = 0;
        props[0].toolType = MotionEvent.TOOL_TYPE_MOUSE;
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[] {
            new MotionEvent.PointerCoords()
        };
        coords[0].x = x;
        coords[0].y = y;
        coords[0].pressure = 0f;
        coords[0].size = 1f;
        coords[0].setAxisValue(MotionEvent.AXIS_VSCROLL, vScroll);
        MotionEvent ev = MotionEvent.obtain(
            now, now, MotionEvent.ACTION_SCROLL, 1, props, coords,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0);
        if (ev == null) return false;
        try {
            setDisplayIdMethod.invoke(ev, targetDisplay);
            return (Boolean) injectInputEventMethod.invoke(inputInjector, ev, INJECT_INPUT_EVENT_MODE_ASYNC);
        } catch (Throwable t) {
            return false;
        } finally {
            ev.recycle();
        }
    }

    private boolean injectPinch(int displayId, float cx, float cy, boolean zoomIn, float spanPx) {
        if (inputInjector == null || injectInputEventMethod == null || setDisplayIdMethod == null) {
            return false;
        }
        int targetDisplay = displayId > 0 ? displayId : activeDisplayId;
        if (targetDisplay <= 0) return false;
        final float deltaSpan = Math.max(180f, spanPx);
        final float startHalf = zoomIn ? 80f : (80f + deltaSpan * 0.5f);
        final float endHalf = zoomIn ? (80f + deltaSpan * 0.5f) : 80f;
        Thread pinchThread = new Thread(() -> {
            long downTime = SystemClock.uptimeMillis();
            MotionEvent.PointerProperties[] p1 = new MotionEvent.PointerProperties[] { new MotionEvent.PointerProperties() };
            p1[0].id = 0; p1[0].toolType = MotionEvent.TOOL_TYPE_FINGER;
            MotionEvent.PointerProperties[] p2 = new MotionEvent.PointerProperties[] {
                new MotionEvent.PointerProperties(), new MotionEvent.PointerProperties()
            };
            p2[0].id = 0; p2[0].toolType = MotionEvent.TOOL_TYPE_FINGER;
            p2[1].id = 1; p2[1].toolType = MotionEvent.TOOL_TYPE_FINGER;
            MotionEvent.PointerCoords[] c1 = new MotionEvent.PointerCoords[] { new MotionEvent.PointerCoords() };
            MotionEvent.PointerCoords[] c2 = new MotionEvent.PointerCoords[] {
                new MotionEvent.PointerCoords(), new MotionEvent.PointerCoords()
            };
            try {
                c1[0].x = cx - startHalf; c1[0].y = cy; c1[0].pressure = 1f; c1[0].size = 1f;
                injectRawMotionEvent(targetDisplay, downTime, downTime, MotionEvent.ACTION_DOWN, 1, p1, c1);
                long t1 = SystemClock.uptimeMillis();
                c2[0].x = cx - startHalf; c2[0].y = cy; c2[0].pressure = 1f; c2[0].size = 1f;
                c2[1].x = cx + startHalf; c2[1].y = cy; c2[1].pressure = 1f; c2[1].size = 1f;
                injectRawMotionEvent(targetDisplay, downTime, t1, MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, p2, c2);
                int steps = 6;
                for (int i = 1; i <= steps; i++) {
                    Thread.sleep(16L);
                    float frac = (float) i / (float) steps;
                    float half = startHalf + (endHalf - startHalf) * frac;
                    c2[0].x = cx - half; c2[0].y = cy;
                    c2[1].x = cx + half; c2[1].y = cy;
                    injectRawMotionEvent(targetDisplay, downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, 2, p2, c2);
                }
                Thread.sleep(12L);
                injectRawMotionEvent(targetDisplay, downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_POINTER_UP | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, p2, c2);
                c1[0].x = cx - endHalf; c1[0].y = cy; c1[0].pressure = 0f; c1[0].size = 1f;
                injectRawMotionEvent(targetDisplay, downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, 1, p1, c1);
            } catch (Throwable ignored) {}
        }, "carbridge-pinch-inject");
        pinchThread.setDaemon(true);
        pinchThread.start();
        return true;
    }

    private void injectRawMotionEvent(
            int targetDisplay, long downTime, long eventTime, int action, int count,
            MotionEvent.PointerProperties[] props, MotionEvent.PointerCoords[] coords) {
        MotionEvent ev = MotionEvent.obtain(
            downTime, eventTime, action, count, props, coords,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        if (ev == null) return;
        try {
            setDisplayIdMethod.invoke(ev, targetDisplay);
            injectInputEventMethod.invoke(inputInjector, ev, INJECT_INPUT_EVENT_MODE_ASYNC);
        } catch (Throwable ignored) {
        } finally {
            ev.recycle();
        }
    }

    private static boolean isGlobalMediaKeyCode(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY
            || keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE
            || keyCode == KeyEvent.KEYCODE_MEDIA_NEXT
            || keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS
            || keyCode == KeyEvent.KEYCODE_MEDIA_STOP
            || keyCode == KeyEvent.KEYCODE_VOICE_ASSIST;
    }

    private boolean injectKey(int displayId, int action, int keyCode, int metaState) {
        if (inputInjector == null || injectInputEventMethod == null || setDisplayIdMethod == null || keyCode <= 0) {
            return false;
        }
        if (keyCode == KeyEvent.KEYCODE_UNKNOWN && activeDisplayGroupId == 0) {
            // Never pulse KEYCODE_UNKNOWN on shared DisplayGroup 0 (would wake physical screen).
            return false;
        }
        boolean globalMediaKey = isGlobalMediaKeyCode(keyCode) && displayId <= 0;
        int targetDisplay = displayId > 0 ? displayId : activeDisplayId;
        if (!globalMediaKey && targetDisplay <= 0) return false;
        int effMeta = metaState;
        if ((effMeta & KeyEvent.META_SHIFT_ON) != 0) {
            effMeta |= KeyEvent.META_SHIFT_LEFT_ON;
        }
        long now = SystemClock.uptimeMillis();
        KeyEvent ev = new KeyEvent(
            now, now, action, keyCode, 0, effMeta,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0,
            KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_KEYBOARD);
        try {
            if (!globalMediaKey) {
                setDisplayIdMethod.invoke(ev, targetDisplay);
            }
            int mode = (keyCode == KeyEvent.KEYCODE_BACK && !globalMediaKey)
                ? INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH
                : INJECT_INPUT_EVENT_MODE_ASYNC;
            boolean ok = (Boolean) injectInputEventMethod.invoke(inputInjector, ev, mode);
            if (ok && !globalMediaKey && action == KeyEvent.ACTION_UP && keyCode == KeyEvent.KEYCODE_BACK) {
                schedulePostBackLandscapeGuard(targetDisplay);
            }
            return ok;
        } catch (Throwable t) {
            return false;
        }
    }

    private void focusDisplayAndTopTaskBestEffort(int targetDisplay) {
        if (targetDisplay <= 0) return;
        try {
            Class<?> smClass = Class.forName("android.os.ServiceManager");
            IBinder wmBinder = (IBinder) smClass.getMethod("getService", String.class).invoke(null, "window");
            if (wmBinder != null) {
                Class<?> stubCls = Class.forName("android.view.IWindowManager$Stub");
                Object wm = stubCls.getMethod("asInterface", IBinder.class).invoke(null, wmBinder);
                if (wm != null) {
                    try {
                        wm.getClass().getMethod("setFocusedDisplay", int.class).invoke(wm, targetDisplay);
                    } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {}
        try {
            Class<?> atmClass = Class.forName("android.app.ActivityTaskManager");
            Object atm = atmClass.getMethod("getService").invoke(null);
            if (atm == null) return;
            java.util.List<?> tasks = queryRecentTasksBestEffort(atm, 12);
            if (tasks == null) return;
            for (Object taskObj : tasks) {
                if (!(taskObj instanceof android.app.ActivityManager.RunningTaskInfo)) continue;
                android.app.ActivityManager.RunningTaskInfo rti =
                    (android.app.ActivityManager.RunningTaskInfo) taskObj;
                int did = Display.INVALID_DISPLAY;
                try { did = rti.getClass().getField("displayId").getInt(rti); } catch (Throwable ignored) {}
                if (did != targetDisplay) continue;
                try {
                    atm.getClass().getMethod("setFocusedRootTask", int.class).invoke(atm, rti.taskId);
                } catch (Throwable ignored) {}
                break;
            }
        } catch (Throwable ignored) {}
    }

    private String queryTopActivityComponentOnDisplay(int displayId) {
        if (displayId <= 0) return null;
        try {
            Class<?> atmClass = Class.forName("android.app.ActivityTaskManager");
            Object atm = atmClass.getMethod("getService").invoke(null);
            java.util.List<?> tasks = queryRecentTasksBestEffort(atm, 16);
            if (tasks != null) {
                for (Object taskObj : tasks) {
                    if (!(taskObj instanceof android.app.ActivityManager.RunningTaskInfo)) continue;
                    android.app.ActivityManager.RunningTaskInfo rti =
                        (android.app.ActivityManager.RunningTaskInfo) taskObj;
                    int did = Display.INVALID_DISPLAY;
                    try { did = rti.getClass().getField("displayId").getInt(rti); } catch (Throwable ignored) {}
                    if (did == displayId && rti.topActivity != null) {
                        return rti.topActivity.flattenToShortString();
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private boolean injectBackSmart(int displayId) {
        int targetDisplay = displayId > 0 ? displayId : activeDisplayId;
        if (targetDisplay <= 0) return false;
        focusDisplayAndTopTaskBestEffort(targetDisplay);
        boolean okDown = injectKey(targetDisplay, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0);
        boolean okUp = injectKey(targetDisplay, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0);
        if (okDown && okUp) return true;
        if (runShellCmd(1200L, "/system/bin/input", "-d", String.valueOf(targetDisplay), "keyevent", "4")) {
            return true;
        }
        String top = queryTopActivityComponentOnDisplay(targetDisplay);
        String topPackage = top == null ? "" : top.substring(0, top.indexOf('/') >= 0 ? top.indexOf('/') : top.length());
        if (AppCatalog.isKnownVideoPackage(topPackage)) {
            boolean escDown = injectKey(targetDisplay, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE, 0);
            boolean escUp = injectKey(targetDisplay, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ESCAPE, 0);
            return escDown && escUp;
        }
        return false;
    }

    private boolean dispatchMediaSessionPlay() {
        return runShellCmd(1500L, "/system/bin/cmd", "media_session", "dispatch", "play");
    }

    private void schedulePostBackLandscapeGuard(final int targetDisplay) {
        if (targetDisplay <= 0) return;
        Thread guard = new Thread(() -> {
            try {
                Thread.sleep(180L);
                enforceLandscapeOnPortraitTaskBestEffort(targetDisplay);
                Thread.sleep(520L);
                if (targetDisplay == activeDisplayId) enforceLandscapeOnPortraitTaskBestEffort(targetDisplay);
            } catch (Throwable ignored) {}
        }, "CarBridge-BackOrientGuard");
        guard.setDaemon(true);
        guard.start();
    }

    private void enforceLandscapeOnPortraitTaskBestEffort(int targetDisplay) {
        Rect landscapeBounds = resolveDisplayLandscapeBounds(targetDisplay);
        if (landscapeBounds == null) return;
        try {
            Class<?> atmClass = Class.forName("android.app.ActivityTaskManager");
            Object atm = atmClass.getMethod("getService").invoke(null);
            if (atm == null) return;
            java.util.List<?> tasks = queryRecentTasksBestEffort(atm, 12);
            if (tasks == null) return;
            for (Object taskObj : tasks) {
                if (!(taskObj instanceof android.app.ActivityManager.RunningTaskInfo)) continue;
                android.app.ActivityManager.RunningTaskInfo rti =
                    (android.app.ActivityManager.RunningTaskInfo) taskObj;
                int did = Display.INVALID_DISPLAY;
                try { did = rti.getClass().getField("displayId").getInt(rti); } catch (Throwable ignored) {}
                if (did != targetDisplay) continue;
                String topPkg = rti.topActivity != null ? rti.topActivity.getPackageName() : null;
                String basePkg = rti.baseActivity != null ? rti.baseActivity.getPackageName() : null;
                String pkg = (topPkg != null && !topPkg.isEmpty()) ? topPkg : basePkg;
                String topCls = rti.topActivity != null ? rti.topActivity.getClassName() : null;
                if (!needsLightweightLandscapeCompat(pkg, topCls)
                        && !CarDisplayLayout.shouldApplyLandscapeCompatOverrides(pkg)) {
                    break;
                }
                boolean portrait = false;
                try {
                    Field cfgField = rti.getClass().getField("configuration");
                    Object cfg = cfgField.get(rti);
                    if (cfg != null) {
                        String fullCfg = cfg.toString();
                        if (fullCfg.contains("port")) {
                            portrait = true;
                        } else {
                            int bIdx = fullCfg.indexOf("mBounds=Rect(");
                            if (bIdx >= 0) {
                                int bEnd = fullCfg.indexOf(')', bIdx);
                                if (bEnd > bIdx) {
                                    String rectPart = fullCfg.substring(bIdx + "mBounds=Rect(".length(), bEnd);
                                    String[] parts = rectPart.replace(" - ", ",").replace(" ", "").split(",");
                                    if (parts.length == 4) {
                                        int l = Integer.parseInt(parts[0]);
                                        int t = Integer.parseInt(parts[1]);
                                        int r = Integer.parseInt(parts[2]);
                                        int b = Integer.parseInt(parts[3]);
                                        if ((b - t) > (r - l)) {
                                            portrait = true;
                                        }
                                    }
                                }
                            }
                        }
                    }
                } catch (Throwable ignored) {}
                if (portrait) {
                    configureDisplayLandscapePolicy(targetDisplay);
                    setTaskWindowingModeBestEffort(atm, rti.taskId, 1);
                    resizeTaskBestEffort(atm, rti.taskId, landscapeBounds);
                    resizeTaskBestEffort(atm, rti.taskId, null);
                }
                break;
            }
        } catch (Throwable ignored) {}
    }

    static final class PstnBridgeResult {
        final boolean dlOk;
        final boolean ulOk;
        final ParcelFileDescriptor dlReadPfd;
        final ParcelFileDescriptor ulWritePfd;
        final String detail;

        PstnBridgeResult(boolean dlOk, boolean ulOk, ParcelFileDescriptor dlReadPfd,
                         ParcelFileDescriptor ulWritePfd, String detail) {
            this.dlOk = dlOk;
            this.ulOk = ulOk;
            this.dlReadPfd = dlReadPfd;
            this.ulWritePfd = ulWritePfd;
            this.detail = detail;
        }
    }

    private PstnBridgeResult startPstnCallAudio(int sampleRate) {
        stopPstnCallAudio();
        int rate = (sampleRate == 8000 || sampleRate == 16000 || sampleRate == 24000) ? sampleRate : 16000;
        StringBuilder detail = new StringBuilder("rate=" + rate);
        synchronized (pstnLock) {
            pstnStopRequested = false;
            tryEnterCallRedirectMode(detail);
            AudioRecord dlRecord = openPstnDownlinkRecord(rate, detail);
            boolean[] usedSecVoiceTx = new boolean[1];
            AudioTrack ulTrack = openPstnUplinkTrack(rate, detail, true, usedSecVoiceTx);
            if (dlRecord == null && ulTrack == null) {
                restoreCallRedirectMode();
                return new PstnBridgeResult(false, false, null, null, detail.toString());
            }
            ParcelFileDescriptor dlReadReturn = null;
            ParcelFileDescriptor ulWriteReturn = null;
            AudioRecord dlStartRef = null;
            Thread dlStartThread = null;
            try {
                if (dlRecord != null) {
                    ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
                    dlReadReturn = pipe[0];
                    pstnDlWriteEnd = pipe[1];
                    activePstnDownlinkRecord = dlRecord;
                    final AudioRecord recRef = dlRecord;
                    final ParcelFileDescriptor writeRef = pipe[1];
                    final int frameBytes = Math.max(640, (rate / 50) * 2);
                    dlStartRef = recRef;
                    pstnDlThread = new Thread(() -> {
                        try {
                            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
                        } catch (Throwable ignored) {}
                        byte[] buf = new byte[frameBytes];
                        try (FileOutputStream fos = new FileOutputStream(writeRef.getFileDescriptor())) {
                            while (!pstnStopRequested) {
                                int n = recRef.read(buf, 0, buf.length);
                                if (n > 0) {
                                    fos.write(buf, 0, n);
                                } else if (n < 0) {
                                    break;
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                    }, "CarBridge-PSTN-DL");
                    pstnDlThread.setDaemon(true);
                    dlStartThread = pstnDlThread;
                }
                if (ulTrack != null) {
                    AudioTrack trkRef = ulTrack;
                    int routedType = prefillAndAwaitTelephonyRoute(trkRef, rate, detail);
                    if (usedSecVoiceTx[0] && routedType != AudioDeviceInfo.TYPE_TELEPHONY) {
                        detail.append(" secVoiceTxRouteFallback=dev_").append(routedType);
                        try { trkRef.stop(); } catch (Throwable ignored) {}
                        try { trkRef.release(); } catch (Throwable ignored) {}
                        ulTrack = openPstnUplinkTrack(rate, detail, false, null);
                        trkRef = ulTrack;
                        if (trkRef != null) {
                            routedType = prefillAndAwaitTelephonyRoute(trkRef, rate, detail);
                        }
                    }
                    if (trkRef != null && !pstnModeRedirectApplied && routedType != AudioDeviceInfo.TYPE_TELEPHONY) {
                        detail.append(" ulRouteRejected=true");
                        try { trkRef.stop(); } catch (Throwable ignored) {}
                        try { trkRef.release(); } catch (Throwable ignored) {}
                        if (dlRecord != null) {
                            try { dlRecord.release(); } catch (Throwable ignored) {}
                        }
                        if (dlReadReturn != null) try { dlReadReturn.close(); } catch (Throwable ignored) {}
                        stopPstnCallAudio();
                        return new PstnBridgeResult(false, false, null, null, detail.toString());
                    }
                    if (trkRef != null) {
                        ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
                        pstnUlReadEnd = pipe[0];
                        ulWriteReturn = pipe[1];
                        activePstnUplinkTrack = trkRef;
                    final AudioTrack activeTrkRef = trkRef;
                    final ParcelFileDescriptor readRef = pipe[0];
                    final int frameBytes = Math.max(640, (rate / 50) * 2);
                    pstnUlThread = new Thread(() -> {
                        try {
                            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
                        } catch (Throwable ignored) {}
                        byte[] buf = new byte[frameBytes + 1];
                        boolean hasCarry = false;
                        byte carryByte = 0;
                        try (FileInputStream fis = new FileInputStream(readRef.getFileDescriptor())) {
                            while (!pstnStopRequested) {
                                int off = hasCarry ? 1 : 0;
                                if (hasCarry) {
                                    buf[0] = carryByte;
                                    hasCarry = false;
                                }
                                int n = fis.read(buf, off, frameBytes);
                                if (n > 0) {
                                    int total = off + n;
                                    int even = total & ~1;
                                    if (even < total) {
                                        carryByte = buf[even];
                                        hasCarry = true;
                                    }
                                    if (even > 0) {
                                        int writtenTotal = 0;
                                        int retries = 0;
                                        while (writtenTotal < even && !pstnStopRequested) {
                                            int written = activeTrkRef.write(
                                                buf, writtenTotal, even - writtenTotal, AudioTrack.WRITE_NON_BLOCKING);
                                            if (written < 0) {
                                                writtenTotal = -1;
                                                break;
                                            }
                                            if (written == 0) {
                                                int maxRetries = writtenTotal > 0 ? 40 : 24;
                                                if (++retries > maxRetries) break;
                                                SystemClock.sleep(5L);
                                                continue;
                                            }
                                            retries = 0;
                                            writtenTotal += written;
                                        }
                                        if (writtenTotal < 0) break;
                                    }
                                } else if (n < 0) {
                                    break;
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                    }, "CarBridge-PSTN-UL");
                        pstnUlThread.setDaemon(true);
                        pstnUlThread.start();
                    }
                }
                if (dlStartRef != null && dlStartThread != null && !pstnStopRequested) {
                    dlStartRef.startRecording();
                    dlStartThread.start();
                }
                if (pstnModeRedirectApplied || savedVoiceCallVolume >= 0 || incallMusicParamApplied || voiceTxControlParamApplied || pstnMicMutedByUs) {
                    startPstnCallEndWatchdogLocked();
                }
                return new PstnBridgeResult(
                    dlRecord != null, ulTrack != null, dlReadReturn, ulWriteReturn, detail.toString());
            } catch (Throwable t) {
                detail.append(" pipeErr=").append(t.getClass().getSimpleName());
                if (dlReadReturn != null) try { dlReadReturn.close(); } catch (Throwable ignored) {}
                if (ulWriteReturn != null) try { ulWriteReturn.close(); } catch (Throwable ignored) {}
                stopPstnCallAudio();
                return new PstnBridgeResult(false, false, null, null, detail.toString());
            }
        }
    }

    private boolean invokeIAudioSetMode(int mode, StringBuilder detail) {
        try {
            Class<?> smClass = Class.forName("android.os.ServiceManager");
            IBinder b = (IBinder) smClass.getMethod("getService", String.class)
                .invoke(null, Context.AUDIO_SERVICE);
            if (b == null) {
                return false;
            }
            Class<?> stubClass = Class.forName("android.media.IAudioService$Stub");
            Object svc = stubClass.getMethod("asInterface", IBinder.class).invoke(null, b);
            if (svc == null) {
                return false;
            }
            Method setMode3 = null;
            for (Method m : svc.getClass().getMethods()) {
                if (!"setMode".equals(m.getName())) continue;
                Class<?>[] p = m.getParameterTypes();
                if (p.length == 3 && p[0] == int.class && IBinder.class.isAssignableFrom(p[1]) && p[2] == String.class) {
                    setMode3 = m;
                    break;
                }
            }
            if (setMode3 != null) {
                setMode3.invoke(svc, mode, pstnModeToken, SHELL_PACKAGE);
                return true;
            }
            if (detail != null) {
                detail.append(" iaudioSetMode=missing");
            }
        } catch (Throwable t) {
            if (detail != null) {
                Throwable cause = t.getCause() != null ? t.getCause() : t;
                detail.append(" iaudioErr=").append(cause.getClass().getSimpleName());
            }
        }
        return false;
    }

    private void tryEnterCallRedirectMode(StringBuilder detail) {
        pstnModeRedirectApplied = false;
        pstnModeSetViaBinder = false;
        savedVoiceCallVolume = -1;
        incallMusicParamApplied = false;
        voiceTxControlParamApplied = false;
        try {
            AudioManager am = (AudioManager) shellContext.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) {
                detail.append(" modeRedir=no_am");
                return;
            }
            int modeBefore = am.getMode();
            int curVol = am.getStreamVolume(AudioManager.STREAM_VOICE_CALL);
            int minVol = 0;
            try {
                minVol = am.getStreamMinVolume(AudioManager.STREAM_VOICE_CALL);
            } catch (Throwable ignored) {}
            savedVoiceCallVolume = curVol;
            try {
                am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, minVol, 0);
            } catch (Throwable ignored) {}
            int afterVol = am.getStreamVolume(AudioManager.STREAM_VOICE_CALL);
            if (!CarPlayTelephonyProtocol.shouldUseCallRedirectModeForApi(Build.MANUFACTURER, Build.VERSION.SDK_INT)) {
                try {
                    am.setParameters("incall_music_enabled=true");
                    incallMusicParamApplied = true;
                } catch (Throwable ignored) {}
                detail.append(" modeBefore=").append(modeBefore)
                    .append(" modeAfter=").append(am.getMode())
                    .append(" modeRedir=skip_legacy_vol_")
                    .append(curVol).append("to").append(afterVol);
                return;
            }
            voiceTxControlParamApplied = ProSamsungVoiceTxUplink.applyVendorCallRedirectParams(am, detail);
            int redirectMode = AudioManager.class.getField("MODE_CALL_REDIRECT").getInt(null);
            boolean viaBinder = invokeIAudioSetMode(redirectMode, detail);
            int modeAfter = am.getMode();
            if (viaBinder && modeAfter == redirectMode) {
                pstnModeRedirectApplied = true;
                pstnModeSetViaBinder = true;
                detail.append(" modeBefore=").append(modeBefore)
                    .append(" modeAfter=").append(modeAfter)
                    .append(" modeRedir=iaudio_ok vol_")
                    .append(curVol).append("to").append(afterVol);
                return;
            }
            am.setMode(redirectMode);
            modeAfter = am.getMode();
            pstnModeRedirectApplied = (modeAfter == redirectMode);
            pstnModeSetViaBinder = false;
            detail.append(" modeBefore=").append(modeBefore)
                .append(" modeAfter=").append(modeAfter)
                .append(" modeRedir=").append(pstnModeRedirectApplied ? "am_ok" : "ignored")
                .append(" vol_").append(curVol).append("to").append(afterVol);
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            pstnModeRedirectApplied = false;
            pstnModeSetViaBinder = false;
            detail.append(" modeRedirErr=").append(cause.getClass().getSimpleName());
        }
    }

    private boolean querySystemInCall() {
        try {
            Object tm = shellContext.getSystemService(Context.TELEPHONY_SERVICE);
            if (tm != null) {
                Method getCallState = tm.getClass().getMethod("getCallState");
                int callState = ((Number) getCallState.invoke(tm)).intValue();
                return callState != 0; // RINGING (1) or OFFHOOK (2)
            }
        } catch (Throwable ignored) {}
        try {
            Object telecom = shellContext.getSystemService(Context.TELECOM_SERVICE);
            if (telecom != null) {
                Method isInCall = telecom.getClass().getMethod("isInCall");
                Object res = isInCall.invoke(telecom);
                if (res instanceof Boolean) {
                    return ((Boolean) res).booleanValue();
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private void startPstnCallEndWatchdogLocked() {
        Thread w = new Thread(() -> {
            long startMs = SystemClock.elapsedRealtime();
            boolean seenActive = false;
            int consecutiveIdle = 0;
            try {
                while (!pstnStopRequested && (pstnModeRedirectApplied || savedVoiceCallVolume >= 0 || incallMusicParamApplied || voiceTxControlParamApplied || pstnMicMutedByUs)) {
                    try { Thread.sleep(250L); } catch (InterruptedException ie) { break; }
                    if (pstnStopRequested) break;
                    if (querySystemInCall()) {
                        seenActive = true;
                        consecutiveIdle = 0;
                    } else {
                        consecutiveIdle++;
                        long elapsed = SystemClock.elapsedRealtime() - startMs;
                        if ((seenActive && consecutiveIdle >= 2) || (!seenActive && elapsed >= 3000L && consecutiveIdle >= 4)) {
                            stopPstnCallAudio();
                            break;
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }, "CarBridge-PSTN-Watchdog");
        w.setDaemon(true);
        pstnWatchdogThread = w;
        w.start();
    }

    private void restoreCallRedirectMode() {
        int restoreVol = savedVoiceCallVolume;
        savedVoiceCallVolume = -1;
        boolean restoreMicMute = pstnMicMutedByUs;
        boolean prevMicMute = savedMicMuteState;
        pstnMicMutedByUs = false;
        boolean clearIncallMusic = incallMusicParamApplied;
        incallMusicParamApplied = false;
        boolean clearVoiceTxCtrl = voiceTxControlParamApplied;
        voiceTxControlParamApplied = false;
        boolean restoreMode = pstnModeRedirectApplied;
        boolean wasBinder = pstnModeSetViaBinder;
        pstnModeRedirectApplied = false;
        pstnModeSetViaBinder = false;
        try {
            AudioManager am = (AudioManager) shellContext.getSystemService(Context.AUDIO_SERVICE);
            if (restoreMicMute && am != null) {
                try { am.setMicrophoneMute(prevMicMute); } catch (Throwable ignored) {}
            }
            if (clearIncallMusic && am != null) {
                try { am.setParameters("incall_music_enabled=false"); } catch (Throwable ignored) {}
            }
            ProSamsungVoiceTxUplink.restoreVendorCallRedirectParams(am, clearVoiceTxCtrl);
            if (restoreVol >= 0 && am != null) {
                try { am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, restoreVol, 0); } catch (Throwable ignored) {}
            }
            if (!restoreMode) return;
            if (wasBinder) {
                invokeIAudioSetMode(AudioManager.MODE_NORMAL, null);
                return;
            }
            if (am != null) {
                int redirectMode = AudioManager.class.getField("MODE_CALL_REDIRECT").getInt(null);
                if (am.getMode() == redirectMode) {
                    am.setMode(AudioManager.MODE_NORMAL);
                }
            }
        } catch (Throwable ignored) {}
    }

    private AudioRecord openPstnDownlinkRecord(int rate, StringBuilder detail) {
        AudioFormat fmt = new AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(rate)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build();
        int minBuf = Math.max(AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT), (rate / 50) * 2 * 4);
        // API 34+ primary: explicit shell context + VOICE_DOWNLINK + CALL_REDIRECT_PSTN
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                int pstnMode = AudioManager.class.getField("CALL_REDIRECT_PSTN").getInt(null);
                AudioRecord.Builder b = new AudioRecord.Builder()
                    .setContext(shellContext)
                    .setAudioSource(MediaRecorder.AudioSource.VOICE_DOWNLINK)
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(minBuf);
                AudioRecord.Builder.class.getMethod("setCallRedirectionMode", int.class).invoke(b, pstnMode);
                AudioRecord rec = b.build();
                if (rec != null && rec.getState() == AudioRecord.STATE_INITIALIZED) {
                    detail.append(" dl=api34_ok");
                    return rec;
                }
                if (rec != null) rec.release();
                detail.append(" dl=api34_uninit");
            } catch (Throwable t) {
                Throwable cause = t.getCause() != null ? t.getCause() : t;
                detail.append(" dlApi34Err=").append(cause.getClass().getSimpleName());
            }
        }
        // Fallback: AOSP AudioManager.getCallDownlinkExtractionAudioRecord(AudioFormat)
        try {
            AudioManager am = (AudioManager) shellContext.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                Method m = AudioManager.class.getMethod("getCallDownlinkExtractionAudioRecord", AudioFormat.class);
                Object r = m.invoke(am, fmt);
                if (r instanceof AudioRecord && ((AudioRecord) r).getState() == AudioRecord.STATE_INITIALIZED) {
                    detail.append(" dl=mgr_ok");
                    return (AudioRecord) r;
                }
                if (r instanceof AudioRecord) ((AudioRecord) r).release();
            }
        } catch (Throwable t) {
            detail.append(" dlMgrErr=").append(t.getClass().getSimpleName());
        }
        // Legacy fallback: AudioRecord.Builder.setCallRedirectionMode(CALL_REDIRECT_PSTN)
        try {
            int pstnMode = AudioManager.class.getField("CALL_REDIRECT_PSTN").getInt(null);
            AudioRecord.Builder b = new AudioRecord.Builder()
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(minBuf);
            Method setRedir = AudioRecord.Builder.class.getMethod("setCallRedirectionMode", int.class);
            setRedir.invoke(b, pstnMode);
            AudioRecord rec = b.build();
            if (rec != null && rec.getState() == AudioRecord.STATE_INITIALIZED) {
                detail.append(" dl=redir_ok");
                return rec;
            }
            if (rec != null) rec.release();
        } catch (Throwable t) {
            detail.append(" dlRedirErr=").append(t.getClass().getSimpleName());
        }
        return null;
    }

    private int prefillAndAwaitTelephonyRoute(AudioTrack trkRef, int rate, StringBuilder detail) {
        try { trkRef.setVolume(AudioTrack.getMaxVolume()); } catch (Throwable ignored) {}
        int startThresh = 0;
        int bufFrames = 0;
        try {
            bufFrames = trkRef.getBufferSizeInFrames();
            if (Build.VERSION.SDK_INT >= 31 && bufFrames > 0) {
                int targetStart = Math.max(rate / 50, Math.min((rate * 80) / 1000, bufFrames / 2));
                try { trkRef.setStartThresholdInFrames(targetStart); } catch (Throwable ignored) {}
            }
            startThresh = trkRef.getStartThresholdInFrames();
        } catch (Throwable ignored) {}
        int primeBytes = CarPlayTelephonyProtocol.computeUplinkPrimeFrames(rate, startThresh, bufFrames) * 2;
        byte[] prefill = new byte[primeBytes];
        int prefilled = 0;
        try {
            prefilled = trkRef.write(prefill, 0, prefill.length, AudioTrack.WRITE_NON_BLOCKING);
        } catch (Throwable ignored) {}
        trkRef.play();
        long routeStartMs = SystemClock.elapsedRealtime();
        long routeDeadlineMs = routeStartMs + 300L;
        int routedType = -1;
        while (SystemClock.elapsedRealtime() < routeDeadlineMs && !pstnStopRequested) {
            try {
                AudioDeviceInfo routed = trkRef.getRoutedDevice();
                if (routed != null) {
                    routedType = routed.getType();
                    if (routedType == AudioDeviceInfo.TYPE_TELEPHONY) {
                        break;
                    }
                }
            } catch (Throwable ignored) {}
            SystemClock.sleep(10L);
        }
        long routeWaitMs = SystemClock.elapsedRealtime() - routeStartMs;
        int ulSess = -1;
        try { ulSess = trkRef.getAudioSessionId(); } catch (Throwable ignored) {}
        detail.append(" prefill=").append(prefilled).append('/').append(primeBytes)
            .append(" routeWaitMs=").append(routeWaitMs)
            .append(" ulRate=").append(trkRef.getSampleRate())
            .append(" ulSess=").append(ulSess)
            .append(" ulDev=").append(routedType);
        return routedType;
    }

    private AudioTrack openPstnUplinkTrack(int rate, StringBuilder detail, boolean allowVendorUplink, boolean[] outUsedVendorUplink) {
        if (outUsedVendorUplink != null) outUsedVendorUplink[0] = false;
        AudioFormat fmt = new AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(rate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build();
        int minBuf = CarPlayTelephonyProtocol.computeUplinkBufferBytes(
            rate,
            AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT));
        if (allowVendorUplink && ProSamsungVoiceTxUplink.shouldPreferVendorUplink()) {
            AudioTrack vendorTrk = ProSamsungVoiceTxUplink.openVendorUplinkTrack(shellContext, fmt, minBuf, detail);
            if (vendorTrk != null) {
                if (outUsedVendorUplink != null) outUsedVendorUplink[0] = true;
                return vendorTrk;
            }
        }
        // API 34+ primary: explicit shell context + USAGE_CALL_ASSISTANT + CALL_REDIRECT_PSTN + TYPE_TELEPHONY
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                int usageCallAssistant = AudioAttributes.class.getField("USAGE_CALL_ASSISTANT").getInt(null);
                int pstnMode = AudioManager.class.getField("CALL_REDIRECT_PSTN").getInt(null);
                AudioAttributes.Builder ab = new AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH);
                AudioAttributes.Builder.class.getMethod("setSystemUsage", int.class).invoke(ab, usageCallAssistant);
                AudioTrack.Builder tb = new AudioTrack.Builder()
                    .setContext(shellContext)
                    .setAudioAttributes(ab.build())
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(minBuf)
                    .setTransferMode(AudioTrack.MODE_STREAM);
                AudioTrack.Builder.class.getMethod("setCallRedirectionMode", int.class).invoke(tb, pstnMode);
                AudioTrack trk = tb.build();
                if (trk != null && trk.getState() == AudioTrack.STATE_INITIALIZED) {
                    boolean prefSet = false;
                    try {
                        AudioManager am = (AudioManager) shellContext.getSystemService(Context.AUDIO_SERVICE);
                        if (am != null) {
                            AudioDeviceInfo[] outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
                            if (outs != null) {
                                for (AudioDeviceInfo dev : outs) {
                                    if (dev != null && dev.getType() == AudioDeviceInfo.TYPE_TELEPHONY) {
                                        prefSet = trk.setPreferredDevice(dev);
                                        break;
                                    }
                                }
                            }
                        }
                    } catch (Throwable ignored) {}
                    detail.append(" ul=api34_ok")
                        .append(prefSet ? ":pref_tel" : "");
                    return trk;
                }
                if (trk != null) trk.release();
                detail.append(" ul=api34_uninit");
            } catch (Throwable t) {
                Throwable cause = t.getCause() != null ? t.getCause() : t;
                detail.append(" ulApi34Err=").append(cause.getClass().getSimpleName());
            }
        }
        // Fallback: AOSP AudioManager.getCallUplinkInjectionAudioTrack(AudioFormat)
        try {
            AudioManager am = (AudioManager) shellContext.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                Method m = AudioManager.class.getMethod("getCallUplinkInjectionAudioTrack", AudioFormat.class);
                Object r = m.invoke(am, fmt);
                if (r instanceof AudioTrack && ((AudioTrack) r).getState() == AudioTrack.STATE_INITIALIZED) {
                    detail.append(" ul=mgr_ok");
                    return (AudioTrack) r;
                }
                if (r instanceof AudioTrack) ((AudioTrack) r).release();
            }
        } catch (Throwable t) {
            detail.append(" ulMgrErr=").append(t.getClass().getSimpleName());
        }
        // Legacy fallback: AudioTrack.Builder.setCallRedirectionMode(CALL_REDIRECT_PSTN)
        try {
            int pstnMode = AudioManager.class.getField("CALL_REDIRECT_PSTN").getInt(null);
            AudioTrack.Builder b = new AudioTrack.Builder()
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(minBuf)
                .setTransferMode(AudioTrack.MODE_STREAM);
            Method setRedir = AudioTrack.Builder.class.getMethod("setCallRedirectionMode", int.class);
            setRedir.invoke(b, pstnMode);
            AudioTrack trk = b.build();
            if (trk != null && trk.getState() == AudioTrack.STATE_INITIALIZED) {
                detail.append(" ul=redir_ok");
                return trk;
            }
            if (trk != null) trk.release();
        } catch (Throwable t) {
            detail.append(" ulRedirErr=").append(t.getClass().getSimpleName());
        }
        return null;
    }

    private void stopPstnCallAudio() {
        synchronized (pstnLock) {
            pstnStopRequested = true;
            restoreCallRedirectMode();
            if (activePstnDownlinkRecord != null) {
                try { activePstnDownlinkRecord.stop(); } catch (Throwable ignored) {}
                try { activePstnDownlinkRecord.release(); } catch (Throwable ignored) {}
                activePstnDownlinkRecord = null;
            }
            if (activePstnUplinkTrack != null) {
                try { activePstnUplinkTrack.stop(); } catch (Throwable ignored) {}
                try { activePstnUplinkTrack.release(); } catch (Throwable ignored) {}
                activePstnUplinkTrack = null;
            }
            if (pstnDlWriteEnd != null) {
                try { pstnDlWriteEnd.close(); } catch (Throwable ignored) {}
                pstnDlWriteEnd = null;
            }
            if (pstnUlReadEnd != null) {
                try { pstnUlReadEnd.close(); } catch (Throwable ignored) {}
                pstnUlReadEnd = null;
            }
            if (pstnDlThread != null) {
                pstnDlThread.interrupt();
                pstnDlThread = null;
            }
            if (pstnUlThread != null) {
                pstnUlThread.interrupt();
                pstnUlThread = null;
            }
            if (pstnWatchdogThread != null) {
                if (Thread.currentThread() != pstnWatchdogThread) {
                    pstnWatchdogThread.interrupt();
                }
                pstnWatchdogThread = null;
            }
        }
        scheduleVoipEval("pstn_stopped");
    }

    /**
     * Read-only UID 2000 reflection probe checking whether OEM PSTN call audio extraction/injection
     * entry points exist on this device without invoking them or altering call audio state.
     */
    private String probePstnCallAudio() {
        StringBuilder sb = new StringBuilder();
        sb.append("uid=").append(Process.myUid()).append(" sdk=").append(Build.VERSION.SDK_INT);
        sb.append(" dl=").append(inspectClassMethodCount(
            "android.media.AudioManager", "getCallDownlinkExtractionAudioRecord"));
        sb.append(" ul=").append(inspectClassMethodCount(
            "android.media.AudioManager", "getCallUplinkInjectionAudioTrack"));
        sb.append(" recRedir=").append(inspectClassMethodCount(
            "android.media.AudioRecord$Builder", "setCallRedirectionMode"));
        sb.append(" trkRedir=").append(inspectClassMethodCount(
            "android.media.AudioTrack$Builder", "setCallRedirectionMode"));
        sb.append(" pstnConst=").append(inspectClassFieldPresent(
            "android.media.AudioManager", "CALL_REDIRECT_PSTN"));
        sb.append(" sysUsage=").append(inspectClassMethodCount(
            "android.media.AudioAttributes$Builder", "setSystemUsage"));
        sb.append(" callAssist=").append(inspectClassFieldPresent(
            "android.media.AudioAttributes", "USAGE_CALL_ASSISTANT"));
        sb.append(" svcDl=").append(inspectClassMethodCount(
            "android.media.IAudioService", "CallDownlink"));
        sb.append(" svcUl=").append(inspectClassMethodCount(
            "android.media.IAudioService", "CallUplink"));
        sb.append(" sysDl=").append(inspectClassMethodCount(
            "android.media.AudioSystem", "CallDownlink"));
        sb.append(" sysUl=").append(inspectClassMethodCount(
            "android.media.AudioSystem", "CallUplink"));
        sb.append(voipBridge.describeProbeFlag());
        return sb.toString();
    }

    private static String inspectClassFieldPresent(String className, String fieldName) {
        try {
            Class<?> cls = Class.forName(className);
            try {
                cls.getField(fieldName);
                return "found";
            } catch (NoSuchFieldException ignored) {
                cls.getDeclaredField(fieldName);
                return "found";
            }
        } catch (NoSuchFieldException ignored) {
            return "missing";
        } catch (Throwable t) {
            return "err:" + t.getClass().getSimpleName();
        }
    }

    private static String inspectClassMethodCount(String className, String token) {
        try {
            Class<?> cls = Class.forName(className);
            int hits = 0;
            for (Method m : cls.getDeclaredMethods()) {
                if (m.getName().contains(token)) {
                    hits++;
                }
            }
            if (hits == 0) {
                for (Method m : cls.getMethods()) {
                    if (m.getName().contains(token)) {
                        hits++;
                    }
                }
            }
            return hits > 0 ? ("found(" + hits + ")") : "missing";
        } catch (Throwable t) {
            return "err:" + t.getClass().getSimpleName();
        }
    }

    /**
     * Pre-applies the 6 lightweight video landscape PlatformCompat overrides with {@code --no-kill}
     * for Bilibili packages when the virtual display starts, so Option A (preserve playback task)
     * has the overrides in place before Bilibili is opened on the phone.
     */
    private void prewarmBilibiliCompatOverridesAsync() {
        prewarmVideoCompatOverridesAsync(AppCatalog.KNOWN_VIDEO_PACKAGES);
    }

    private void prewarmVideoCompatOverridesAsync(String[] packages) {
        if (packages == null || packages.length == 0) return;
        final String[] copy = packages.clone();
        Thread t = new Thread(() -> {
            for (String pkg : copy) {
                if (pkg == null || pkg.isEmpty() || !IpcSecurityPolicy.isSafeActivityTarget(pkg, null)) {
                    continue;
                }
                if (resolveInstalledPackageUids(new String[] { pkg }).length == 0) {
                    continue;
                }
                try {
                    applyLandscapeCompatOverrides(pkg, false);
                } catch (Throwable ignored) {}
            }
        }, "carbridge-video-compat-prewarm");
        t.setDaemon(true);
        t.start();
    }

    private String[] queryActiveVideoDecoderPackages() {
        String out = readShellOutput(800L, "/system/bin/dumpsys", "media.resource_manager");
        if (out == null || out.isEmpty()) return new String[0];
        java.util.LinkedHashSet<String> pkgs = new java.util.LinkedHashSet<>();
        String[] lines = out.split("\n");
        String currentPkg = null;
        for (String rawLine : lines) {
            if (rawLine == null) continue;
            String line = rawLine.trim();
            if (line.contains("client_name:") || line.contains("package:")) {
                int idx = line.indexOf(':');
                if (idx >= 0 && idx + 1 < line.length()) {
                    String candidate = line.substring(idx + 1).trim();
                    int sp = candidate.indexOf(' ');
                    if (sp > 0) candidate = candidate.substring(0, sp);
                    int col = candidate.indexOf(':');
                    if (col > 0) candidate = candidate.substring(0, col);
                    if (candidate.contains(".") && !candidate.startsWith("android.") && !candidate.startsWith("com.android.")) {
                        currentPkg = candidate;
                    }
                }
            }
            if (currentPkg != null && (line.contains("video/") || line.contains("type: 2"))) {
                pkgs.add(currentPkg);
            }
        }
        return pkgs.toArray(new String[0]);
    }

    private boolean launchActivityOnDisplay(
            int displayId, String pkg, String cls, boolean launcherFlags, boolean forceStopPortraitVideo, boolean smartLandscape) {
        int targetDisplay = displayId > 0 ? displayId : activeDisplayId;
        if (targetDisplay <= 0 || !IpcSecurityPolicy.isSafeActivityTarget(pkg, cls)) return false;
        boolean hasTask = !"dev.carbridge.probe".equals(pkg) && hasExistingTask(pkg);
        boolean preservePlaybackTask = CarDisplayLayout.shouldPreserveBilibiliPlaybackTask(pkg);
        boolean videoCompat = CarDisplayLayout.shouldApplyVideoLandscapeCompatOverrides(pkg);
        // Never reset video compat overrides mid-session: wiping them while the process is alive
        // causes Bilibili to fall back to portrait when switched back onto the car display.
        // resetAllCompatOverrides() cleans them up on CarPlay disconnect.
        boolean compatNewlyApplied = applyLandscapeCompatOverrides(pkg, cls, !hasTask);

        // Heal any task left in WINDOWING_MODE_FREEFORM (5) by v0.8.5 so Freeform Z-order never
        // covers subsequent FULLSCREEN apps or causes dual-resumed GPU contention.
        if (!"dev.carbridge.probe".equals(pkg)) {
            demoteFreeformTasksOnDisplayBestEffort(targetDisplay);
        }

        // If a living user-app Task already exists (e.g. active Amap navigation on Display #0 or
        // returning from a brief daemon recovery), move that exact Task onto targetDisplay without
        // resetting its Activity stack or restarting the process.
        if (!"dev.carbridge.probe".equals(pkg)
                && tryMoveExistingTaskToDisplay(pkg, targetDisplay, compatNewlyApplied, preservePlaybackTask, forceStopPortraitVideo, smartLandscape)) {
            return true;
        }
        prewarmedOnlyCompatPackages.remove(pkg);

        // Primary path: direct Binder IPC via IActivityManager.startActivityAsUser.
        // Never use FLAG_ACTIVITY_RESET_TASK_IF_NEEDED so warm tasks preserve their top Activity.
        if (cls != null && !cls.isEmpty()) {
            try {
                Class<?> iAppThread = Class.forName("android.app.IApplicationThread");
                Class<?> profInfo = Class.forName("android.app.ProfilerInfo");
                Method startAct = activityManager.getClass().getMethod(
                    "startActivityAsUser",
                    iAppThread, String.class, Intent.class, String.class, IBinder.class, String.class,
                    int.class, int.class, profInfo, Bundle.class, int.class);

                Intent intent = new Intent();
                intent.setComponent(new ComponentName(pkg, cls));
                if (launcherFlags) {
                    intent.setAction(Intent.ACTION_MAIN);
                    intent.addCategory(Intent.CATEGORY_LAUNCHER);
                }
                int flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_NO_ANIMATION
                    | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT;
                if (AppCatalog.PKG_NETEASE_MUSIC.equals(pkg)) {
                    flags |= Intent.FLAG_ACTIVITY_MULTIPLE_TASK;
                }
                intent.addFlags(flags);

                int res = -1;
                ActivityOptions opts = ActivityOptions.makeBasic();
                opts.setLaunchDisplayId(targetDisplay);
                try {
                    ActivityOptions.class.getMethod("setLaunchWindowingMode", int.class).invoke(opts, 1);
                } catch (Throwable ignored) {}
                res = (Integer) startAct.invoke(
                    activityManager,
                    null, SHELL_PACKAGE, intent, null, null, null,
                    0, 0, null, opts.toBundle(), -2 /* UserHandle.USER_CURRENT */);
                if (res >= 0) {
                    setFocusedDisplayBestEffort(targetDisplay);
                    return true;
                }
            } catch (Throwable ignored) {}
        }

        // Secondary fallback path: shell cmd activity start-activity (without RESET_TASK_IF_NEEDED)
        String flagHex = AppCatalog.PKG_NETEASE_MUSIC.equals(pkg) ? "0x18030000" : "0x10030000";
        java.lang.Process p = null;
        try {
            ProcessBuilder pb;
            if (cls != null && !cls.isEmpty()) {
                pb = new ProcessBuilder(
                    "/system/bin/cmd", "activity", "start-activity",
                    "--display", String.valueOf(targetDisplay),
                    "--windowingMode", "1",
                    "-f", flagHex,
                    "-n", pkg + "/" + cls);
            } else {
                pb = new ProcessBuilder(
                    "/system/bin/cmd", "activity", "start-activity",
                    "--display", String.valueOf(targetDisplay),
                    "--windowingMode", "1",
                    "-f", flagHex,
                    "-a", Intent.ACTION_MAIN,
                    "-c", Intent.CATEGORY_LAUNCHER,
                    "-p", pkg);
            }
            pb.redirectErrorStream(true);
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            p = pb.start();
            boolean finished = p.waitFor(2000L, TimeUnit.MILLISECONDS);
            return finished && p.exitValue() == 0;
        } catch (Throwable t) {
            return false;
        } finally {
            if (p != null) {
                try { p.destroy(); } catch (Throwable ignored) {}
            }
        }
    }

    /**
     * Launches a navigation voice deep-link directly onto {@code targetDisplay} via UID 2000
     * so Android 14–17 BAL never blocks it and the activity never pulls back to Display #0.
     */
    private boolean launchNavigationVoiceOnDisplay(
            int displayId,
            String pkg,
            String uri,
            boolean amapAutoBroadcast) {
        int targetDisplay = displayId > 0 ? displayId : activeDisplayId;
        if (targetDisplay <= 0 || !IpcSecurityPolicy.isSafePackageName(pkg)) {
            return false;
        }
        boolean bcastOk = false;
        if (amapAutoBroadcast) {
            java.lang.Process bp = null;
            try {
                ProcessBuilder pb = new ProcessBuilder(
                    "/system/bin/cmd", "activity", "broadcast",
                    "-a", "AUTONAVI_STANDARD_BROADCAST_SEND",
                    "-p", pkg,
                    "--ei", "KEY_TYPE", "10034",
                    "--ei", "EXTRA_OPERATE_TYPE", "1");
                pb.redirectErrorStream(true);
                pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
                bp = pb.start();
                bcastOk = bp.waitFor(1500L, TimeUnit.MILLISECONDS) && bp.exitValue() == 0;
            } catch (Throwable ignored) {
            } finally {
                if (bp != null) {
                    try { bp.destroy(); } catch (Throwable ignored) {}
                }
            }
        }
        if (uri == null || uri.isEmpty() || !IpcSecurityPolicy.isSafeNavigationVoiceUri(uri)) {
            return bcastOk;
        }
        try {
            Class<?> iAppThread = Class.forName("android.app.IApplicationThread");
            Class<?> profInfo = Class.forName("android.app.ProfilerInfo");
            Method startAct = activityManager.getClass().getMethod(
                "startActivityAsUser",
                iAppThread, String.class, Intent.class, String.class, IBinder.class, String.class,
                int.class, int.class, profInfo, Bundle.class, int.class);
            Intent intent = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(uri));
            intent.setPackage(pkg);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            ActivityOptions opts = ActivityOptions.makeBasic();
            opts.setLaunchDisplayId(targetDisplay);
            try {
                ActivityOptions.class.getMethod("setLaunchWindowingMode", int.class).invoke(opts, 1);
            } catch (Throwable ignored) {}
            int res = (Integer) startAct.invoke(
                activityManager,
                null, SHELL_PACKAGE, intent, null, null, null,
                0, 0, null, opts.toBundle(), -2 /* UserHandle.USER_CURRENT */);
            if (res >= 0) {
                setFocusedDisplayBestEffort(targetDisplay);
                return true;
            }
        } catch (Throwable ignored) {}
        java.lang.Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(
                "/system/bin/cmd", "activity", "start-activity",
                "--display", String.valueOf(targetDisplay),
                "--windowingMode", "1",
                "-a", Intent.ACTION_VIEW,
                "-d", uri,
                "-p", pkg);
            pb.redirectErrorStream(true);
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            p = pb.start();
            boolean finished = p.waitFor(2000L, TimeUnit.MILLISECONDS);
            return (finished && p.exitValue() == 0) || bcastOk;
        } catch (Throwable ignored) {
            return bcastOk;
        } finally {
            if (p != null) {
                try { p.destroy(); } catch (Throwable ignored) {}
            }
        }
    }

    /**
     * Locates a living task for {@code pkg} via {@code IActivityTaskManager} and moves it directly
     * onto {@code targetDisplay} without resetting its top Activity (preserving active navigation
     * or media screens across phone <-> car display handoffs).
     */
    private boolean hasExistingTask(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        try {
            Class<?> atmClass = Class.forName("android.app.ActivityTaskManager");
            Object atm = atmClass.getMethod("getService").invoke(null);
            if (atm == null) return false;
            java.util.List<?> tasks = null;
            for (Method m : atm.getClass().getMethods()) {
                if (!"getTasks".equals(m.getName())) continue;
                Class<?>[] pt = m.getParameterTypes();
                try {
                    if (pt.length == 1 && pt[0] == int.class) {
                        tasks = (java.util.List<?>) m.invoke(atm, 32);
                        break;
                    } else if (pt.length == 3 && pt[0] == int.class
                            && pt[1] == boolean.class && pt[2] == boolean.class) {
                        tasks = (java.util.List<?>) m.invoke(atm, 32, false, false);
                        break;
                    } else if (pt.length == 4 && pt[0] == int.class
                            && pt[1] == boolean.class && pt[2] == boolean.class && pt[3] == int.class) {
                        tasks = (java.util.List<?>) m.invoke(atm, 32, false, false, -1);
                        break;
                    }
                } catch (Throwable ignored) {}
            }
            if (tasks == null || tasks.isEmpty()) return false;
            for (Object taskObj : tasks) {
                if (!(taskObj instanceof android.app.ActivityManager.RunningTaskInfo)) continue;
                android.app.ActivityManager.RunningTaskInfo rti =
                    (android.app.ActivityManager.RunningTaskInfo) taskObj;
                String topPkg = rti.topActivity != null ? rti.topActivity.getPackageName() : null;
                String basePkg = rti.baseActivity != null ? rti.baseActivity.getPackageName() : null;
                if (pkg.equals(topPkg) || pkg.equals(basePkg)) {
                    if (CarDisplayLayout.PKG_AMAP_PHONE.equals(pkg)) {
                        String topCls = rti.topActivity != null ? rti.topActivity.getClassName() : null;
                        String baseCls = rti.baseActivity != null ? rti.baseActivity.getClassName() : null;
                        if (CarDisplayLayout.isUcarTaskClassName(topCls)
                                || CarDisplayLayout.isUcarTaskClassName(baseCls)) {
                            continue;
                        }
                    }
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    @SuppressWarnings("unchecked")
    private boolean tryMoveExistingTaskToDisplay(String pkg, int targetDisplay, boolean compatNewlyApplied,
                                                 boolean preservePlaybackTask, boolean forceStopPortraitVideo, boolean smartLandscape) {
        try {
            Class<?> atmClass = Class.forName("android.app.ActivityTaskManager");
            Object atm = atmClass.getMethod("getService").invoke(null);
            if (atm == null) return false;

            java.util.List<?> tasks = null;
            for (Method m : atm.getClass().getMethods()) {
                if (!"getTasks".equals(m.getName())) continue;
                Class<?>[] pt = m.getParameterTypes();
                try {
                    if (pt.length == 1 && pt[0] == int.class) {
                        tasks = (java.util.List<?>) m.invoke(atm, 32);
                        break;
                    } else if (pt.length == 3 && pt[0] == int.class
                            && pt[1] == boolean.class && pt[2] == boolean.class) {
                        tasks = (java.util.List<?>) m.invoke(atm, 32, false, false);
                        break;
                    } else if (pt.length == 4 && pt[0] == int.class
                            && pt[1] == boolean.class && pt[2] == boolean.class && pt[3] == int.class) {
                        tasks = (java.util.List<?>) m.invoke(atm, 32, false, false, -1);
                        break;
                    }
                } catch (Throwable ignored) {}
            }
            if (tasks == null || tasks.isEmpty()) return false;

            int matchedTaskId = -1;
            int matchedDisplayId = Display.INVALID_DISPLAY;
            android.app.ActivityManager.RunningTaskInfo matchedTask = null;
            for (Object taskObj : tasks) {
                if (!(taskObj instanceof android.app.ActivityManager.RunningTaskInfo)) continue;
                android.app.ActivityManager.RunningTaskInfo rti =
                    (android.app.ActivityManager.RunningTaskInfo) taskObj;
                String topPkg = rti.topActivity != null ? rti.topActivity.getPackageName() : null;
                String basePkg = rti.baseActivity != null ? rti.baseActivity.getPackageName() : null;
                if (pkg.equals(topPkg) || pkg.equals(basePkg)) {
                    if (CarDisplayLayout.PKG_AMAP_PHONE.equals(pkg)) {
                        String topCls = rti.topActivity != null ? rti.topActivity.getClassName() : null;
                        String baseCls = rti.baseActivity != null ? rti.baseActivity.getClassName() : null;
                        if (CarDisplayLayout.isUcarTaskClassName(topCls)
                                || CarDisplayLayout.isUcarTaskClassName(baseCls)) {
                            continue;
                        }
                    }
                    int taskDisplayId = Display.INVALID_DISPLAY;
                    try {
                        Field df = rti.getClass().getField("displayId");
                        taskDisplayId = df.getInt(rti);
                    } catch (Throwable ignored) {}
                    if (!DaemonRecoveryPolicy.shouldReuseCarTask(pkg, taskDisplayId, targetDisplay)) {
                        continue;
                    }
                    matchedTaskId = rti.taskId;
                    matchedTask = rti;
                    matchedDisplayId = taskDisplayId;
                    break;
                }
            }
            if (matchedTaskId <= 0) return false;

            boolean movedAcrossDisplays = false;
            if (matchedDisplayId != targetDisplay) {
                String topCls = matchedTask != null && matchedTask.topActivity != null
                    ? matchedTask.topActivity.getClassName() : null;
                boolean portrait = smartLandscape && isPortraitTask(matchedTask);
                boolean wasPrewarmedOnly = prewarmedOnlyCompatPackages.contains(pkg);
                if (CarDisplayLayout.shouldRestartWarmPortraitVideoTask(
                        pkg, topCls, portrait, forceStopPortraitVideo, wasPrewarmedOnly)) {
                    // Android ignores PlatformCompat overrides on an already-running process,
                    // so restart warm portrait video tasks once so landscape overrides take effect.
                    prewarmedOnlyCompatPackages.remove(pkg);
                    runShellCmd(1500L, "/system/bin/am", "force-stop", pkg);
                    try { Thread.sleep(120L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                    return false;
                }
                if (preservePlaybackTask) {
                    configureDisplayLandscapePolicy(targetDisplay);
                }
                boolean moved = false;
                try {
                    Method moveRoot = atm.getClass().getMethod("moveRootTaskToDisplay", int.class, int.class);
                    moveRoot.invoke(atm, matchedTaskId, targetDisplay);
                    moved = true;
                } catch (Throwable ignored) {
                    moved = runShellCmd(1500L, "/system/bin/cmd", "activity", "display",
                        "move-stack", String.valueOf(matchedTaskId), String.valueOf(targetDisplay));
                }
                if (!moved) return false;
                movedAcrossDisplays = true;
            }

            // Keep ordinary tasks in WINDOWING_MODE_FULLSCREEN (1) so only one top app is
            // visible/resumed, except when hot-migrating an actively playing portrait-locked
            // video task (e.g. Bilibili UnitedBizDetailsActivity) across displays: use Freeform
            // (windowingMode=5) + a 2px width nudge to force onConfigurationChanged into landscape
            // without restarting playback. demoteFreeformTasksOnDisplayBestEffort() restores
            // fullscreen automatically on app switch or disconnect.
            boolean taskIsFreeform = isTaskFreeform(matchedTask);
            Rect landscapeBounds = resolveDisplayLandscapeBounds(targetDisplay);
            if (preservePlaybackTask && movedAcrossDisplays && landscapeBounds != null) {
                setTaskWindowingModeBestEffort(atm, matchedTaskId, 5);
                freeformLandscapeTaskIds.add(matchedTaskId);
                int nudgeW = Math.max(320, landscapeBounds.width() - 2);
                Rect nudgeBounds = new Rect(
                    landscapeBounds.left, landscapeBounds.top,
                    landscapeBounds.left + nudgeW, landscapeBounds.bottom);
                resizeTaskBestEffort(atm, matchedTaskId, nudgeBounds);
                boolean didDisplayNudge = false;
                boolean nudgedAppDisplay = (targetDisplay == appDisplayId && appDisplayId > 0);
                int origW = nudgedAppDisplay ? appVirtualDisplayWidth : activeVirtualDisplayWidth;
                int origH = nudgedAppDisplay ? appVirtualDisplayHeight : activeVirtualDisplayHeight;
                int origDpi = nudgedAppDisplay ? appVirtualDisplayDpi : activeVirtualDisplayDpi;
                if ((nudgedAppDisplay || targetDisplay == activeDisplayId)
                        && origW >= 320 && origH >= 240 && origDpi > 0) {
                    // Nudge DPI by 2 in addition to width: video detail activities (e.g. Bilibili
                    // UnitedBizDetailsActivity) self-handle orientation|screenSize without recreating
                    // their portrait ViewTree, whereas a density change triggers in-place recreation
                    // on the landscape display while preserving playback state.
                    int nudgeDpi = origDpi < 638 ? (origDpi + 2) : (origDpi - 2);
                    didDisplayNudge = nudgedAppDisplay
                        ? resizeAppDisplay(origW - 2, origH, nudgeDpi)
                        : resizeDisplay(origW - 2, origH, nudgeDpi);
                }
                try { Thread.sleep(80L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                if (didDisplayNudge) {
                    if (nudgedAppDisplay) {
                        resizeAppDisplay(origW, origH, origDpi);
                    } else {
                        resizeDisplay(origW, origH, origDpi);
                    }
                }
                resizeTaskBestEffort(atm, matchedTaskId, landscapeBounds);
            } else if (movedAcrossDisplays || compatNewlyApplied || taskIsFreeform) {
                if (!movedAcrossDisplays || !preservePlaybackTask) {
                    configureDisplayLandscapePolicy(targetDisplay);
                }
                setTaskWindowingModeBestEffort(atm, matchedTaskId, 1);
                freeformLandscapeTaskIds.remove(matchedTaskId);
                if (landscapeBounds != null && (!preservePlaybackTask || taskIsFreeform)) {
                    resizeTaskBestEffort(atm, matchedTaskId, landscapeBounds);
                    resizeTaskBestEffort(atm, matchedTaskId, null);
                }
            }

            boolean focused = false;
            try {
                Method focusRoot = atm.getClass().getMethod("setFocusedRootTask", int.class);
                focusRoot.invoke(atm, matchedTaskId);
                focused = true;
            } catch (Throwable ignored) {}
            if (!focused || (!preservePlaybackTask && (movedAcrossDisplays || compatNewlyApplied || taskIsFreeform))) {
                try {
                    Method startRecents = atm.getClass().getMethod("startActivityFromRecents", int.class, Bundle.class);
                    ActivityOptions opts = ActivityOptions.makeBasic();
                    opts.setLaunchDisplayId(targetDisplay);
                    try {
                        ActivityOptions.class.getMethod("setLaunchWindowingMode", int.class).invoke(opts, 1);
                    } catch (Throwable ignored) {}
                    startRecents.invoke(atm, matchedTaskId, opts.toBundle());
                } catch (Throwable ignored) {}
            }
            setFocusedDisplayBestEffort(targetDisplay);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private Rect resolveDisplayLandscapeBounds(int displayId) {
        if (displayId <= 0 || displayManager == null) return null;
        try {
            Display d = displayManager.getDisplay(displayId);
            if (d == null) return null;
            android.graphics.Point sz = new android.graphics.Point();
            d.getRealSize(sz);
            int w = Math.max(sz.x, sz.y);
            int h = Math.min(sz.x, sz.y);
            if (w > 0 && h > 0) {
                return new Rect(0, 0, w, h);
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static boolean setTaskWindowingModeBestEffort(Object atm, int taskId, int windowingMode) {
        if (atm == null || taskId <= 0) return false;
        try {
            atm.getClass().getMethod("setTaskWindowingMode", int.class, int.class, boolean.class)
                .invoke(atm, taskId, windowingMode, false);
            return true;
        } catch (Throwable t3) {
            try {
                atm.getClass().getMethod("setTaskWindowingMode", int.class, int.class)
                    .invoke(atm, taskId, windowingMode);
                return true;
            } catch (Throwable ignored) {
                return false;
            }
        }
    }

    private static boolean resizeTaskBestEffort(Object atm, int taskId, Rect bounds) {
        if (atm == null || taskId <= 0) return false;
        try {
            atm.getClass().getMethod("resizeTask", int.class, Rect.class, int.class)
                .invoke(atm, taskId, bounds, 0);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    private void enforceFreeformBoundsOnTaskBestEffort(String pkg, int targetDisplay, Rect landscapeBounds) {
        if (pkg == null || targetDisplay <= 0 || landscapeBounds == null) return;
        try {
            Class<?> atmClass = Class.forName("android.app.ActivityTaskManager");
            Object atm = atmClass.getMethod("getService").invoke(null);
            if (atm == null) return;
            java.util.List<?> tasks = queryRecentTasksBestEffort(atm, 24);
            if (tasks == null) return;
            for (Object taskObj : tasks) {
                if (!(taskObj instanceof android.app.ActivityManager.RunningTaskInfo)) continue;
                android.app.ActivityManager.RunningTaskInfo rti =
                    (android.app.ActivityManager.RunningTaskInfo) taskObj;
                String topPkg = rti.topActivity != null ? rti.topActivity.getPackageName() : null;
                String basePkg = rti.baseActivity != null ? rti.baseActivity.getPackageName() : null;
                if (!pkg.equals(topPkg) && !pkg.equals(basePkg)) continue;
                int did = Display.INVALID_DISPLAY;
                try { did = rti.getClass().getField("displayId").getInt(rti); } catch (Throwable ignored) {}
                if (did != targetDisplay) continue;
                if (setTaskWindowingModeBestEffort(atm, rti.taskId, 5)) {
                    freeformLandscapeTaskIds.add(rti.taskId);
                }
                resizeTaskBestEffort(atm, rti.taskId, landscapeBounds);
                break;
            }
        } catch (Throwable ignored) {}
    }

    private static boolean isPortraitTask(android.app.ActivityManager.RunningTaskInfo task) {
        if (task == null) return false;
        try {
            Object config = task.getClass().getField("configuration").get(task);
            return config instanceof android.content.res.Configuration
                && ((android.content.res.Configuration) config).orientation
                    == android.content.res.Configuration.ORIENTATION_PORTRAIT;
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            return false;
        }
    }

    private static boolean isTaskFreeform(android.app.ActivityManager.RunningTaskInfo rti) {
        if (rti == null) return false;
        try {
            Field cfgField = rti.getClass().getField("configuration");
            Object cfg = cfgField.get(rti);
            if (cfg != null) {
                String s = cfg.toString().toLowerCase(Locale.ROOT);
                if (s.contains("mwindowingmode=freeform") || s.contains("windowingmode=5")) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private void demoteFreeformTasksOnDisplayBestEffort(int targetDisplay) {
        if (targetDisplay <= 0) return;
        try {
            Class<?> atmClass = Class.forName("android.app.ActivityTaskManager");
            Object atm = atmClass.getMethod("getService").invoke(null);
            if (atm == null) return;
            Integer[] trackedIds;
            synchronized (freeformLandscapeTaskIds) {
                trackedIds = freeformLandscapeTaskIds.isEmpty()
                    ? new Integer[0]
                    : freeformLandscapeTaskIds.toArray(new Integer[0]);
                freeformLandscapeTaskIds.clear();
            }
            for (Integer id : trackedIds) {
                if (id == null || id <= 0) continue;
                setTaskWindowingModeBestEffort(atm, id, 1);
                resizeTaskBestEffort(atm, id, null);
            }
            java.util.List<?> tasks = queryRecentTasksBestEffort(atm, 24);
            if (tasks == null) return;
            for (Object taskObj : tasks) {
                if (!(taskObj instanceof android.app.ActivityManager.RunningTaskInfo)) continue;
                android.app.ActivityManager.RunningTaskInfo rti =
                    (android.app.ActivityManager.RunningTaskInfo) taskObj;
                int did = Display.INVALID_DISPLAY;
                try { did = rti.getClass().getField("displayId").getInt(rti); } catch (Throwable ignored) {}
                if (did == targetDisplay && isTaskFreeform(rti)) {
                    setTaskWindowingModeBestEffort(atm, rti.taskId, 1);
                    resizeTaskBestEffort(atm, rti.taskId, null);
                }
            }
        } catch (Throwable ignored) {}
    }

    private void restoreFreeformLandscapeTasks() {
        Integer[] ids;
        synchronized (freeformLandscapeTaskIds) {
            if (freeformLandscapeTaskIds.isEmpty()) return;
            ids = freeformLandscapeTaskIds.toArray(new Integer[0]);
            freeformLandscapeTaskIds.clear();
        }
        try {
            Class<?> atmClass = Class.forName("android.app.ActivityTaskManager");
            Object atm = atmClass.getMethod("getService").invoke(null);
            if (atm == null) return;
            for (Integer id : ids) {
                if (id == null || id <= 0) continue;
                setTaskWindowingModeBestEffort(atm, id, 1);
                resizeTaskBestEffort(atm, id, null);
            }
        } catch (Throwable ignored) {}
    }

    @SuppressWarnings("unchecked")
    private static java.util.List<?> queryRecentTasksBestEffort(Object atm, int maxNum) {
        if (atm == null) return null;
        for (Method m : atm.getClass().getMethods()) {
            if (!"getTasks".equals(m.getName())) continue;
            Class<?>[] pt = m.getParameterTypes();
            try {
                if (pt.length == 1 && pt[0] == int.class) {
                    return (java.util.List<?>) m.invoke(atm, maxNum);
                } else if (pt.length == 3 && pt[0] == int.class
                        && pt[1] == boolean.class && pt[2] == boolean.class) {
                    return (java.util.List<?>) m.invoke(atm, maxNum, false, false);
                } else if (pt.length == 4 && pt[0] == int.class
                        && pt[1] == boolean.class && pt[2] == boolean.class && pt[3] == int.class) {
                    return (java.util.List<?>) m.invoke(atm, maxNum, false, false, -1);
                }
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private String inspectDisplayTopActivity(int displayId, String pkg) {
        StringBuilder sb = new StringBuilder();
        if (displayId > 0 && displayManager != null) {
            try {
                Display d = displayManager.getDisplay(displayId);
                if (d != null) {
                    android.graphics.Point sz = new android.graphics.Point();
                    d.getRealSize(sz);
                    sb.append("disp=").append(sz.x).append('x').append(sz.y)
                        .append("@rot").append(d.getRotation());
                }
            } catch (Throwable ignored) {}
        }
        try {
            Class<?> atmClass = Class.forName("android.app.ActivityTaskManager");
            Object atm = atmClass.getMethod("getService").invoke(null);
            java.util.List<?> tasks = queryRecentTasksBestEffort(atm, 24);
            if (tasks != null) {
                android.app.ActivityManager.RunningTaskInfo matched = null;
                for (Object taskObj : tasks) {
                    if (!(taskObj instanceof android.app.ActivityManager.RunningTaskInfo)) continue;
                    android.app.ActivityManager.RunningTaskInfo rti =
                        (android.app.ActivityManager.RunningTaskInfo) taskObj;
                    int did = Display.INVALID_DISPLAY;
                    try { did = rti.getClass().getField("displayId").getInt(rti); } catch (Throwable ignored) {}
                    String topPkg = rti.topActivity != null ? rti.topActivity.getPackageName() : null;
                    String basePkg = rti.baseActivity != null ? rti.baseActivity.getPackageName() : null;
                    boolean pkgMatch = pkg != null && !pkg.isEmpty() && (pkg.equals(topPkg) || pkg.equals(basePkg));
                    if (did == displayId && (pkgMatch || matched == null)) {
                        matched = rti;
                        if (pkgMatch) break;
                    } else if (matched == null && pkgMatch) {
                        matched = rti;
                    }
                }
                if (matched != null) {
                    int did = Display.INVALID_DISPLAY;
                    try { did = matched.getClass().getField("displayId").getInt(matched); } catch (Throwable ignored) {}
                    if (sb.length() > 0) sb.append(' ');
                    sb.append("taskId=").append(matched.taskId)
                        .append(" taskDisp=").append(did)
                        .append(" top=").append(matched.topActivity != null ? matched.topActivity.flattenToShortString() : "null");
                    try {
                        Field cfgField = matched.getClass().getField("configuration");
                        Object cfg = cfgField.get(matched);
                        if (cfg != null) {
                            String fullCfg = cfg.toString().replace('\n', ' ');
                            int wmIdx = fullCfg.indexOf("mWindowingMode=");
                            if (wmIdx >= 0) {
                                int wmEnd = wmIdx + "mWindowingMode=".length();
                                while (wmEnd < fullCfg.length()) {
                                    char c = fullCfg.charAt(wmEnd);
                                    if (c == ' ' || c == '}' || c == ',' || c == ']') break;
                                    wmEnd++;
                                }
                                sb.append(" winMode=").append(fullCfg.substring(wmIdx + "mWindowingMode=".length(), wmEnd));
                            }
                            int bIdx = fullCfg.indexOf("mBounds=Rect(");
                            if (bIdx >= 0) {
                                int bEnd = fullCfg.indexOf(')', bIdx + "mBounds=Rect(".length());
                                if (bEnd > bIdx) {
                                    sb.append(" bounds=").append(fullCfg.substring(bIdx + "mBounds=".length(), bEnd + 1));
                                }
                            }
                            String cfgStr = fullCfg.length() > 260 ? fullCfg.substring(0, 260) + "..." : fullCfg;
                            sb.append(" cfg=[").append(cfgStr).append(']');
                        }
                    } catch (Throwable ignored) {}
                } else {
                    if (sb.length() > 0) sb.append(' ');
                    sb.append("task=none");
                }
            }
        } catch (Throwable t) {
            if (sb.length() > 0) sb.append(' ');
            sb.append("taskErr=").append(t.getClass().getSimpleName());
        }
        if (sb.length() > 0) sb.append(' ');
        sb.append("compat=(").append(lastCompatDiag).append(')');
        return sb.toString();
    }

    private static void setFocusedDisplayBestEffort(int displayId) {
        if (displayId <= 0) return;
        try {
            Class<?> smClass = Class.forName("android.os.ServiceManager");
            IBinder wmBinder = (IBinder) smClass.getMethod("getService", String.class).invoke(null, "window");
            if (wmBinder == null) return;
            Class<?> stubClass = Class.forName("android.view.IWindowManager$Stub");
            Object wm = stubClass.getMethod("asInterface", IBinder.class).invoke(null, wmBinder);
            if (wm == null) return;
            Class<?> wmClass = Class.forName("android.view.IWindowManager");
            wmClass.getMethod("setFocusedDisplay", int.class).invoke(wm, displayId);
        } catch (Throwable ignored) {}
    }

    private final class CarDisplayBinder extends Binder {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            if (code == INTERFACE_TRANSACTION) {
                if (reply != null) reply.writeString(CarDisplayProtocol.DESCRIPTOR);
                return true;
            }
            int callingUid = Binder.getCallingUid();
            if (!IpcSecurityPolicy.isAllowedDaemonCallerUid(callingUid, refreshAllowedAppUidIfNeeded(callingUid))) {
                if (reply != null) {
                    reply.writeException(new SecurityException("unauthorized caller uid=" + callingUid));
                }
                return true;
            }
            try {
                switch (code) {
                    case CarDisplayProtocol.TX_PING: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        reply.writeNoException();
                        reply.writeInt(Process.myUid());
                        reply.writeInt(CarDisplayProtocol.PROTOCOL_VERSION);
                        reply.writeInt(CarDisplayProtocol.DAEMON_BUILD_REVISION);
                        return true;
                    }
                    case CarDisplayProtocol.TX_CREATE_VIRTUAL_DISPLAY: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        int w = data.readInt();
                        int h = data.readInt();
                        int dpi = data.readInt();
                        Surface surf = data.readInt() != 0 ? Surface.CREATOR.createFromParcel(data) : null;
                        int[] outId = new int[1];
                        String tier = createVirtualDisplay(w, h, dpi, surf, outId);
                        reply.writeNoException();
                        reply.writeInt(outId[0]);
                        reply.writeString(tier);
                        return true;
                    }
                    case CarDisplayProtocol.TX_SET_SURFACE: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        Surface surf = data.readInt() != 0 ? Surface.CREATOR.createFromParcel(data) : null;
                        boolean ok = setDisplaySurface(surf);
                        reply.writeNoException();
                        reply.writeInt(ok ? 1 : 0);
                        return true;
                    }
                    case CarDisplayProtocol.TX_RESIZE_DISPLAY: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        int w = data.readInt();
                        int h = data.readInt();
                        int dpi = data.readInt();
                        boolean ok = resizeDisplay(w, h, dpi);
                        reply.writeNoException();
                        reply.writeInt(ok ? 1 : 0);
                        return true;
                    }
                    case CarDisplayProtocol.TX_RELEASE_DISPLAY: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        releaseActiveDisplay();
                        reply.writeNoException();
                        return true;
                    }
                    case CarDisplayProtocol.TX_INJECT_MOTION: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        int displayId = data.readInt();
                        long downTime = data.readLong();
                        int action = data.readInt();
                        float x = data.readFloat();
                        float y = data.readFloat();
                        boolean ok = injectMotion(displayId, downTime, action, x, y);
                        if (reply != null) {
                            reply.writeNoException();
                            reply.writeInt(ok ? 1 : 0);
                        }
                        return true;
                    }
                    case CarDisplayProtocol.TX_INJECT_KEY: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        int displayId = data.readInt();
                        int action = data.readInt();
                        int keyCode = data.readInt();
                        boolean ok = injectKey(displayId, action, keyCode, 0);
                        if (reply != null) {
                            reply.writeNoException();
                            reply.writeInt(ok ? 1 : 0);
                        }
                        return true;
                    }
                    case CarDisplayProtocol.TX_INJECT_KEY_META: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        int displayId = data.readInt();
                        int action = data.readInt();
                        int keyCode = data.readInt();
                        int metaState = data.readInt();
                        boolean ok = injectKey(displayId, action, keyCode, metaState);
                        if (reply != null) {
                            reply.writeNoException();
                            reply.writeInt(ok ? 1 : 0);
                        }
                        return true;
                    }
                    case CarDisplayProtocol.TX_LAUNCH_ACTIVITY: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        int displayId = data.readInt();
                        String pkg = data.readString();
                        String cls = data.readString();
                        boolean launcherFlags = data.readInt() != 0;
                        boolean forceStopPortraitVideo = data.dataAvail() > 0 && data.readInt() != 0;
                        boolean smartLandscape = data.dataAvail() > 0 && data.readInt() != 0;
                        boolean ok = launchActivityOnDisplay(
                            displayId, pkg, cls, launcherFlags, forceStopPortraitVideo, smartLandscape);
                        reply.writeNoException();
                        reply.writeInt(ok ? 1 : 0);
                        return true;
                    }
                    case CarDisplayProtocol.TX_SHUTDOWN: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        stopAudioCapture();
                        stopNavAudioCapture();
                        stopPstnCallAudio();
                        voipBridge.stop();
                        stopVoipMonitor();
                        releaseActiveDisplay();
                        reply.writeNoException();
                        new Thread(() -> {
                            try { Thread.sleep(100L); } catch (InterruptedException ignored) {}
                            System.exit(0);
                        }).start();
                        return true;
                    }
                    case CarDisplayProtocol.TX_START_AUDIO_CAPTURE: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        int sampleRate = data.readInt();
                        int channels = data.readInt();
                        boolean strictExcludeNav = data.dataAvail() > 0 && data.readInt() != 0;
                        ParcelFileDescriptor pfd = startAudioCapture(sampleRate, channels, strictExcludeNav);
                        reply.writeNoException();
                        if (pfd != null) {
                            reply.writeInt(1);
                            pfd.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
                        } else {
                            reply.writeInt(0);
                        }
                        reply.writeString(lastCommPolicyStatus);
                        return true;
                    }
                    case CarDisplayProtocol.TX_STOP_AUDIO_CAPTURE: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        stopAudioCapture();
                        reply.writeNoException();
                        return true;
                    }
                    case CarDisplayProtocol.TX_SET_PHYSICAL_SCREEN_POWER: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        int requested = data.readInt();
                        boolean ok = requested == 2 ? setPhysicalDisplayPowerInternal(true, true)
                            : setPhysicalDisplayPower(requested != 0);
                        reply.writeNoException();
                        reply.writeInt(ok ? 1 : 0);
                        return true;
                    }
                    case CarDisplayProtocol.TX_WAKE_UP_DEVICE: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        boolean ok = wakeUpDevice();
                        reply.writeNoException();
                        reply.writeInt(ok ? 1 : 0);
                        return true;
                    }
                    case CarDisplayProtocol.TX_CREATE_SECONDARY_DISPLAY: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        int w = data.readInt();
                        int h = data.readInt();
                        int dpi = data.readInt();
                        Surface surf = data.readInt() != 0 ? Surface.CREATOR.createFromParcel(data) : null;
                        int[] outId = new int[1];
                        String tier = createSecondaryVirtualDisplay(w, h, dpi, surf, outId);
                        reply.writeNoException();
                        reply.writeInt(outId[0]);
                        reply.writeString(tier);
                        return true;
                    }
                    case CarDisplayProtocol.TX_SET_FONT_SCALE: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        float scale = data.readFloat();
                        boolean ok;
                        synchronized (displayLock) {
                            ok = setSessionFontScaleLocked(scale);
                        }
                        reply.writeNoException();
                        reply.writeInt(ok ? 1 : 0);
                        return true;
                    }
                    case CarDisplayProtocol.TX_GRANT_WRITE_SECURE_SETTINGS: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        boolean ok = runShellCmd(
                            2500L,
                            "/system/bin/pm",
                            "grant",
                            "dev.carbridge.probe",
                            "android.permission.WRITE_SECURE_SETTINGS");
                        reply.writeNoException();
                        reply.writeInt(ok ? 1 : 0);
                        return true;
                    }
                    case CarDisplayProtocol.TX_GRANT_MOCK_LOCATION: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        boolean ok = runShellCmd(
                            2500L,
                            "/system/bin/appops",
                            "set",
                            "dev.carbridge.probe",
                            "android:mock_location",
                            "allow");
                        runShellCmd(
                            2000L,
                            "/system/bin/pm",
                            "grant",
                            "dev.carbridge.probe",
                            "android.permission.ACCESS_COARSE_LOCATION");
                        runShellCmd(
                            2000L,
                            "/system/bin/pm",
                            "grant",
                            "dev.carbridge.probe",
                            "android.permission.ACCESS_FINE_LOCATION");
                        reply.writeNoException();
                        reply.writeInt(ok ? 1 : 0);
                        return true;
                    }
                    case CarDisplayProtocol.TX_SET_HEADLESS_WAKE_LOCK: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        boolean enable = data.readInt() != 0;
                        boolean ok = setHeadlessWakeLock(enable);
                        reply.writeNoException();
                        reply.writeInt(ok ? 1 : 0);
                        return true;
                    }
                    case CarDisplayProtocol.TX_GET_LAST_SLEEP_REASON: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        long eventUptimeMs = data.readLong();
                        int reason = getLastSleepReason(eventUptimeMs);
                        reply.writeNoException();
                        reply.writeInt(reason);
                        return true;
                    }
                    case CarDisplayProtocol.TX_WAKE_UP_VIRTUAL_DISPLAY: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        int mode = wakeUpVirtualDisplay();
                        reply.writeNoException();
                        reply.writeInt(mode);
                        return true;
                    }
                    case CarDisplayProtocol.TX_START_NAV_AUDIO_CAPTURE: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        int sampleRate = data.readInt();
                        int channels = data.readInt();
                        ParcelFileDescriptor pfd = startNavAudioCapture(sampleRate, channels);
                        reply.writeNoException();
                        if (pfd != null) {
                            reply.writeInt(1);
                            pfd.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
                        } else {
                            reply.writeInt(0);
                        }
                        reply.writeString(lastNavCaptureStatus);
                        return true;
                    }
                    case CarDisplayProtocol.TX_STOP_NAV_AUDIO_CAPTURE: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        stopNavAudioCapture();
                        reply.writeNoException();
                        return true;
                    }
                    case CarDisplayProtocol.TX_PROBE_PSTN_CALL_AUDIO: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        String summary = probePstnCallAudio();
                        reply.writeNoException();
                        reply.writeString(summary);
                        return true;
                    }
                    case CarDisplayProtocol.TX_LAUNCH_CAR_MODE_APP: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        int displayId = data.readInt();
                        String pkg = data.readString();
                        boolean splitCardMode = data.readInt() != 0;
                        boolean initialLaunch = data.readInt() != 0;
                        boolean ok = launchCarModeApp(displayId, pkg, splitCardMode, initialLaunch);
                        reply.writeNoException();
                        reply.writeInt(ok ? 1 : 0);
                        return true;
                    }
                    case CarDisplayProtocol.TX_SELF_UPGRADE: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        String newApkPath = data.readString();
                        String appPackage = data.readString();
                        boolean ok = triggerSelfUpgrade(newApkPath, appPackage);
                        reply.writeNoException();
                        reply.writeInt(ok ? 1 : 0);
                        return true;
                    }
                    case CarDisplayProtocol.TX_START_PSTN_CALL_AUDIO: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        int sampleRate = data.readInt();
                        PstnBridgeResult res = startPstnCallAudio(sampleRate);
                        reply.writeNoException();
                        reply.writeInt(res.dlOk ? 1 : 0);
                        reply.writeInt(res.ulOk ? 1 : 0);
                        reply.writeString(res.detail);
                        if (res.dlReadPfd != null) {
                            reply.writeInt(1);
                            res.dlReadPfd.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
                        } else {
                            reply.writeInt(0);
                        }
                        if (res.ulWritePfd != null) {
                            reply.writeInt(1);
                            res.ulWritePfd.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
                        } else {
                            reply.writeInt(0);
                        }
                        return true;
                    }
                    case CarDisplayProtocol.TX_STOP_PSTN_CALL_AUDIO: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        stopPstnCallAudio();
                        scheduleVoipEval("pstn_stop");
                        mainHandler.removeCallbacks(voipDelayedRecheckTask);
                        mainHandler.postDelayed(
                            voipDelayedRecheckTask, VoipCallAudioPolicy.CALL_END_SETTLE_RECHECK_DELAY_MS);
                        reply.writeNoException();
                        return true;
                    }
                    case CarDisplayProtocol.TX_GRANT_ALL_APP_PERMS: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        int mask = grantAllAppPermissions();
                        String btMac = readLocalBluetoothMac();
                        reply.writeNoException();
                        reply.writeInt(mask);
                        reply.writeString(btMac);
                        return true;
                    }
                    case CarDisplayProtocol.TX_GET_LOCAL_BT_MAC: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        String btMac = readLocalBluetoothMac();
                        reply.writeNoException();
                        reply.writeString(btMac);
                        return true;
                    }
                    case CarDisplayProtocol.TX_INSPECT_DISPLAY_TOP_ACTIVITY: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        int displayId = data.readInt();
                        String pkg = data.readString();
                        String summary = inspectDisplayTopActivity(displayId, pkg);
                        reply.writeNoException();
                        reply.writeString(summary != null ? summary : "");
                        return true;
                    }
                    case CarDisplayProtocol.TX_CONFIGURE_VOIP_CALL_BRIDGE: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        boolean enabled = data.readInt() != 0;
                        int sampleRate = data.readInt();
                        String[] voipPkgs = data.dataAvail() > 0 ? data.createStringArray() : null;
                        boolean active = voipBridge.configure(enabled, sampleRate, voipPkgs);
                        syncVoipMonitorState();
                        scheduleVoipEval("configure");
                        reply.writeNoException();
                        reply.writeInt(active ? 1 : 0);
                        reply.writeString(voipBridge.getLastStatus());
                        return true;
                    }
                    case CarDisplayProtocol.TX_SET_WECHAT_CALL_HINT: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        boolean incoming = data.readInt() != 0;
                        boolean ongoing = data.readInt() != 0;
                        String hintPkg = data.dataAvail() > 0 ? data.readString() : "";
                        voipBridge.setWechatCallHint(incoming, ongoing, hintPkg);
                        scheduleVoipEval("wechat_hint");
                        reply.writeNoException();
                        return true;
                    }
                    case CarDisplayProtocol.TX_QUERY_VOIP_CALL_AUDIO_READY: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        boolean ready = voipBridge.isReadyToAttach();
                        reply.writeNoException();
                        reply.writeInt(ready ? 1 : 0);
                        reply.writeInt(voipBridge.getActiveRate());
                        reply.writeString(voipBridge.getLastStatus());
                        return true;
                    }
                    case CarDisplayProtocol.TX_ATTACH_VOIP_CALL_AUDIO: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        int sampleRate = data.readInt();
                        PstnBridgeResult res = voipBridge.attach(sampleRate);
                        reply.writeNoException();
                        reply.writeInt(res.dlOk ? 1 : 0);
                        reply.writeInt(res.ulOk ? 1 : 0);
                        reply.writeString(res.detail);
                        if (res.dlReadPfd != null) {
                            reply.writeInt(1);
                            res.dlReadPfd.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
                        } else {
                            reply.writeInt(0);
                        }
                        if (res.ulWritePfd != null) {
                            reply.writeInt(1);
                            res.ulWritePfd.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
                        } else {
                            reply.writeInt(0);
                        }
                        return true;
                    }
                    case CarDisplayProtocol.TX_STOP_VOIP_CALL_AUDIO: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        voipBridge.stop();
                        scheduleVoipEval("voip_stop");
                        reply.writeNoException();
                        return true;
                    }
                    case CarDisplayProtocol.TX_INJECT_SCROLL: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        int dId = data.readInt();
                        float sx = data.readFloat();
                        float sy = data.readFloat();
                        float vScroll = data.readFloat();
                        boolean ok = injectScroll(dId, sx, sy, vScroll);
                        reply.writeNoException();
                        reply.writeInt(ok ? 1 : 0);
                        return true;
                    }
                    case CarDisplayProtocol.TX_INJECT_PINCH: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        int dId = data.readInt();
                        float cx = data.readFloat();
                        float cy = data.readFloat();
                        boolean zoomIn = data.readInt() != 0;
                        float spanPx = data.readFloat();
                        boolean ok = injectPinch(dId, cx, cy, zoomIn, spanPx);
                        reply.writeNoException();
                        reply.writeInt(ok ? 1 : 0);
                        return true;
                    }
                    case CarDisplayProtocol.TX_PREWARM_VIDEO_COMPAT: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        String[] pkgs = data.createStringArray();
                        prewarmVideoCompatOverridesAsync(pkgs);
                        reply.writeNoException();
                        return true;
                    }
                    case CarDisplayProtocol.TX_QUERY_ACTIVE_VIDEO_PACKAGES: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        String[] activePkgs = queryActiveVideoDecoderPackages();
                        reply.writeNoException();
                        reply.writeStringArray(activePkgs);
                        return true;
                    }
                    case CarDisplayProtocol.TX_DISPATCH_MEDIA_PLAY: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        boolean ok = dispatchMediaSessionPlay();
                        reply.writeNoException();
                        reply.writeInt(ok ? 1 : 0);
                        return true;
                    }
                    case CarDisplayProtocol.TX_INJECT_BACK_SMART: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        int dId = data.readInt();
                        boolean ok = injectBackSmart(dId);
                        reply.writeNoException();
                        reply.writeInt(ok ? 1 : 0);
                        return true;
                    }
                    case CarDisplayProtocol.TX_LAUNCH_VIEW_URI_ON_DISPLAY: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        int dId = data.readInt();
                        String pkg = data.readString();
                        String uri = data.readString();
                        boolean amapAutoBroadcast = data.readInt() != 0;
                        boolean ok = launchNavigationVoiceOnDisplay(dId, pkg, uri, amapAutoBroadcast);
                        reply.writeNoException();
                        reply.writeInt(ok ? 1 : 0);
                        return true;
                    }
                    case CarDisplayProtocol.TX_CREATE_APP_DISPLAY: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        int w = data.readInt();
                        int h = data.readInt();
                        int dpi = data.readInt();
                        Surface surf = data.readInt() != 0 ? Surface.CREATOR.createFromParcel(data) : null;
                        int[] outId = new int[1];
                        String tier = createAppVirtualDisplay(w, h, dpi, surf, outId);
                        reply.writeNoException();
                        reply.writeInt(outId[0]);
                        reply.writeString(tier);
                        return true;
                    }
                    case CarDisplayProtocol.TX_RESIZE_APP_DISPLAY: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        int w = data.readInt();
                        int h = data.readInt();
                        int dpi = data.readInt();
                        boolean ok = resizeAppDisplay(w, h, dpi);
                        reply.writeNoException();
                        reply.writeInt(ok ? 1 : 0);
                        return true;
                    }
                    case CarDisplayProtocol.TX_SET_APP_DISPLAY_SURFACE: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        Surface surf = data.readInt() != 0 ? Surface.CREATOR.createFromParcel(data) : null;
                        boolean ok = setAppDisplaySurface(surf);
                        reply.writeNoException();
                        reply.writeInt(ok ? 1 : 0);
                        return true;
                    }
                    default:
                        return super.onTransact(code, data, reply, flags);
                }
            } catch (Throwable t) {
                if (reply != null) {
                    reply.writeException(new RuntimeException(t.getClass().getSimpleName()));
                }
                return true;
            }
        }
    }
}
