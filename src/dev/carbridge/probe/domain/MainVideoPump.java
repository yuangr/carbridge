// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.util.function.BooleanSupplier;

/**
 * Pure-Java main screen ({@code type=110}) video pump thread, adaptive bitrate controller,
 * and fallback UDP transport helper extracted from {@link StreamSetupProbe}.
 */
public final class MainVideoPump {

    private static final int MAX_INBOUND_LOGS = 20;

    private MainVideoPump() {}

    public static VideoBitrateAdapter adaptMainVideoBitrate(
            VideoBitrateAdapter adapter,
            RtspRunState st,
            VideoStreamCipher loopCipher,
            ProbeSession.Log log) {
        if (st == null || st.videoStream == null) {
            return adapter;
        }
        int nomBitrate = st.videoStream.configuredBitrateBps();
        if (nomBitrate <= 0) {
            return adapter;
        }
        boolean isHevc = st.videoStream.isHevc();
        boolean altActive = st.altScreenActive.get();
        boolean mainVideoActive = AppCatalog.isKnownVideoPackage(StreamSetupProbe.getForegroundPrimaryPackage());
        int effTarget = VideoBitrateAdapter.resolveEffectiveMainTargetBps(
            nomBitrate, altActive, mainVideoActive, isHevc);
        String capReason = altActive ? "dual_screen_cap" : "video_playback_cap";
        if (adapter == null) {
            int minFloor = isHevc
                ? VideoBitrateAdapter.MIN_HEVC_BITRATE_BPS
                : VideoBitrateAdapter.MIN_BITRATE_BPS;
            adapter = new VideoBitrateAdapter(effTarget, minFloor, true);
            if (effTarget < nomBitrate) {
                st.videoStream.updateBitrateBps(effTarget);
                log.event("VIDEO_BITRATE_ADAPTED",
                    "bitrate=" + effTarget + " prev=" + nomBitrate + " reason=" + capReason);
            }
        } else {
            int prevCapBps = adapter.getCurrentBitrateBps();
            int capBps = adapter.setTargetBitrateBps(effTarget);
            if (capBps > 0) {
                st.videoStream.updateBitrateBps(capBps);
                log.event("VIDEO_BITRATE_ADAPTED",
                    "bitrate=" + capBps + " prev=" + prevCapBps + " reason=" + capReason);
            }
        }
        long writeMs = loopCipher.getLastWriteMs();
        int prevBps = adapter.getCurrentBitrateBps();
        int nextBps = adapter.onTcpWriteSample(writeMs, System.currentTimeMillis());
        if (nextBps > 0) {
            st.videoStream.updateBitrateBps(nextBps);
            log.event("VIDEO_BITRATE_ADAPTED",
                "bitrate=" + nextBps + " prev=" + prevBps + " writeMs=" + writeMs);
        }
        return adapter;
    }

    static void startVideoUdpInboundListener(final java.net.DatagramSocket sock, final ProbeSession.Log log) {
        Thread thread = new Thread(() -> {
            byte[] buffer = new byte[2048];
            int logged = 0;
            try {
                sock.setSoTimeout(1000);
            } catch (Exception ignored) {}
            while (!sock.isClosed()) {
                try {
                    java.net.DatagramPacket pkt = new java.net.DatagramPacket(buffer, buffer.length);
                    sock.receive(pkt);
                    if (logged < MAX_INBOUND_LOGS) {
                        log.event("VIDEO_UDP_INBOUND", "车机向本机视频 UDP 端口回送数据: len=" + pkt.getLength()
                            + " from=" + pkt.getAddress().getHostAddress() + ":" + pkt.getPort());
                        logged++;
                    }
                } catch (java.net.SocketTimeoutException idle) {
                    // No inbound traffic; keep waiting until the socket closes.
                } catch (Exception e) {
                    if (sock.isClosed()) return;
                    log.event("VIDEO_UDP_LISTENER_WARN", "视频 UDP 入站监听已停止: class=" + e.getClass().getSimpleName());
                    return;
                }
            }
        }, "CarPlay-Video-Udp-Inbound");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * Returns null when an active video TCP socket is connected so traffic goes solely via TCP;
     * otherwise lazily creates the fallback UDP socket.
     */
    public static java.net.DatagramSocket selectFallbackUdpIfNoTcp(
            java.util.concurrent.atomic.AtomicReference<java.net.DatagramSocket> activeVideoUdp,
            java.net.Socket tcpSock,
            ProbeSession.Log log) {
        return selectFallbackUdpIfNoTcp(activeVideoUdp, tcpSock, null, log);
    }

    public static java.net.DatagramSocket selectFallbackUdpIfNoTcp(
            java.util.concurrent.atomic.AtomicReference<java.net.DatagramSocket> activeVideoUdp,
            java.net.Socket tcpSock,
            String localIp,
            ProbeSession.Log log) {
        if (tcpSock != null && tcpSock.isConnected() && !tcpSock.isClosed()) {
            return null;
        }
        return getOrCreateVideoUdp(activeVideoUdp, localIp, log);
    }

    /**
     * Ensures activeVideoUdp holds an open, bound DatagramSocket with inbound listener active.
     */
    public static java.net.DatagramSocket getOrCreateVideoUdp(
            java.util.concurrent.atomic.AtomicReference<java.net.DatagramSocket> activeVideoUdp,
            ProbeSession.Log log) {
        return getOrCreateVideoUdp(activeVideoUdp, null, log);
    }

    /**
     * Ensures activeVideoUdp holds an open DatagramSocket optionally bound to non-loopback {@code localIp}.
     */
    public static java.net.DatagramSocket getOrCreateVideoUdp(
            java.util.concurrent.atomic.AtomicReference<java.net.DatagramSocket> activeVideoUdp,
            String localIp,
            ProbeSession.Log log) {
        synchronized (activeVideoUdp) {
            java.net.DatagramSocket vUdp = activeVideoUdp.get();
            if (vUdp == null || vUdp.isClosed()) {
                try {
                    java.net.InetAddress bindAddr = RtspRunState.parseNonLoopbackIpv4(localIp);
                    if (bindAddr != null) {
                        try {
                            vUdp = new java.net.DatagramSocket(new java.net.InetSocketAddress(bindAddr, 0));
                        } catch (Exception bindErr) {
                            vUdp = new java.net.DatagramSocket();
                        }
                    } else {
                        vUdp = new java.net.DatagramSocket();
                    }
                    activeVideoUdp.set(vUdp);
                    if (log != null) {
                        log.event("VIDEO_UDP_LOCAL_PORT", "视频 UDP 套接字已绑定本机端口 " + vUdp.getLocalPort()
                            + "；车机若按来源端口回送数据，该端口即为唯一可观测入口");
                    }
                    startVideoUdpInboundListener(vUdp, log);
                } catch (Exception e) {
                    if (log != null) {
                        log.event("VIDEO_UDP_INIT_FAILED", "exception=" + e.getClass().getSimpleName());
                    }
                    return null;
                }
            }
            return vUdp;
        }
    }

    static Thread startVideoPumpThread(
            final RtspRunState st,
            final String targetHost,
            final java.util.concurrent.atomic.AtomicBoolean pumpStop,
            final BooleanSupplier canceled,
            final ProbeSession.Log log) {
        Thread pump = new Thread(() -> {
            long nextHeartbeat = System.currentTimeMillis();
            long nextIdleLogMs = nextHeartbeat + 10000L;
            long videoPolls = 0L;
            long realFramesSent = 0L;
            long nextAvSyncSampleMs = 0L;
            int lastAvSyncTargetMs = 0;
            long avSyncDroppedFrames = 0L;
            long lastBorrowDrainNs = 0L;
            VideoBitrateAdapter bitrateAdapter = null;
            java.net.InetAddress cachedTargetAddr = null;
            while (!pumpStop.get() && !canceled.getAsBoolean() && !st.controlClosed.get()) {
                long now = System.currentTimeMillis();
                if (cachedTargetAddr == null) {
                    try {
                        cachedTargetAddr = java.net.InetAddress.getByName(targetHost);
                    } catch (Exception ignored) {}
                }
                if (now >= nextHeartbeat) {
                    long kaInterval = 500L;
                    if (st.streamSetupSuccess.get() || st.videoPortConfirmed.get() || st.fallbackUdpStreamActive.get()) {
                        try {
                            java.net.Socket tcpSock = st.activeVideoTcp.get();
                            boolean awaitTcpPublish = st.hapControlActive
                                && st.videoPortConfirmed.get() && tcpSock == null && !st.videoTcpRefused.get();
                            if (!awaitTcpPublish && !st.isEncryptedVideoPendingCipher(tcpSock) && cachedTargetAddr != null) {
                                java.net.DatagramSocket loopUdp = selectFallbackUdpIfNoTcp(st.activeVideoUdp, tcpSock, st.localIp, log);
                                VideoStreamCipher loopCipher = (tcpSock != null) ? st.activeVideoCipher.get() : null;
                                if (loopCipher != null && loopCipher.matchesSocket(tcpSock)) {
                                    kaInterval = 1000L;
                                    if (loopCipher.hasSentCodecConfig()) {
                                        H264VideoStreamer.injectStatsHeartbeat(null, tcpSock, cachedTargetAddr, st.activeVideoPort.get(), loopCipher);
                                    }
                                } else {
                                    H264VideoStreamer.injectHeartbeat(loopUdp, tcpSock, cachedTargetAddr, st.activeVideoPort.get(), loopCipher);
                                    H264VideoStreamer.injectStatsHeartbeat(loopUdp, tcpSock, cachedTargetAddr, st.activeVideoPort.get(), loopCipher);
                                }
                            } else {
                                kaInterval = awaitTcpPublish ? 20L : 100L;
                            }
                        } catch (Exception ignored) {}
                    }
                    nextHeartbeat = now + kaInterval;
                }
                int sentNals = 0;
                boolean borrowedPause = st.screenBorrowed.get();
                if (borrowedPause) {
                    if (!st.videoSyncDelayBuffer.isEmpty()) {
                        st.videoSyncDelayBuffer.clear();
                    }
                    long borrowNowNs = System.nanoTime();
                    if (st.videoSource != null && (lastBorrowDrainNs == 0L || (borrowNowNs - lastBorrowDrainNs) >= 120_000_000L)) {
                        lastBorrowDrainNs = borrowNowNs;
                        try { st.videoSource.drainAndDiscardWhilePaused(); } catch (Throwable ignored) {}
                    }
                } else {
                    lastBorrowDrainNs = 0L;
                }
                if (!borrowedPause
                        && (st.streamSetupSuccess.get() || st.videoPortConfirmed.get() || st.fallbackUdpStreamActive.get())) {
                    try {
                        int pumpPort = st.activeVideoPort.get();
                        java.net.Socket tcpSock = st.activeVideoTcp.get();
                        boolean awaitTcpPublish = st.hapControlActive
                            && st.videoPortConfirmed.get() && tcpSock == null && !st.videoTcpRefused.get();
                        if (!awaitTcpPublish && !st.isEncryptedVideoPendingCipher(tcpSock) && cachedTargetAddr != null) {
                            java.net.DatagramSocket loopUdp = selectFallbackUdpIfNoTcp(st.activeVideoUdp, tcpSock, st.localIp, log);
                            VideoStreamCipher loopCipher = (tcpSock != null) ? st.activeVideoCipher.get() : null;
                            if (st.pendingUnborrowRefresh.compareAndSet(true, false)) {
                                st.videoSyncDelayBuffer.clear();
                                if (st.videoSource != null) {
                                    try { st.videoSource.prepareKeyFrameRefresh(); } catch (Throwable ignored) {}
                                }
                                if (loopCipher != null && loopCipher.matchesSocket(tcpSock) && loopCipher.hasSentCodecConfig()) {
                                    H264VideoStreamer.injectCodecConfigRefresh(
                                        tcpSock, pumpPort, st.activeDisplayWidth, st.activeDisplayHeight, st.videoStream, log, loopCipher);
                                } else {
                                    H264VideoStreamer.injectCodecConfigFromSource(
                                        loopUdp, tcpSock, cachedTargetAddr, pumpPort, st.activeDisplayWidth, st.activeDisplayHeight, st.videoStream, log, loopCipher);
                                }
                                int unborrowIdr = H264VideoStreamer.injectKeyFrameFromSource(
                                    loopUdp, tcpSock, cachedTargetAddr, pumpPort, st.activeDisplayWidth, st.activeDisplayHeight, st.videoStream, log, loopCipher);
                                if (unborrowIdr > 0) {
                                    sentNals += unborrowIdr;
                                    realFramesSent++;
                                }
                            }
                            int avSyncMode = RtspRunState.avSyncMode;
                            int configuredAvSyncDelayMs = RtspRunState.avSyncVideoDelayMs;
                            String activeFrontVideoPkg = StreamSetupProbe.videoPlayingInFront() ? StreamSetupProbe.getForegroundPrimaryPackage() : "";
                            boolean lowLatencyAudioActiveOrPending =
                                st.activeMainAudioStreamType == CarPlayAudioStreamer.STREAM_TYPE_MAIN_AUDIO
                                    || AudioStreamCoordinator.shouldUseLowLatencyMainAudio(st, activeFrontVideoPkg);
                            int effectiveAvSyncDelayMs = AudioStreamCoordinator.resolveEffectiveAvSyncDelayMs(
                                lowLatencyAudioActiveOrPending, avSyncMode, configuredAvSyncDelayMs, activeFrontVideoPkg);
                            st.videoSyncDelayBuffer.setTargetDelayMs(effectiveAvSyncDelayMs);
                            if (lastAvSyncTargetMs != effectiveAvSyncDelayMs) {
                                log.event("VIDEO_AV_SYNC_TARGET_CHANGED", "mode=" + avSyncMode
                                    + " configuredMs=" + configuredAvSyncDelayMs + " targetMs=" + effectiveAvSyncDelayMs);
                                nextAvSyncSampleMs = now + 3_000L;
                                lastAvSyncTargetMs = effectiveAvSyncDelayMs;
                            }
                            boolean useSyncDelayBuffer = effectiveAvSyncDelayMs > 0 || !st.videoSyncDelayBuffer.isEmpty();
                            if (!useSyncDelayBuffer) {
                                for (int drainBurst = 0; drainBurst < 4
                                        && !pumpStop.get() && !canceled.getAsBoolean() && !st.controlClosed.get()
                                        && !st.screenBorrowed.get(); drainBurst++) {
                                    if (loopCipher == null ? (videoPolls % 10L == 0L) : !loopCipher.hasSentCodecConfig()) {
                                        ProbeSession.Log cfgLog = (loopCipher != null && !loopCipher.hasSentCodecConfig()) ? log : null;
                                        H264VideoStreamer.injectCodecConfigFromSource(
                                            loopUdp, tcpSock, cachedTargetAddr, pumpPort, st.activeDisplayWidth, st.activeDisplayHeight, st.videoStream, cfgLog, loopCipher);
                                    }
                                    int nals = (drainBurst == 0)
                                        ? H264VideoStreamer.injectKeyFrameFromSource(
                                            loopUdp, tcpSock, cachedTargetAddr, pumpPort, st.activeDisplayWidth, st.activeDisplayHeight, st.videoStream, null, loopCipher)
                                        : H264VideoStreamer.injectQueuedFrameFromSource(
                                            loopUdp, tcpSock, cachedTargetAddr, pumpPort, st.activeDisplayWidth, st.activeDisplayHeight, st.videoStream, null, loopCipher);
                                    videoPolls++;
                                    if (nals <= 0) {
                                        break;
                                    }
                                    sentNals += nals;
                                    realFramesSent++;
                                    if (loopCipher != null && loopCipher.matchesSocket(tcpSock)) {
                                        bitrateAdapter = adaptMainVideoBitrate(bitrateAdapter, st, loopCipher, log);
                                    }
                                    if (realFramesSent == 1L || realFramesSent == 300L || realFramesSent % 1800L == 0L) {
                                        nextIdleLogMs = System.currentTimeMillis() + 60_000L;
                                        log.event("VIDEO_STREAM_PUMPING",
                                            "视频推流管线持续活跃: realSent=" + realFramesSent + " polls=" + videoPolls
                                            + " (实时推流)，帧源=" + st.videoStream.describe()
                                            + ", vfr=" + StreamSetupProbe.queryVfrTierLabel()
                                            + ", target=" + targetHost + ":" + pumpPort
                                            + ", fallbackUdp=" + st.fallbackUdpStreamActive.get()
                                            + ", 累计发送(含心跳/配置) " + VideoSendStats.summary());
                                    }
                                }
                            } else {
                                if (loopCipher == null ? (videoPolls % 10L == 0L) : !loopCipher.hasSentCodecConfig()) {
                                    ProbeSession.Log cfgLog = (loopCipher != null && !loopCipher.hasSentCodecConfig()) ? log : null;
                                    H264VideoStreamer.injectCodecConfigFromSource(
                                        loopUdp, tcpSock, cachedTargetAddr, pumpPort, st.activeDisplayWidth, st.activeDisplayHeight, st.videoStream, cfgLog, loopCipher);
                                }
                                boolean bufferWasEmpty = st.videoSyncDelayBuffer.isEmpty();
                                for (int pull = 0; pull < 4
                                        && !pumpStop.get() && !canceled.getAsBoolean() && !st.controlClosed.get()
                                        && !st.screenBorrowed.get(); pull++) {
                                    java.util.List<byte[]> incoming = (pull == 0 && bufferWasEmpty)
                                        ? st.videoStream.keyFrameNalUnits()
                                        : st.videoStream.pollQueuedNalUnits();
                                    if (incoming == null || incoming.isEmpty()) {
                                        break;
                                    }
                                    VideoSyncDelayBuffer.OfferResult offerRes =
                                        st.videoSyncDelayBuffer.offer(incoming, st.videoStream.isHevc());
                                    avSyncDroppedFrames += offerRes.droppedFrames;
                                    if (offerRes.needsSyncFrame) {
                                        try { st.videoStream.requestKeyFrame(); } catch (Throwable ignored) {}
                                    }
                                }
                                for (int emit = 0; emit < 4
                                        && !pumpStop.get() && !canceled.getAsBoolean() && !st.controlClosed.get()
                                        && !st.screenBorrowed.get(); emit++) {
                                    java.util.List<byte[]> readyNals = st.videoSyncDelayBuffer.pollReadyFrame();
                                    if (readyNals == null || readyNals.isEmpty()) {
                                        break;
                                    }
                                    if (loopCipher != null && !loopCipher.hasSentCodecConfig()) {
                                        H264VideoStreamer.injectCodecConfigFromSource(
                                            loopUdp, tcpSock, cachedTargetAddr, pumpPort, st.activeDisplayWidth, st.activeDisplayHeight, st.videoStream, log, loopCipher);
                                    }
                                    int nals = H264VideoStreamer.sendAccessUnitFromSource(
                                        loopUdp, tcpSock, cachedTargetAddr, pumpPort, st.activeDisplayWidth, st.activeDisplayHeight,
                                        readyNals, st.videoStream, null, loopCipher, false);
                                    videoPolls++;
                                    if (nals <= 0) {
                                        break;
                                    }
                                    sentNals += nals;
                                    realFramesSent++;
                                    if (loopCipher != null && loopCipher.matchesSocket(tcpSock)) {
                                        bitrateAdapter = adaptMainVideoBitrate(bitrateAdapter, st, loopCipher, log);
                                    }
                                    if (realFramesSent == 1L || realFramesSent == 300L || realFramesSent % 1800L == 0L) {
                                        nextIdleLogMs = System.currentTimeMillis() + 60_000L;
                                        log.event("VIDEO_STREAM_PUMPING",
                                            "视频推流管线持续活跃: realSent=" + realFramesSent + " polls=" + videoPolls
                                            + " (音画同步延时=" + effectiveAvSyncDelayMs + "ms, q=" + st.videoSyncDelayBuffer.size()
                                            + ")，帧源=" + st.videoStream.describe()
                                            + ", vfr=" + StreamSetupProbe.queryVfrTierLabel()
                                            + ", target=" + targetHost + ":" + pumpPort
                                            + ", fallbackUdp=" + st.fallbackUdpStreamActive.get()
                                            + ", 累计发送(含心跳/配置) " + VideoSendStats.summary());
                                    }
                                }
                            }
                            if (useSyncDelayBuffer && now >= nextAvSyncSampleMs) {
                                nextAvSyncSampleMs = now + 5_000L;
                                log.event("VIDEO_AV_SYNC_SAMPLE", "targetMs=" + effectiveAvSyncDelayMs
                                    + " currentMs=" + st.videoSyncDelayBuffer.effectiveDelayNs(System.nanoTime()) / 1_000_000L
                                    + " lastReleaseAgeMs=" + st.videoSyncDelayBuffer.lastReleaseAgeMs()
                                    + " queueFrames=" + st.videoSyncDelayBuffer.size()
                                    + " queueBytes=" + st.videoSyncDelayBuffer.bufferedBytes()
                                    + " droppedTotal=" + avSyncDroppedFrames);
                            }
                            if (sentNals == 0 && now >= nextIdleLogMs) {
                                nextIdleLogMs = now + 60_000L;
                                log.event("VIDEO_STREAM_PUMPING",
                                    "视频推流管线持续活跃: realSent=" + realFramesSent + " polls=" + videoPolls
                                    + " (静态保活等待新帧)，帧源=" + st.videoStream.describe()
                                    + ", vfr=" + StreamSetupProbe.queryVfrTierLabel()
                                    + ", target=" + targetHost + ":" + pumpPort
                                    + ", fallbackUdp=" + st.fallbackUdpStreamActive.get()
                                    + ", 累计发送(含心跳/配置) " + VideoSendStats.summary());
                            }
                        }
                    } catch (Exception ignored) {}
                }
                if (sentNals == 0) {
                    long idleSleepMs = borrowedPause ? 25L
                        : ((st.videoStream != null && st.videoStream.describe().startsWith("mediacodec:"))
                            ? DaemonRecoveryPolicy.VIDEO_PUMP_IDLE_SLEEP_MS : 10L);
                    if (!borrowedPause && !st.videoSyncDelayBuffer.isEmpty()) {
                        long waitMs = st.videoSyncDelayBuffer.millisUntilNextReady();
                        if (waitMs >= 0L) {
                            idleSleepMs = Math.min(idleSleepMs, Math.max(1L, Math.min(6L, waitMs)));
                        }
                    }
                    try {
                        Thread.sleep(idleSleepMs);
                    } catch (InterruptedException ie) {
                        break;
                    }
                }
            }
        }, "CarPlay-Video-Pump");
        pump.setPriority(Math.min(Thread.MAX_PRIORITY, Thread.NORM_PRIORITY + 2));
        pump.setDaemon(true);
        pump.start();
        return pump;
    }
}
