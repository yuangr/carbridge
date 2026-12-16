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
import dev.carbridge.probe.domain.HeadunitProfileRegistry;

/**
 * Fetches and caches the remote {@code profiles/headunits.json} catalog over HTTPS so new
 * community headunit profiles can be delivered without waiting for a full APK release.
 */
public final class RemoteProfileUpdater {

    public static final class FetchResult {
        public final boolean ok;
        public final int profileCount;
        public final String message;

        public FetchResult(boolean ok, int profileCount, String message) {
            this.ok = ok;
            this.profileCount = profileCount;
            this.message = message != null ? message : "";
        }
    }

    public interface Callback {
        void onResult(FetchResult result);
    }

    private static final int TIMEOUT_MS = 5000;
    private static final int MAX_BYTES = 256 * 1024;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private RemoteProfileUpdater() {}

    /** Applies any previously cached remote headunit profiles JSON on app startup (offline-safe). */
    public static void loadCachedProfiles(Context ctx) {
        if (ctx == null) return;
        String cached = AppPreferences.loadRemoteHeadunitProfilesJson(ctx);
        if (!cached.isEmpty()) {
            HeadunitProfileRegistry.applyRemoteProfilesJson(cached);
        }
    }

    public static void fetchAndApplyAsync(Context ctx, Callback callback) {
        if (ctx == null || callback == null) return;
        final Context appCtx = ctx.getApplicationContext();
        Thread worker = new Thread(() -> {
            FetchResult res = fetchSync(appCtx);
            MAIN.post(() -> callback.onResult(res));
        }, "CarBridge-ProfileSync");
        worker.setDaemon(true);
        worker.start();
    }

    private static FetchResult fetchSync(Context appCtx) {
        HttpsURLConnection conn = null;
        try {
            URL url = new URL(HeadunitProfileRegistry.REMOTE_PROFILES_URL);
            conn = (HttpsURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(TIMEOUT_MS);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", "CarBridge/" + Version.NAME);

            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                return new FetchResult(false, HeadunitProfileRegistry.loadBuiltInProfiles().size(),
                    "无法获取最新车机档案（HTTP " + code + "）");
            }
            String json = readUtf8Bounded(conn.getInputStream());
            int count = HeadunitProfileRegistry.applyRemoteProfilesJson(json);
            if (count <= 0) {
                return new FetchResult(false, HeadunitProfileRegistry.loadBuiltInProfiles().size(),
                    "远端车机档案格式无效，已保留内置档案");
            }
            AppPreferences.saveRemoteHeadunitProfilesJson(appCtx, json);
            return new FetchResult(true, count, "已更新车机档案（共 " + count + " 套车型方案）");
        } catch (Throwable t) {
            return new FetchResult(false, HeadunitProfileRegistry.loadBuiltInProfiles().size(),
                "当前网络不可用，继续使用本地内置车机档案");
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Throwable ignored) {}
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
                int take = Math.min(n, MAX_BYTES - total);
                if (take > 0) {
                    out.write(buf, 0, take);
                    total += take;
                }
                if (total >= MAX_BYTES) break;
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
