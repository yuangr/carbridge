// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.SystemClock;

import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import dev.carbridge.probe.domain.AmapLinkProtocol;
import dev.carbridge.probe.domain.AmapTrafficLightHelper;
import dev.carbridge.probe.domain.Iap2RouteGuidanceHelper;

/**
 * Binds to phone AutoNavi Amap ({@code com.autonavi.minimap}) real exported service
 * {@code com.amap.bundle.wearable.connect.glass.AmapLinkService} via
 * {@code com.amap.linksdk.aidldefine.ILinkSdkControl} / {@code ILinkSdkCallback}, authenticates,
 * queries active route state ({@code cmd=7/5}), reassembles chunked Base64 frames, decrypts
 * {@code LinkEnvelope} AES-GCM payloads, and extracts {@code bizType == 113} turn-by-turn events.
 */
public final class AmapLinkNavTracker {

    private static final String AMAP_PHONE_PKG = dev.carbridge.probe.domain.AppCatalog.PKG_AMAP_PHONE;
    private static final String AMAP_LINK_SERVICE_CLS =
        "com.amap.bundle.wearable.connect.glass.AmapLinkService";
    private static final String AMAP_LINK_ACTION =
        "com.autonavi.minimap.service.NAVIGATION_SERVICE";
    private static final String CONTROL_DESCRIPTOR =
        "com.amap.linksdk.aidldefine.ILinkSdkControl";
    private static final String CALLBACK_DESCRIPTOR =
        "com.amap.linksdk.aidldefine.ILinkSdkCallback";

    private static final int MAX_FD_PAYLOAD_BYTES = AmapLinkProtocol.MAX_PAYLOAD_BYTES;
    private static final int MAX_AUTH_RETRIES = 3;
    private static final long[] RETRY_BACKOFF_MS = new long[] { 5_000L, 10_000L, 20_000L };
    private static final int MAX_BIND_RETRIES = 8;
    private static final long[] BIND_RETRY_BACKOFF_MS = new long[] {
        3_000L, 5_000L, 10_000L, 15_000L, 20_000L, 30_000L, 30_000L, 30_000L
    };
    private static final AtomicInteger REQUEST_SEQ = new AtomicInteger(100_000);

    private static final Object LOCK = new Object();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "CarBridge-AmapLink");
        t.setDaemon(true);
        return t;
    });

    private static final AmapLinkProtocol.ChunkAssembler CHUNK_ASSEMBLER =
        new AmapLinkProtocol.ChunkAssembler();

    private static volatile Iap2RouteGuidanceHelper.RouteGuidanceSnapshot latestSnapshot =
        Iap2RouteGuidanceHelper.RouteGuidanceSnapshot.idle();
    private static volatile List<AmapTrafficLightHelper.LinkEndpoint> latestLinkEndpoints =
        Collections.emptyList();
    private static volatile AmapTrafficLightHelper.TrafficSignal latestTrafficSignal = null;

    private static Context boundAppContext;
    private static ServiceConnection activeConn;
    private static IBinder serviceBinder;
    private static IBinder.DeathRecipient activeDeathRecipient;
    private static long lastAutoRebindMs = 0L;
    private static long lastRouteSegRefreshMs = 0L;
    private static volatile String activeAuthToken = "";
    private static int sessionToken = 0;
    private static boolean authenticated = false;
    private static boolean registered = false;
    private static int retryCount = 0;
    private static int bindRetryCount = 0;
    private static int callbackCount = 0;
    private static int trafficLightType12Count = 0;
    private static int trafficLightParsedCount = 0;
    private static int seenNavItemTypeMask = 0;
    private static Runnable pendingRetryRunnable;
    private static Runnable pendingBindRetryRunnable;

    private static final Binder CALLBACK_STUB = new Binder() {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            if (code == INTERFACE_TRANSACTION) {
                if (reply != null) reply.writeString(CALLBACK_DESCRIPTOR);
                return true;
            }
            if (code == IBinder.FIRST_CALL_TRANSACTION) {
                try {
                    data.enforceInterface(CALLBACK_DESCRIPTOR);
                } catch (SecurityException ignored) {}
                final String raw = data.readString();
                if (reply != null) reply.writeNoException();
                enqueueRawPayload(raw, "string");
                return true;
            }
            if (code == IBinder.FIRST_CALL_TRANSACTION + 1) {
                try {
                    data.enforceInterface(CALLBACK_DESCRIPTOR);
                } catch (SecurityException ignored) {}
                data.readString(); // metadata string (untrusted; not logged directly)
                final ParcelFileDescriptor pfd = data.readInt() != 0
                    ? ParcelFileDescriptor.CREATOR.createFromParcel(data)
                    : null;
                if (reply != null) reply.writeNoException();
                WORKER.execute(() -> {
                    try {
                        String raw = readBoundedFdUtf8(pfd);
                        handleRawPayload(raw, "fd");
                    } finally {
                        if (pfd != null) {
                            try { pfd.close(); } catch (Throwable ignored) {}
                        }
                    }
                });
                return true;
            }
            return super.onTransact(code, data, reply, flags);
        }
    };

    private AmapLinkNavTracker() {}

    public static void register(Context ctx) {
        if (ctx == null) return;
        final Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        synchronized (LOCK) {
            if (activeConn != null) {
                return;
            }
            sessionToken++;
            final int myToken = sessionToken;
            authenticated = false;
            registered = false;
            retryCount = 0;
            bindRetryCount = 0;
            callbackCount = 0;
            cancelPendingRetryLocked();
            cancelPendingBindRetryLocked();
            CHUNK_ASSEMBLER.reset();
            latestSnapshot = Iap2RouteGuidanceHelper.RouteGuidanceSnapshot.idle();
            latestLinkEndpoints = Collections.emptyList();
            latestTrafficSignal = null;
            attemptBindLocked(app, myToken);
        }
    }

    /** Renews the {@code AmapLinkService} bind retry budget whenever Amap is launched or foregrounded. */
    public static void onAmapAppLaunched(Context ctx) {
        if (ctx == null) return;
        final Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        ServiceConnection staleConn = null;
        IBinder staleBinder = null;
        IBinder.DeathRecipient staleDr = null;
        synchronized (LOCK) {
            if (activeConn != null && registered && serviceBinder != null && serviceBinder.pingBinder()) {
                return;
            }
            if (activeConn != null && !registered && (serviceBinder == null || !serviceBinder.pingBinder())) {
                staleConn = activeConn;
                staleBinder = serviceBinder;
                staleDr = activeDeathRecipient;
                activeConn = null;
                serviceBinder = null;
                activeDeathRecipient = null;
                authenticated = false;
                registered = false;
            }
        }
        if (staleBinder != null && staleDr != null) {
            try { staleBinder.unlinkToDeath(staleDr, 0); } catch (Throwable ignored) {}
        }
        if (staleConn != null) {
            try { app.unbindService(staleConn); } catch (Throwable ignored) {}
        }
        synchronized (LOCK) {
            if (activeConn == null) {
                bindRetryCount = 0;
                retryCount = 0;
                cancelPendingRetryLocked();
                cancelPendingBindRetryLocked();
                if (sessionToken <= 0) {
                    sessionToken = 1;
                }
                attemptBindLocked(app, sessionToken);
            }
        }
    }

    private static void handleBinderLost(
            final Context app,
            final ServiceConnection connRef,
            final IBinder binderRef,
            final int myToken,
            final String reason) {
        IBinder.DeathRecipient drToUnlink = null;
        boolean shouldRebind = false;
        synchronized (LOCK) {
            if (connRef != null && activeConn != connRef) {
                return;
            }
            if (binderRef != null && serviceBinder != null && serviceBinder != binderRef) {
                return;
            }
            drToUnlink = activeDeathRecipient;
            activeDeathRecipient = null;
            serviceBinder = null;
            authenticated = false;
            registered = false;
            activeConn = null;
            shouldRebind = (myToken == sessionToken) && CarDisplayController.isVirtualDisplaySessionMounted();
        }
        if (binderRef != null && drToUnlink != null) {
            try { binderRef.unlinkToDeath(drToUnlink, 0); } catch (Throwable ignored) {}
        }
        if (connRef != null && app != null) {
            try { app.unbindService(connRef); } catch (Throwable ignored) {}
        }
        CarDisplayController.logSessionEvent("AMAP_LINK_DISCONNECTED", "reason=" + reason + " rebind=" + shouldRebind);
        if (shouldRebind && app != null) {
            MAIN.postDelayed(() -> {
                synchronized (LOCK) {
                    if (myToken != sessionToken || activeConn != null
                            || !CarDisplayController.isVirtualDisplaySessionMounted()) {
                        return;
                    }
                    bindRetryCount = 0;
                    retryCount = 0;
                    cancelPendingRetryLocked();
                    cancelPendingBindRetryLocked();
                    attemptBindLocked(app, myToken);
                }
            }, 2_000L);
        }
    }

    private static void attemptBindLocked(final Context app, final int myToken) {
        if (app == null || myToken != sessionToken || activeConn != null) {
            return;
        }
        ServiceConnection conn = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder service) {
                final ServiceConnection selfConn = this;
                IBinder prevBinder = null;
                IBinder.DeathRecipient prevDr = null;
                IBinder.DeathRecipient dr = () ->
                    handleBinderLost(app, selfConn, service, myToken, "binder_died");
                synchronized (LOCK) {
                    if (myToken != sessionToken || activeConn != this) {
                        return;
                    }
                    prevBinder = serviceBinder;
                    prevDr = activeDeathRecipient;
                    serviceBinder = service;
                    activeDeathRecipient = dr;
                    bindRetryCount = 0;
                    cancelPendingBindRetryLocked();
                }
                if (prevBinder != null && prevDr != null) {
                    try { prevBinder.unlinkToDeath(prevDr, 0); } catch (Throwable ignored) {}
                }
                try {
                    service.linkToDeath(dr, 0);
                } catch (Throwable linkErr) {
                    handleBinderLost(app, selfConn, service, myToken, "link_to_death_failed");
                    return;
                }
                CarDisplayController.logSessionEvent(
                    "AMAP_LINK_SERVICE_CONNECTED",
                    "pkg=" + AMAP_PHONE_PKG + " cls=" + AMAP_LINK_SERVICE_CLS);
                WORKER.execute(() -> authenticateAndRegister(service, myToken));
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                handleBinderLost(app, this, null, myToken, "service_disconnected");
            }
        };

        Intent explicitIntent = new Intent(AMAP_LINK_ACTION);
        explicitIntent.setClassName(AMAP_PHONE_PKG, AMAP_LINK_SERVICE_CLS);
        String resolvedInfo = "none";
        try {
            PackageManager pm = app.getPackageManager();
            if (pm != null) {
                ResolveInfo ri = pm.resolveService(explicitIntent, 0);
                if (ri != null && ri.serviceInfo != null) {
                    resolvedInfo = "exp=" + ri.serviceInfo.exported
                        + ",perm=" + (ri.serviceInfo.permission != null && !ri.serviceInfo.permission.isEmpty());
                }
            }
        } catch (Throwable rt) {
            resolvedInfo = "err:" + rt.getClass().getSimpleName();
        }

        boolean bound = false;
        String mode = "explicit";
        String expErr = "none";
        String actErr = "none";
        try {
            bound = app.bindService(explicitIntent, conn, Context.BIND_AUTO_CREATE);
        } catch (Throwable t) {
            expErr = t.getClass().getSimpleName();
        }
        if (!bound) {
            mode = "action_fallback";
            try {
                Intent actionIntent = new Intent(AMAP_LINK_ACTION);
                actionIntent.setPackage(AMAP_PHONE_PKG);
                bound = app.bindService(actionIntent, conn, Context.BIND_AUTO_CREATE);
            } catch (Throwable t) {
                actErr = t.getClass().getSimpleName();
            }
        }
        int attemptNum = bindRetryCount + 1;
        CarDisplayController.logSessionEvent(
            "AMAP_LINK_BIND",
            "bound=" + bound + " mode=" + mode + " pkg=" + AMAP_PHONE_PKG
                + " resolved=" + resolvedInfo
                + " expErr=" + expErr + " actErr=" + actErr
                + " attempt=" + attemptNum);
        if (bound) {
            activeConn = conn;
            boundAppContext = app;
        } else {
            try { app.unbindService(conn); } catch (Throwable ignored) {}
            if (bindRetryCount < MAX_BIND_RETRIES) {
                final long delayMs = BIND_RETRY_BACKOFF_MS[Math.min(bindRetryCount, BIND_RETRY_BACKOFF_MS.length - 1)];
                bindRetryCount++;
                cancelPendingBindRetryLocked();
                Runnable r = () -> {
                    synchronized (LOCK) {
                        if (myToken != sessionToken || activeConn != null) return;
                        pendingBindRetryRunnable = null;
                        attemptBindLocked(app, myToken);
                    }
                };
                pendingBindRetryRunnable = r;
                MAIN.postDelayed(r, delayMs);
            }
        }
    }

    public static void unregister(Context ctx) {
        ServiceConnection connToUnbind;
        Context appToUnbind;
        IBinder svcToUnreg;
        IBinder.DeathRecipient drToUnlink;
        boolean wasRegistered;
        synchronized (LOCK) {
            sessionToken++;
            cancelPendingRetryLocked();
            cancelPendingBindRetryLocked();
            connToUnbind = activeConn;
            appToUnbind = boundAppContext != null
                ? boundAppContext
                : (ctx != null && ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx);
            svcToUnreg = serviceBinder;
            drToUnlink = activeDeathRecipient;
            wasRegistered = registered;
            activeConn = null;
            boundAppContext = null;
            serviceBinder = null;
            activeDeathRecipient = null;
            authenticated = false;
            registered = false;
            retryCount = 0;
            bindRetryCount = 0;
            callbackCount = 0;
            CHUNK_ASSEMBLER.reset();
            latestSnapshot = Iap2RouteGuidanceHelper.RouteGuidanceSnapshot.idle();
            latestLinkEndpoints = Collections.emptyList();
            latestTrafficSignal = null;
            activeAuthToken = "";
            lastRouteSegRefreshMs = 0L;
        }
        if (svcToUnreg != null && drToUnlink != null) {
            try { svcToUnreg.unlinkToDeath(drToUnlink, 0); } catch (Throwable ignored) {}
        }
        if (svcToUnreg != null && wasRegistered) {
            WORKER.execute(() -> unregisterCallbackWithService(svcToUnreg));
        }
        if (connToUnbind != null && appToUnbind != null) {
            try {
                appToUnbind.unbindService(connToUnbind);
            } catch (Throwable ignored) {}
        }
        CarDisplayController.logSessionEvent(
            "AMAP_LINK_UNBIND",
            "hadConn=" + (connToUnbind != null) + " wasReg=" + wasRegistered);
    }

    public static Iap2RouteGuidanceHelper.RouteGuidanceSnapshot queryCurrentSnapshot() {
        return Iap2RouteGuidanceHelper.resolveFreshSnapshot(
            latestSnapshot, SystemClock.elapsedRealtime());
    }

    /** Returns the latest fresh Amap traffic-light countdown signal, or {@code null} if expired/absent. */
    public static AmapTrafficLightHelper.TrafficSignal queryFreshTrafficSignal() {
        AmapTrafficLightHelper.TrafficSignal sig = latestTrafficSignal;
        if (sig != null && sig.isFresh(SystemClock.elapsedRealtime())) {
            return sig;
        }
        return null;
    }

    /** Fallback update from Amap navigation notification text when it contains countdown info. */
    public static void onAmapNotificationText(String text) {
        if (text == null || text.isEmpty()) return;
        long now = SystemClock.elapsedRealtime();
        AmapTrafficLightHelper.TrafficSignal sig =
            AmapTrafficLightHelper.parseNotificationText(text, now);
        if (sig != null) {
            AmapTrafficLightHelper.TrafficSignal prevSig = latestTrafficSignal;
            latestTrafficSignal = sig;
            if (isTrafficSignalChanged(prevSig, sig, now)) {
                CarDisplayController.invalidateMediaCard();
            }
        }
        Context rebindCtx = null;
        synchronized (LOCK) {
            if (!registered && boundAppContext != null && (now - lastAutoRebindMs) >= 10_000L) {
                lastAutoRebindMs = now;
                rebindCtx = boundAppContext;
            }
        }
        if (rebindCtx != null) {
            onAmapAppLaunched(rebindCtx);
        }
    }

    /** Returns sanitized diagnostic state summary (no authToken or road names). */
    public static String getDiagnosticSummary() {
        synchronized (LOCK) {
            Iap2RouteGuidanceHelper.RouteGuidanceSnapshot snap = queryCurrentSnapshot();
            return String.format(Locale.ROOT,
                "bound=%s auth=%s reg=%s cb=%d active=%s mType=%d distM=%d",
                activeConn != null && serviceBinder != null,
                authenticated,
                registered,
                callbackCount,
                snap != null && snap.isActiveRoute(),
                snap != null ? snap.maneuverType : -1,
                snap != null ? snap.segRemainDisM : -1);
        }
    }

    private static void authenticateAndRegister(IBinder service, int myToken) {
        if (service == null || !service.pingBinder()) return;
        synchronized (LOCK) {
            if (myToken != sessionToken) return;
        }
        try {
            // Step 1: transact(1) -> auth JSON (never log token value!)
            String authRaw = callStringTransact(service, 1, null);
            String authStatus = AmapLinkProtocol.extractJsonString(authRaw, "status");
            String authDataObj = AmapLinkProtocol.extractJsonObject(authRaw, "data");
            String authToken = AmapLinkProtocol.extractJsonString(
                authDataObj.isEmpty() ? authRaw : authDataObj, "token");
            boolean authOk = "success".equalsIgnoreCase(authStatus) && !authToken.isEmpty();
            CarDisplayController.logSessionEvent(
                "AMAP_LINK_AUTH",
                "status=" + (authStatus.isEmpty() ? "empty" : authStatus) + " hasToken=" + (!authToken.isEmpty()));
            if (!authOk) {
                scheduleRetry(myToken, "auth_rejected");
                return;
            }
            synchronized (LOCK) {
                if (myToken != sessionToken) return;
                authenticated = true;
                activeAuthToken = authToken;
            }

            // Step 2: transact(3, CALLBACK_STUB) -> register callback (int != 0 means accepted)
            int regResult = callRegisterTransact(service, 3, CALLBACK_STUB);
            boolean accepted = regResult != 0;
            CarDisplayController.logSessionEvent(
                "AMAP_LINK_REGISTER",
                "accepted=" + accepted + " code=" + regResult);
            if (!accepted) {
                scheduleRetry(myToken, "reg_rejected");
                return;
            }
            synchronized (LOCK) {
                if (myToken != sessionToken) return;
                registered = true;
            }

            // Step 3: transact(2) read-only guidance refresh commands (cmd=7, cmd=5)
            String sessionId = "carbridge-" + myToken;
            for (int cmd : new int[] { 7, 5 }) {
                synchronized (LOCK) {
                    if (myToken != sessionToken) return;
                }
                int reqId = REQUEST_SEQ.incrementAndGet();
                String queryJson = AmapLinkProtocol.buildGuidanceQueryJson(cmd, reqId, authToken, sessionId);
                try {
                    String rsp = callStringTransact(service, 2, queryJson);
                    String status = AmapLinkProtocol.extractJsonString(rsp, "status");
                    int errCode = AmapLinkProtocol.extractJsonInt(rsp, "errorCode", 0);
                    CarDisplayController.logSessionEvent(
                        "AMAP_LINK_QUERY",
                        "cmd=" + cmd + " status=" + (status.isEmpty() ? "empty" : status) + " errorCode=" + errCode);
                } catch (Throwable qt) {
                    CarDisplayController.logSessionEvent(
                        "AMAP_LINK_QUERY",
                        "cmd=" + cmd + " err=" + qt.getClass().getSimpleName());
                }
            }
        } catch (Throwable t) {
            CarDisplayController.logSessionEvent(
                "AMAP_LINK_AUTH_WARN",
                "class=" + t.getClass().getSimpleName());
            scheduleRetry(myToken, t.getClass().getSimpleName());
        }
    }

    private static void scheduleRetry(final int myToken, final String reason) {
        final long delayMs;
        final int attempt;
        synchronized (LOCK) {
            if (myToken != sessionToken || retryCount >= MAX_AUTH_RETRIES) {
                return;
            }
            delayMs = RETRY_BACKOFF_MS[Math.min(retryCount, RETRY_BACKOFF_MS.length - 1)];
            retryCount++;
            attempt = retryCount;
            cancelPendingRetryLocked();
            Runnable r = () -> {
                IBinder svc;
                synchronized (LOCK) {
                    if (myToken != sessionToken || activeConn == null) return;
                    svc = serviceBinder;
                }
                if (svc != null && svc.pingBinder()) {
                    WORKER.execute(() -> authenticateAndRegister(svc, myToken));
                }
            };
            pendingRetryRunnable = r;
            MAIN.postDelayed(r, delayMs);
        }
        CarDisplayController.logSessionEvent(
            "AMAP_LINK_RETRY_SCHEDULED",
            "attempt=" + attempt + " delayMs=" + delayMs + " reason=" + reason);
    }

    private static void cancelPendingRetryLocked() {
        if (pendingRetryRunnable != null) {
            MAIN.removeCallbacks(pendingRetryRunnable);
            pendingRetryRunnable = null;
        }
    }

    private static void cancelPendingBindRetryLocked() {
        if (pendingBindRetryRunnable != null) {
            MAIN.removeCallbacks(pendingBindRetryRunnable);
            pendingBindRetryRunnable = null;
        }
    }

    private static String callStringTransact(IBinder target, int code, String argStr)
            throws RemoteException {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CONTROL_DESCRIPTOR);
            if (argStr != null) {
                data.writeString(argStr);
            }
            if (!target.transact(code, data, reply, 0)) {
                throw new RemoteException("transact(" + code + ") returned false");
            }
            reply.readException();
            String res = reply.readString();
            return res != null ? res : "";
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static int callRegisterTransact(IBinder target, int code, IBinder cb)
            throws RemoteException {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CONTROL_DESCRIPTOR);
            data.writeStrongBinder(cb);
            if (!target.transact(code, data, reply, 0)) {
                throw new RemoteException("transact(" + code + ") returned false");
            }
            reply.readException();
            return reply.readInt();
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static void unregisterCallbackWithService(IBinder service) {
        if (service == null || !service.pingBinder()) return;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CONTROL_DESCRIPTOR);
            data.writeStrongBinder(CALLBACK_STUB);
            service.transact(4, data, reply, 0);
        } catch (Throwable ignored) {
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static void enqueueRawPayload(final String raw, final String sourceKind) {
        if (raw == null || raw.isEmpty()) return;
        WORKER.execute(() -> handleRawPayload(raw, sourceKind));
    }

    private static void handleRawPayload(String raw, String sourceKind) {
        if (raw == null || raw.isEmpty()) return;
        String assembled = CHUNK_ASSEMBLER.accept(raw);
        if (assembled == null) {
            return;
        }
        String decoded = AmapLinkProtocol.decodeEnvelope(assembled);
        boolean decrypted = decoded != null;
        if (!decrypted) {
            logCallbackOutcome(sourceKind, raw.length(), false, false, latestSnapshot);
            return;
        }
        long nowElapsed = SystemClock.elapsedRealtime();
        long nowEpochSec = System.currentTimeMillis() / 1000L;
        Iap2RouteGuidanceHelper.RouteGuidanceSnapshot prev = latestSnapshot;
        Iap2RouteGuidanceHelper.RouteGuidanceSnapshot next =
            Iap2RouteGuidanceHelper.parseAmapLinkBiz113Payload(decoded, prev, nowElapsed, nowEpochSec);
        latestSnapshot = next;
        updateTrafficLightFromBiz113(decoded, next, nowElapsed);
        requestRouteSegmentsRefreshIfMissing(next, nowElapsed);
        boolean prevActive = prev != null && prev.isActiveRoute();
        boolean nextActive = next != null && next.isActiveRoute();
        if (!prevActive && nextActive) {
            CarDisplayController.onAmapNavigationBecameActive();
        }
        int bizType = AmapLinkProtocol.extractJsonInt(decoded, "bizType", -1);
        logCallbackOutcome(sourceKind, raw.length(), true, bizType == AmapLinkProtocol.BIZ_TYPE_NAVIGATION, next);
    }

    private static void updateTrafficLightFromBiz113(
            String decodedJson,
            Iap2RouteGuidanceHelper.RouteGuidanceSnapshot snap,
            long nowElapsed) {
        List<AmapLinkProtocol.NavItem> items = AmapLinkProtocol.extractNavItems(decodedJson);
        if (items.isEmpty()) return;
        int segRemain = snap != null ? snap.segRemainDisM : -1;
        int maneuver = snap != null ? snap.maneuverType : 0;
        for (AmapLinkProtocol.NavItem item : items) {
            if (item.type >= 0 && item.type < 31) {
                synchronized (LOCK) {
                    seenNavItemTypeMask |= (1 << item.type);
                }
            }
            if (item.type == AmapTrafficLightHelper.ITEM_TYPE_LINK_ENDPOINTS) {
                int segLen = AmapLinkProtocol.extractJsonInt(item.dataJson, "length",
                    AmapLinkProtocol.extractJsonInt(item.dataJson, "segLength", segRemain));
                List<AmapTrafficLightHelper.LinkEndpoint> ends =
                    AmapTrafficLightHelper.parseLinkEndpoints(item.dataJson, segLen);
                if (!ends.isEmpty()) {
                    latestLinkEndpoints = ends;
                }
            } else if (item.type == AmapTrafficLightHelper.ITEM_TYPE_TRAFFIC_LIGHT) {
                synchronized (LOCK) {
                    trafficLightType12Count++;
                }
                AmapTrafficLightHelper.TrafficSignal sig = AmapTrafficLightHelper.parseType12TrafficLight(
                    item.dataJson, latestLinkEndpoints, segRemain, maneuver, nowElapsed);
                if (sig != null) {
                    AmapTrafficLightHelper.TrafficSignal prevSig = latestTrafficSignal;
                    latestTrafficSignal = sig;
                    synchronized (LOCK) {
                        trafficLightParsedCount++;
                    }
                    if (isTrafficSignalChanged(prevSig, sig, nowElapsed)) {
                        CarDisplayController.invalidateMediaCard();
                    }
                }
            }
        }
    }

    private static void logCallbackOutcome(
            String sourceKind,
            int rawBytes,
            boolean decrypted,
            boolean isBiz113,
            Iap2RouteGuidanceHelper.RouteGuidanceSnapshot snap) {
        int count;
        int tl12;
        int tlOk;
        int typeMask;
        synchronized (LOCK) {
            callbackCount++;
            count = callbackCount;
            tl12 = trafficLightType12Count;
            tlOk = trafficLightParsedCount;
            typeMask = seenNavItemTypeMask;
        }
        if (count <= 10 || (count & (count - 1)) == 0) {
            boolean active = snap != null && snap.isActiveRoute();
            int maneuver = snap != null ? snap.maneuverType : -1;
            int distM = snap != null ? snap.segRemainDisM : -1;
            int remM = snap != null ? snap.routeRemainDisM : -1;
            int lanes = (snap != null && snap.lanes != null) ? snap.lanes.size() : 0;
            CarDisplayController.logSessionEvent("AMAP_LINK_CALLBACK", String.format(Locale.ROOT,
                "count=%d src=%s bytes=%d dec=%s biz113=%s active=%s mType=%d distM=%d remM=%d lanes=%d tl12=%d tlOk=%d tMask=0x%x",
                count, sourceKind, rawBytes, decrypted, isBiz113, active, maneuver, distM, remM, lanes, tl12, tlOk, typeMask));
        }
    }

    private static boolean isTrafficSignalChanged(
            AmapTrafficLightHelper.TrafficSignal prev,
            AmapTrafficLightHelper.TrafficSignal next,
            long nowElapsed) {
        if (next == null) return prev != null;
        if (prev == null) return true;
        if (prev.color != next.color || prev.straightThrough != next.straightThrough) {
            return true;
        }
        return !prev.formatLabel(nowElapsed).equals(next.formatLabel(nowElapsed));
    }

    private static void requestRouteSegmentsRefreshIfMissing(
            Iap2RouteGuidanceHelper.RouteGuidanceSnapshot snap,
            long nowElapsed) {
        if (snap == null || !snap.isActiveRoute()) return;
        boolean missing = snap.routeSegments == null || snap.routeSegments.isEmpty();
        boolean exhausted = snap.currentSegmentIndex >= 0
            && snap.routeSegments != null
            && snap.currentSegmentIndex + 1 >= snap.routeSegments.size()
            && snap.routeRemainDisM > 200;
        if (!missing && !exhausted) return;
        final IBinder svc;
        final String token;
        final int myToken;
        synchronized (LOCK) {
            if (!authenticated || !registered || serviceBinder == null || !serviceBinder.pingBinder()) {
                return;
            }
            if (activeAuthToken == null || activeAuthToken.isEmpty()) {
                return;
            }
            if (lastRouteSegRefreshMs > 0L && (nowElapsed - lastRouteSegRefreshMs) < 8_000L) {
                return;
            }
            lastRouteSegRefreshMs = nowElapsed;
            svc = serviceBinder;
            token = activeAuthToken;
            myToken = sessionToken;
        }
        WORKER.execute(() -> {
            try {
                int reqId = REQUEST_SEQ.incrementAndGet();
                String queryJson = AmapLinkProtocol.buildGuidanceQueryJson(
                    7, reqId, token, "carbridge-" + myToken);
                callStringTransact(svc, 2, queryJson);
            } catch (Throwable ignored) {}
        });
    }

    private static String readBoundedFdUtf8(ParcelFileDescriptor pfd) {
        if (pfd == null) return "";
        try (FileInputStream fis = new FileInputStream(pfd.getFileDescriptor())) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
            byte[] buf = new byte[8192];
            int total = 0;
            int n;
            while (total < MAX_FD_PAYLOAD_BYTES
                    && (n = fis.read(buf, 0, Math.min(buf.length, MAX_FD_PAYLOAD_BYTES - total))) > 0) {
                out.write(buf, 0, n);
                total += n;
            }
            return new String(out.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return "";
        }
    }
}
