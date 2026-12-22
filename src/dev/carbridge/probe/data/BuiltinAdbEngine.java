// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.ssl.SSLSockets;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.lang.reflect.Method;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSocket;

import dev.carbridge.probe.MainActivity;
import dev.carbridge.probe.domain.AdbPairingParser;
import dev.carbridge.probe.domain.AdbProtocol;
import dev.carbridge.probe.domain.AdbSpake2;
import dev.carbridge.probe.domain.DaemonRecoveryPolicy;

/**
 * Self-contained Wireless ADB Pairing + Auto-Activation engine replacing external Shizuku.
 *
 * <ul>
 *   <li>One-time pairing: discovers {@code _adb-tls-pairing._tcp}, completes TLS 1.3 + RFC 5705
 *       {@code adb-label\0} export + Curve25519 SPAKE2 + AES-128-GCM {@code PeerInfo} exchange,
 *       then spawns {@link CarDisplayDaemon} and self-grants {@code WRITE_SECURE_SETTINGS}.</li>
 *   <li>Zero-tap reboot recovery: when paired &amp; holding {@code WRITE_SECURE_SETTINGS}, toggles
 *       {@code adb_wifi_enabled = 1} briefly, resolves local {@code _adb-tls-connect._tcp}, connects
 *       via mTLS ({@code A_STLS}), spawns {@link CarDisplayDaemon} detached in UID 2000, and safely
 *       restores {@code adb_wifi_enabled = 0} immediately afterwards.</li>
 * </ul>
 */
public final class BuiltinAdbEngine {

    public interface StateListener {
        void onBuiltinAdbStateChanged(String message);
    }

    public static final class Endpoint {
        public final String host;
        public final int port;

        Endpoint(String host, int port) {
            this.host = host;
            this.port = port;
        }

        @Override public String toString() {
            return host + ":" + port;
        }
    }

    public static final class Result {
        public final boolean success;
        public final boolean needsPairing;
        public final boolean needsWifi;
        public final boolean daemonConnected;
        public final String message;

        Result(boolean success, boolean needsPairing, boolean needsWifi, boolean daemonConnected, String message) {
            this.success = success;
            this.needsPairing = needsPairing;
            this.needsWifi = needsWifi;
            this.daemonConnected = daemonConnected;
            this.message = message;
        }
    }

    public static final String PAIRING_CHANNEL_ID = "carbridge_adb_pairing";
    public static final int PAIRING_NOTIF_ID = 4309;
    public static final String REMOTE_INPUT_KEY = "key_pairing_code";

    private static final String SERVICE_PAIRING = "_adb-tls-pairing._tcp";
    private static final String SERVICE_CONNECT = "_adb-tls-connect._tcp";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "CarBridge-BuiltinAdb");
        t.setDaemon(true);
        return t;
    });
    private static final CopyOnWriteArrayList<StateListener> LISTENERS = new CopyOnWriteArrayList<>();
    private static final Object ACTIVATE_LOCK = new Object();

    private static volatile boolean activating = false;
    private static volatile boolean priorRestoreKilledDaemon = false;
    private static volatile long lastAutoAttemptMs = 0L;
    private static volatile NsdManager.DiscoveryListener activePairWatchListener;
    private static final CopyOnWriteArrayList<Object> ACTIVE_PAIR_INFO_CALLBACKS = new CopyOnWriteArrayList<>();
    private static final Executor NSD_CALLBACK_EXEC = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "CarBridge-NsdCb");
        t.setDaemon(true);
        return t;
    });
    private static volatile Endpoint lastDiscoveredPairingEndpoint;

    private BuiltinAdbEngine() {}

    public static void addListener(StateListener l) {
        if (l != null) LISTENERS.addIfAbsent(l);
    }

    public static void removeListener(StateListener l) {
        if (l != null) LISTENERS.remove(l);
    }

    public static boolean isPaired(Context ctx) {
        return BuiltinAdbKeyStore.isPaired(ctx);
    }

    public static boolean isActivating() {
        return activating;
    }

    public static boolean hasWriteSecureSettings(Context ctx) {
        if (ctx == null) return false;
        return ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS)
            == PackageManager.PERMISSION_GRANTED;
    }

    public static Endpoint getLastDiscoveredPairingEndpoint() {
        return lastDiscoveredPairingEndpoint;
    }

    // --- Interactive Notification Helper for 1-Tap Pairing without Leaving Android Settings ---

    public static void startPairingAssistant(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        lastDiscoveredPairingEndpoint = null;
        CarPlayAccessibilityService.armPairingAutoRead(90_000L);
        if (!AdbPairingService.start(app)) {
            boolean autoRead = CarPlayAccessibilityService.isServiceEnabled();
            showPairingNotification(app,
                "CarBridge 无线配对助手已就绪",
                autoRead
                    ? "打开「无线调试 → 使用配对码配对」将尝试自动读取配对码；亦可直接下拉通知输入 6 位码（端口自动捕获）"
                    : "进入「无线调试 → 使用配对码配对」后，下拉本通知输入 6 位数字即可（端口自动捕获，无需手动填端口）",
                true);
            startPairingWatcher(app);
        }
    }

    public static void stopPairingAssistant(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        CarPlayAccessibilityService.disarmPairingAutoRead();
        stopPairingWatcher(app);
        AdbPairingService.stop(app);
        cancelPairingNotification(app);
    }

    /** Called by {@link CarPlayAccessibilityService} when a pairing code is auto-detected from Settings UI. */
    public static void submitAutoReadPairing(Context ctx, AdbPairingParser.ParsedPairing parsed) {
        if (ctx == null || parsed == null || parsed.code.isEmpty()) return;
        final Context app = ctx.getApplicationContext();
        String epLabel = parsed.hasEndpoint() ? (" :" + parsed.port) : "（自动匹配端口）";
        showPairingNotification(app,
            "已自动识别配对码" + epLabel,
            "正在后台完成无线调试配对并自动激活虚拟屏引擎...",
            false);
        pairAsync(app, parsed.code, parsed.host, parsed.port, res -> {
            if (res.success && res.daemonConnected) {
                AdbPairingService.stop(app);
                showPairingNotification(app,
                    "CarBridge 虚拟屏引擎已配对并激活",
                    res.message,
                    false);
            } else if (res.success) {
                AdbPairingService.stop(app);
                showPairingNotification(app,
                    "无线调试配对成功",
                    res.message,
                    false);
            } else {
                // Fall back gracefully to manual 6-digit RemoteInput while keeping port watcher alive
                CarPlayAccessibilityService.armPairingAutoRead(30_000L);
                showPairingNotification(app,
                    "自动配对未完成，可直接在通知栏输入 6 位码重试",
                    res.message,
                    true);
            }
            android.widget.Toast.makeText(app, res.message, android.widget.Toast.LENGTH_LONG).show();
        });
    }

    static Notification buildPairingNotification(Context ctx, String title, String text, boolean withInput) {
        if (ctx == null) return null;
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                ensurePairingChannel(ctx, nm);
            }
            int iconRes = ctx.getResources().getIdentifier("ic_stat_carbridge", "drawable", ctx.getPackageName());
            Intent openIntent = new Intent(ctx, MainActivity.class);
            openIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent openPi = PendingIntent.getActivity(
                ctx, 1, openIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            Notification.Builder b = new Notification.Builder(ctx, PAIRING_CHANNEL_ID)
                .setSmallIcon(iconRes != 0 ? iconRes : android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(openPi)
                .setOnlyAlertOnce(true)
                .setOngoing(withInput)
                .setAutoCancel(!withInput);

            if (withInput) {
                RemoteInput ri = new RemoteInput.Builder(REMOTE_INPUT_KEY)
                    .setLabel("仅需输入 6 位配对码")
                    .build();
                Intent submitIntent = new Intent(ctx, AdbPairingReceiver.class);
                submitIntent.setAction(AdbPairingReceiver.ACTION_SUBMIT_CODE);
                PendingIntent submitPi = PendingIntent.getBroadcast(
                    ctx, 10, submitIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
                Notification.Action inputAction = new Notification.Action.Builder(
                    null, "输入 6 位配对码", submitPi)
                    .addRemoteInput(ri)
                    .setAllowGeneratedReplies(false)
                    .build();
                b.addAction(inputAction);

                Intent cancelIntent = new Intent(ctx, AdbPairingReceiver.class);
                cancelIntent.setAction(AdbPairingReceiver.ACTION_CANCEL_PAIRING);
                PendingIntent cancelPi = PendingIntent.getBroadcast(
                    ctx, 11, cancelIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                b.addAction(new Notification.Action.Builder(null, "取消", cancelPi).build());
            }
            return b.build();
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static void showPairingNotification(Context ctx, String title, String text, boolean withInput) {
        if (ctx == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 33
                    && ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
                return;
            }
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            Notification n = buildPairingNotification(ctx, title, text, withInput);
            if (n != null) {
                nm.notify(PAIRING_NOTIF_ID, n);
            }
        } catch (Throwable ignored) {}
    }

    public static void cancelPairingNotification(Context ctx) {
        if (ctx == null) return;
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(PAIRING_NOTIF_ID);
        } catch (Throwable ignored) {}
    }

    private static void ensurePairingChannel(Context ctx, NotificationManager nm) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationChannel ch = new NotificationChannel(
            PAIRING_CHANNEL_ID, "无线调试配对助手", NotificationManager.IMPORTANCE_HIGH);
        ch.setDescription("在系统开发者选项内直接通过通知栏输入 6 位配对码完成 CarBridge 授权");
        nm.createNotificationChannel(ch);
    }

    static void startPairingWatcherIfNeeded(Context ctx) {
        if (activePairWatchListener != null) return;
        startPairingWatcher(ctx);
    }

    static void startPairingWatcher(Context ctx) {
        stopPairingWatcher(ctx);
        if (ctx == null) return;
        try {
            NsdManager nsd = (NsdManager) ctx.getSystemService(Context.NSD_SERVICE);
            if (nsd == null) return;
            NsdManager.DiscoveryListener dl = new NsdManager.DiscoveryListener() {
                @Override public void onStartDiscoveryFailed(String t, int err) {}
                @Override public void onStopDiscoveryFailed(String t, int err) {}
                @Override public void onDiscoveryStarted(String regType) {}
                @Override public void onDiscoveryStopped(String serviceType) {}
                @Override public void onServiceLost(NsdServiceInfo info) {}
                @Override
                @SuppressWarnings("deprecation")
                public void onServiceFound(NsdServiceInfo info) {
                    if (info == null) return;
                    if (Build.VERSION.SDK_INT >= 34) {
                        try {
                            NsdManager.ServiceInfoCallback cb = new NsdManager.ServiceInfoCallback() {
                                @Override public void onServiceInfoCallbackRegistrationFailed(int err) {}
                                @Override public void onServiceLost() {}
                                @Override public void onServiceInfoCallbackUnregistered() {}
                                @Override
                                public void onServiceUpdated(NsdServiceInfo resolved) {
                                    onPairingEndpointResolved(ctx, filterLocalEndpoint(ctx, resolved));
                                }
                            };
                            ACTIVE_PAIR_INFO_CALLBACKS.add(cb);
                            nsd.registerServiceInfoCallback(info, NSD_CALLBACK_EXEC, cb);
                            return;
                        } catch (Throwable ignored) {}
                    }
                    try {
                        nsd.resolveService(info, new NsdManager.ResolveListener() {
                            @Override public void onResolveFailed(NsdServiceInfo si, int err) {}
                            @Override public void onServiceResolved(NsdServiceInfo resolved) {
                                onPairingEndpointResolved(ctx, filterLocalEndpoint(ctx, resolved));
                            }
                        });
                    } catch (Throwable ignored) {}
                }
            };
            activePairWatchListener = dl;
            nsd.discoverServices(SERVICE_PAIRING, NsdManager.PROTOCOL_DNS_SD, dl);
        } catch (Throwable ignored) {}
    }

    private static void onPairingEndpointResolved(Context ctx, Endpoint ep) {
        if (ep == null) return;
        Endpoint prev = lastDiscoveredPairingEndpoint;
        lastDiscoveredPairingEndpoint = ep;
        if (prev == null || prev.port != ep.port || !prev.host.equals(ep.host)) {
            showPairingNotification(ctx,
                "已自动捕获配对端口 :" + ep.port,
                "端口已就绪！点击下方「输入 6 位配对码」填入屏幕上的 6 位数字即可（无需输端口）",
                true);
            notifyListeners("已自动捕获配对端口 " + ep);
        }
    }

    public static void stopPairingWatcher(Context ctx) {
        NsdManager.DiscoveryListener dl = activePairWatchListener;
        activePairWatchListener = null;
        if (ctx != null) {
            try {
                NsdManager nsd = (NsdManager) ctx.getSystemService(Context.NSD_SERVICE);
                if (nsd != null) {
                    if (Build.VERSION.SDK_INT >= 34) {
                        for (Object cb : ACTIVE_PAIR_INFO_CALLBACKS) {
                            try {
                                nsd.unregisterServiceInfoCallback((NsdManager.ServiceInfoCallback) cb);
                            } catch (Throwable ignored) {}
                        }
                    }
                    ACTIVE_PAIR_INFO_CALLBACKS.clear();
                    if (dl != null) {
                        nsd.stopServiceDiscovery(dl);
                    }
                }
            } catch (Throwable ignored) {
                ACTIVE_PAIR_INFO_CALLBACKS.clear();
            }
        } else {
            ACTIVE_PAIR_INFO_CALLBACKS.clear();
        }
    }

    // --- One-Time Pairing Execution ---

    public static void pairAsync(
            Context ctx, String codeInput, String optionalHost, int optionalPort, Consumer<Result> onComplete) {
        if (ctx == null) return;
        final Context app = ctx.getApplicationContext();
        EXEC.execute(() -> {
            Result res = pairBlocking(app, codeInput, optionalHost, optionalPort);
            CarDisplayController.notifyExternalStateChanged();
            notifyListeners(res.message);
            if (onComplete != null) {
                MAIN.post(() -> onComplete.accept(res));
            }
        });
    }

    public static Result pairBlocking(Context ctx, String codeInput, String optionalHost, int optionalPort) {
        AdbPairingParser.ParsedPairing parsed = AdbPairingParser.parseUserInput(codeInput);
        if (parsed == null) {
            return new Result(false, true, false, CarDisplayController.isDaemonConnected(),
                "配对码格式有误，请输入 6 位纯数字");
        }
        String cleanCode = parsed.code;
        String host = parsed.hasEndpoint() ? parsed.host : (optionalHost == null ? "" : optionalHost.trim());
        int port = parsed.hasEndpoint() ? parsed.port : optionalPort;

        if (!WifiEndpointManager.inspectWifi(ctx).isConnected) {
            return new Result(false, true, true, CarDisplayController.isDaemonConnected(),
                "请先连接 Wi-Fi（家中 Wi-Fi 或宝马车机热点均可，无需外网），再配对无线调试");
        }

        BuiltinAdbKeyStore store;
        try {
            store = BuiltinAdbKeyStore.getInstance(ctx);
        } catch (Exception e) {
            return new Result(false, true, false, false,
                "密钥初始化失败：" + e.getClass().getSimpleName());
        }

        List<Endpoint> tried = new ArrayList<>();
        Throwable lastPairErr = null;
        Endpoint pairedTarget = null;

        // Fast path: if explicit host:port or live mDNS-captured endpoint is available, try immediately (0ms wait)
        Endpoint immediate = (!host.isEmpty() && port > 0)
            ? new Endpoint(host, port)
            : lastDiscoveredPairingEndpoint;
        if (immediate != null) {
            tried.add(immediate);
            try {
                executePairingExchange(immediate.host, immediate.port, cleanCode, store);
                BuiltinAdbKeyStore.setPaired(ctx, true);
                pairedTarget = immediate;
            } catch (Throwable t) {
                lastPairErr = t;
            }
        }

        // Fresh mDNS fallback if no immediate endpoint or immediate connection failed (not wrong code)
        if (pairedTarget == null && (lastPairErr == null || !isAuthOrCodeError(lastPairErr))
                && (host.isEmpty() || port <= 0)) {
            List<Endpoint> eps = discoverLocalEndpoints(ctx, SERVICE_PAIRING, 3800L);
            for (Endpoint target : eps) {
                if (containsEndpoint(tried, target)) continue;
                tried.add(target);
                try {
                    executePairingExchange(target.host, target.port, cleanCode, store);
                    BuiltinAdbKeyStore.setPaired(ctx, true);
                    pairedTarget = target;
                    break;
                } catch (Throwable t) {
                    lastPairErr = t;
                    if (isAuthOrCodeError(t)) {
                        break;
                    }
                }
            }
        }

        if (tried.isEmpty()) {
            return new Result(false, true, false, CarDisplayController.isDaemonConnected(),
                "未发现本机配对端口：请保持【使用配对码配对】弹窗打开，或点手动输入端口重试");
        }
        if (pairedTarget == null) {
            Endpoint first = tried.get(0);
            String hint = (lastPairErr != null && isAuthOrCodeError(lastPairErr))
                ? "配对码错误或配对弹窗已关闭，请重新打开【使用配对码配对】并核对 6 位数字"
                : ("无线配对失败 (" + first + ")：" + (lastPairErr != null ? safeErr(lastPairErr) : "连接超时"));
            BuiltinAdbKeyStore.setLastStatusNote(ctx, hint);
            return new Result(false, true, false, CarDisplayController.isDaemonConnected(), hint);
        }

        stopPairingWatcher(ctx);
        CarPlayAccessibilityService.disarmPairingAutoRead();
        AdbPairingService.stop(ctx);

        // Immediately spawn CarDisplayDaemon and auto-grant all permissions + BT MAC!
        Result act = autoActivateDaemonBlocking(ctx, true);
        if (act.daemonConnected) {
            if (CarDisplayController.supportsOneClickGrant() && !hasWriteSecureSettings(ctx)) {
                CarDisplayController.grantAllAppPermissionsAndDetectMacBlocking(ctx);
            }
            CarDisplayController.notifyExternalStateChanged();
            String msg = "配对并激活成功 (UID " + CarDisplayController.getDaemonUid() + ")！"
                + (hasWriteSecureSettings(ctx)
                    ? "已取得永久自启权限并自动补齐常用权限，后续重启手机无需再次配对。"
                    : "守护进程已启动。");
            BuiltinAdbKeyStore.setLastStatusNote(ctx, msg);
            return new Result(true, false, false, true, msg);
        }
        String partialMsg = "无线配对已成功写入系统信任，但立即启动引擎未完成：" + act.message;
        BuiltinAdbKeyStore.setLastStatusNote(ctx, partialMsg);
        return new Result(true, false, act.needsWifi, false, partialMsg);
    }

    private static void executePairingExchange(
            String host, int port, String pin, BuiltinAdbKeyStore store) throws Exception {
        try (Socket raw = new Socket()) {
            raw.connect(new InetSocketAddress(host, port), 5000);
            raw.setSoTimeout(8000);
            raw.setTcpNoDelay(true);

            SSLSocket ssl = (SSLSocket) store.getSslContext().getSocketFactory()
                .createSocket(raw, host, port, true);
            ssl.setSoTimeout(8000);
            ssl.startHandshake();

            byte[] keyMaterial = exportAdbKeyingMaterial(ssl);
            byte[] pinBytes = pin.getBytes(StandardCharsets.UTF_8);
            byte[] spakePassword = new byte[pinBytes.length + keyMaterial.length];
            System.arraycopy(pinBytes, 0, spakePassword, 0, pinBytes.length);
            System.arraycopy(keyMaterial, 0, spakePassword, pinBytes.length, keyMaterial.length);

            DataInputStream in = new DataInputStream(ssl.getInputStream());
            DataOutputStream out = new DataOutputStream(ssl.getOutputStream());

            AdbSpake2.PairingAuth auth = AdbSpake2.PairingAuth.createClient(spakePassword);
            try {
                // 1. Exchange SPAKE2 public points
                byte[] ourSpake = auth.getMessage();
                writePairingPacket(out, AdbProtocol.PAIR_TYPE_SPAKE2, ourSpake);

                AdbProtocol.PairingHeader peerSpakeHdr = readPairingHeader(in);
                if (peerSpakeHdr.type != AdbProtocol.PAIR_TYPE_SPAKE2) {
                    throw new IOException("Expected SPAKE2 packet, got type=" + peerSpakeHdr.type);
                }
                byte[] peerSpake = new byte[peerSpakeHdr.payloadSize];
                in.readFully(peerSpake);
                if (!auth.initCipher(peerSpake)) {
                    throw new IOException("SPAKE2 cipher init failed");
                }

                // 2. Exchange AES-128-GCM encrypted PeerInfo (our 524B+name RSA public key)
                byte[] plainPeerInfo = AdbProtocol.encodePeerInfo(
                    AdbProtocol.PEER_INFO_ADB_RSA_PUB_KEY, store.getEncodedAdbUserPubKey());
                byte[] encPeerInfo = auth.encrypt(plainPeerInfo);
                writePairingPacket(out, AdbProtocol.PAIR_TYPE_PEER_INFO, encPeerInfo);

                AdbProtocol.PairingHeader peerInfoHdr = readPairingHeader(in);
                if (peerInfoHdr.type != AdbProtocol.PAIR_TYPE_PEER_INFO) {
                    throw new IOException("Expected PeerInfo packet, got type=" + peerInfoHdr.type);
                }
                byte[] peerEncInfo = new byte[peerInfoHdr.payloadSize];
                in.readFully(peerEncInfo);
                byte[] decrypted = auth.decrypt(peerEncInfo);
                AdbProtocol.decodePeerInfoType(decrypted);
            } finally {
                auth.destroy();
            }
        }
    }

    private static byte[] exportAdbKeyingMaterial(SSLSocket ssl) throws Exception {
        try {
            if (SSLSockets.isSupportedSocket(ssl)) {
                byte[] km = SSLSockets.exportKeyingMaterial(
                    ssl, AdbProtocol.EXPORTED_KEY_LABEL, null, AdbProtocol.EXPORTED_KEY_SIZE);
                if (km != null && km.length == AdbProtocol.EXPORTED_KEY_SIZE) {
                    return km;
                }
            }
        } catch (Throwable ignored) {}

        // Fallback reflection for custom ROM Conscrypt variants
        try {
            Class<?> conscryptCls = Class.forName("com.android.org.conscrypt.Conscrypt");
            Method m = conscryptCls.getMethod("exportKeyingMaterial",
                SSLSocket.class, String.class, byte[].class, int.class);
            byte[] km = (byte[]) m.invoke(null, ssl, AdbProtocol.EXPORTED_KEY_LABEL, null, AdbProtocol.EXPORTED_KEY_SIZE);
            if (km != null && km.length == AdbProtocol.EXPORTED_KEY_SIZE) {
                return km;
            }
        } catch (Throwable t) {
            throw new IOException("exportKeyingMaterial unavailable: " + safeErr(t), t);
        }
        throw new IOException("exportKeyingMaterial returned empty keying material");
    }

    private static void writePairingPacket(DataOutputStream out, byte type, byte[] payload) throws IOException {
        out.write(AdbProtocol.encodePairingHeader(type, payload.length));
        out.write(payload);
        out.flush();
    }

    private static AdbProtocol.PairingHeader readPairingHeader(DataInputStream in) throws IOException {
        byte[] hdr = new byte[AdbProtocol.PAIR_HEADER_SIZE];
        in.readFully(hdr);
        return AdbProtocol.decodePairingHeader(hdr);
    }

    // --- Zero-Tap Daemon Auto-Activation ---

    /** Silently triggers auto-activation if paired, daemon offline or outdated, and Wi-Fi connected. */
    public static void maybeAutoActivateInBackground(Context ctx, boolean force) {
        boolean needUpgrade = CarDisplayController.isDaemonProtocolOutdated()
            && !CarDisplayController.isVirtualDisplaySessionMounted();
        if (ctx == null || (CarDisplayController.isDaemonConnected() && !needUpgrade) || activating) return;
        if (!isPaired(ctx)) return;
        long now = System.currentTimeMillis();
        if (!force && (now - lastAutoAttemptMs) < 12_000L) return;
        if (!WifiEndpointManager.inspectWifi(ctx).isConnected) return;
        if (!hasWriteSecureSettings(ctx) && !isAdbWifiCurrentlyOn(ctx)) return;
        lastAutoAttemptMs = now;
        autoActivateDaemonAsync(ctx, false, null);
    }

    public static void autoActivateDaemonAsync(Context ctx, boolean userTriggered, Consumer<Result> onComplete) {
        if (ctx == null) return;
        final Context app = ctx.getApplicationContext();
        EXEC.execute(() -> {
            Result res = autoActivateDaemonBlocking(app, userTriggered);
            CarDisplayController.notifyExternalStateChanged();
            notifyListeners(res.message);
            if (onComplete != null) {
                MAIN.post(() -> onComplete.accept(res));
            }
        });
    }

    public static Result autoActivateDaemonBlocking(Context ctx, boolean userTriggered) {
        synchronized (ACTIVATE_LOCK) {
            boolean needUpgrade = CarDisplayController.isDaemonProtocolOutdated()
                && !CarDisplayController.isVirtualDisplaySessionMounted();
            if (CarDisplayController.isDaemonConnected() && !needUpgrade) {
                CarDisplayController.grantWriteSecureSettingsIfNeeded(ctx);
                CarDisplayController.autoDetectBtMacIfNeeded(ctx);
                return new Result(true, false, false, true,
                    "独立虚拟屏引擎已就绪 (UID " + CarDisplayController.getDaemonUid() + ")");
            }

            if (!isPaired(ctx)) {
                return new Result(false, true, false, false, "尚未完成一次性无线调试配对");
            }
            if (!WifiEndpointManager.inspectWifi(ctx).isConnected) {
                return new Result(false, false, true, false,
                    "当前未连接 Wi-Fi（连接家用或车机 Wi-Fi 后即可自动激活）");
            }

            ContentResolver cr = ctx.getContentResolver();
            boolean hasSecure = hasWriteSecureSettings(ctx);
            boolean wasAdbWifiOn = isAdbWifiCurrentlyOn(ctx);
            boolean usbAdbOn = isUsbAdbEnabled(ctx);
            boolean toggledAdbWifiOn = false;

            activating = true;
            try {
                if (!wasAdbWifiOn) {
                    if (!hasSecure) {
                        return new Result(false, false, false, false,
                            "无线调试未开启且暂未获得 WRITE_SECURE_SETTINGS，请手动开启一次无线调试后激活");
                    }
                    boolean ok = Settings.Global.putInt(cr, "adb_wifi_enabled", 1);
                    if (!ok || !isAdbWifiCurrentlyOn(ctx)) {
                        return new Result(false, false, false, false,
                            "系统拒绝代码开启无线调试，请手动点一次系统设置中的「无线调试」开关");
                    }
                    toggledAdbWifiOn = true;
                    sleepQuiet(400L);
                }

                List<Endpoint> endpoints = discoverLocalEndpoints(ctx, SERVICE_CONNECT, 4200L);
                if (endpoints.isEmpty() && toggledAdbWifiOn) {
                    sleepQuiet(500L);
                    endpoints = discoverLocalEndpoints(ctx, SERVICE_CONNECT, 2500L);
                }
                if (endpoints.isEmpty()) {
                    return new Result(false, false, false, false,
                        "已开启无线调试但未发现本机 ADB 端口（请确认 Wi-Fi 稳定并重试）");
                }

                if (needUpgrade && CarDisplayController.shutdownDaemon()) {
                    sleepQuiet(150L);
                }

                BuiltinAdbKeyStore store = BuiltinAdbKeyStore.getInstance(ctx);
                Throwable lastErr = null;
                String lastShellDiag = "";
                boolean authRejected = false;
                for (Endpoint ep : endpoints) {
                    try {
                        String diag = spawnDaemonOverAdb(ctx, ep.host, ep.port, store);
                        if (diag != null && !diag.isEmpty()) {
                            lastShellDiag = diag;
                        }
                        boolean connected = waitForDaemonBinder(4500L);
                        if (connected) {
                            CarDisplayController.grantWriteSecureSettingsIfNeeded(ctx);
                            // Only restore adb_wifi_enabled=0 when safe (USB ADB enabled and prior
                            // restore didn't kill adbd's daemon cgroup).
                            boolean shouldRestoreOff = DaemonRecoveryPolicy.shouldRestoreAdbWifiOff(
                                toggledAdbWifiOn, usbAdbOn, priorRestoreKilledDaemon);
                            if (shouldRestoreOff) {
                                try { Settings.Global.putInt(cr, "adb_wifi_enabled", 0); } catch (Throwable ignored) {}
                                toggledAdbWifiOn = false;
                                sleepQuiet(250L);
                                if (!CarDisplayController.isDaemonConnected()) {
                                    priorRestoreKilledDaemon = true;
                                    try {
                                        Settings.Global.putInt(cr, "adb_wifi_enabled", 1);
                                        sleepQuiet(400L);
                                        List<Endpoint> retryEps = discoverLocalEndpoints(ctx, SERVICE_CONNECT, 3000L);
                                        for (Endpoint rep : retryEps) {
                                            try {
                                                spawnDaemonOverAdb(ctx, rep.host, rep.port, store);
                                                if (waitForDaemonBinder(4500L)) {
                                                    CarDisplayController.grantWriteSecureSettingsIfNeeded(ctx);
                                                    break;
                                                }
                                            } catch (Throwable ignored) {}
                                        }
                                    } catch (Throwable ignored) {}
                                }
                            } else if (toggledAdbWifiOn) {
                                toggledAdbWifiOn = false;
                            }
                            if (CarDisplayController.isDaemonConnected()) {
                                if (CarDisplayController.supportsOneClickGrant()
                                        && (userTriggered
                                            || !hasWriteSecureSettings(ctx)
                                            || dev.carbridge.probe.data.AppPreferences.loadControllerBtMac(ctx).trim().isEmpty())) {
                                    CarDisplayController.grantAllAppPermissionsAndDetectMacBlocking(ctx);
                                }
                                String okMsg = "独立虚拟屏引擎已自动激活 (UID " + CarDisplayController.getDaemonUid() + ")";
                                BuiltinAdbKeyStore.setLastStatusNote(ctx, okMsg);
                                return new Result(true, false, false, true, okMsg);
                            }
                            lastErr = new IOException("守护进程启动后随无线调试关闭而退出");
                        }
                    } catch (Throwable t) {
                        lastErr = t;
                        if (isTlsAuthRejected(t)) {
                            authRejected = true;
                        }
                    }
                }

                if (authRejected) {
                    // Only clear pairing flag if peer definitively rejected our TLS cert during mTLS
                    BuiltinAdbKeyStore.setPaired(ctx, false);
                    String msg = "系统已移除已配对设备信任，请重新用 6 位配对码配对一次";
                    BuiltinAdbKeyStore.setLastStatusNote(ctx, msg);
                    return new Result(false, true, false, false, msg);
                }

                String detail = lastErr != null
                    ? safeErr(lastErr)
                    : (lastShellDiag.isEmpty() ? "守护进程未回连 Binder" : ("守护进程未回连 (" + lastShellDiag + ")"));
                String errMsg = "自动激活未完成：" + detail;
                BuiltinAdbKeyStore.setLastStatusNote(ctx, errMsg);
                return new Result(false, false, false, false, errMsg);
            } catch (Throwable t) {
                String errMsg = "自动激活异常：" + safeErr(t);
                BuiltinAdbKeyStore.setLastStatusNote(ctx, errMsg);
                return new Result(false, false, false, false, errMsg);
            } finally {
                if (toggledAdbWifiOn) {
                    try {
                        Settings.Global.putInt(cr, "adb_wifi_enabled", 0);
                    } catch (Throwable ignored) {}
                }
                activating = false;
            }
        }
    }

    private static String spawnDaemonOverAdb(
            Context ctx, String host, int port, BuiltinAdbKeyStore store) throws Exception {
        String apkPath = ctx.getPackageCodePath();
        if (apkPath == null || apkPath.isEmpty()) {
            throw new IOException("packageCodePath empty");
        }
        String shellCmd = AdbPairingParser.buildDetachedDaemonShellCmd(
            apkPath, CarDisplayDaemon.class.getName(), CarDisplayProtocol.AUTHORITY, ctx.getPackageName());

        StringBuilder shellOut = new StringBuilder();
        try (Socket raw = new Socket()) {
            raw.connect(new InetSocketAddress(host, port), 3500);
            raw.setSoTimeout(7000);
            raw.setTcpNoDelay(true);

            DataInputStream in = new DataInputStream(raw.getInputStream());
            DataOutputStream out = new DataOutputStream(raw.getOutputStream());

            writeAdbMessage(out, new AdbProtocol.AdbMessage(
                AdbProtocol.A_CNXN, AdbProtocol.A_VERSION_SKIP_CHECKSUM, AdbProtocol.A_MAXDATA, "host::"));

            boolean checkSum = true;
            AdbProtocol.AdbMessage msg = AdbProtocol.AdbMessage.readFrom(in, AdbProtocol.A_MAXDATA);
            if (msg.command == AdbProtocol.A_STLS) {
                writeAdbMessage(out, new AdbProtocol.AdbMessage(
                    AdbProtocol.A_STLS, AdbProtocol.A_STLS_VERSION, 0, (byte[]) null));

                SSLSocket tls = (SSLSocket) store.getSslContext().getSocketFactory()
                    .createSocket(raw, host, port, true);
                tls.setSoTimeout(7000);
                tls.startHandshake();

                in = new DataInputStream(tls.getInputStream());
                out = new DataOutputStream(tls.getOutputStream());
                try {
                    msg = AdbProtocol.AdbMessage.readFrom(in, AdbProtocol.A_MAXDATA);
                } catch (EOFException eof) {
                    throw new SSLHandshakeException("ADB TLS peer closed before A_CNXN");
                }
            } else if (msg.command == AdbProtocol.A_AUTH && msg.arg0 == AdbProtocol.ADB_AUTH_TOKEN) {
                byte[] sig = AdbProtocol.adbAuthSignToken(store.getPrivateKey(), msg.data);
                writeAdbMessage(out, new AdbProtocol.AdbMessage(
                    AdbProtocol.A_AUTH, AdbProtocol.ADB_AUTH_SIGNATURE, 0, sig));
                msg = AdbProtocol.AdbMessage.readFrom(in, AdbProtocol.A_MAXDATA);
                if (msg.command != AdbProtocol.A_CNXN) {
                    writeAdbMessage(out, new AdbProtocol.AdbMessage(
                        AdbProtocol.A_AUTH, AdbProtocol.ADB_AUTH_RSAPUBLICKEY, 0, store.getEncodedAdbUserPubKey()));
                    msg = AdbProtocol.AdbMessage.readFrom(in, AdbProtocol.A_MAXDATA);
                }
            }

            if (msg.command != AdbProtocol.A_CNXN) {
                throw new IOException("Expected A_CNXN, got 0x" + Integer.toHexString(msg.command));
            }
            checkSum = (msg.arg0 == AdbProtocol.A_VERSION_MIN);
            int maxData = msg.arg1 > 0 ? msg.arg1 : AdbProtocol.A_MAXDATA;

            final int localId = 1;
            writeAdbMessage(out, new AdbProtocol.AdbMessage(
                AdbProtocol.A_OPEN, localId, 0, "shell:" + shellCmd));

            AdbProtocol.AdbMessage openResp = AdbProtocol.AdbMessage.readFrom(in, maxData);
            if (openResp.command == AdbProtocol.A_OKAY) {
                int remoteId = openResp.arg0;
                while (true) {
                    AdbProtocol.AdbMessage streamMsg;
                    try {
                        streamMsg = AdbProtocol.AdbMessage.readFrom(in, maxData);
                    } catch (EOFException eof) {
                        break;
                    }
                    if (!streamMsg.isValid(checkSum)) continue;
                    if (streamMsg.command == AdbProtocol.A_WRTE) {
                        if (streamMsg.data != null && streamMsg.data.length > 0 && shellOut.length() < 300) {
                            String chunk = new String(streamMsg.data, StandardCharsets.UTF_8);
                            int remain = 300 - shellOut.length();
                            shellOut.append(chunk.length() <= remain ? chunk : chunk.substring(0, remain));
                        }
                        writeAdbMessage(out, new AdbProtocol.AdbMessage(
                            AdbProtocol.A_OKAY, localId, remoteId, (byte[]) null));
                    } else if (streamMsg.command == AdbProtocol.A_CLSE) {
                        writeAdbMessage(out, new AdbProtocol.AdbMessage(
                            AdbProtocol.A_CLSE, localId, remoteId, (byte[]) null));
                        break;
                    }
                }
            } else if (openResp.command == AdbProtocol.A_CLSE) {
                writeAdbMessage(out, new AdbProtocol.AdbMessage(
                    AdbProtocol.A_CLSE, localId, openResp.arg0, (byte[]) null));
            } else {
                throw new IOException("Expected A_OKAY on shell OPEN, got 0x" + Integer.toHexString(openResp.command));
            }
        }
        return shellOut.toString().replace('\r', ' ').replace('\n', ' ').trim();
    }

    private static void writeAdbMessage(DataOutputStream out, AdbProtocol.AdbMessage msg) throws IOException {
        out.write(msg.toBytes());
        out.flush();
    }

    private static boolean waitForDaemonBinder(long maxWaitMs) {
        long deadline = System.currentTimeMillis() + maxWaitMs;
        while (System.currentTimeMillis() < deadline) {
            if (CarDisplayController.isDaemonConnected() && !CarDisplayController.isDaemonProtocolOutdated()) {
                return true;
            }
            sleepQuiet(100L);
        }
        return CarDisplayController.isDaemonConnected();
    }

    // --- Local mDNS Discovery Filtered to This Phone's IP Addresses ---

    @SuppressWarnings("deprecation")
    private static List<Endpoint> discoverLocalEndpoints(Context ctx, String serviceType, long windowMs) {
        NsdManager nsd = (NsdManager) ctx.getSystemService(Context.NSD_SERVICE);
        if (nsd == null) return Collections.emptyList();

        Set<String> localIps = collectLocalIpSet();
        String preferredIpv4 = WifiEndpointManager.inspectWifi(ctx).localIp;
        List<Endpoint> matched = new ArrayList<>();
        BlockingQueue<NsdServiceInfo> queue = new LinkedBlockingQueue<>();
        AtomicBoolean discoveryStarted = new AtomicBoolean(false);

        NsdManager.DiscoveryListener listener = new NsdManager.DiscoveryListener() {
            @Override public void onStartDiscoveryFailed(String t, int err) {}
            @Override public void onStopDiscoveryFailed(String t, int err) {}
            @Override public void onDiscoveryStarted(String regType) { discoveryStarted.set(true); }
            @Override public void onDiscoveryStopped(String serviceType) {}
            @Override public void onServiceLost(NsdServiceInfo serviceInfo) {}
            @Override public void onServiceFound(NsdServiceInfo serviceInfo) {
                if (serviceInfo != null) queue.offer(serviceInfo);
            }
        };

        try {
            nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener);
            long deadline = System.currentTimeMillis() + windowMs;
            while (System.currentTimeMillis() < deadline && matched.size() < 4) {
                long rem = Math.max(40L, deadline - System.currentTimeMillis());
                NsdServiceInfo found = queue.poll(Math.min(250L, rem), TimeUnit.MILLISECONDS);
                if (found == null) continue;

                Endpoint ep = resolveServiceEndpoint(nsd, found, localIps, preferredIpv4);
                if (ep != null && !containsEndpoint(matched, ep)) {
                    matched.add(ep);
                    if (matched.size() == 1) {
                        long grace = Math.min(250L, Math.max(0L, deadline - System.currentTimeMillis()));
                        deadline = Math.min(deadline, System.currentTimeMillis() + grace);
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            try {
                if (discoveryStarted.get()) {
                    nsd.stopServiceDiscovery(listener);
                }
            } catch (Throwable ignored) {}
        }
        return matched;
    }

    @SuppressWarnings("deprecation")
    private static Endpoint resolveServiceEndpoint(
            NsdManager nsd, NsdServiceInfo found, Set<String> localIps, String preferredIpv4) {
        final CountDownLatch latch = new CountDownLatch(1);
        final Endpoint[] resolvedHolder = new Endpoint[1];

        if (Build.VERSION.SDK_INT >= 34) {
            NsdManager.ServiceInfoCallback cb = new NsdManager.ServiceInfoCallback() {
                @Override public void onServiceInfoCallbackRegistrationFailed(int err) {
                    latch.countDown();
                }
                @Override public void onServiceLost() {}
                @Override public void onServiceInfoCallbackUnregistered() {}
                @Override
                public void onServiceUpdated(NsdServiceInfo si) {
                    Endpoint ep = filterLocalEndpoint(localIps, preferredIpv4, si);
                    if (ep != null) {
                        resolvedHolder[0] = ep;
                        latch.countDown();
                    }
                }
            };
            try {
                nsd.registerServiceInfoCallback(found, NSD_CALLBACK_EXEC, cb);
                latch.await(1500L, TimeUnit.MILLISECONDS);
            } catch (Throwable ignored) {
            } finally {
                try {
                    nsd.unregisterServiceInfoCallback(cb);
                } catch (Throwable ignored) {}
            }
            return resolvedHolder[0];
        }

        try {
            nsd.resolveService(found, new NsdManager.ResolveListener() {
                @Override public void onResolveFailed(NsdServiceInfo si, int err) {
                    latch.countDown();
                }
                @Override public void onServiceResolved(NsdServiceInfo si) {
                    resolvedHolder[0] = filterLocalEndpoint(localIps, preferredIpv4, si);
                    latch.countDown();
                }
            });
            latch.await(1500L, TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {}
        return resolvedHolder[0];
    }

    private static Endpoint filterLocalEndpoint(Context ctx, NsdServiceInfo info) {
        String prefV4 = ctx != null ? WifiEndpointManager.inspectWifi(ctx).localIp : "";
        return filterLocalEndpoint(collectLocalIpSet(), prefV4, info);
    }

    @SuppressWarnings("deprecation")
    private static Endpoint filterLocalEndpoint(Set<String> localIps, String preferredIpv4, NsdServiceInfo info) {
        if (info == null) return null;
        int port = info.getPort();
        if (port <= 0) return null;

        List<InetAddress> addrs = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                List<InetAddress> multi = info.getHostAddresses();
                if (multi != null) addrs.addAll(multi);
            } catch (Throwable ignored) {}
        }
        if (addrs.isEmpty()) {
            InetAddress legacy = info.getHost();
            if (legacy != null) addrs.add(legacy);
        }
        if (addrs.isEmpty()) return null;

        // Pass 1: exact local IPv4 match
        for (InetAddress addr : addrs) {
            if (addr instanceof Inet4Address) {
                String h = stripScope(addr.getHostAddress());
                if ("127.0.0.1".equals(h) || localIps.isEmpty() || localIps.contains(h)) {
                    return new Endpoint(h, port);
                }
            }
        }
        // Pass 2: local IPv6 match -> adbd binds dual-stack wildcard, connect via local IPv4 or 127.0.0.1
        for (InetAddress addr : addrs) {
            if (addr instanceof Inet6Address) {
                String h = stripScope(addr.getHostAddress());
                if ("::1".equals(h) || localIps.contains(h)) {
                    String connectHost = (preferredIpv4 != null && !preferredIpv4.isEmpty()) ? preferredIpv4 : "127.0.0.1";
                    return new Endpoint(connectHost, port);
                }
            }
        }
        return null;
    }

    private static Set<String> collectLocalIpSet() {
        Set<String> set = new LinkedHashSet<>();
        set.add("127.0.0.1");
        set.add("::1");
        try {
            Enumeration<NetworkInterface> nifs = NetworkInterface.getNetworkInterfaces();
            while (nifs != null && nifs.hasMoreElements()) {
                NetworkInterface nif = nifs.nextElement();
                if (!nif.isUp()) continue;
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    String h = stripScope(a.getHostAddress());
                    if (!h.isEmpty()) {
                        set.add(h);
                    }
                }
            }
        } catch (Throwable ignored) {}
        return set;
    }

    private static String stripScope(String host) {
        if (host == null) return "";
        int pct = host.indexOf('%');
        return (pct >= 0 ? host.substring(0, pct) : host).trim().toLowerCase(Locale.ROOT);
    }

    private static boolean containsEndpoint(List<Endpoint> list, Endpoint target) {
        for (Endpoint ep : list) {
            if (ep.host.equals(target.host) && ep.port == target.port) return true;
        }
        return false;
    }

    public static boolean isAdbWifiCurrentlyOn(Context ctx) {
        try {
            return Settings.Global.getInt(ctx.getContentResolver(), "adb_wifi_enabled", 0) == 1;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isUsbAdbEnabled(Context ctx) {
        try {
            return Settings.Global.getInt(ctx.getContentResolver(), Settings.Global.ADB_ENABLED, 0) == 1;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isAuthOrCodeError(Throwable t) {
        String s = String.valueOf(t.getMessage()).toLowerCase(Locale.ROOT);
        return s.contains("bad_record_mac") || s.contains("spake2") || s.contains("peerinfo")
            || s.contains("tag mismatch") || s.contains("aeadbadtag");
    }

    private static boolean isTlsAuthRejected(Throwable t) {
        if (t instanceof SSLHandshakeException) return true;
        Throwable c = t.getCause();
        return c instanceof SSLHandshakeException;
    }

    private static String safeErr(Throwable t) {
        String msg = t.getMessage();
        if (msg == null || msg.trim().isEmpty()) return t.getClass().getSimpleName();
        return t.getClass().getSimpleName() + ": " + msg;
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
    }

    private static void notifyListeners(String msg) {
        MAIN.post(() -> {
            for (StateListener l : LISTENERS) {
                try { l.onBuiltinAdbStateChanged(msg); } catch (Throwable ignored) {}
            }
        });
    }
}
