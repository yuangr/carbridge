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
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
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
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import dev.carbridge.probe.domain.AudioPcmProcessor;
import dev.carbridge.probe.domain.CarDisplayLayout;
import dev.carbridge.probe.domain.CarPlayTelephonyProtocol;
import dev.carbridge.probe.domain.AdbPairingParser;
import dev.carbridge.probe.domain.DaemonRecoveryPolicy;
import dev.carbridge.probe.domain.HeadlessScreenState;
import dev.carbridge.probe.domain.IpcSecurityPolicy;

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

    private final Object displayLock = new Object();
    private final String authority;
    private final String registrationToken;
    private volatile int allowedAppUid = -1;
    private final Context shellContext;
    private final IInterface activityManager;
    private final DisplayManager displayManager;
    private final Object inputInjector;
    private final Method injectInputEventMethod;
    private final Method setDisplayIdMethod;
    private final CarDisplayBinder binder = new CarDisplayBinder();
    private final Set<String> compatOverriddenPackages = Collections.synchronizedSet(new LinkedHashSet<>());

    private VirtualDisplay activeVirtualDisplay;
    private int activeDisplayId = Display.INVALID_DISPLAY;
    private int activeDisplayGroupId = 0;
    private VirtualDisplay secondaryVirtualDisplay;
    private int secondaryDisplayId = Display.INVALID_DISPLAY;
    private String savedOriginalFontScale = null;
    private String savedOriginalBrightnessMode = null;
    private volatile boolean physicalDisplayForcedOff = false;
    private final Object powerLock = new Object();
    private PowerManager.WakeLock headlessDisplayWakeLock;

    private final Object audioLock = new Object();
    private AudioRecord activeAudioRecord;
    private ParcelFileDescriptor audioPipeWriteEnd;
    private Thread audioCaptureThread;
    private volatile boolean audioStopRequested;
    private Object activeCommAudioPolicy;
    private AudioRecord activeCommAudioRecord;
    private Thread commAudioCaptureThread;
    private final Object commQueueLock = new Object();
    private final ArrayDeque<byte[]> commPcmQueue = new ArrayDeque<>();
    private volatile long lastCommAudioActiveMs = 0L;
    private volatile String lastCommPolicyStatus = "uninit";

    private final Object navAudioLock = new Object();
    private AudioRecord activeNavAudioRecord;
    private Object activeNavAudioPolicy;
    private ParcelFileDescriptor navAudioPipeWriteEnd;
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
                activeDisplayGroupId = detectDisplayGroupId(outVd[0].getDisplay(), activeDisplayId);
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

        // Intentionally omit VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL so living user apps
        // (e.g. Amap navigation, music players) migrate smoothly back to Display #0 instead of
        // being destroyed when the virtual display disconnects or hot-recovers.
        int tier1Flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
            | DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
            | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
            | VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH
            | VIRTUAL_DISPLAY_FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS
            | VIRTUAL_DISPLAY_FLAG_TRUSTED
            | VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP
            | VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED
            | VIRTUAL_DISPLAY_FLAG_TOUCH_FEEDBACK_DISABLED;
        if (Build.VERSION.SDK_INT >= 34) {
            tier1Flags |= VIRTUAL_DISPLAY_FLAG_OWN_FOCUS | VIRTUAL_DISPLAY_FLAG_DEVICE_DISPLAY_GROUP;
        }
        int tier2Flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
            | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
            | VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH
            | VIRTUAL_DISPLAY_FLAG_TRUSTED
            | VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP
            | VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED;
        int tier3Flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
            | DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
            | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
            | VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH;

        int[] tiers = new int[] { tier1Flags, tier2Flags, tier3Flags };
        String[] names = new String[] { "tier1_trusted_decor", "tier2_trusted_core", "tier3_public_presentation" };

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
                activeVirtualDisplay.resize(Math.max(240, width) & ~1, Math.max(240, height) & ~1,
                    Math.max(160, Math.min(640, dpi)));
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
            setPhysicalDisplayPower(true);
        }
        synchronized (powerLock) {
            restoreOriginalBrightnessModeLocked();
        }
        releaseSecondaryDisplayLocked();
        if (activeVirtualDisplay != null) {
            try { activeVirtualDisplay.setSurface(null); } catch (Throwable ignored) {}
            try { activeVirtualDisplay.release(); } catch (Throwable ignored) {}
            activeVirtualDisplay = null;
        }
        activeDisplayId = Display.INVALID_DISPLAY;
        activeDisplayGroupId = 0;
        resetAllCompatOverrides();
    }

    private void releaseSecondaryDisplayLocked() {
        if (secondaryVirtualDisplay != null) {
            try { secondaryVirtualDisplay.setSurface(null); } catch (Throwable ignored) {}
            try { secondaryVirtualDisplay.release(); } catch (Throwable ignored) {}
            secondaryVirtualDisplay = null;
        }
        secondaryDisplayId = Display.INVALID_DISPLAY;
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
    private boolean pauseAutoBrightnessLocked() {
        if (savedOriginalBrightnessMode != null) {
            return false;
        }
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
            return true;
        }
        return false;
    }

    private void restoreOriginalBrightnessModeLocked() {
        String orig = savedOriginalBrightnessMode;
        if (orig != null) {
            savedOriginalBrightnessMode = null;
            try {
                int mode = Integer.parseInt(orig.trim());
                if (Settings.System.putInt(
                        shellContext.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS_MODE, mode)) {
                    return;
                }
            } catch (Throwable ignored) {}
            runShellCmd(1500L, "/system/bin/settings", "put", "system", "screen_brightness_mode", orig);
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
                boolean reflOk = setPhysicalDisplayPowerViaReflection(false);
                boolean cmdOk = runShellCmd(2000L, "/system/bin/cmd", "display", "power-off", "0");
                boolean ok = reflOk || cmdOk;
                if (ok) {
                    physicalDisplayForcedOff = true;
                }
                return ok;
            }
            boolean ok = runShellCmd(2000L, "/system/bin/cmd", "display", "power-reset", "0");
            if (!ok) {
                ok = setPhysicalDisplayPowerViaReflection(true);
            }
            physicalDisplayForcedOff = false;
            restoreOriginalBrightnessModeLocked();
            return ok;
        }
    }

    private static boolean setPhysicalDisplayPowerViaReflection(boolean on) {
        IBinder token = null;
        try {
            Class<?> dcClass = Class.forName("com.android.server.display.DisplayControl");
            long[] ids = (long[]) dcClass.getMethod("getPhysicalDisplayIds").invoke(null);
            if (ids != null && ids.length > 0) {
                token = (IBinder) dcClass.getMethod("getPhysicalDisplayToken", long.class).invoke(null, ids[0]);
            }
        } catch (Throwable ignored) {}

        Class<?> scClass;
        try {
            scClass = Class.forName("android.view.SurfaceControl");
        } catch (Throwable t) {
            return false;
        }
        if (token == null) {
            try {
                token = (IBinder) scClass.getMethod("getInternalDisplayToken").invoke(null);
            } catch (Throwable ignored) {}
        }
        if (token == null) {
            try {
                token = (IBinder) scClass.getMethod("getBuiltInDisplay", int.class).invoke(null, 0);
            } catch (Throwable ignored) {}
        }
        if (token == null) return false;
        try {
            // POWER_MODE_OFF = 0, POWER_MODE_NORMAL = 2
            Method setMode = scClass.getMethod("setDisplayPowerMode", IBinder.class, int.class);
            setMode.invoke(null, token, on ? 2 : 0);
            return true;
        } catch (Throwable t) {
            return false;
        }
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
        setHeadlessWakeLock(true);
        if (vdId > 0 && groupId > 0) {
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
        synchronized (powerLock) {
            pauseAutoBrightnessLocked();
        }
        boolean woke = wakeUpDevice();
        setPhysicalDisplayPowerViaReflection(false);
        try {
            Thread.sleep(DaemonRecoveryPolicy.HEADLESS_FAST_REASSERT_DELAY_1_MS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        setPhysicalDisplayPowerInternal(false, true);
        return woke ? CarDisplayProtocol.WAKE_MODE_SHARED_GROUP0 : CarDisplayProtocol.WAKE_MODE_FAILED;
    }

    private int getLastSleepReason() {
        String out = readShellOutput(1200L, "/system/bin/sh", "-c",
            "dumpsys power | grep -m 3 mLastSleepReason");
        return HeadlessScreenState.parseLastSleepReason(out);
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

    private ParcelFileDescriptor startAudioCapture(int sampleRate, int channels) {
        synchronized (audioLock) {
            stopAudioCaptureLocked();
            int rate = sampleRate > 0 ? sampleRate : 48_000;
            int ch = (channels == 1) ? 1 : 2;
            int chMask = (ch == 1) ? AudioFormat.CHANNEL_IN_MONO : AudioFormat.CHANNEL_IN_STEREO;
            int frameBytes = 1024 * ch * 2;
            AudioRecord record = null;
            ParcelFileDescriptor[] pipe = null;
            try {
                int minBuf = AudioRecord.getMinBufferSize(rate, chMask, AudioFormat.ENCODING_PCM_16BIT);
                int bufSize = Math.max(Math.max(minBuf, 8192), frameBytes * 8);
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
                if (record.getState() != AudioRecord.STATE_INITIALIZED) {
                    record.release();
                    return null;
                }
                pipe = ParcelFileDescriptor.createPipe();
                final ParcelFileDescriptor readEnd = pipe[0];
                final ParcelFileDescriptor writeEnd = pipe[1];
                record.startRecording();

                activeAudioRecord = record;
                audioPipeWriteEnd = writeEnd;
                audioStopRequested = false;
                startCommOverlayCaptureLocked(rate, ch, frameBytes);

                final AudioRecord capturedRec = record;
                Thread t = new Thread(() -> {
                    try {
                        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
                    } catch (Throwable ignored) {}
                    byte[] pcm = new byte[frameBytes];
                    try (FileOutputStream fos = new FileOutputStream(writeEnd.getFileDescriptor())) {
                        while (!audioStopRequested) {
                            int filled = 0;
                            while (!audioStopRequested && filled < frameBytes) {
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
                            if (filled < 0) {
                                break;
                            }
                            if (filled == frameBytes) {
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
                                fos.write(pcm, 0, frameBytes);
                            }
                        }
                    } catch (IOException ignored) {
                    } catch (Throwable ignored) {
                    } finally {
                        stopAudioCaptureIfMatches(capturedRec, writeEnd);
                    }
                }, "CarBridge-Audio-Submix");
                t.setDaemon(true);
                audioCaptureThread = t;
                t.start();
                return readEnd;
            } catch (Throwable t) {
                if (record != null) {
                    try { record.release(); } catch (Throwable ignored) {}
                }
                if (pipe != null) {
                    try { if (pipe[0] != null) pipe[0].close(); } catch (Throwable ignored) {}
                    try { if (pipe[1] != null) pipe[1].close(); } catch (Throwable ignored) {}
                }
                return null;
            }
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
                        if (filled == frameBytes && AudioPcmProcessor.hasAudiblePcm16Le(buf, 0, frameBytes, 8)) {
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
                int bufSize = Math.max(Math.max(minBuf, 8192), frameBytes * 8);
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
            unregisterAudioPolicyQuiet(activeCommAudioPolicy);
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
        synchronized (audioLock) {
            if (activeAudioRecord == rec) {
                activeAudioRecord = null;
                audioStopRequested = true;
                stopCommOverlayCaptureLocked();
                try {
                    if (rec.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                        rec.stop();
                    }
                } catch (Throwable ignored) {}
                try { rec.release(); } catch (Throwable ignored) {}
            }
            if (audioPipeWriteEnd == writeEnd) {
                audioPipeWriteEnd = null;
                try { writeEnd.close(); } catch (Throwable ignored) {}
            }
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
    }

    private void stopAudioCaptureLocked() {
        audioStopRequested = true;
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
        synchronized (navAudioLock) {
            stopNavAudioCapture();
            int[] navUids = resolveInstalledPackageUids("com.autonavi.minimap", "com.autonavi.amapauto");
            if (navUids.length == 0) {
                lastNavCaptureStatus = "no_nav_uids";
                return null;
            }
            Object audioPolicy = null;
            AudioRecord record = null;
            ParcelFileDescriptor[] pipe = null;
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
                StringBuilder sinkStatus = new StringBuilder();
                record = createContextBoundAudioRecordSink(audioPolicy, audioMix, sampleRate, channels, sinkStatus);
                if (record == null || record.getState() != AudioRecord.STATE_INITIALIZED) {
                    unregisterAudioPolicyQuiet(audioPolicy);
                    if (record != null) record.release();
                    lastNavCaptureStatus = sinkStatus.length() > 0 ? sinkStatus.toString() : "sink_uninit";
                    return null;
                }

                pipe = ParcelFileDescriptor.createPipe();
                final ParcelFileDescriptor readEnd = pipe[0];
                final ParcelFileDescriptor writeEnd = pipe[1];
                final AudioRecord capturedRec = record;
                final int frameBytes = 1024 * Math.max(1, channels) * 2;
                activeNavAudioPolicy = audioPolicy;
                activeNavAudioRecord = capturedRec;
                navAudioPipeWriteEnd = writeEnd;
                navAudioStopRequested = false;
                capturedRec.startRecording();
                lastNavCaptureStatus = sinkStatus.length() > 0 ? ("ok:" + sinkStatus) : "ok";

                Thread t = new Thread(() -> {
                    byte[] pcm = new byte[frameBytes];
                    try (FileOutputStream fos = new FileOutputStream(writeEnd.getFileDescriptor())) {
                        while (!navAudioStopRequested) {
                            int filled = 0;
                            while (filled < frameBytes && !navAudioStopRequested) {
                                int n = capturedRec.read(pcm, filled, frameBytes - filled);
                                if (n < 0) { filled = -1; break; }
                                if (n == 0) continue;
                                filled += n;
                            }
                            if (filled < 0) break;
                            if (filled == frameBytes) {
                                long commTs = lastCommAudioActiveMs;
                                if (commTs > 0L && (SystemClock.elapsedRealtime() - commTs) < 600L) {
                                    AudioPcmProcessor.attenuatePcm16Le(pcm, 0, frameBytes, 2);
                                }
                                fos.write(pcm, 0, frameBytes);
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
                return readEnd;
            } catch (Throwable t) {
                Throwable cause = t.getCause() != null ? t.getCause() : t;
                String msg = cause.getMessage();
                String cleaned = (msg != null && !msg.isEmpty()) ? msg.replaceAll("[^A-Za-z0-9_.:/-]", "_") : "";
                String safeMsg = cleaned.isEmpty() ? "" : cleaned.substring(0, Math.min(cleaned.length(), 48));
                lastNavCaptureStatus = "err_" + cause.getClass().getSimpleName()
                    + (safeMsg.isEmpty() ? "" : (":" + safeMsg));
                unregisterAudioPolicyQuiet(audioPolicy);
                if (record != null) { try { record.release(); } catch (Throwable ignored2) {} }
                if (pipe != null) {
                    try { if (pipe[0] != null) pipe[0].close(); } catch (Throwable ignored2) {}
                    try { if (pipe[1] != null) pipe[1].close(); } catch (Throwable ignored2) {}
                }
                return null;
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

    private void stopNavAudioCaptureIfMatches(AudioRecord rec, ParcelFileDescriptor writeEnd) {
        synchronized (navAudioLock) {
            if (activeNavAudioRecord == rec) {
                activeNavAudioRecord = null;
                navAudioStopRequested = true;
                try {
                    if (rec.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) rec.stop();
                } catch (Throwable ignored) {}
                try { rec.release(); } catch (Throwable ignored) {}
                unregisterAudioPolicyQuiet(activeNavAudioPolicy);
                activeNavAudioPolicy = null;
            }
            if (navAudioPipeWriteEnd == writeEnd) {
                navAudioPipeWriteEnd = null;
                try { writeEnd.close(); } catch (Throwable ignored) {}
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
            unregisterAudioPolicyQuiet(activeNavAudioPolicy);
            activeNavAudioPolicy = null;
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
        runShellCmd(1500L, "/system/bin/sh", "-c", script);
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

    private void applyLandscapeCompatOverrides(String pkg) {
        if (pkg == null || pkg.isEmpty() || "dev.carbridge.probe".equals(pkg)) return;
        if (!isSafePackageName(pkg) || !compatOverriddenPackages.add(pkg)) return;
        String script =
            "cmd activity compat enable --no-kill OVERRIDE_UNDEFINED_ORIENTATION_TO_NOSENSOR " + pkg + ";"
            + " cmd activity compat enable --no-kill OVERRIDE_ANY_ORIENTATION " + pkg + ";"
            + " cmd activity compat enable --no-kill OVERRIDE_ANY_ORIENTATION_TO_USER " + pkg + ";"
            + " cmd activity compat enable --no-kill FORCE_RESIZE_APP " + pkg + ";"
            + " cmd activity compat enable --no-kill OVERRIDE_ENABLE_COMPAT_IGNORE_REQUESTED_ORIENTATION " + pkg + ";"
            + " cmd activity compat enable --no-kill ENABLE_FLUID_RESIZING " + pkg + ";"
            + " cmd activity compat enable --no-kill UNIVERSAL_RESIZABLE_BY_DEFAULT " + pkg;
        runShellCmd(2500L, "/system/bin/sh", "-c", script);
        try {
            Thread.sleep(120L);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private void resetAllCompatOverrides() {
        String[] pkgs;
        synchronized (compatOverriddenPackages) {
            pkgs = compatOverriddenPackages.toArray(new String[0]);
            compatOverriddenPackages.clear();
        }
        StringBuilder sb = new StringBuilder();
        for (String p : pkgs) {
            if (isSafePackageName(p)) {
                sb.append("cmd activity compat reset-all --no-kill ").append(p).append(';');
            }
        }
        sb.append("cmd window reset-multi-window-config");
        runShellCmd(2000L, "/system/bin/sh", "-c", sb.toString());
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
            p = pb.start();
            boolean finished = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            return finished && p.exitValue() == 0;
        } catch (Throwable t) {
            return false;
        } finally {
            if (p != null) {
                try { p.destroy(); } catch (Throwable ignored) {}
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

        // Unlock Android 13-16 restricted settings first so notification listener & accessibility succeed.
        runShellCmd(2000L, "/system/bin/appops", "set", pkg, "ACCESS_RESTRICTED_SETTINGS", "allow");

        // Bit 0: WRITE_SECURE_SETTINGS (enables reboot-persistent auto-rebind & wireless ADB auto-enable)
        if (runShellCmd(2500L, "/system/bin/pm", "grant", pkg, "android.permission.WRITE_SECURE_SETTINGS")) {
            mask |= (1 << 0);
        }

        // Bit 1: Runtime Bluetooth / Notification / Mic permissions
        String[] runtimePerms = new String[] {
            "android.permission.BLUETOOTH_CONNECT",
            "android.permission.BLUETOOTH_SCAN",
            "android.permission.BLUETOOTH_ADVERTISE",
            "android.permission.POST_NOTIFICATIONS",
            "android.permission.RECORD_AUDIO"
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
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            p = pb.start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(line);
                }
            }
            p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            return sb.toString().trim();
        } catch (Throwable t) {
            return null;
        } finally {
            if (p != null) {
                try { p.destroy(); } catch (Throwable ignored) {}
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

    private static boolean isGlobalMediaKeyCode(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY
            || keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE
            || keyCode == KeyEvent.KEYCODE_MEDIA_NEXT
            || keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS
            || keyCode == KeyEvent.KEYCODE_MEDIA_STOP;
    }

    private boolean injectKey(int displayId, int action, int keyCode, int metaState) {
        if (inputInjector == null || injectInputEventMethod == null || setDisplayIdMethod == null || keyCode <= 0) {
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
            return (Boolean) injectInputEventMethod.invoke(inputInjector, ev, INJECT_INPUT_EVENT_MODE_ASYNC);
        } catch (Throwable t) {
            return false;
        }
    }

    private static final class PstnBridgeResult {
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
            AudioTrack ulTrack = openPstnUplinkTrack(rate, detail);
            if (dlRecord == null && ulTrack == null) {
                restoreCallRedirectMode();
                return new PstnBridgeResult(false, false, null, null, detail.toString());
            }
            ParcelFileDescriptor dlReadReturn = null;
            ParcelFileDescriptor ulWriteReturn = null;
            try {
                if (dlRecord != null) {
                    ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
                    dlReadReturn = pipe[0];
                    pstnDlWriteEnd = pipe[1];
                    activePstnDownlinkRecord = dlRecord;
                    final AudioRecord recRef = dlRecord;
                    final ParcelFileDescriptor writeRef = pipe[1];
                    final int frameBytes = Math.max(640, (rate / 50) * 2);
                    recRef.startRecording();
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
                    pstnDlThread.start();
                }
                if (ulTrack != null) {
                    ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
                    pstnUlReadEnd = pipe[0];
                    ulWriteReturn = pipe[1];
                    activePstnUplinkTrack = ulTrack;
                    final AudioTrack trkRef = ulTrack;
                    final ParcelFileDescriptor readRef = pipe[0];
                    final int frameBytes = Math.max(640, (rate / 50) * 2);
                    try { trkRef.setVolume(AudioTrack.getMaxVolume()); } catch (Throwable ignored) {}
                    trkRef.play();
                    try {
                        detail.append(" ulRate=").append(trkRef.getSampleRate());
                        AudioDeviceInfo routed = trkRef.getRoutedDevice();
                        if (routed != null) {
                            detail.append(" ulDev=").append(routed.getType());
                        }
                    } catch (Throwable ignored) {}
                    pstnUlThread = new Thread(() -> {
                        try {
                            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
                        } catch (Throwable ignored) {}
                        byte[] buf = new byte[frameBytes];
                        try (FileInputStream fis = new FileInputStream(readRef.getFileDescriptor())) {
                            while (!pstnStopRequested) {
                                int n = fis.read(buf, 0, buf.length);
                                if (n > 0) {
                                    int even = n & ~1;
                                    if (even > 0) {
                                        trkRef.write(buf, 0, even, AudioTrack.WRITE_BLOCKING);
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
                if (pstnModeRedirectApplied || savedVoiceCallVolume >= 0 || incallMusicParamApplied) {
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
        try {
            AudioManager am = (AudioManager) shellContext.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) {
                detail.append(" modeRedir=no_am");
                return;
            }
            int modeBefore = am.getMode();
            if (!CarPlayTelephonyProtocol.shouldUseCallRedirectMode(Build.MANUFACTURER)) {
                // Samsung Qualcomm Audio HAL accepts TYPE_TELEPHONY uplink writes but drops them
                // before the cellular modem TX mixer; forcing MODE_CALL_REDIRECT kills the local
                // microphone and makes two-way conversation impossible. Keep MODE_IN_CALL so the
                // phone mic stays active, minimize earpiece volume during the call, and also try
                // Qualcomm's incall_music parameter in case TX mixing activates in MODE_IN_CALL.
                int curVol = am.getStreamVolume(AudioManager.STREAM_VOICE_CALL);
                int minVol = 0;
                try {
                    minVol = am.getStreamMinVolume(AudioManager.STREAM_VOICE_CALL);
                } catch (Throwable ignored) {}
                savedVoiceCallVolume = curVol;
                try {
                    am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, minVol, 0);
                } catch (Throwable ignored) {}
                try {
                    am.setParameters("incall_music_enabled=true");
                    incallMusicParamApplied = true;
                } catch (Throwable ignored) {}
                int afterVol = am.getStreamVolume(AudioManager.STREAM_VOICE_CALL);
                detail.append(" modeBefore=").append(modeBefore)
                    .append(" modeAfter=").append(am.getMode())
                    .append(" modeRedir=skip_samsung_vol_")
                    .append(curVol).append("to").append(afterVol);
                return;
            }
            int redirectMode = AudioManager.class.getField("MODE_CALL_REDIRECT").getInt(null);
            boolean viaBinder = invokeIAudioSetMode(redirectMode, detail);
            int modeAfter = am.getMode();
            if (viaBinder && modeAfter == redirectMode) {
                pstnModeRedirectApplied = true;
                pstnModeSetViaBinder = true;
                detail.append(" modeBefore=").append(modeBefore)
                    .append(" modeAfter=").append(modeAfter)
                    .append(" modeRedir=iaudio_ok");
                return;
            }
            am.setMode(redirectMode);
            modeAfter = am.getMode();
            pstnModeRedirectApplied = (modeAfter == redirectMode);
            pstnModeSetViaBinder = false;
            detail.append(" modeBefore=").append(modeBefore)
                .append(" modeAfter=").append(modeAfter)
                .append(" modeRedir=").append(pstnModeRedirectApplied ? "am_ok" : "ignored");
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
                while (!pstnStopRequested && (pstnModeRedirectApplied || savedVoiceCallVolume >= 0 || incallMusicParamApplied)) {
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
        boolean clearIncallMusic = incallMusicParamApplied;
        incallMusicParamApplied = false;
        boolean restoreMode = pstnModeRedirectApplied;
        boolean wasBinder = pstnModeSetViaBinder;
        pstnModeRedirectApplied = false;
        pstnModeSetViaBinder = false;
        try {
            AudioManager am = (AudioManager) shellContext.getSystemService(Context.AUDIO_SERVICE);
            if (clearIncallMusic && am != null) {
                try { am.setParameters("incall_music_enabled=false"); } catch (Throwable ignored) {}
            }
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
        // Primary: AOSP AudioManager.getCallDownlinkExtractionAudioRecord(AudioFormat)
        // which sets VOICE_DOWNLINK + CALL_REDIRECT_PSTN + TELEPHONY_RX attributes together.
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
        // Fallback: AudioRecord.Builder.setCallRedirectionMode(CALL_REDIRECT_PSTN)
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

    private AudioTrack openPstnUplinkTrack(int rate, StringBuilder detail) {
        AudioFormat fmt = new AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(rate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build();
        int minBuf = Math.max(AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT), (rate / 50) * 2 * 4);
        // Primary: AOSP AudioManager.getCallUplinkInjectionAudioTrack(AudioFormat)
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
        // Fallback: AudioTrack.Builder.setCallRedirectionMode(CALL_REDIRECT_PSTN)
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

    private boolean launchActivityOnDisplay(int displayId, String pkg, String cls, boolean launcherFlags) {
        int targetDisplay = displayId > 0 ? displayId : activeDisplayId;
        if (targetDisplay <= 0 || !IpcSecurityPolicy.isSafeActivityTarget(pkg, cls)) return false;
        applyLandscapeCompatOverrides(pkg);

        // If a living user-app Task already exists (e.g. active Amap navigation on Display #0 or
        // returning from a brief daemon recovery), move that exact Task onto targetDisplay without
        // resetting its Activity stack or restarting the process.
        if (!"dev.carbridge.probe".equals(pkg) && tryMoveExistingTaskToDisplay(pkg, targetDisplay)) {
            return true;
        }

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
                intent.addFlags(flags);

                ActivityOptions opts = ActivityOptions.makeBasic();
                opts.setLaunchDisplayId(targetDisplay);
                try {
                    ActivityOptions.class.getMethod("setLaunchWindowingMode", int.class).invoke(opts, 1);
                } catch (Throwable ignored) {}
                Bundle bOpts = opts.toBundle();

                int res = (Integer) startAct.invoke(
                    activityManager,
                    null, SHELL_PACKAGE, intent, null, null, null,
                    0, 0, null, bOpts, -2 /* UserHandle.USER_CURRENT */);
                if (res >= 0) {
                    setFocusedDisplayBestEffort(targetDisplay);
                    return true;
                }
            } catch (Throwable ignored) {}
        }

        // Secondary fallback path: shell cmd activity start-activity (without RESET_TASK_IF_NEEDED)
        String flagHex = "0x10030000";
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
     * Locates a living task for {@code pkg} via {@code IActivityTaskManager} and moves it directly
     * onto {@code targetDisplay} without resetting its top Activity (preserving active navigation
     * or media screens across phone <-> car display handoffs).
     */
    @SuppressWarnings("unchecked")
    private boolean tryMoveExistingTaskToDisplay(String pkg, int targetDisplay) {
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
                    matchedTaskId = rti.taskId;
                    try {
                        Field df = rti.getClass().getField("displayId");
                        matchedDisplayId = df.getInt(rti);
                    } catch (Throwable ignored) {}
                    break;
                }
            }
            if (matchedTaskId <= 0) return false;

            boolean movedAcrossDisplays = false;
            if (matchedDisplayId != targetDisplay) {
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
                try {
                    atm.getClass().getMethod("setTaskWindowingMode", int.class, int.class, boolean.class)
                        .invoke(atm, matchedTaskId, 1, false);
                } catch (Throwable t3) {
                    try {
                        atm.getClass().getMethod("setTaskWindowingMode", int.class, int.class)
                            .invoke(atm, matchedTaskId, 1);
                    } catch (Throwable ignored) {}
                }
                try {
                    atm.getClass().getMethod("resizeTask", int.class, Rect.class, int.class)
                        .invoke(atm, matchedTaskId, null, 0);
                } catch (Throwable ignored) {}
            }

            boolean focused = false;
            try {
                Method focusRoot = atm.getClass().getMethod("setFocusedRootTask", int.class);
                focusRoot.invoke(atm, matchedTaskId);
                focused = true;
            } catch (Throwable ignored) {}
            if (!movedAcrossDisplays || !focused) {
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
            if (!IpcSecurityPolicy.isAllowedDaemonCallerUid(callingUid, ensureAllowedAppUid())) {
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
                        boolean ok = launchActivityOnDisplay(displayId, pkg, cls, launcherFlags);
                        reply.writeNoException();
                        reply.writeInt(ok ? 1 : 0);
                        return true;
                    }
                    case CarDisplayProtocol.TX_SHUTDOWN: {
                        data.enforceInterface(CarDisplayProtocol.DESCRIPTOR);
                        stopAudioCapture();
                        stopNavAudioCapture();
                        stopPstnCallAudio();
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
                        ParcelFileDescriptor pfd = startAudioCapture(sampleRate, channels);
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
                        boolean on = data.readInt() != 0;
                        boolean ok = setPhysicalDisplayPower(on);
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
                        int reason = getLastSleepReason();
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
