// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.RouteInfo;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSpecifier;
import android.os.Build;
import dev.carbridge.probe.domain.CarPlayHidDecoder;
import dev.carbridge.probe.domain.HapPairingStore;
import dev.carbridge.probe.domain.HeadunitProfileRegistry;
import dev.carbridge.probe.domain.InfoDescriptorParser;
import dev.carbridge.probe.domain.MdnsCarPlayResponder;
import dev.carbridge.probe.domain.PairingProbe;
import dev.carbridge.probe.domain.ProbeSession;
import dev.carbridge.probe.domain.RtspRunState;
import dev.carbridge.probe.domain.RtspSession;
import dev.carbridge.probe.domain.TargetHostSelector;
import dev.carbridge.probe.domain.VideoFrameSource;
import dev.carbridge.probe.domain.WlanIap2Server;
import java.io.IOException;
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
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * Manages Wi-Fi state detection, gateway endpoint resolution, and RTSP control plane handshake (port 7000).
 * Isolates Wi-Fi network routing from Cellular mobile data interference via process and socket binding.
 */
public final class WifiEndpointManager {
    public static final int DEFAULT_RTSP_PORT = 7000;
    public static final int DEFAULT_TIMEOUT_MS = 6000;
    public static final String BMW_HEAD_UNIT_IP = dev.carbridge.probe.domain.TargetHostSelector.BMW_HEAD_UNIT_IP;
    public static final String BMW_DEFAULT_SUBNET_PREFIX = dev.carbridge.probe.domain.TargetHostSelector.BMW_DEFAULT_SUBNET_PREFIX;

    public static final class WifiState {
        public final boolean isConnected;
        public final String ssid;
        public final String localIp;
        public final String gatewayIp;

        public WifiState(boolean isConnected, String ssid, String localIp, String gatewayIp) {
            this.isConnected = isConnected;
            this.ssid = ssid != null ? ssid : "未知";
            this.localIp = localIp != null ? localIp : "无";
            this.gatewayIp = gatewayIp != null ? gatewayIp : "无";
        }

        public boolean isBmwHotspot() {
            return dev.carbridge.probe.domain.TargetHostSelector.isBmwHotspot(ssid, localIp, gatewayIp);
        }
    }

    public static WifiState inspectWifi(Context context) {
        boolean connected = isWifiConnected(context);
        String ssid = findSsid(context);
        String localIp = findLocalIp(context);
        String gatewayIp = findGatewayIp(context);
        return new WifiState(connected, ssid, localIp, gatewayIp);
    }

    /**
     * Resolves the active Wi-Fi Network object from ConnectivityManager.
     * Prioritizes networks in BMW subnet (172.16.222.x) if multiple Wi-Fi interfaces exist.
     * Excludes VPN overlay networks (e.g. Clash/WireGuard tun0 carrying TRANSPORT_WIFI|TRANSPORT_VPN).
     */
    private static boolean isNonVpnWifi(NetworkCapabilities caps) {
        return caps != null
            && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
    }

    private static boolean isVpnInterfaceName(String ifaceName) {
        if (ifaceName == null || ifaceName.isEmpty()) return false;
        String lower = ifaceName.toLowerCase(Locale.ROOT);
        return lower.startsWith("tun")
            || lower.startsWith("utun")
            || lower.startsWith("ppp")
            || lower.startsWith("wg")
            || lower.startsWith("tailscale")
            || lower.startsWith("ipsec");
    }

    public static Network findWifiNetwork(ConnectivityManager cm) {
        if (cm == null) return null;
        Network candidate = null;
        try {
            Network[] networks = cm.getAllNetworks();
            if (networks != null) {
                for (Network net : networks) {
                    NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                    if (isNonVpnWifi(caps)) {
                        LinkProperties lp = cm.getLinkProperties(net);
                        if (lp != null && isVpnInterfaceName(lp.getInterfaceName())) {
                            continue;
                        }
                        if (lp != null) {
                            for (LinkAddress la : lp.getLinkAddresses()) {
                                InetAddress addr = la.getAddress();
                                if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                                    String ip = addr.getHostAddress();
                                    if (ip != null && ip.startsWith(BMW_DEFAULT_SUBNET_PREFIX)) {
                                        return net; // Direct match for BMW hotspot subnet
                                    }
                                }
                            }
                        }
                        if (candidate == null) {
                            candidate = net;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        if (candidate != null) return candidate;

        try {
            Network active = cm.getActiveNetwork();
            if (active != null) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                if (isNonVpnWifi(caps)) {
                    LinkProperties lp = cm.getLinkProperties(active);
                    if (lp == null || !isVpnInterfaceName(lp.getInterfaceName())) {
                        return active;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public static boolean isWifiConnected(Context context) {
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null && findWifiNetwork(cm) != null) {
                return true;
            }
            String ifaceIp = findLocalIpFromNetworkInterfaces();
            if (ifaceIp != null && !ifaceIp.isEmpty()) {
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static String cleanSsid(String ssid) {
        if (ssid == null) return null;
        if (ssid.startsWith("\"") && ssid.endsWith("\"") && ssid.length() >= 2) {
            ssid = ssid.substring(1, ssid.length() - 1);
        }
        if (!ssid.isEmpty() && !ssid.equals("<unknown ssid>")) {
            return ssid;
        }
        return null;
    }

    public static String findSsid(Context context) {
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                Network wifiNet = findWifiNetwork(cm);
                if (wifiNet != null) {
                    NetworkCapabilities caps = cm.getNetworkCapabilities(wifiNet);
                    if (caps != null) {
                        Object transportInfo = caps.getTransportInfo();
                        if (transportInfo instanceof WifiInfo) {
                            String s = cleanSsid(((WifiInfo) transportInfo).getSSID());
                            if (s != null) return s;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        try {
            WifiManager wm = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                WifiInfo info = wm.getConnectionInfo();
                if (info != null) {
                    String s = cleanSsid(info.getSSID());
                    if (s != null) return s;
                }
            }
        } catch (Throwable ignored) {}
        return "未知/未授权位置";
    }

    /**
     * Enumerates hardware network interfaces (wlan*, wifi*, p2p*) for non-loopback IPv4 address.
     */
    public static String findLocalIpFromNetworkInterfaces() {
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            if (interfaces == null) return null;
            String fallbackIp = null;
            while (interfaces.hasMoreElements()) {
                NetworkInterface iface = interfaces.nextElement();
                if (iface.isLoopback() || !iface.isUp()) continue;
                String name = iface.getName().toLowerCase(Locale.ROOT);
                if (name.startsWith("wlan") || name.startsWith("wifi") || name.startsWith("p2p") || name.startsWith("ap")) {
                    Enumeration<InetAddress> addrs = iface.getInetAddresses();
                    while (addrs.hasMoreElements()) {
                        InetAddress addr = addrs.nextElement();
                        if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                            String host = addr.getHostAddress();
                            if (host != null) {
                                if (host.startsWith(BMW_DEFAULT_SUBNET_PREFIX) || host.startsWith("172.16.")) {
                                    return host;
                                }
                                if (fallbackIp == null) {
                                    fallbackIp = host;
                                }
                            }
                        }
                    }
                }
            }
            return fallbackIp;
        } catch (Throwable ignored) {}
        return null;
    }

    public static String findLocalIp(Context context) {
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                Network wifiNet = findWifiNetwork(cm);
                if (wifiNet != null) {
                    LinkProperties lp = cm.getLinkProperties(wifiNet);
                    if (lp != null) {
                        for (LinkAddress la : lp.getLinkAddresses()) {
                            InetAddress addr = la.getAddress();
                            if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                                return addr.getHostAddress();
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}

        String ifaceIp = findLocalIpFromNetworkInterfaces();
        if (ifaceIp != null) return ifaceIp;

        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                Network active = cm.getActiveNetwork();
                if (active != null) {
                    NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                    if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                        LinkProperties lp = cm.getLinkProperties(active);
                        if (lp != null && !isVpnInterfaceName(lp.getInterfaceName())) {
                            for (LinkAddress la : lp.getLinkAddresses()) {
                                InetAddress addr = la.getAddress();
                                if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                                    return addr.getHostAddress();
                                }
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public static String findGatewayIp(Context context) {
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                Network wifiNet = findWifiNetwork(cm);
                if (wifiNet != null) {
                    LinkProperties lp = cm.getLinkProperties(wifiNet);
                    if (lp != null) {
                        // 1. Try DHCP server address (API 30+)
                        Inet4Address dhcp = lp.getDhcpServerAddress();
                        if (dhcp != null && !dhcp.isAnyLocalAddress()) {
                            return dhcp.getHostAddress();
                        }
                        // 2. Iterate routes for default gateway
                        for (RouteInfo route : lp.getRoutes()) {
                            if (route.isDefaultRoute() && route.getGateway() != null) {
                                String host = route.getGateway().getHostAddress();
                                if (host != null && !host.equals("0.0.0.0") && !host.equals("::")) {
                                    return host;
                                }
                            }
                        }
                        // 3. Any gateway route
                        for (RouteInfo route : lp.getRoutes()) {
                            if (route.getGateway() != null) {
                                String host = route.getGateway().getHostAddress();
                                if (host != null && !host.equals("0.0.0.0") && !host.equals("::")) {
                                    return host;
                                }
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}

        // 4. If local IP is in BMW subnet 172.16.222.x, BMW head unit IP is 172.16.222.97
        String localIp = findLocalIp(context);
        if (localIp != null && localIp.startsWith(BMW_DEFAULT_SUBNET_PREFIX)) {
            return BMW_HEAD_UNIT_IP;
        }

        return null;
    }

    public static void scanGatewayPorts(String host, BooleanSupplier canceled, ProbeSession.Log log) {
        if (canceled.getAsBoolean() || host == null || host.equals("无")) return;
        int[] ports = new int[] {7000, 7100, 5000, 35824, 35825, 50000, 50001, 51000, 80, 8080};
        StringBuilder open = new StringBuilder();
        int count = 0;
        for (int p : ports) {
            if (canceled.getAsBoolean()) break;
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress(host, p), 70);
                if (count > 0) open.append(", ");
                open.append(p);
                count++;
            } catch (Throwable ignored) {}
        }
        log.event("WIFI_PORT_SCAN", "target=" + host + " scanned=" + ports.length
            + " open_count=" + count + " open_ports=[" + open + "]");
    }

    public static boolean isLoopbackHost(String host) {
        if (host == null) return false;
        String trimmed = host.trim();
        return "127.0.0.1".equals(trimmed)
            || "localhost".equalsIgnoreCase(trimmed)
            || "::1".equals(trimmed);
    }

    /**
     * Resolves prioritized, deduplicated target IP candidates for RTSP handshake.
     * Ensures BMW MGU22 standard IP (172.16.222.97) is candidate #1 when in BMW hotspot or subnet.
     */
    public static List<String> resolveTargetCandidates(WifiState state, String hostOverride) {
        boolean isBmw = state != null && state.isBmwHotspot();
        String local = state != null ? state.localIp : null;
        String gw = state != null ? state.gatewayIp : null;
        return dev.carbridge.probe.domain.TargetHostSelector.resolveCandidates(hostOverride, isBmw, local, gw);
    }

    public static String probeRtsp(Context context, String hostOverride, int port, BooleanSupplier canceled, ProbeSession.Log log) {
        return probeRtsp(context, hostOverride, port, null, canceled, log);
    }

    public static String probeRtsp(Context context, String hostOverride, int port, String controllerDeviceIdOverride, BooleanSupplier canceled, ProbeSession.Log log) {
        return probeRtsp(context, hostOverride, port, controllerDeviceIdOverride, null, null, canceled, log);
    }

    public static String probeRtsp(
            Context context,
            String hostOverride,
            int port,
            String controllerDeviceIdOverride,
            String bmwWifiSsid,
            String bmwWifiPass,
            BooleanSupplier canceled,
            ProbeSession.Log log) {
        return probeRtsp(context, hostOverride, port, controllerDeviceIdOverride,
            bmwWifiSsid, bmwWifiPass, null, null, canceled, log);
    }

    public static String probeRtsp(
            Context context,
            String hostOverride,
            int port,
            String controllerDeviceIdOverride,
            String bmwWifiSsid,
            String bmwWifiPass,
            String peerBtAddress,
            HeadunitProfileRegistry.HeadunitProfile headunitProfile,
            BooleanSupplier canceled,
            ProbeSession.Log log) {
        if (canceled.getAsBoolean()) return "CANCELED";

        final HeadunitProfileRegistry.HeadunitProfile activeProfile = headunitProfile != null
            ? headunitProfile
            : HeadunitProfileRegistry.bmwBaselineProfile();
        log.event("HEADUNIT_WIFI_STRATEGY", activeProfile.strategySummary());

        final String normalizedOverride = RtspRunState.normalizeControllerDeviceId(controllerDeviceIdOverride);
        final String controllerDeviceId = normalizedOverride != null ? normalizedOverride : RtspRunState.DEFAULT_CONTROLLER_DEVICE_ID;
        log.event("CONTROLLER_DEVICE_ID_CONFIG", "source=" + (normalizedOverride != null ? "user_bt_mac" : "default_synthetic")
            + " device_id=" + InfoDescriptorParser.maskDeviceId(controllerDeviceId));

        final boolean loopbackOverride = isLoopbackHost(hostOverride);
        ConnectivityManager cm = null;
        Network wifiNetwork = null;
        ConnectivityManager.NetworkCallback requestedNetCallback = null;
        ConnectivityManager.NetworkCallback localWifiCallback = null;
        boolean usedLocalOnlyWifi = false;
        boolean processBound = false;
        WifiManager.MulticastLock multicastLock = null;
        WlanIap2Server wlanIap2 = null;
        MdnsCarPlayResponder mdns = null;
        NsdManager nsdManager = null;
        final List<NsdManager.RegistrationListener> nsdListeners = new ArrayList<>();
        if (loopbackOverride) {
            log.event("WIFI_LOOPBACK_MODE", "检测到回环调试目标 (" + hostOverride.trim() + ")；跳过 Wi-Fi 进程绑定、WLAN iAP2 与 mDNS/NSD 广播");
        } else {
            try {
                cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) {
                    Network existingWifi = findWifiNetwork(cm);
                    String[] existingAddrs = inspectNetworkAddresses(cm, existingWifi);
                    boolean onBmwSubnet = existingAddrs[0] != null && existingAddrs[0].startsWith(BMW_DEFAULT_SUBNET_PREFIX);
                    String currentSsid = findSsid(context);
                    boolean alreadyOnSavedCarSsid = bmwWifiSsid != null && !bmwWifiSsid.trim().isEmpty()
                        && existingWifi != null && currentSsid != null
                        && currentSsid.equalsIgnoreCase(bmwWifiSsid.trim());
                    if (onBmwSubnet || alreadyOnSavedCarSsid) {
                        wifiNetwork = existingWifi;
                    } else if (bmwWifiSsid != null && !bmwWifiSsid.trim().isEmpty()) {
                        RequestedNetwork localReq = requestBmwLocalWifi(cm, bmwWifiSsid.trim(), bmwWifiPass, canceled, log);
                        if (localReq != null) {
                            localWifiCallback = localReq.callback;
                            if (localReq.network != null) {
                                wifiNetwork = localReq.network;
                                usedLocalOnlyWifi = true;
                            }
                        }
                    }
                    if (wifiNetwork == null) {
                        wifiNetwork = existingWifi;
                    }
                    if (wifiNetwork != null) {
                        processBound = cm.bindProcessToNetwork(wifiNetwork);
                        log.event("WIFI_PROCESS_BOUND", "已将进程网络流量绑定至车载 Wi-Fi 网卡 (" + wifiNetwork + ")，隔离移动蜂窝数据 bound=" + processBound + " local_only=" + usedLocalOnlyWifi);
                    } else {
                        log.event("WIFI_PROCESS_BOUND", "未找到独立的 Wi-Fi Network 对象，尝试主动申请无互联网 Wi-Fi 网卡");
                    }
                    if (!processBound || wifiNetwork == null) {
                        RequestedNetwork req = requestActiveWifiNetwork(cm);
                        if (req != null) {
                            requestedNetCallback = req.callback;
                            if (req.network != null) {
                                wifiNetwork = req.network;
                            }
                        }
                        if (wifiNetwork != null) {
                            processBound = cm.bindProcessToNetwork(wifiNetwork);
                            log.event("WIFI_NETWORK_REQUEST_BOUND", "network=" + wifiNetwork + " bound=" + processBound);
                        }
                    }
                }
            } catch (Throwable t) {
                log.event("WIFI_PROCESS_BOUND_WARN", "exception=" + t.getClass().getSimpleName());
            }
        }

        VehicleGnssMockInjector gnssInjector = null;
        try {
            WifiState state = inspectWifi(context);
            String[] netAddrs = inspectNetworkAddresses(cm, wifiNetwork);
            if (netAddrs[0] != null && !netAddrs[0].isEmpty()) {
                String effSsid = (usedLocalOnlyWifi && bmwWifiSsid != null && !bmwWifiSsid.trim().isEmpty())
                    ? bmwWifiSsid.trim()
                    : state.ssid;
                String effGw = (netAddrs[1] != null && !netAddrs[1].isEmpty()) ? netAddrs[1] : state.gatewayIp;
                state = new WifiState(true, effSsid, netAddrs[0], effGw);
            }
            if (!loopbackOverride && !usedLocalOnlyWifi && cm != null && wifiNetwork != null) {
                try {
                    Network active = cm.getActiveNetwork();
                    NetworkCapabilities activeCaps = active != null ? cm.getNetworkCapabilities(active) : null;
                    if (wifiNetwork.equals(active) && activeCaps != null
                            && !activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                        log.event("WIFI_INTERNET_COEXIST_HINT",
                            "系统 WLAN 当前为默认网络且无互联网；在系统【WLAN 设置】忽略 DIRECT-BMW 后，探针可通过无互联网专用通道连接车机并保留 5G/4G 联网");
                    }
                } catch (Throwable ignored) {}
            }
            log.event("WIFI_CONTEXT", "connected=" + state.isConnected + " ssid=" + state.ssid
                + " local_ip=" + state.localIp + " gateway=" + state.gatewayIp + " local_only=" + usedLocalOnlyWifi);
            String attemptLocalIp = loopbackOverride ? "127.0.0.1" : state.localIp;

            String pairingSlot = HeadunitProfileRegistry.resolveHapPairingSlot(loopbackOverride, peerBtAddress, activeProfile.id);
            log.event("WIFI_PAIR_SLOT", "slot=" + pairingSlot + " profile=" + activeProfile.id);
            HapPairingStore pairingStore = new FileHapPairingStore(context, pairingSlot);
            HapPairingStore.Credential existingCred = pairingStore.load();
            String clientPairingId = (existingCred != null && existingCred.clientPairingId != null && !existingCred.clientPairingId.isEmpty())
                ? existingCred.clientPairingId
                : PairingProbe.DEFAULT_PERSISTENT_PAIRING_ID;
            String sharedDeviceUuid = dev.carbridge.probe.domain.DeviceUuidSession.resolveForSlot(
                pairingSlot, existingCred != null ? existingCred.clientPairingId : null);
            dev.carbridge.probe.domain.IdentityProbe.activeSessionDeviceUuid = sharedDeviceUuid;

            final CountDownLatch nsdReady = new CountDownLatch(2);
            boolean nsdStarted = false;
            if (!loopbackOverride) {
                try {
                    WifiManager wm = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                    if (wm != null) {
                        multicastLock = wm.createMulticastLock("CarBridge-CarPlay-mDNS");
                        multicastLock.setReferenceCounted(false);
                        multicastLock.acquire();
                    }
                } catch (Throwable ignored) {}

                try {
                    wlanIap2 = new WlanIap2Server(state.localIp, clientPairingId, canceled, log);
                    wlanIap2.start();
                    if (wlanIap2.getPort() > 0) {
                        nsdManager = registerNsdServices(context, wifiNetwork, wlanIap2.getPort(), controllerDeviceId, clientPairingId, nsdListeners, nsdReady, log);
                        nsdStarted = (nsdManager != null);
                        mdns = new MdnsCarPlayResponder(state.localIp, wlanIap2.getPort(), controllerDeviceId, clientPairingId, nsdStarted, log);
                        mdns.start();
                        if (nsdStarted && mdns.isRunning()) {
                            log.event("MDNS_PASSIVE_OBSERVER_ACTIVE", "Android NsdManager 为唯一活跃 _carplay-ctrl._tcp/_iap2._tcp 广播器；MdnsCarPlayResponder 运行于被动观察模式，避免 RFC 6762 同名碰撞");
                        }
                    }
                } catch (Throwable srvErr) {
                    log.event("WLAN_IAP2_INIT_WARN", "exception=" + srvErr.getClass().getSimpleName());
                }
            }
            final MdnsCarPlayResponder activeMdns = mdns;
            final Runnable onSessionSetupSuccess = (activeMdns != null && !nsdStarted) ? activeMdns::announceNow : null;

            DiscoveredAirplayEndpoint discoveredAirplay = null;
            if (!loopbackOverride && (hostOverride == null || hostOverride.trim().isEmpty())
                    && activeProfile.preferMdnsAirplay && !canceled.getAsBoolean()) {
                discoveredAirplay = discoverAirplayEndpoint(context, activeProfile.supportsIpv6, 1800L, canceled, log);
            }

            List<String> candidates = resolveTargetCandidates(state, hostOverride);
            if (port <= 0) port = DEFAULT_RTSP_PORT;
            List<TargetHostSelector.EndpointCandidate> endpointCandidates = TargetHostSelector.buildEndpointCandidates(
                hostOverride,
                port,
                candidates,
                discoveredAirplay != null ? discoveredAirplay.host : null,
                discoveredAirplay != null ? discoveredAirplay.port : 0,
                activeProfile);
            log.event("WIFI_TARGET_CANDIDATES", "候选车机端点列表: " + endpointCandidates);
            TelephonyCapabilityProbe.logOnce(context, log);
            CarDisplayController.probePstnCallAudioNow(log);
            final Context appCtx = context.getApplicationContext();
            CarPlayTelephonyBridge.startCallMonitor(appCtx, log);
            gnssInjector = new VehicleGnssMockInjector(appCtx);
            final VehicleGnssMockInjector activeGnssInjector = gnssInjector;
            dev.carbridge.probe.domain.StreamSetupProbe.setVehicleLocationListener(
                snap -> activeGnssInjector.onVehicleLocation(snap, log));
            int[] cachedDisplaySize = AppPreferences.loadLastDisplaySize(appCtx);
            final int initDisplayW = cachedDisplaySize[0];
            final int initDisplayH = cachedDisplaySize[1];
            dev.carbridge.probe.domain.StreamSetupProbe.setDisplaySizeNegotiatedListener(
                (w, h) -> AppPreferences.saveLastDisplaySize(appCtx, w, h));
            if (!CarDisplayController.shouldUseVirtualDisplay()
                    && ScreenCaptureService.hasActiveProjection()
                    && ScreenCaptureService.isForceLandscapeEnabled()) {
                CarPlayAccessibilityService.setForceLandscape(true, log);
            }

            String lastError = "RTSP_CONNECT_FAILED";
            for (int i = 0; i < endpointCandidates.size(); i++) {
                if (canceled.getAsBoolean()) return "CANCELED";
                TargetHostSelector.EndpointCandidate ep = endpointCandidates.get(i);
                String targetHost = ep.host;
                int targetPort = ep.port;
                log.event("RTSP_TCP_CONNECT_BEGIN", "target=" + targetHost + ":" + targetPort
                    + " source=" + ep.source + " timeout=" + DEFAULT_TIMEOUT_MS
                    + "ms (候选 " + (i + 1) + "/" + endpointCandidates.size() + ")");
                if (i == 0 && nsdStarted && !canceled.getAsBoolean()) {
                    try {
                        boolean nsdDone = nsdReady.await(950L, TimeUnit.MILLISECONDS);
                        log.event("NSD_PRE_RTSP_READY", "done=" + nsdDone + " remaining=" + nsdReady.getCount());
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return "CANCELED";
                    }
                }
                if (i == 0 && !loopbackOverride && wlanIap2 != null && !canceled.getAsBoolean()) {
                    long ctrlWaitStart = System.currentTimeMillis();
                    long ctrlDeadline = ctrlWaitStart + 1200L;
                    while (wlanIap2.getAcceptedCount() == 0
                            && !canceled.getAsBoolean()
                            && System.currentTimeMillis() < ctrlDeadline) {
                        try {
                            Thread.sleep(50L);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            return "CANCELED";
                        }
                    }
                    long waitedMs = System.currentTimeMillis() - ctrlWaitStart;
                    log.event("WLAN_CTRL_PRE_RTSP_WAIT",
                        "accepted=" + wlanIap2.getAcceptedCount() + " waited_ms=" + waitedMs);
                }

                if (canceled.getAsBoolean()) return "CANCELED";

                int maxHostAttempts = (i == 0 && !loopbackOverride) ? 2 : 1;
                for (int hostTry = 0; hostTry < maxHostAttempts; hostTry++) {
                    if (canceled.getAsBoolean()) return "CANCELED";
                    try {
                        log.event("WIFI_PAIR_STORE_INIT", existingCred != null
                            ? ("检测到持久化 HAP 配对凭据: " + existingCred.safeSummary())
                            : "本地尚无持久化 HAP 配对凭据，Attempt 1 将执行完整 Pair-Setup (M1-M6) -> Pair-Verify");

                        // Attempt 1 (Plan B): Full persistent HAP Pair-Setup M1-M6 (if unpaired) + Pair-Verify M1-M4 -> Single-display baseline SETUP (no viewAreas, event-driven SETUP /1)
                        final long attemptStartMs = android.os.SystemClock.elapsedRealtime();
                        final AtomicBoolean sessionEstablished = new AtomicBoolean(false);
                        final Runnable trackedSetupSuccess = () -> {
                            sessionEstablished.set(true);
                            if (onSessionSetupSuccess != null) {
                                onSessionSetupSuccess.run();
                            }
                        };
                        boolean initialPreRecord = HeadunitProfileRegistry.shouldUsePreRecordScreenBootstrap(activeProfile, null);
                        boolean initialDefer = !initialPreRecord;
                        String attemptResult = runSingleRtspAttempt(
                            wifiNetwork, processBound, targetHost, targetPort, attemptLocalIp, controllerDeviceId, canceled, log,
                            true, initialPreRecord, true, false, true, true, initialDefer, trackedSetupSuccess, pairingStore,
                            initDisplayW, initDisplayH);
                        if (("RTSP_PAIR_AUTH_FAILED".equals(attemptResult) || "RTSP_HAP_HANDSHAKE_FAILED".equals(attemptResult))
                                && !canceled.getAsBoolean()) {
                            log.event("RTSP_FALLBACK_STRATEGY",
                                "首轮 Pair-Verify HAP 加密尝试未通过 (" + attemptResult
                                + ")；等待 300ms 后复用已保存凭据执行纯 /pair-verify 明文控件对照探测 (allowHapEncryption=false, skipPairSetup=true, useCarPlaySessionSetup=true, forceBaselineSingleDisplay=true)");
                            try {
                                Thread.sleep(300L);
                            } catch (InterruptedException ignored) {}
                            if (!canceled.getAsBoolean()) {
                                try {
                                    attemptResult = runSingleRtspAttempt(
                                        wifiNetwork, processBound, targetHost, targetPort, attemptLocalIp, controllerDeviceId, canceled, log,
                                        true, false, false, true, true, true, true, trackedSetupSuccess, pairingStore,
                                        initDisplayW, initDisplayH);
                                } catch (IOException fbEx) {
                                    log.event("RTSP_FALLBACK_TCP_FAILED", "二轮 Pair-Verify 明文重连异常 target=" + targetHost + ":" + targetPort
                                        + " exception=" + fbEx.getClass().getSimpleName());
                                }
                            }
                        }
                        if (dev.carbridge.probe.domain.DaemonRecoveryPolicy.shouldRetryPreRecordFallback(
                                attemptResult, canceled.getAsBoolean(), sessionEstablished.get(),
                                android.os.SystemClock.elapsedRealtime() - attemptStartMs)) {
                            log.event("RTSP_FALLBACK_STRATEGY",
                                "首轮单屏基线事件驱动会话控制连接关闭 (RTSP_CONTROL_CLOSED)；等待 300ms 后保持 WLAN iAP2/mDNS 在线，切换前置 Stream SETUP 单屏基线参数重试 (preRecordStreamSetup=true, forceBaselineSingleDisplay=true, skipPairSetup=true)");
                            try {
                                Thread.sleep(300L);
                            } catch (InterruptedException ignored) {}
                            if (!canceled.getAsBoolean()) {
                                try {
                                    boolean fallbackHap = existingCred != null || (pairingStore != null && pairingStore.load() != null);
                                    attemptResult = runSingleRtspAttempt(
                                        wifiNetwork, processBound, targetHost, targetPort, attemptLocalIp, controllerDeviceId, canceled, log,
                                        false, true, fallbackHap, true, true, true, false, onSessionSetupSuccess, pairingStore,
                                        initDisplayW, initDisplayH);
                                } catch (IOException fbEx) {
                                    log.event("RTSP_FALLBACK_TCP_FAILED", "基线单屏回退重连异常 target=" + targetHost + ":" + targetPort
                                        + " exception=" + fbEx.getClass().getSimpleName());
                                }
                            }
                        }
                        return attemptResult;
                    } catch (IOException e) {
                        lastError = "RTSP_CONNECT_FAILED";
                        log.event("RTSP_TCP_FAILED", "target=" + targetHost + ":" + targetPort + " exception=" + e.getClass().getSimpleName());
                        if (e instanceof java.net.SocketTimeoutException
                                && hostTry + 1 < maxHostAttempts
                                && !canceled.getAsBoolean()) {
                            log.event("RTSP_GATEWAY_TIMEOUT_RETRY",
                                "真实车机网关首包 RTSP 响应超时，等待 500ms 后原地重连 " + targetHost + ":" + targetPort
                                    + " (尝试 " + (hostTry + 2) + "/" + maxHostAttempts + ")");
                            try {
                                Thread.sleep(500L);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                return "CANCELED";
                            }
                            continue;
                        }
                        if (!loopbackOverride && !canceled.getAsBoolean() && i == 0) {
                            scanGatewayPorts(targetHost, canceled, log);
                        }
                        if (i + 1 < endpointCandidates.size() && !canceled.getAsBoolean()) {
                            log.event("RTSP_TARGET_RETRY", "尝试下一候选端点: " + endpointCandidates.get(i + 1));
                        }
                        break;
                    }
                }
            }
            if (TargetHostSelector.shouldRunLateMdnsFallback(
                    loopbackOverride, hostOverride, activeProfile.preferMdnsAirplay, lastError)
                    && !canceled.getAsBoolean()) {
                log.event("WIFI_LATE_MDNS_FALLBACK_BEGIN",
                    "primary_profile=" + activeProfile.id + " error=" + lastError + "；启动 mDNS/IPv6 与多端口回退探测");
                DiscoveredAirplayEndpoint lateEp = discoverAirplayEndpoint(context, true, 1800L, canceled, log);
                List<TargetHostSelector.EndpointCandidate> lateCandidates =
                    TargetHostSelector.buildLateFallbackCandidates(
                        candidates,
                        lateEp != null ? lateEp.host : null,
                        lateEp != null ? lateEp.port : 0,
                        endpointCandidates);
                for (int li = 0; li < lateCandidates.size(); li++) {
                    if (canceled.getAsBoolean()) return "CANCELED";
                    TargetHostSelector.EndpointCandidate ep = lateCandidates.get(li);
                    log.event("RTSP_LATE_FALLBACK_CONNECT",
                        "target=" + ep.host + ":" + ep.port + " source=" + ep.source
                            + " (" + (li + 1) + "/" + lateCandidates.size() + ")");
                    try {
                        boolean fallbackPreRecord = HeadunitProfileRegistry.shouldUsePreRecordScreenBootstrap(activeProfile, null);
                        return runSingleRtspAttempt(
                            wifiNetwork, processBound, ep.host, ep.port, attemptLocalIp, controllerDeviceId, canceled, log,
                            true, fallbackPreRecord, true, false, true, true, !fallbackPreRecord, onSessionSetupSuccess, pairingStore,
                            initDisplayW, initDisplayH);
                    } catch (IOException lateEx) {
                        log.event("RTSP_TCP_FAILED",
                            "target=" + ep.host + ":" + ep.port + " exception=" + lateEx.getClass().getSimpleName());
                    }
                }
            }
            return lastError;
        } finally {
            CarPlayTelephonyBridge.stopCallMonitor();
            dev.carbridge.probe.domain.StreamSetupProbe.setVehicleLocationListener(null);
            if (gnssInjector != null) {
                try { gnssInjector.stop(log); } catch (Throwable ignored) {}
            }
            CarPlayAccessibilityService.setForceLandscape(false, log);
            if (nsdManager != null) {
                for (NsdManager.RegistrationListener listener : nsdListeners) {
                    try { nsdManager.unregisterService(listener); } catch (Throwable ignored) {}
                }
            }
            if (mdns != null) {
                try { mdns.close(); } catch (Throwable ignored) {}
            }
            if (wlanIap2 != null) {
                try { wlanIap2.close(); } catch (Throwable ignored) {}
            }
            if (multicastLock != null && multicastLock.isHeld()) {
                try { multicastLock.release(); } catch (Throwable ignored) {}
            }
            if (cm != null) {
                if (localWifiCallback != null) {
                    try { cm.unregisterNetworkCallback(localWifiCallback); } catch (Throwable ignored) {}
                }
                if (requestedNetCallback != null) {
                    try { cm.unregisterNetworkCallback(requestedNetCallback); } catch (Throwable ignored) {}
                }
                if (processBound) {
                    try { cm.bindProcessToNetwork(null); } catch (Throwable ignored) {}
                }
            }
        }
    }

    private static final class RequestedNetwork {
        final Network network;
        final ConnectivityManager.NetworkCallback callback;
        RequestedNetwork(Network network, ConnectivityManager.NetworkCallback callback) {
            this.network = network;
            this.callback = callback;
        }
    }

    private static RequestedNetwork requestActiveWifiNetwork(final ConnectivityManager cm) {
        if (cm == null) return null;
        try {
            NetworkRequest req;
            try {
                req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
                    .build();
            } catch (Throwable fallbackBuild) {
                req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build();
            }
            final CountDownLatch latch = new CountDownLatch(1);
            final Network[] found = { null };
            ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    try {
                        NetworkCapabilities caps = cm.getNetworkCapabilities(network);
                        if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                            return;
                        }
                    } catch (Throwable ignored) {}
                    if (found[0] == null) {
                        found[0] = network;
                    }
                    try {
                        LinkProperties lp = cm.getLinkProperties(network);
                        if (lp != null) {
                            for (LinkAddress la : lp.getLinkAddresses()) {
                                InetAddress a = la.getAddress();
                                if (a instanceof Inet4Address && a.getHostAddress() != null
                                        && a.getHostAddress().startsWith(BMW_DEFAULT_SUBNET_PREFIX)) {
                                    found[0] = network;
                                    latch.countDown();
                                    return;
                                }
                            }
                        }
                    } catch (Throwable ignored) {}
                    latch.countDown();
                }
            };
            cm.requestNetwork(req, cb);
            try {
                latch.await(450L, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            return new RequestedNetwork(found[0], cb);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String[] inspectNetworkAddresses(ConnectivityManager cm, Network net) {
        String localIp = null;
        String gwIp = null;
        if (cm == null || net == null) return new String[] { null, null };
        try {
            LinkProperties lp = cm.getLinkProperties(net);
            if (lp != null) {
                for (LinkAddress la : lp.getLinkAddresses()) {
                    InetAddress addr = la.getAddress();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        localIp = addr.getHostAddress();
                        break;
                    }
                }
                for (RouteInfo ri : lp.getRoutes()) {
                    InetAddress gw = ri.getGateway();
                    if (gw instanceof Inet4Address && !gw.isAnyLocalAddress() && !gw.isLoopbackAddress()) {
                        gwIp = gw.getHostAddress();
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return new String[] { localIp, gwIp };
    }

    private static boolean hasValidatedCellular(ConnectivityManager cm) {
        if (cm == null) return false;
        try {
            Network[] nets = cm.getAllNetworks();
            if (nets == null) return false;
            for (Network net : nets) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                if (caps != null
                        && caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                        && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static RequestedNetwork requestBmwLocalWifi(
            final ConnectivityManager cm,
            final String ssid,
            final String passphrase,
            final BooleanSupplier canceled,
            final ProbeSession.Log log) {
        if (cm == null || ssid == null || ssid.isEmpty()) return null;
        try {
            WifiNetworkSpecifier.Builder specBuilder = new WifiNetworkSpecifier.Builder().setSsid(ssid);
            if (passphrase != null && !passphrase.isEmpty()) {
                specBuilder.setWpa2Passphrase(passphrase);
            }
            NetworkRequest req = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(specBuilder.build())
                .build();
            final CountDownLatch done = new CountDownLatch(1);
            final Network[] granted = { null };
            ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    granted[0] = network;
                    done.countDown();
                }

                @Override
                public void onUnavailable() {
                    done.countDown();
                }
            };
            if (log != null) {
                log.event("WIFI_LOCAL_ONLY_REQUEST",
                    "正在通过无互联网专用通道连接车机热点 (ssid=" + ssid + "，保持手机 5G/4G 联网)");
            }
            cm.requestNetwork(req, cb);
            long deadlineMs = System.currentTimeMillis() + 18_000L;
            while (done.getCount() > 0L
                    && (canceled == null || !canceled.getAsBoolean())
                    && System.currentTimeMillis() < deadlineMs) {
                try {
                    done.await(250L, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (granted[0] != null) {
                String[] addrs = inspectNetworkAddresses(cm, granted[0]);
                if (log != null) {
                    log.event("WIFI_LOCAL_ONLY_CONNECTED",
                        "ip=" + (addrs[0] != null ? addrs[0] : "unknown")
                        + " gw=" + (addrs[1] != null ? addrs[1] : "unknown")
                        + " cellular_online=" + hasValidatedCellular(cm));
                }
                return new RequestedNetwork(granted[0], cb);
            }
            if (log != null) {
                log.event("WIFI_LOCAL_ONLY_UNAVAILABLE", "专用通道连接超时或被取消，尝试回退系统当前 WLAN");
            }
            try { cm.unregisterNetworkCallback(cb); } catch (Throwable ignored) {}
            return new RequestedNetwork(null, null);
        } catch (Throwable t) {
            if (log != null) {
                log.event("WIFI_LOCAL_ONLY_WARN", "exception=" + t.getClass().getSimpleName());
            }
            return null;
        }
    }

    private static NsdManager registerNsdServices(
            Context context,
            Network wifiNetwork,
            int port,
            String deviceId,
            String clientUuid,
            List<NsdManager.RegistrationListener> registeredListeners,
            final CountDownLatch nsdReady,
            final ProbeSession.Log log) {
        try {
            NsdManager nsd = (NsdManager) context.getSystemService(Context.NSD_SERVICE);
            if (nsd == null || port <= 0) return null;
            String[] types = new String[] { "_carplay-ctrl._tcp", "_iap2._tcp" };
            for (final String type : types) {
                NsdServiceInfo info = new NsdServiceInfo();
                info.setServiceName("iPhone");
                info.setServiceType(type);
                info.setPort(port);
                info.setAttribute("txtvers", "1");
                info.setAttribute("id", deviceId);
                info.setAttribute("deviceid", deviceId);
                info.setAttribute("uuid", clientUuid);
                info.setAttribute("srcvers", "566.25.21");
                if (Build.VERSION.SDK_INT >= 34 && wifiNetwork != null) {
                    try {
                        info.setNetwork(wifiNetwork);
                    } catch (Throwable ignored) {}
                }
                NsdManager.RegistrationListener listener = new NsdManager.RegistrationListener() {
                    @Override public void onRegistrationFailed(NsdServiceInfo si, int err) {
                        log.event("NSD_SERVICE_FAILED", "type=" + type + " error=" + err);
                        if (nsdReady != null) nsdReady.countDown();
                    }
                    @Override public void onUnregistrationFailed(NsdServiceInfo si, int err) {}
                    @Override public void onServiceRegistered(NsdServiceInfo si) {
                        String registeredName = si != null && si.getServiceName() != null ? si.getServiceName() : "unknown";
                        String registeredType = si != null && si.getServiceType() != null ? si.getServiceType() : type;
                        int registeredPort = (si != null && si.getPort() > 0) ? si.getPort() : port;
                        List<String> hostList = new ArrayList<>();
                        if (si != null) {
                            if (Build.VERSION.SDK_INT >= 34) {
                                try {
                                    List<InetAddress> addrs = si.getHostAddresses();
                                    if (addrs != null) {
                                        for (InetAddress a : addrs) {
                                            if (a != null && hostList.size() < 4) {
                                                hostList.add(a.getHostAddress());
                                            }
                                        }
                                    }
                                } catch (Throwable ignored) {}
                            }
                            if (hostList.isEmpty()) {
                                try {
                                    InetAddress h = si.getHost();
                                    if (h != null) {
                                        hostList.add(h.getHostAddress());
                                    }
                                } catch (Throwable ignored) {}
                            }
                        }
                        StringBuilder txtSummary = new StringBuilder("[");
                        if (si != null) {
                            try {
                                Map<String, byte[]> attrs = si.getAttributes();
                                if (attrs != null) {
                                    boolean firstAttr = true;
                                    for (Map.Entry<String, byte[]> entry : attrs.entrySet()) {
                                        if (!firstAttr) txtSummary.append(", ");
                                        firstAttr = false;
                                        String k = entry.getKey() != null ? entry.getKey().toLowerCase(Locale.ROOT) : "";
                                        byte[] rawVal = entry.getValue();
                                        String val = rawVal != null ? new String(rawVal, StandardCharsets.UTF_8) : "";
                                        if ("id".equals(k) || "deviceid".equals(k) || "mac".equals(k) || "btmac".equals(k)) {
                                            txtSummary.append(k).append('=').append(InfoDescriptorParser.maskDeviceId(val));
                                        } else if (("txtvers".equals(k) || "srcvers".equals(k)) && val.length() <= 24) {
                                            txtSummary.append(k).append('=').append(val);
                                        } else {
                                            txtSummary.append(k).append("=len:").append(val.length());
                                        }
                                    }
                                }
                            } catch (Throwable ignored) {}
                        }
                        txtSummary.append(']');
                        log.event("NSD_SERVICE_REGISTERED", "type=" + registeredType
                            + " requested_name=iPhone registered_name=" + registeredName
                            + " port=" + registeredPort
                            + " network_bound=" + (Build.VERSION.SDK_INT >= 34 && wifiNetwork != null)
                            + " hosts=" + hostList
                            + " txt=" + txtSummary);
                        if (nsdReady != null) nsdReady.countDown();
                    }
                    @Override public void onServiceUnregistered(NsdServiceInfo si) {}
                };
                nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener);
                registeredListeners.add(listener);
            }
            return nsd;
        } catch (Throwable t) {
            log.event("NSD_REGISTER_WARN", "exception=" + t.getClass().getSimpleName());
            return null;
        }
    }

    private static final class DiscoveredAirplayEndpoint {
        final String host;
        final int port;
        final String serviceName;
        DiscoveredAirplayEndpoint(String host, int port, String serviceName) {
            this.host = host;
            this.port = port;
            this.serviceName = serviceName;
        }
    }

    /**
     * Bounded active {@code _airplay._tcp.} mDNS/NSD discovery used by non-BMW multi-brand
     * headunits (Audi MIB3, VW/Porsche, Mercedes MBUX, BMW ID9, GM, Honda, aftermarket boxes)
     * that announce dynamic AirPlay RTSP ports or IPv6 endpoints.
     */
    @SuppressWarnings("deprecation")
    private static DiscoveredAirplayEndpoint discoverAirplayEndpoint(
            Context context,
            boolean allowIpv6,
            long timeoutMs,
            BooleanSupplier canceled,
            ProbeSession.Log log) {
        NsdManager nsd = null;
        NsdManager.DiscoveryListener discoveryListener = null;
        final AtomicBoolean discoveryActive = new AtomicBoolean(false);
        try {
            nsd = (NsdManager) context.getSystemService(Context.NSD_SERVICE);
            if (nsd == null) return null;
            final NsdManager nsdRef = nsd;
            final CountDownLatch foundLatch = new CountDownLatch(1);
            final AtomicReference<DiscoveredAirplayEndpoint> resultRef = new AtomicReference<>();
            final AtomicBoolean resolving = new AtomicBoolean(false);

            discoveryListener = new NsdManager.DiscoveryListener() {
                @Override public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                    discoveryActive.set(false);
                    foundLatch.countDown();
                }
                @Override public void onStopDiscoveryFailed(String serviceType, int errorCode) {
                    discoveryActive.set(false);
                }
                @Override public void onDiscoveryStarted(String serviceType) {
                    discoveryActive.set(true);
                }
                @Override public void onDiscoveryStopped(String serviceType) {
                    discoveryActive.set(false);
                }
                @Override public void onServiceLost(NsdServiceInfo serviceInfo) {}
                @Override public void onServiceFound(NsdServiceInfo serviceInfo) {
                    if (serviceInfo == null || resultRef.get() != null
                            || (canceled != null && canceled.getAsBoolean())) {
                        return;
                    }
                    if (!resolving.compareAndSet(false, true)) return;
                    try {
                        nsdRef.resolveService(serviceInfo, new NsdManager.ResolveListener() {
                            @Override public void onResolveFailed(NsdServiceInfo si, int err) {
                                resolving.set(false);
                            }
                            @Override public void onServiceResolved(NsdServiceInfo si) {
                                try {
                                    if (si != null && si.getPort() > 0) {
                                        String resolvedHost = pickResolvedHost(si, allowIpv6);
                                        if (resolvedHost != null && !resolvedHost.isEmpty()) {
                                            resultRef.compareAndSet(null,
                                                new DiscoveredAirplayEndpoint(resolvedHost, si.getPort(), si.getServiceName()));
                                            foundLatch.countDown();
                                            return;
                                        }
                                    }
                                } catch (Throwable ignored) {}
                                resolving.set(false);
                            }
                        });
                    } catch (Throwable t) {
                        resolving.set(false);
                    }
                }
            };

            long t0 = System.currentTimeMillis();
            nsd.discoverServices("_airplay._tcp.", NsdManager.PROTOCOL_DNS_SD, discoveryListener);
            long deadline = t0 + Math.max(300L, timeoutMs);
            while (foundLatch.getCount() > 0L
                    && (canceled == null || !canceled.getAsBoolean())
                    && System.currentTimeMillis() < deadline) {
                try {
                    foundLatch.await(150L, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            DiscoveredAirplayEndpoint ep = resultRef.get();
            long elapsed = System.currentTimeMillis() - t0;
            if (ep != null) {
                log.event("MDNS_AIRPLAY_DISCOVERED",
                    "host=" + ep.host + " port=" + ep.port
                        + " service=" + (ep.serviceName != null ? ep.serviceName : "airplay")
                        + " elapsed_ms=" + elapsed);
            } else {
                log.event("MDNS_AIRPLAY_DISCOVERY_EMPTY", "elapsed_ms=" + elapsed + "；将按车型默认端口候选回退探测");
            }
            return ep;
        } catch (Throwable t) {
            log.event("MDNS_AIRPLAY_DISCOVERY_WARN", "exception=" + t.getClass().getSimpleName());
            return null;
        } finally {
            if (nsd != null && discoveryListener != null && discoveryActive.get()) {
                try { nsd.stopServiceDiscovery(discoveryListener); } catch (Throwable ignored) {}
            }
        }
    }

    private static String pickResolvedHost(NsdServiceInfo si, boolean allowIpv6) {
        String ipv6Candidate = null;
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                List<InetAddress> addrs = si.getHostAddresses();
                if (addrs != null) {
                    for (InetAddress a : addrs) {
                        if (a == null || a.isLoopbackAddress()) continue;
                        if (a instanceof Inet4Address) {
                            return a.getHostAddress();
                        }
                        if (allowIpv6 && a instanceof Inet6Address && ipv6Candidate == null) {
                            ipv6Candidate = a.getHostAddress();
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }
        try {
            InetAddress h = si.getHost();
            if (h != null && !h.isLoopbackAddress()) {
                if (h instanceof Inet4Address) return h.getHostAddress();
                if (allowIpv6 && h instanceof Inet6Address && ipv6Candidate == null) {
                    ipv6Candidate = h.getHostAddress();
                }
            }
        } catch (Throwable ignored) {}
        return ipv6Candidate;
    }

    private static Socket createBoundRtspSocket(Network wifiNetwork, boolean allowNetworkBindSocket, String targetHost, String fallbackLocalIp, ProbeSession.Log log) {
        Socket socket = new Socket();
        boolean boundByNet = false;
        if (wifiNetwork != null && allowNetworkBindSocket) {
            try {
                wifiNetwork.bindSocket(socket);
                boundByNet = true;
            } catch (Throwable bindErr) {
                log.event("WIFI_SOCKET_BIND_WARN", "exception=" + bindErr.getClass().getSimpleName());
            }
        }
        boolean targetIsIpv6 = targetHost != null && targetHost.indexOf(':') >= 0;
        if (!boundByNet && !targetIsIpv6) {
            InetAddress bindAddr = RtspRunState.parseNonLoopbackIpv4(fallbackLocalIp);
            if (bindAddr != null) {
                try {
                    socket.bind(new InetSocketAddress(bindAddr, 0));
                    log.event("WIFI_LOCAL_IP_SOCKET_BOUND", "localIp=" + bindAddr.getHostAddress());
                } catch (Throwable ipBindErr) {
                    log.event("WIFI_SOCKET_BIND_WARN", "exception=" + ipBindErr.getClass().getSimpleName());
                    try { socket.close(); } catch (IOException ignored) {}
                    socket = new Socket();
                }
            }
        }
        return socket;
    }

    private static String runSingleRtspAttempt(
            Network wifiNetwork,
            boolean allowNetworkBindSocket,
            String targetHost,
            int port,
            String fallbackLocalIp,
            String controllerDeviceId,
            BooleanSupplier canceled,
            ProbeSession.Log log,
            boolean allowRecordRetry,
            boolean preRecordStreamSetup,
            boolean allowHapEncryption,
            boolean skipPairSetup,
            boolean useCarPlaySessionSetup,
            boolean forceBaselineSingleDisplay,
            boolean deferStreamSetupUntilEvent,
            Runnable onSessionSetupSuccess,
            HapPairingStore pairingStore,
            int initDisplayW,
            int initDisplayH) throws IOException {
        try (Socket socket = createBoundRtspSocket(wifiNetwork, allowNetworkBindSocket, targetHost, fallbackLocalIp, log)) {
            socket.connect(new InetSocketAddress(targetHost, port), DEFAULT_TIMEOUT_MS);
            socket.setSoTimeout(DEFAULT_TIMEOUT_MS);
            try { socket.setTcpNoDelay(true); } catch (Exception ignored) {}
            try { socket.setTrafficClass(0x88); } catch (Exception ignored) {}
            log.event("RTSP_TCP_CONNECTED", "TCP握手成功；车机在 " + targetHost + ":" + port
                + " 正常监听 AirPlay RTSP 协议 (allowRecordRetry=" + allowRecordRetry
                + ", preRecordStreamSetup=" + preRecordStreamSetup
                + ", deferStreamSetupUntilEvent=" + deferStreamSetupUntilEvent
                + ", allowHapEncryption=" + allowHapEncryption
                + ", skipPairSetup=" + skipPairSetup
                + ", useCarPlaySessionSetup=" + useCarPlaySessionSetup
                + ", baselineSingleDisplay=" + forceBaselineSingleDisplay
                + ", persistentStore=" + (pairingStore != null) + ")");

            String actualLocalIp = (socket.getLocalAddress() != null && !socket.getLocalAddress().isAnyLocalAddress())
                ? socket.getLocalAddress().getHostAddress()
                : fallbackLocalIp;

            VideoFrameSource.Factory sourceFactory = new VideoFrameSource.Factory() {
                @Override
                public VideoFrameSource create(int w, int h) {
                    return MediaCodecVideoSource.create(w, h, log, false);
                }

                @Override
                public VideoFrameSource create(int w, int h, boolean preferHevc) {
                    return MediaCodecVideoSource.create(w, h, log, preferHevc);
                }
            };
            MediaCodecVideoSource mediaSource = MediaCodecVideoSource.create(
                initDisplayW,
                initDisplayH,
                log,
                false);
            VideoFrameSource frameSource = "mediacodec:none".equals(mediaSource.describe()) ? null : mediaSource;
            if (frameSource == null) {
                mediaSource.release();
            }
            log.event("VIDEO_FRAME_SOURCE", "初始帧源=" + (frameSource != null ? frameSource.describe() : ("synthetic:" + initDisplayW + "x" + initDisplayH))
                + " init=" + initDisplayW + "x" + initDisplayH
                + " (若 /info 协商不同主屏分辨率，将自动按协商尺寸重建编码器)");
            CarPlayAccessibilityService.resetSessionState();
            CarDisplayController.resetInputState();
            log.event("HID_INJECT_STATE", "accessibility_enabled=" + CarPlayAccessibilityService.isServiceEnabled()
                + " vdisplay_daemon=" + CarDisplayController.isDaemonConnected()
                + " vdisplay_enabled=" + CarDisplayController.isVirtualDisplayModeEnabled());
            dev.carbridge.probe.domain.StreamSetupProbe.setAltVideoSourceFactory(new VideoFrameSource.Factory() {
                @Override
                public VideoFrameSource create(int w, int h) {
                    return MediaCodecVideoSource.createSecondaryAltScreen(w, h, log, false);
                }

                @Override
                public VideoFrameSource create(int w, int h, boolean preferHevc) {
                    return MediaCodecVideoSource.createSecondaryAltScreen(w, h, log, preferHevc);
                }
            });
            dev.carbridge.probe.domain.StreamSetupProbe.setNavAudioSourceFactory(
                new dev.carbridge.probe.domain.AudioFrameSource.Factory() {
                    @Override
                    public dev.carbridge.probe.domain.AudioFrameSource create(
                            dev.carbridge.probe.domain.ProbeSession.Log l) {
                        return MediaCodecAudioSource.createNavAudioSource(l);
                    }

                    @Override
                    public dev.carbridge.probe.domain.AudioFrameSource create(
                            dev.carbridge.probe.domain.ProbeSession.Log l,
                            long audioFormatMask) {
                        return MediaCodecAudioSource.createNavAudioSource(l, audioFormatMask);
                    }
                });
            dev.carbridge.probe.domain.StreamSetupProbe.setAlertRingtoneSourceFactory(
                new dev.carbridge.probe.domain.AudioFrameSource.Factory() {
                    @Override
                    public dev.carbridge.probe.domain.AudioFrameSource create(
                            dev.carbridge.probe.domain.ProbeSession.Log l) {
                        return MediaCodecAudioSource.createSynthesizedRingtoneOpusSource(l);
                    }
                });
            try {
                return RtspSession.run(socket.getInputStream(), socket.getOutputStream(), targetHost, port,
                    actualLocalIp, canceled, log, frameSource, allowRecordRetry, preRecordStreamSetup,
                    allowHapEncryption, skipPairSetup, useCarPlaySessionSetup,
                    ms -> { try { socket.setSoTimeout(ms); } catch (Exception ignored) {} },
                    pairingStore, sourceFactory, forceBaselineSingleDisplay, deferStreamSetupUntilEvent,
                    onSessionSetupSuccess, controllerDeviceId,
                    report -> {
                        dev.carbridge.probe.domain.DaemonRecoveryPolicy.HidRoute route =
                            dev.carbridge.probe.domain.DaemonRecoveryPolicy.resolveHidRoute(
                                CarDisplayController.isVirtualDisplayActive(),
                                CarDisplayController.isVirtualDisplaySessionMounted());
                        if (route == dev.carbridge.probe.domain.DaemonRecoveryPolicy.HidRoute.VIRTUAL_DISPLAY) {
                            CarDisplayController.dispatchHidReport(report, log);
                        } else if (route == dev.carbridge.probe.domain.DaemonRecoveryPolicy.HidRoute.SUPPRESS_DURING_RECOVERY) {
                            CarDisplayController.triggerRecoveryIfNeeded();
                        } else {
                            CarPlayAccessibilityService.dispatchHidReport(report, log);
                        }
                    },
                    new dev.carbridge.probe.domain.AudioFrameSource.Factory() {
                        @Override
                        public dev.carbridge.probe.domain.AudioFrameSource create(ProbeSession.Log l) {
                            return MediaCodecAudioSource.create(l);
                        }

                        @Override
                        public dev.carbridge.probe.domain.AudioFrameSource create(
                                ProbeSession.Log l, long audioFormatMask) {
                            return MediaCodecAudioSource.createForFormat(l, audioFormatMask);
                        }
                    });
            } finally {
                dev.carbridge.probe.domain.StreamSetupProbe.setAltVideoSourceFactory(null);
                dev.carbridge.probe.domain.StreamSetupProbe.setNavAudioSourceFactory(null);
                dev.carbridge.probe.domain.StreamSetupProbe.setAlertRingtoneSourceFactory(null);
                if (frameSource != null) {
                    frameSource.release();
                }
            }
        }
    }

    private WifiEndpointManager() {}
}
