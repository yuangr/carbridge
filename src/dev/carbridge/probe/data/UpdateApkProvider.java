// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * Pure Android SDK read-only {@link ContentProvider} (zero AndroidX FileProvider dependency)
 * dedicated exclusively to serving the verified in-app downloaded update APK to the Android
 * PackageInstaller via {@code FLAG_GRANT_READ_URI_PERMISSION}.
 */
public final class UpdateApkProvider extends ContentProvider {

    public static final String AUTHORITY = "dev.carbridge.probe.updateprovider";
    public static final String APK_FILE_NAME = "carbridge-update.apk";
    public static final String APK_MIME_TYPE = "application/vnd.android.package-archive";
    private static final String UPDATES_DIR = "updates";

    public static File resolveUpdateApkFile(Context ctx) {
        File dir = new File(ctx.getApplicationContext().getCacheDir(), UPDATES_DIR);
        return new File(dir, APK_FILE_NAME);
    }

    public static Uri buildUpdateApkUri() {
        return new Uri.Builder()
            .scheme("content")
            .authority(AUTHORITY)
            .appendPath(APK_FILE_NAME)
            .build();
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public String getType(Uri uri) {
        return isAllowedApkUri(uri) ? APK_MIME_TYPE : null;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        if (!isAllowedApkUri(uri) || getContext() == null) {
            return null;
        }
        File file = resolveUpdateApkFile(getContext());
        if (!file.isFile()) {
            return null;
        }
        String[] cols = (projection != null && projection.length > 0)
            ? projection
            : new String[] { OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE };
        MatrixCursor cursor = new MatrixCursor(cols, 1);
        Object[] row = new Object[cols.length];
        for (int i = 0; i < cols.length; i++) {
            if (OpenableColumns.DISPLAY_NAME.equals(cols[i])) {
                row[i] = APK_FILE_NAME;
            } else if (OpenableColumns.SIZE.equals(cols[i])) {
                row[i] = file.length();
            }
        }
        cursor.addRow(row);
        return cursor;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!isAllowedApkUri(uri) || getContext() == null) {
            throw new FileNotFoundException("Unsupported update URI");
        }
        if (mode != null && !"r".equals(mode)) {
            throw new SecurityException("Read-only update provider");
        }
        File file = resolveUpdateApkFile(getContext());
        if (!file.isFile() || !file.canRead()) {
            throw new FileNotFoundException("Update APK not found");
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("Read-only provider");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("Read-only provider");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("Read-only provider");
    }

    private static boolean isAllowedApkUri(Uri uri) {
        if (uri == null || !AUTHORITY.equals(uri.getAuthority())) {
            return false;
        }
        String path = uri.getPath();
        return ("/" + APK_FILE_NAME).equals(path);
    }
}
