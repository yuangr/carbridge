// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;

import javax.net.ssl.HttpsURLConnection;

import dev.carbridge.probe.Version;
import dev.carbridge.probe.domain.UpdateCheckerPolicy;

/**
 * Lightweight background GitHub Releases checker using pure Android/JDK {@link HttpsURLConnection}.
 * Fails silently when offline or connected to an internet-less car Wi-Fi during automatic checks.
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

    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int READ_TIMEOUT_MS = 5000;
    private static final int MAX_RESPONSE_BYTES = 256 * 1024;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static volatile boolean autoCheckAttemptedThisProcess = false;

    private GitHubReleaseUpdater() {}

    /**
     * Checks GitHub Releases once per app process on cold start (respecting cooldown & dismissed version),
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
                // Newer exists, but user previously chose "稍后" during auto-check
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
