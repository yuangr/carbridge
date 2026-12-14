// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.Manifest;
import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * On-device Step 1 feasibility probe for replacing external Shizuku with built-in self-healing
 * Wireless ADB activation on Android 11–17 devices (including Samsung One UI):
 * <ol>
 *   <li>Verifies granting &amp; persistence of {@code WRITE_SECURE_SETTINGS}.</li>
 *   <li>Verifies writing {@code Settings.Global.adb_wifi_enabled = 1} programmatically.</li>
 *   <li>Verifies mDNS {@code _adb-tls-connect._tcp} port advertisement over active Wi-Fi
 *       (home Wi-Fi or BMW {@code LocalOnly} hotspot) and safely restores prior state.</li>
 * </ol>
 */
public final class WirelessAdbProbe {

    private static final String SERVICE_TYPE_ADB_TLS = "_adb-tls-connect._tcp";

    public static final class ProbeResult {
        public final String deviceSummary;
        public final boolean daemonConnected;
        public final boolean hadWriteSecureBefore;
        public final boolean grantedNow;
        public final boolean hasWriteSecureAfter;
        public final int adbEnabled;
        public final int adbWifiBefore;
        public final boolean adbWifiWriteOk;
        public final String adbWifiWriteError;
        public final int adbWifiAfter;
        public final boolean restoredToBefore;
        public final String wifiSummary;
        public final String wlan0Ip;
        public final List<String> discoveredEndpoints;
        public final String reportText;

        ProbeResult(
                String deviceSummary,
                boolean daemonConnected,
                boolean hadWriteSecureBefore,
                boolean grantedNow,
                boolean hasWriteSecureAfter,
                int adbEnabled,
                int adbWifiBefore,
                boolean adbWifiWriteOk,
                String adbWifiWriteError,
                int adbWifiAfter,
                boolean restoredToBefore,
                String wifiSummary,
                String wlan0Ip,
                List<String> discoveredEndpoints,
                String reportText) {
            this.deviceSummary = deviceSummary;
            this.daemonConnected = daemonConnected;
            this.hadWriteSecureBefore = hadWriteSecureBefore;
            this.grantedNow = grantedNow;
            this.hasWriteSecureAfter = hasWriteSecureAfter;
            this.adbEnabled = adbEnabled;
            this.adbWifiBefore = adbWifiBefore;
            this.adbWifiWriteOk = adbWifiWriteOk;
            this.adbWifiWriteError = adbWifiWriteError;
            this.adbWifiAfter = adbWifiAfter;
            this.restoredToBefore = restoredToBefore;
            this.wifiSummary = wifiSummary;
            this.wlan0Ip = wlan0Ip;
            this.discoveredEndpoints = Collections.unmodifiableList(new ArrayList<>(discoveredEndpoints));
            this.reportText = reportText;
        }
    }

    private WirelessAdbProbe() {}

    public static void runAsync(Context context, Consumer<ProbeResult> onComplete) {
        final Context appCtx = context.getApplicationContext();
        final Handler main = new Handler(Looper.getMainLooper());
        Thread t = new Thread(() -> {
            ProbeResult res = runBlocking(appCtx);
            if (onComplete != null) {
                main.post(() -> onComplete.accept(res));
            }
        }, "CarBridge-WirelessAdb-Probe");
        t.setDaemon(true);
        t.start();
    }

    private static ProbeResult runBlocking(Context ctx) {
        String deviceSummary = Build.MANUFACTURER + " " + Build.MODEL
            + " (Android " + Build.VERSION.RELEASE + " / SDK " + Build.VERSION.SDK_INT + ")";
        boolean daemonConnected = CarDisplayController.isDaemonConnected();
        boolean hadBefore = ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS)
            == PackageManager.PERMISSION_GRANTED;
        boolean grantedNow = false;
        if (!hadBefore && daemonConnected) {
            grantedNow = CarDisplayController.grantWriteSecureSettings();
        }
        boolean hasAfter = ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS)
            == PackageManager.PERMISSION_GRANTED;

        String wifiSummary = inspectWifiSummary(ctx);
        String wlan0Ip = resolveWlan0Ipv4();

        ContentResolver cr = ctx.getContentResolver();
        int adbEnabled = readGlobalInt(cr, Settings.Global.ADB_ENABLED);
        int adbWifiBefore = readGlobalInt(cr, "adb_wifi_enabled");
        boolean writeOk = false;
        String writeErr = "none";
        int adbWifiAfter = adbWifiBefore;
        boolean restored = false;
        List<String> endpoints = new ArrayList<>();

        try {
            try {
                writeOk = Settings.Global.putInt(cr, "adb_wifi_enabled", 1);
                if (!writeOk) {
                    writeErr = "putInt returned false";
                }
            } catch (Throwable t) {
                writeOk = false;
                writeErr = t.getClass().getSimpleName() + ": " + t.getMessage();
            }

            try {
                Thread.sleep(900L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            adbWifiAfter = readGlobalInt(cr, "adb_wifi_enabled");
            endpoints = discoverAdbTlsEndpoints(ctx, 4000L);
        } finally {
            if (adbWifiBefore == 0 && writeOk) {
                try {
                    restored = Settings.Global.putInt(cr, "adb_wifi_enabled", 0);
                } catch (Throwable ignored) {}
            }
        }

        String verdict;
        if (hasAfter && writeOk && adbWifiAfter == 1 && !endpoints.isEmpty()) {
            verdict = "✅ 完全可行：代码可自动开启无线调试，且已发现本机 ADB 端口";
        } else if (hasAfter && writeOk && adbWifiAfter == 1) {
            verdict = "⚠️ 权限可行但未扫到端口：可能未连 Wi-Fi、或热点未触发 adbd 广播，请确认 Wi-Fi 并对比开启前";
        } else if (hadBefore || daemonConnected) {
            verdict = "❌ 写入 adb_wifi_enabled 受系统策略拦截（重启后需手动点一次无线调试磁贴）";
        } else {
            verdict = "⚠️ 守护进程未激活且无 WRITE_SECURE_SETTINGS：请先激活一次 Shizuku 后再点检测以授予永久权限";
        }

        StringBuilder sb = new StringBuilder();
        sb.append("设备：").append(deviceSummary).append('\n');
        sb.append("守护进程：").append(daemonConnected ? "已连接 (UID " + CarDisplayController.getDaemonUid() + ")" : "未连接").append('\n');
        sb.append("WRITE_SECURE_SETTINGS：")
            .append(hasAfter ? "已持有" : "未持有")
            .append(grantedNow ? "（本次自动授予，重启不丢失）" : (hadBefore ? "（已持久化保留）" : ""))
            .append('\n');
        sb.append("Wi-Fi 状态：").append(wifiSummary).append(" | wlan0=").append(wlan0Ip).append('\n');
        sb.append("全局 adb_enabled=").append(adbEnabled)
            .append(" | adb_wifi_enabled：前=").append(adbWifiBefore)
            .append(" → 写入=").append(writeOk ? "成功" : ("失败(" + writeErr + ")"))
            .append(" → 后=").append(adbWifiAfter)
            .append(restored ? "（已自动还原 0）" : "").append('\n');
        sb.append("mDNS 发现 (_adb-tls-connect._tcp)：")
            .append(endpoints.isEmpty() ? "未发现" : String.join(", ", endpoints)).append('\n');
        sb.append("\n结论：").append(verdict);

        return new ProbeResult(
            deviceSummary, daemonConnected, hadBefore, grantedNow, hasAfter,
            adbEnabled, adbWifiBefore, writeOk, writeErr, adbWifiAfter, restored,
            wifiSummary, wlan0Ip, endpoints, sb.toString());
    }

    private static int readGlobalInt(ContentResolver cr, String key) {
        try {
            return Settings.Global.getInt(cr, key, -1);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static String inspectWifiSummary(Context ctx) {
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return "ConnectivityManager=null";
            Network[] nets = cm.getAllNetworks();
            List<String> wifiTags = new ArrayList<>();
            for (Network n : nets) {
                NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                if (nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    boolean hasInet = nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
                    boolean validated = nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                    wifiTags.add(hasInet ? (validated ? "常规WiFi(有网)" : "常规WiFi(无校验)") : "专用WiFi(无外网/LocalOnly)");
                }
            }
            return wifiTags.isEmpty() ? "无Wi-Fi连接" : String.join(" + ", wifiTags);
        } catch (Throwable t) {
            return "读取失败(" + t.getClass().getSimpleName() + ")";
        }
    }

    private static String resolveWlan0Ipv4() {
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                String name = nif.getName();
                if (name == null || !name.startsWith("wlan") || !nif.isUp()) continue;
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        return name + ":" + addr.getHostAddress();
                    }
                }
            }
        } catch (Throwable ignored) {}
        return "none";
    }

    @SuppressWarnings("deprecation")
    private static List<String> discoverAdbTlsEndpoints(Context ctx, long windowMs) {
        List<String> results = new ArrayList<>();
        NsdManager nsd = (NsdManager) ctx.getSystemService(Context.NSD_SERVICE);
        if (nsd == null) return results;

        BlockingQueue<NsdServiceInfo> queue = new LinkedBlockingQueue<>();
        NsdManager.DiscoveryListener discoveryListener = new NsdManager.DiscoveryListener() {
            @Override public void onStartDiscoveryFailed(String serviceType, int errorCode) {}
            @Override public void onStopDiscoveryFailed(String serviceType, int errorCode) {}
            @Override public void onDiscoveryStarted(String regType) {}
            @Override public void onDiscoveryStopped(String serviceType) {}
            @Override
            public void onServiceFound(NsdServiceInfo serviceInfo) {
                if (serviceInfo != null) {
                    queue.offer(serviceInfo);
                }
            }
            @Override public void onServiceLost(NsdServiceInfo serviceInfo) {}
        };

        try {
            nsd.discoverServices(SERVICE_TYPE_ADB_TLS, NsdManager.PROTOCOL_DNS_SD, discoveryListener);
            long deadlineMs = System.currentTimeMillis() + windowMs;
            int resolvedCount = 0;
            while (System.currentTimeMillis() < deadlineMs && resolvedCount < 3) {
                long remaining = Math.max(50L, deadlineMs - System.currentTimeMillis());
                NsdServiceInfo candidate = queue.poll(Math.min(250L, remaining), TimeUnit.MILLISECONDS);
                if (candidate == null) continue;

                final CountDownLatch resolveLatch = new CountDownLatch(1);
                final String[] resolvedTag = { null };
                try {
                    nsd.resolveService(candidate, new NsdManager.ResolveListener() {
                        @Override
                        public void onResolveFailed(NsdServiceInfo info, int errorCode) {
                            resolvedTag[0] = info.getServiceName() + "(resolveErr=" + errorCode + ")";
                            resolveLatch.countDown();
                        }

                        @Override
                        public void onServiceResolved(NsdServiceInfo info) {
                            InetAddress host = info.getHost();
                            String hostStr = (host != null && host.getHostAddress() != null)
                                ? host.getHostAddress() : "unknown";
                            resolvedTag[0] = String.format(Locale.US, "%s:%d", hostStr, info.getPort());
                            resolveLatch.countDown();
                        }
                    });
                    resolveLatch.await(1500L, TimeUnit.MILLISECONDS);
                    if (resolvedTag[0] != null && !results.contains(resolvedTag[0])) {
                        results.add(resolvedTag[0]);
                        resolvedCount++;
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            results.add("scanErr=" + t.getClass().getSimpleName());
        } finally {
            try {
                nsd.stopServiceDiscovery(discoveryListener);
            } catch (Throwable ignored) {}
        }
        return results;
    }
}
