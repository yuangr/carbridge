// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.HttpsURLConnection;

import dev.carbridge.probe.Version;
import dev.carbridge.probe.domain.UpdateCheckerPolicy;

/**
 * Lightweight background GitHub Releases checker &amp; in-app APK downloader using pure JDK/Android
 * {@link HttpsURLConnection}. Fails silently when offline during automatic startup checks.
 */
public final class GitHubReleaseUpdater {

    public enum Status {
        UPDATE_AVAILABLE,
        UP_TO_DATE,
        SKIPPED_COOLDOWN,
        FAILED
    }

    public static final class CheckResult {
        public final Status status;
        public final UpdateCheckerPolicy.ReleaseInfo release;
        public final String message;

        public CheckResult(Status status, UpdateCheckerPolicy.ReleaseInfo release, String message) {
            this.status = status;
            this.release = release;
            this.message = message == null ? "" : message;
        }
    }

    public interface Callback {
        void onResult(CheckResult result);
    }

    public interface DownloadCallback {
        void onProgress(long downloadedBytes, long totalBytes);
        void onCompleted(File apkFile);
        void onFailed(String message);
    }

    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int READ_TIMEOUT_MS = 5000;
    private static final int DOWNLOAD_READ_TIMEOUT_MS = 15000;
    private static final int MAX_RESPONSE_BYTES = 256 * 1024;
    private static final long MAX_APK_BYTES = 64L * 1024L * 1024L;
    private static final int MAX_REDIRECTS = 6;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final AtomicBoolean DOWNLOAD_IN_FLIGHT = new AtomicBoolean(false);

    private static volatile boolean autoCheckAttemptedThisProcess = false;

    private GitHubReleaseUpdater() {}

    /**
     * Checks GitHub Releases once per app process on cold start (respecting cooldown &amp; dismissed version),
     * or immediately when {@code manual == true}.
     */
    public static void checkAsync(Context ctx, boolean manual, Callback callback) {
        if (ctx == null || callback == null) return;
        final Context appCtx = ctx.getApplicationContext();

        if (!manual) {
            if (autoCheckAttemptedThisProcess) {
                return;
            }
            long now = System.currentTimeMillis();
            long lastOk = AppPreferences.loadLastUpdateCheckMs(appCtx);
            if (!UpdateCheckerPolicy.shouldRunAutoCheck(now, lastOk, false)) {
                return;
            }
            autoCheckAttemptedThisProcess = true;
        }

        Thread worker = new Thread(() -> {
            CheckResult result = performCheckSync(appCtx, manual);
            MAIN.post(() -> callback.onResult(result));
        }, "CarBridge-UpdateCheck");
        worker.setDaemon(true);
        worker.start();
    }

    /**
     * Downloads a release APK over HTTPS to {@link UpdateApkProvider#resolveUpdateApkFile(Context)}
     * with live progress reporting and cancellation support.
     */
    public static AtomicBoolean downloadApkAsync(
            Context ctx, String apkUrl, DownloadCallback callback) {
        AtomicBoolean cancelled = new AtomicBoolean(false);
        if (ctx == null || callback == null || apkUrl == null || !apkUrl.startsWith("https://")) {
            if (callback != null) {
                MAIN.post(() -> callback.onFailed("无效的更新包地址"));
            }
            return cancelled;
        }
        if (!DOWNLOAD_IN_FLIGHT.compareAndSet(false, true)) {
            MAIN.post(() -> callback.onFailed("已有更新包正在下载中"));
            return cancelled;
        }
        final Context appCtx = ctx.getApplicationContext();
        Thread worker = new Thread(() -> downloadApkSync(appCtx, apkUrl, cancelled, callback),
            "CarBridge-ApkDownload");
        worker.setDaemon(true);
        worker.start();
        return cancelled;
    }

    private static void downloadApkSync(
            Context appCtx, String startUrl, AtomicBoolean cancelled, DownloadCallback callback) {
        HttpsURLConnection conn = null;
        File finalFile = UpdateApkProvider.resolveUpdateApkFile(appCtx);
        File parentDir = finalFile.getParentFile();
        if (parentDir != null && !parentDir.exists()) {
            parentDir.mkdirs();
        }
        File tempFile = new File(parentDir, UpdateApkProvider.APK_FILE_NAME + ".part");
        File verifyFile = new File(parentDir, "carbridge-update.verify.apk");
        try {
            conn = openHttpsWithRedirects(startUrl);
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                MAIN.post(() -> callback.onFailed("下载失败（HTTP " + code + "）"));
                return;
            }
            long total = conn.getContentLengthLong();
            if (total > MAX_APK_BYTES) {
                MAIN.post(() -> callback.onFailed("安装包体积异常，已中止下载"));
                return;
            }
            long downloaded = 0L;
            long lastNotifyMs = 0L;
            byte[] first4 = new byte[4];
            int first4Count = 0;

            try (InputStream in = conn.getInputStream();
                 FileOutputStream out = new FileOutputStream(tempFile, false)) {
                byte[] buf = new byte[16 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (cancelled.get()) {
                        tempFile.delete();
                        return;
                    }
                    if (first4Count < 4) {
                        int take = Math.min(4 - first4Count, n);
                        System.arraycopy(buf, 0, first4, first4Count, take);
                        first4Count += take;
                    }
                    downloaded += n;
                    if (downloaded > MAX_APK_BYTES) {
                        tempFile.delete();
                        MAIN.post(() -> callback.onFailed("安装包超过安全大小上限"));
                        return;
                    }
                    out.write(buf, 0, n);
                    long now = System.currentTimeMillis();
                    if (now - lastNotifyMs >= 100L || (total > 0 && downloaded >= total)) {
                        lastNotifyMs = now;
                        final long dSnap = downloaded;
                        final long tSnap = total;
                        MAIN.post(() -> callback.onProgress(dSnap, tSnap));
                    }
                }
                out.flush();
            }

            if (cancelled.get()) {
                tempFile.delete();
                return;
            }
            // Verify ZIP/APK local file header magic (PK\x03\x04)
            if (first4Count < 4 || first4[0] != 0x50 || first4[1] != 0x4B
                    || first4[2] != 0x03 || first4[3] != 0x04 || downloaded < 16_384L) {
                tempFile.delete();
                MAIN.post(() -> callback.onFailed("下载内容不是有效的 APK 安装包，请改用浏览器下载"));
                return;
            }
            // Rename to a .apk suffix before PackageManager archive inspection for OEM compatibility.
            if (verifyFile.exists()) {
                verifyFile.delete();
            }
            if (!tempFile.renameTo(verifyFile)) {
                tempFile.delete();
                MAIN.post(() -> callback.onFailed("准备校验安装包失败，请检查存储空间"));
                return;
            }
            if (!hasMatchingSigningCertificate(appCtx, verifyFile)) {
                verifyFile.delete();
                MAIN.post(() -> callback.onFailed("安装包签名校验未通过，请改用浏览器下载"));
                return;
            }
            if (finalFile.exists()) {
                finalFile.delete();
            }
            if (!verifyFile.renameTo(finalFile)) {
                verifyFile.delete();
                MAIN.post(() -> callback.onFailed("保存安装包失败，请检查存储空间"));
                return;
            }
            MAIN.post(() -> callback.onCompleted(finalFile));
        } catch (Throwable t) {
            tempFile.delete();
            verifyFile.delete();
            if (!cancelled.get()) {
                MAIN.post(() -> callback.onFailed("下载中断，请检查网络后重试或改用浏览器下载"));
            }
        } finally {
            DOWNLOAD_IN_FLIGHT.set(false);
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Throwable ignored) {}
            }
        }
    }

    private static boolean hasMatchingSigningCertificate(Context appCtx, File apkFile) {
        if (appCtx == null || apkFile == null || !apkFile.isFile()) {
            return false;
        }
        try {
            PackageManager pm = appCtx.getPackageManager();
            if (pm == null) return false;
            PackageInfo selfInfo = getSigningPackageInfo(pm, appCtx.getPackageName());
            byte[] selfDigest = primarySignerSha256(selfInfo);
            if (selfDigest == null) {
                return false;
            }
            PackageInfo archiveInfo = getArchiveSigningPackageInfo(pm, apkFile.getAbsolutePath());
            if (archiveInfo == null || !appCtx.getPackageName().equals(archiveInfo.packageName)) {
                return false;
            }
            byte[] archiveDigest = primarySignerSha256(archiveInfo);
            return archiveDigest != null && Arrays.equals(selfDigest, archiveDigest);
        } catch (Throwable ignored) {
            return false;
        }
    }

    @SuppressWarnings("deprecation")
    private static PackageInfo getSigningPackageInfo(PackageManager pm, String pkg) throws Exception {
        if (Build.VERSION.SDK_INT >= 33) {
            return pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES));
        }
        return pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES);
    }

    @SuppressWarnings("deprecation")
    private static PackageInfo getArchiveSigningPackageInfo(PackageManager pm, String archivePath) {
        if (Build.VERSION.SDK_INT >= 33) {
            return pm.getPackageArchiveInfo(
                archivePath,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES));
        }
        return pm.getPackageArchiveInfo(archivePath, PackageManager.GET_SIGNING_CERTIFICATES);
    }

    private static byte[] primarySignerSha256(PackageInfo info) {
        if (info == null) return null;
        SigningInfo si = info.signingInfo;
        if (si == null || si.hasMultipleSigners()) return null;
        Signature[] signers = si.getApkContentsSigners();
        if (signers == null || signers.length == 0 || signers[0] == null) {
            return null;
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return md.digest(signers[0].toByteArray());
        } catch (Exception e) {
            return null;
        }
    }

    private static HttpsURLConnection openHttpsWithRedirects(String startUrl) throws Exception {
        URL url = new URL(startUrl);
        for (int hops = 0; hops < MAX_REDIRECTS; hops++) {
            if (!"https".equalsIgnoreCase(url.getProtocol())
                    || !UpdateCheckerPolicy.isTrustedDownloadHost(url.getHost())) {
                throw new SecurityException("Untrusted APK download URL");
            }
            HttpsURLConnection conn = (HttpsURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(DOWNLOAD_READ_TIMEOUT_MS);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("User-Agent", "CarBridge/" + Version.NAME);
            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_PERM
                    || code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_SEE_OTHER
                    || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.trim().isEmpty()) {
                    throw new IllegalStateException("Empty redirect location");
                }
                url = new URL(url, loc.trim());
                continue;
            }
            return conn;
        }
        throw new IllegalStateException("Too many redirects");
    }

    private static CheckResult performCheckSync(Context appCtx, boolean manual) {
        HttpsURLConnection conn = null;
        try {
            URL url = new URL(UpdateCheckerPolicy.LATEST_RELEASE_API_URL);
            conn = (HttpsURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("Accept", "application/vnd.github+json");
            conn.setRequestProperty("User-Agent", "CarBridge/" + Version.NAME);

            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                return new CheckResult(Status.FAILED, null, "无法获取版本信息（HTTP " + code + "）");
            }

            String json = readUtf8Bounded(conn.getInputStream());
            UpdateCheckerPolicy.ReleaseInfo info = UpdateCheckerPolicy.parseLatestReleaseJson(json);
            if (info == null) {
                return new CheckResult(Status.FAILED, null, "版本数据格式异常，请稍后重试");
            }

            AppPreferences.saveLastUpdateCheckMs(appCtx, System.currentTimeMillis());
            String dismissed = AppPreferences.loadDismissedUpdateVersion(appCtx);
            if (UpdateCheckerPolicy.shouldPromptUpdate(info.version, Version.NAME, dismissed, manual)) {
                return new CheckResult(Status.UPDATE_AVAILABLE, info, "发现新版本 v" + info.version);
            }
            if (UpdateCheckerPolicy.isNewerVersion(info.version, Version.NAME)) {
                return new CheckResult(Status.SKIPPED_COOLDOWN, info, "已有新版本 v" + info.version);
            }
            return new CheckResult(Status.UP_TO_DATE, info, "当前已是最新版本 (v" + Version.NAME + ")");
        } catch (Throwable t) {
            return new CheckResult(Status.FAILED, null, "当前网络不可用，无法检查更新");
        } finally {
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Throwable ignored) {}
            }
        }
    }

    private static String readUtf8Bounded(InputStream in) throws Exception {
        if (in == null) return "";
        try (InputStream stream = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int total = 0;
            int n;
            while ((n = stream.read(buf)) > 0) {
                int take = Math.min(n, MAX_RESPONSE_BYTES - total);
                if (take > 0) {
                    out.write(buf, 0, take);
                    total += take;
                }
                if (total >= MAX_RESPONSE_BYTES) {
                    break;
                }
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
