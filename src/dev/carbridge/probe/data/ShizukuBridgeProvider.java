// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Process;

import dev.carbridge.probe.domain.IpcSecurityPolicy;
import moe.shizuku.api.BinderContainer;

/**
 * Receives privileged Binders both from Shizuku Manager ({@code sendBinder}) and from our own
 * UID 2000 {@link CarDisplayDaemon} ({@code registerDisplayDaemon}). Protected in the manifest by
 * {@code android.permission.INTERACT_ACROSS_USERS_FULL} so only the system, ADB shell, Shizuku, or
 * this app itself can invoke it.
 */
public final class ShizukuBridgeProvider extends ContentProvider {

    private static final String METHOD_SEND_BINDER = "sendBinder";
    private static final String EXTRA_BINDER = "moe.shizuku.privileged.api.intent.extra.BINDER";
    private static final Binder APP_TOKEN = new Binder();

    @Override
    public boolean onCreate() {
        if (getContext() != null) {
            CarDisplayController.init(getContext());
        }
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        if (extras == null) {
            return null;
        }
        extras.setClassLoader(BinderContainer.class.getClassLoader());
        Bundle reply = new Bundle();

        int callingUid = Binder.getCallingUid();
        int selfUid = Process.myUid();
        if (METHOD_SEND_BINDER.equals(method)) {
            int shizukuUid = resolveShizukuUid(getContext());
            if (!IpcSecurityPolicy.isAllowedProviderCallerUid(callingUid, selfUid, shizukuUid, true)) {
                throw new SecurityException("Unauthorized sendBinder caller uid=" + callingUid);
            }
            BinderContainer container = extras.getParcelable(EXTRA_BINDER);
            if (container != null && container.binder != null && getContext() != null) {
                ShizukuClient.onBinderReceived(container.binder, getContext().getPackageName());
            }
            return reply;
        }

        if (CarDisplayProtocol.METHOD_REGISTER_DISPLAY_DAEMON.equals(method)) {
            if (!IpcSecurityPolicy.isAllowedProviderCallerUid(callingUid, selfUid, -1, false)) {
                throw new SecurityException("Unauthorized daemon registration caller uid=" + callingUid);
            }
            String providedToken = extras.getString(CarDisplayProtocol.EXTRA_REG_TOKEN);
            if (!CarDisplayController.validateDaemonRegistrationToken(providedToken)) {
                throw new SecurityException("Invalid daemon registration token");
            }
            IBinder daemonBinder = extras.getBinder(CarDisplayProtocol.EXTRA_DAEMON_BINDER);
            if (daemonBinder != null) {
                CarDisplayController.onDaemonBinderReceived(daemonBinder);
                reply.putBinder(CarDisplayProtocol.EXTRA_APP_TOKEN, APP_TOKEN);
            }
            return reply;
        }

        return reply;
    }

    private static int resolveShizukuUid(Context ctx) {
        if (ctx == null) return -1;
        try {
            PackageManager pm = ctx.getPackageManager();
            return pm != null ? pm.getPackageUid(ShizukuClient.SHIZUKU_MANAGER_PACKAGE, 0) : -1;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
