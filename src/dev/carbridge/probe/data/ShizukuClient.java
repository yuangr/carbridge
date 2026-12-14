// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;

import java.util.concurrent.CopyOnWriteArrayList;

import dev.carbridge.probe.domain.IpcSecurityPolicy;

/**
 * Zero-dependency raw-Binder client compatible with Shizuku Server API v11-v13.
 */
public final class ShizukuClient {

    public interface Listener {
        void onShizukuStateChanged();
    }

    public static final String SHIZUKU_MANAGER_PACKAGE = "moe.shizuku.privileged.api";

    private static final String SHIZUKU_SERVICE_DESC = "moe.shizuku.server.IShizukuService";
    private static final String SHIZUKU_APP_DESC = "moe.shizuku.server.IShizukuApplication";

    private static final int TX_GET_UID = IBinder.FIRST_CALL_TRANSACTION + 3;
    private static final int TX_NEW_PROCESS = IBinder.FIRST_CALL_TRANSACTION + 7;
    private static final int TX_REQUEST_PERMISSION = IBinder.FIRST_CALL_TRANSACTION + 14;
    private static final int TX_CHECK_SELF_PERMISSION = IBinder.FIRST_CALL_TRANSACTION + 15;
    private static final int TX_ATTACH_APPLICATION_V13 = IBinder.FIRST_CALL_TRANSACTION + 17;
    private static final int TX_ATTACH_APPLICATION_V11 = IBinder.FIRST_CALL_TRANSACTION + 13;

    private static final int APP_TX_BIND_APPLICATION = IBinder.FIRST_CALL_TRANSACTION + 1;
    private static final int APP_TX_DISPATCH_PERMISSION_RESULT = IBinder.FIRST_CALL_TRANSACTION + 2;

    private static final String KEY_ATTACH_API_VERSION = "shizuku:attach-api-version";
    private static final String KEY_ATTACH_PACKAGE_NAME = "shizuku:attach-package-name";
    private static final String KEY_REPLY_UID = "shizuku:attach-reply-uid";
    private static final String KEY_REPLY_VERSION = "shizuku:attach-reply-version";
    private static final String KEY_REPLY_GRANTED = "shizuku:attach-reply-permission-granted";
    private static final String KEY_PERM_ALLOWED = "shizuku:request-permission-reply-allowed";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<>();

    private static volatile IBinder serviceBinder;
    private static volatile int serverUid = -1;
    private static volatile int serverVersion = -1;
    private static volatile boolean permissionGranted;
    private static volatile boolean binderAttached;
    @SuppressWarnings("unused")
    private static volatile IBinder heldDaemonProcessBinder;

    private static final Binder SHIZUKU_APPLICATION_STUB = new Binder() {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            if (code == INTERFACE_TRANSACTION) {
                if (reply != null) reply.writeString(SHIZUKU_APP_DESC);
                return true;
            }
            if (code == APP_TX_BIND_APPLICATION) {
                data.enforceInterface(SHIZUKU_APP_DESC);
                Bundle b = data.readInt() != 0 ? Bundle.CREATOR.createFromParcel(data) : null;
                if (b != null) {
                    serverUid = b.getInt(KEY_REPLY_UID, -1);
                    serverVersion = b.getInt(KEY_REPLY_VERSION, -1);
                    permissionGranted = b.getBoolean(KEY_REPLY_GRANTED, false);
                }
                binderAttached = true;
                notifyListeners();
                return true;
            }
            if (code == APP_TX_DISPATCH_PERMISSION_RESULT) {
                data.enforceInterface(SHIZUKU_APP_DESC);
                data.readInt(); // requestCode
                Bundle b = data.readInt() != 0 ? Bundle.CREATOR.createFromParcel(data) : null;
                boolean allowed = b != null && b.getBoolean(KEY_PERM_ALLOWED, false);
                permissionGranted = allowed;
                notifyListeners();
                return true;
            }
            try {
                return super.onTransact(code, data, reply, flags);
            } catch (Throwable t) {
                return false;
            }
        }
    };

    private static final IBinder.DeathRecipient DEATH_RECIPIENT = () -> {
        serviceBinder = null;
        binderAttached = false;
        permissionGranted = false;
        serverUid = -1;
        serverVersion = -1;
        heldDaemonProcessBinder = null;
        notifyListeners();
    };

    private ShizukuClient() {}

    public static void addListener(Listener l) {
        if (l != null) LISTENERS.addIfAbsent(l);
    }

    public static void removeListener(Listener l) {
        if (l != null) LISTENERS.remove(l);
    }

    public static boolean isShizukuInstalled(Context ctx) {
        if (ctx == null) return false;
        try {
            PackageManager pm = ctx.getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(SHIZUKU_MANAGER_PACKAGE, 0);
            return ai != null;
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean isBinderAlive() {
        IBinder b = serviceBinder;
        return b != null && b.pingBinder();
    }

    public static boolean isPermissionGranted() {
        return isBinderAlive() && permissionGranted;
    }

    public static int getServerUid() {
        return serverUid;
    }

    public static int getServerVersion() {
        return serverVersion;
    }

    public static synchronized void onBinderReceived(IBinder binder, String packageName) {
        if (binder == serviceBinder) return;
        if (serviceBinder != null) {
            try { serviceBinder.unlinkToDeath(DEATH_RECIPIENT, 0); } catch (Throwable ignored) {}
        }
        serviceBinder = binder;
        binderAttached = false;
        permissionGranted = false;
        serverUid = -1;
        serverVersion = -1;
        if (binder == null || !binder.pingBinder()) {
            serviceBinder = null;
            notifyListeners();
            return;
        }
        try {
            binder.linkToDeath(DEATH_RECIPIENT, 0);
        } catch (Throwable ignored) {}
        attachApplication(binder, packageName);
        notifyListeners();
    }

    private static void attachApplication(IBinder binder, String packageName) {
        if (binder == null) return;
        String pkg = (packageName != null && !packageName.isEmpty()) ? packageName : "dev.carbridge.probe";
        // Try Shizuku v13 attachApplication first
        try {
            Bundle args = new Bundle();
            args.putInt(KEY_ATTACH_API_VERSION, 13);
            args.putString(KEY_ATTACH_PACKAGE_NAME, pkg);
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(SHIZUKU_SERVICE_DESC);
                data.writeStrongBinder(SHIZUKU_APPLICATION_STUB);
                data.writeInt(1);
                args.writeToParcel(data, 0);
                boolean ok = binder.transact(TX_ATTACH_APPLICATION_V13, data, reply, 0);
                reply.readException();
                if (ok) {
                    binderAttached = true;
                    refreshStateFallback(binder);
                    return;
                }
            } finally {
                reply.recycle();
                data.recycle();
            }
        } catch (Throwable ignored) {}

        // Fallback to Shizuku v11 attachApplication
        try {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(SHIZUKU_SERVICE_DESC);
                data.writeStrongBinder(SHIZUKU_APPLICATION_STUB);
                data.writeString(pkg);
                boolean ok = binder.transact(TX_ATTACH_APPLICATION_V11, data, reply, 0);
                reply.readException();
                if (ok) {
                    binderAttached = true;
                    refreshStateFallback(binder);
                }
            } finally {
                reply.recycle();
                data.recycle();
            }
        } catch (Throwable ignored) {}
    }

    private static void refreshStateFallback(IBinder binder) {
        if (!permissionGranted) {
            permissionGranted = queryPermission(binder);
        }
        if (serverUid < 0 && permissionGranted) {
            serverUid = queryUid(binder);
        }
    }

    public static boolean checkSelfPermission() {
        IBinder b = serviceBinder;
        if (b == null || !b.pingBinder()) return false;
        permissionGranted = queryPermission(b);
        return permissionGranted;
    }

    private static boolean queryPermission(IBinder binder) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(SHIZUKU_SERVICE_DESC);
            binder.transact(TX_CHECK_SELF_PERMISSION, data, reply, 0);
            reply.readException();
            return reply.readInt() != 0;
        } catch (Throwable t) {
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static int queryUid(IBinder binder) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(SHIZUKU_SERVICE_DESC);
            binder.transact(TX_GET_UID, data, reply, 0);
            reply.readException();
            return reply.readInt();
        } catch (Throwable t) {
            return -1;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    public static boolean requestPermission(int requestCode) {
        IBinder b = serviceBinder;
        if (b == null || !b.pingBinder()) return false;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(SHIZUKU_SERVICE_DESC);
            data.writeInt(requestCode);
            b.transact(TX_REQUEST_PERMISSION, data, reply, 0);
            reply.readException();
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** Spawns {@link CarDisplayDaemon} inside Shizuku's UID 2000 process via {@code newProcess}. */
    public static boolean spawnCarDisplayDaemon(Context ctx) {
        IBinder b = serviceBinder;
        if (ctx == null || b == null || !b.pingBinder() || !checkSelfPermission()) {
            return false;
        }
        String apkPath;
        try {
            apkPath = ctx.getPackageCodePath();
        } catch (Throwable t) {
            return false;
        }
        if (apkPath == null || apkPath.isEmpty()) return false;

        String regToken = CarDisplayController.issueDaemonRegistrationToken();
        String[] cmd = new String[] {
            "/system/bin/app_process",
            "-Djava.class.path=" + apkPath,
            "/",
            CarDisplayDaemon.class.getName(),
            CarDisplayProtocol.AUTHORITY,
            IpcSecurityPolicy.ARG_TOKEN_PREFIX + regToken
        };
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(SHIZUKU_SERVICE_DESC);
            data.writeStringArray(cmd);
            data.writeStringArray(null);
            data.writeString("/");
            b.transact(TX_NEW_PROCESS, data, reply, 0);
            reply.readException();
            IBinder proc = reply.readStrongBinder();
            heldDaemonProcessBinder = proc;
            return proc != null;
        } catch (Throwable t) {
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static void notifyListeners() {
        MAIN.post(() -> {
            for (Listener l : LISTENERS) {
                try {
                    l.onShizukuStateChanged();
                } catch (Throwable ignored) {}
            }
        });
    }
}
