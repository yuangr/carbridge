// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * Daemon listener on the head unit event channel: ACKs RTSP/HTTP events, parses bplist
 * payloads and drives keyframe injection. Split from RtspSession at the same nesting level.
 */
public final class EventChannelListener {

    /**
     * Starts the daemon event channel reader on an already connected socket.
     */
    static void start(final java.net.Socket fEventSocket, final String targetHost, final RtspRunState st, final ProbeSession.Log log) {
        final java.util.concurrent.CountDownLatch screenGrantLatch = st.screenGrantLatch;
        final java.util.concurrent.atomic.AtomicReference<java.net.DatagramSocket> activeVideoUdp = st.activeVideoUdp;
        final java.util.concurrent.atomic.AtomicReference<java.net.Socket> activeVideoTcp = st.activeVideoTcp;
        final java.util.concurrent.atomic.AtomicInteger activeVideoPort = st.activeVideoPort;
        Thread eventThread = new Thread(() -> {
            InputStream eis = null;
            OutputStream eos = null;
            try {
                InputStream rawEis = fEventSocket.getInputStream();
                OutputStream rawEos = fEventSocket.getOutputStream();
                if (st.hapControlActive && st.hapSharedKey != null && st.hapSharedKey.length >= 32) {
                    int b0 = rawEis.read();
                    int b1 = b0 >= 0 ? rawEis.read() : -1;
                    if (b0 < 0 || b1 < 0) {
                        log.event("RTSP_EVENT_CHANNEL_EOF", "车机在发送首帧事件前关闭了 eventPort=5001 连接 (pre_first_frame_eof=true)");
                        return;
                    }
                    if (HapStreamCipher.isPlaintextRtspOrHttpPrefix(b0, b1)) {
                        PushbackInputStream pb = new PushbackInputStream(rawEis, 2);
                        pb.unread(new byte[] { (byte) b0, (byte) b1 });
                        eis = pb;
                        eos = rawEos;
                        log.event("RTSP_EVENT_CHANNEL_MODE", "Event 通道检测到明文前缀 (" + (char) b0 + (char) b1 + ")；在 HAP 控制模式下保持明文事件通信");
                    } else {
                        int blockLen = (b0 & 0xFF) | ((b1 & 0xFF) << 8);
                        if (blockLen < 1 || blockLen > HapStreamCipher.MAX_BLOCK_PLAINTEXT) {
                            throw new HapStreamCipher.HapProtocolException(false, "Event 通道首帧长度非法: " + blockLen);
                        }
                        byte[] cipherAndTag = new byte[blockLen + HapStreamCipher.TAG_BYTES];
                        HapStreamCipher.readFully(rawEis, cipherAndTag);
                        byte[] aad = new byte[] { (byte) b0, (byte) b1 };
                        byte[] nonce0 = HapStreamCipher.encodeCounterNonce(0L);
                        byte[] serverWriteKey = HapCrypto.deriveHapKey(st.hapSharedKey, "Events-Salt", "Events-Write-Encryption-Key");
                        byte[] serverReadKey = HapCrypto.deriveHapKey(st.hapSharedKey, "Events-Salt", "Events-Read-Encryption-Key");
                        byte[] firstPlain = HapCrypto.chacha20Poly1305Decrypt(serverWriteKey, nonce0, cipherAndTag, aad);
                        byte[] activeReadKey;
                        byte[] activeWriteKey;
                        String directionLabel;
                        if (firstPlain != null && firstPlain.length == blockLen) {
                            activeReadKey = serverWriteKey;
                            activeWriteKey = serverReadKey;
                            directionLabel = "Events-Write->read / Events-Read->write";
                        } else {
                            firstPlain = HapCrypto.chacha20Poly1305Decrypt(serverReadKey, nonce0, cipherAndTag, aad);
                            if (firstPlain == null || firstPlain.length != blockLen) {
                                throw new HapStreamCipher.HapProtocolException(false, "Event 通道首帧 HAP 解密校验失败 (两种密钥方向均未匹配)");
                            }
                            activeReadKey = serverReadKey;
                            activeWriteKey = serverWriteKey;
                            directionLabel = "Events-Read->read / Events-Write->write (non-swapped)";
                        }
                        log.event("RTSP_EVENT_CHANNEL_MODE", "Event 通道已启用 HAP ChaCha20-Poly1305 AEAD (" + directionLabel + ")");
                        eis = new SequenceInputStream(
                            new ByteArrayInputStream(firstPlain),
                            new HapStreamCipher.HapInputStream(rawEis, activeReadKey, 1L));
                        eos = new HapStreamCipher.HapOutputStream(rawEos, activeWriteKey);
                    }
                } else {
                    eis = rawEis;
                    eos = rawEos;
                }

                byte[] ebuf;
                DiagnosticLogPolicy.EventChannelIap2Sampler iap2EventSampler =
                    new DiagnosticLogPolicy.EventChannelIap2Sampler();
                while (!fEventSocket.isClosed() && (ebuf = readNextEventMessage(eis)) != null) {
                    int n = ebuf.length;
                    if (n > 0) {
                        String reqStr = new String(ebuf, 0, Math.min(n, 512), StandardCharsets.US_ASCII);
                        String[] lines = reqStr.split("\r\n");
                        String firstLine = lines.length > 0 ? lines[0] : "";
                        int eventCSeq = -1;
                        for (String l : lines) {
                            if (l.regionMatches(true, 0, "CSeq:", 0, 5)) {
                                try {
                                    eventCSeq = Integer.parseInt(l.substring(5).trim());
                                } catch (Exception ignored) {}
                                break;
                            }
                        }
                        // 先尝试解析事件载荷 (bplist) 以识别高频 HID 报文并避免触发逐帧刷屏日志
                        Map<String, Object> eventDict = null;
                        String payloadSummary = null;
                        String payloadParseWarn = null;
                        try {
                            int bplistIdx = -1;
                            for (int i = 0; i <= n - 8; i++) {
                                if (ebuf[i] == 'b' && ebuf[i+1] == 'p' && ebuf[i+2] == 'l' && ebuf[i+3] == 'i' && ebuf[i+4] == 's' && ebuf[i+5] == 't') {
                                    bplistIdx = i;
                                    break;
                                }
                            }
                            if (bplistIdx >= 0) {
                                byte[] plistBytes = new byte[n - bplistIdx];
                                System.arraycopy(ebuf, bplistIdx, plistBytes, 0, plistBytes.length);
                                eventDict = BinaryPlistReader.parseRootDict(plistBytes);
                                if (eventDict != null) {
                                    payloadSummary = summarizeEventPayload(eventDict);
                                }
                            }
                        } catch (Exception e) {
                            payloadParseWarn = e.getClass().getSimpleName();
                        }

                        boolean hidEvent = isHidEvent(firstLine, eventDict);
                        String eventType = (eventDict != null && eventDict.get("type") instanceof String)
                            ? (String) eventDict.get("type") : null;
                        boolean logEvent = !hidEvent
                            && iap2EventSampler.shouldLog(eventType, payloadParseWarn != null);
                        if (logEvent) {
                            log.event("RTSP_EVENT_RECEIVED", "车机事件通道推送: " + firstLine + (eventCSeq >= 0 ? " cseq=" + eventCSeq : "") + " len=" + n);
                            if (payloadSummary != null) {
                                log.event("RTSP_EVENT_PAYLOAD", payloadSummary);
                            } else if (payloadParseWarn != null) {
                                log.event("RTSP_EVENT_PAYLOAD_WARN", "exception=" + payloadParseWarn);
                            }
                        }

                        // 宝马实证时序（085004 & 第 54 轮对账）：车机通过 TCP 事件通道下发 POST /command，
                        // 必须立即在微秒级完成 200 OK ACK 回复，绝不能让后续密集的视频关键帧连灌阻塞 TCP ACK 的发送时机！
                        if (firstLine.startsWith("POST") || firstLine.startsWith("GET")) {
                            byte[] ackBody = null;
                            if (eventDict != null && "changeModes".equals(eventDict.get("type"))) {
                                ackBody = buildAckForChangeModes(
                                    eventDict,
                                    st != null && st.carPlayWifiAudioActive,
                                    st != null && st.telephonyActive.get(),
                                    st != null && st.turnByTurnActive.get());
                            }
                            int ackLen = ackBody != null ? ackBody.length : 0;
                            StringBuilder ackSb = new StringBuilder();
                            if (firstLine.contains("RTSP/")) {
                                ackSb.append("RTSP/1.0 200 OK\r\n");
                            } else {
                                ackSb.append("HTTP/1.1 200 OK\r\n");
                            }
                            if (eventCSeq >= 0) {
                                ackSb.append("CSeq: ").append(eventCSeq).append("\r\n");
                            }
                            if (ackLen > 0) {
                                ackSb.append("Content-Type: application/x-apple-binary-plist\r\n");
                            }
                            ackSb.append("Content-Length: ").append(ackLen).append("\r\n\r\n");
                            byte[] ackHdr = ackSb.toString().getBytes(StandardCharsets.US_ASCII);
                            eos.write(ackHdr);
                            if (ackLen > 0) {
                                eos.write(ackBody);
                            }
                            eos.flush();
                            if (logEvent) {
                                log.event("RTSP_EVENT_ACK_SENT", "已向车机即时回复事件响应 (status=200" + (eventCSeq >= 0 ? " cseq=" + eventCSeq : "") + " body_len=" + ackLen + ")");
                            }
                        }

                        // 车机下发 POST /command 时解除初始等待；仅在未能解析为结构化 bplist 时回退按字符串关键字触发 modesChanged
                        if (firstLine.contains("POST /command") || reqStr.contains("take") || reqStr.contains("screen") || firstLine.contains("command")) {
                            screenGrantLatch.countDown();
                            if (eventDict == null && (reqStr.contains("take") || reqStr.contains("screen"))) {
                                st.pendingModesChanged.set(true);
                            }
                        }

                        // 依据事件类型调度视频关键帧连灌、主屏接管重申或 HID 解码记录
                        dispatchParsedEvent(firstLine, eventDict, targetHost, st, log);
                    }
                }
                if (!fEventSocket.isClosed()) {
                    log.event("RTSP_EVENT_CHANNEL_EOF", "车机已关闭 eventPort 事件连接 (EOF)");
                }
            } catch (Exception e) {
                if (!fEventSocket.isClosed()) {
                    log.event("RTSP_EVENT_CLIENT_DISCONNECT", "exception=" + e.getClass().getSimpleName());
                }
            } finally {
                try { fEventSocket.close(); } catch (Exception ignored) {}
                if (eis != null) {
                    try { eis.close(); } catch (Exception ignored) {}
                }
                if (eos != null) {
                    try { eos.close(); } catch (Exception ignored) {}
                }
            }
        }, "CarPlay-Event-Listener");
        eventThread.setPriority(Math.min(Thread.MAX_PRIORITY, Thread.NORM_PRIORITY + 2));
        eventThread.setDaemon(true);
        eventThread.start();
    }

    public static boolean isHidEvent(String firstLine, Map<String, Object> eventDict) {
        if (firstLine != null && firstLine.contains("/hidSendReport")) {
            return true;
        }
        return eventDict != null && "hidSendReport".equals(eventDict.get("type"));
    }

    /** Returns true when a {@code requestUI} URL represents a non-destructive short BACK press. */
    public static boolean shouldIgnoreRequestedUiUrl(String url) {
        return url != null && "oem:back".equalsIgnoreCase(url.trim());
    }

    /** Handles parsed inbound RTSP/HTTP bplist events (forceKeyFrame, requestUI, changeModes, changeUIContext, modesChanged, hidSendReport). */
    public static void dispatchParsedEvent(Map<String, Object> eventDict, String targetHost, RtspRunState st, ProbeSession.Log log) {
        dispatchParsedEvent(null, eventDict, targetHost, st, log);
    }

    /** Overload carrying the request line so direct {@code POST /hidSendReport} endpoints are handled alongside {@code POST /command}. */
    public static void dispatchParsedEvent(String requestLine, Map<String, Object> eventDict, String targetHost, RtspRunState st, ProbeSession.Log log) {
        boolean hidRequestLine = requestLine != null && requestLine.contains("/hidSendReport");
        if (eventDict == null && !hidRequestLine) return;
        Object typeObj = eventDict != null ? eventDict.get("type") : null;
        if (hidRequestLine || "hidSendReport".equals(typeObj)) {
            handleHidSendReport(requestLine, eventDict, st, log);
            return;
        }
        maybeDispatchNightMode(eventDict, log);
        if ("forceKeyFrame".equals(typeObj)) {
            String reqUuid = extractEventUuid(eventDict);
            if (reqUuid != null && st.altDisplayUuid != null
                    && !st.altDisplayUuid.isEmpty()
                    && reqUuid.equalsIgnoreCase(st.altDisplayUuid)) {
                if (st.altScreenClosedByStopUi.get() && !st.altScreenShowUiReceived.get()) return;
                st.altScreenKeyFrameRequested.set(true);
                if (st.altScreenShowUiReceived.get()) {
                    st.altScreenPaused.set(false);
                }
                VideoFrameSource altSrc = st.altVideoSource;
                if (altSrc != null) {
                    try { altSrc.requestKeyFrame(); } catch (Throwable ignored) {}
                }
                if (!st.altScreenActive.get()) {
                    st.altScreenReopenRequested.set(true);
                }
                log.event("RTSP_ALT_SCREEN_FORCE_KEYFRAME_RECEIVED",
                    "收到仪表盘副屏 forceKeyFrame (uuid=" + reqUuid
                        + " active=" + st.altScreenActive.get()
                        + " paused=" + st.altScreenPaused.get() + ")；立即刷新副屏 SPS/PPS 与 IDR 关键帧");
                return;
            }
            if (st.deferStreamSetupUntilEvent
                    && !st.screenGrantRequested.get()
                    && !st.videoPortConfirmed.get()
                    && !st.grantStreamSetupDone.get()) {
                log.event("RTSP_FORCE_KEYFRAME_DEFERRED",
                    "收到主屏接管前 forceKeyFrame；保持控制通道静默等待 requestUI 完成 modesChanged(Controller) 后再发起 SETUP /1");
                return;
            }
            log.event("RTSP_FORCE_KEYFRAME_RECEIVED", "车机在事件通道主动索要 H.264 IDR 关键帧！即时高频连灌注入 (出画面就绪)");
            if (!st.videoPortConfirmed.get() && !st.streamSetupSuccess.get() && !st.grantStreamSetupDone.get()) {
                st.pendingEventStreamSetup.set(true);
            }
            triggerBurstIfVideoReady(targetHost, st, log, "forceKeyFrame");
        } else if ("requestUI".equals(typeObj)) {
            st.cancelStartupAutoJump();
            log.event("RTSP_REQUEST_UI_RECEIVED", "收到车机 requestUI，等待控制线程处理主屏授权和流协商");
            st.videoStreamTornDownByTake.set(false);
            st.screenGrantRequested.set(true);
            st.carRequestedUiOrGrant.set(true);
            Object paramsObj = eventDict.get("params");
            if (paramsObj instanceof Map) {
                Object u = ((Map<?, ?>) paramsObj).get("url");
                if (u instanceof String && !((String) u).trim().isEmpty()) {
                    String trimmed = ((String) u).trim();
                    if (shouldIgnoreRequestedUiUrl(trimmed)) {
                        st.requestedUiUrl.set(null);
                        log.event("RTSP_REQUEST_UI_OEM_BACK_IGNORED",
                            "收到非破坏性 requestUI(oem:back)，保持 CarPlay 激活且不下发 changeUIContext");
                    } else {
                        st.requestedUiUrl.set(trimmed);
                    }
                } else {
                    st.requestedUiUrl.set(null);
                }
            } else {
                st.requestedUiUrl.set(null);
            }
            st.pendingModesChanged.set(true);
            triggerBurstIfVideoReady(targetHost, st, log, "requestUI");
        } else if ("changeModes".equals(typeObj)) {
            long screenTt = resourceTransferType(eventDict, 1L);
            long audioTt = resourceTransferType(eventDict, 2L);
            if (audioTt >= 0L) {
                if (audioTt == 1L || audioTt == 3L) {
                    st.mainAudioOwnershipEpoch.incrementAndGet();
                    if (!st.mainAudioBorrowedByCar.getAndSet(true)) {
                        st.mainAudioBorrowedSinceMs = System.currentTimeMillis();
                    }
                } else if (audioTt == 2L || audioTt == 4L) {
                    st.mainAudioOwnershipEpoch.incrementAndGet();
                    if (st.mainAudioBorrowedByCar.getAndSet(false)) {
                        long borrowedForMs = st.mainAudioBorrowedSinceMs > 0L
                            ? Math.max(0L, System.currentTimeMillis() - st.mainAudioBorrowedSinceMs)
                            : 0L;
                        st.mainAudioBorrowedSinceMs = 0L;
                        st.mainAudioResyncRequested.set(true);
                        if (borrowedForMs >= 3_000L
                                && st.activeMainAudioStreamType == CarPlayAudioStreamer.STREAM_TYPE_MAIN_HIGH_AUDIO) {
                            st.mainAudioRebuildRequested.set(true);
                        }
                    }
                }
            }
            if (screenTt < 0L && audioTt >= 0L) {
                log.event("RTSP_CHANGE_MODES_DIRECTION",
                    "车机 changeModes 方向: resource=mainAudio(2) transferType=" + audioTt
                        + (audioTt == 1 ? " (车机收回音频 take)"
                           : audioTt == 2 ? " (车机释放音频 untake)"
                           : audioTt == 3 ? " (车机暂借音频 borrow)"
                           : audioTt == 4 ? " (车机归还音频 unborrow)"
                           : " (音频模式变更)")
                        + " borrowed=" + st.mainAudioBorrowedByCar.get());
                return;
            }
            long transferType = screenTt >= 0L ? screenTt : firstTransferType(eventDict);
            if (transferType < 0L) {
                log.event("RTSP_CHANGE_MODES_DIRECTION",
                    "车机 changeModes 方向: 无资源切换 (仅应用状态更新 " + summarizeEventPayload(eventDict) + ")；保持当前主屏状态");
                return;
            }
            log.event("RTSP_CHANGE_MODES_DIRECTION", "车机 changeModes 方向: transferType=" + transferType
                + (transferType == 3 ? " (车机借出/暂借主屏 borrow)"
                   : transferType == 1 ? " (车机收回主屏资源 take)"
                   : transferType == 2 ? " (车机释放主屏资源 untake)"
                   : transferType == 4 ? " (车机归还/恢复状态 unborrow/recover)"
                   : " (未识别)"));
            if (transferType == 1L || transferType == 3L) st.cancelStartupAutoJump();
            if (transferType == 1L) {
                // 车机永久接管 (take)：取消未执行的 Controller 申报并让屏，调度流级 TEARDOWN 以便后续重入重建
                if (st.screenBorrowed.getAndSet(false)) {
                    StreamSetupProbe.notifyMainScreenBorrowChanged(false);
                }
                st.pendingModesChanged.set(false);
                st.pendingEventStreamSetup.set(false);
                st.screenGrantRequested.set(false);
                boolean hasStream = st.videoPortConfirmed.get()
                    || st.streamSetupSuccess.get()
                    || st.grantStreamSetupDone.get()
                    || st.activeVideoTcp.get() != null;
                if (hasStream) {
                    st.pendingStreamTeardown.set(true);
                    st.videoStreamTornDownByTake.set(true);
                }
                log.event("RTSP_CHANGE_MODES_RELEASED",
                    "车机发起 take 收回主屏；已应答 entity=2/permanentEntity=2 让屏，不再重申 Controller (teardownScheduled="
                        + hasStream + ")");
            } else if (transferType == 3L) {
                boolean hasStream = st.videoPortConfirmed.get()
                    || st.streamSetupSuccess.get()
                    || st.grantStreamSetupDone.get()
                    || st.activeVideoTcp.get() != null;
                if (hasStream) {
                    // Keep the live type=110 TCP video socket open during temporary screen borrow
                    // (e.g. BMW reverse camera / PDC / native overlay): pause frame pumping instead
                    // of tearing down the stream so unborrow(4) resumes immediately with avcC + IDR.
                    st.screenBorrowed.set(true);
                    StreamSetupProbe.notifyMainScreenBorrowChanged(true);
                    st.pendingUnborrowRefresh.set(false);
                    st.pendingModesChanged.set(false);
                    st.pendingEventStreamSetup.set(false);
                    log.event("RTSP_CHANGE_MODES_BORROW_PAUSED",
                        "车机借出主屏 (borrow) 时暂停推流并保活 TCP 视频通道（不发 TEARDOWN），等待 unborrow(4) 瞬时恢复");
                } else {
                    // If a prior unborrow(4)/rebuild was already queued before SETUP finished,
                    // re-arm screenBorrowed so the next unborrow(4) still rebuilds type=110.
                    boolean interruptedRebuild = st.pendingModesChanged.get()
                        || st.pendingEventStreamSetup.get()
                        || st.isScreenGrantRequested();
                    if (interruptedRebuild) {
                        st.screenBorrowed.set(true);
                    }
                    st.pendingModesChanged.set(false);
                    st.pendingEventStreamSetup.set(false);
                    log.event("RTSP_CHANGE_MODES_BORROW_DEFERRED",
                        "车机在视频流尚未建立前发起 borrow(3) 借屏；保持静默等待后续 requestUI/unborrow 触发建流，不抢发 modesChanged/SETUP"
                            + (interruptedRebuild ? " (preserveBorrowed=true)" : ""));
                }
            } else {
                st.carRequestedUiOrGrant.set(true);
                if (st.videoSource != null) {
                    try { st.videoSource.requestKeyFrame(); } catch (Throwable ignored) {}
                }
                if (st.screenBorrowed.compareAndSet(true, false)) {
                    StreamSetupProbe.notifyMainScreenBorrowChanged(false);
                    java.net.Socket liveTcp = st.activeVideoTcp.get();
                    boolean tcpAlive = liveTcp != null && !liveTcp.isClosed() && liveTcp.isConnected();
                    if (tcpAlive) {
                        st.pendingUnborrowRefresh.set(true);
                        log.event("RTSP_CHANGE_MODES_UNBORROW_RESUME",
                            "收到车机归还主屏 (transferType=" + transferType + ")；TCP 视频流仍存活，交由视频泵线程顺序刷新 Codec Config 与 IDR 恢复画面");
                    } else {
                        st.screenGrantRequested.set(true);
                        st.pendingModesChanged.set(true);
                        log.event("RTSP_CHANGE_MODES_UNBORROW_REBUILD",
                            "收到车机归还主屏 (transferType=" + transferType + ")；原视频通道已关闭，重新声明 Controller 并重建 Stream SETUP /1");
                    }
                } else if (st.videoStreamTornDownByTake.compareAndSet(true, false)
                        && !st.videoPortConfirmed.get()
                        && st.activeVideoTcp.get() == null
                        && !st.pendingModesChanged.get()) {
                    st.screenGrantRequested.set(true);
                    st.pendingModesChanged.set(true);
                    log.event("RTSP_CHANGE_MODES_RECOVER_REBUILD",
                        "收到车机归还/释放主屏 (transferType=" + transferType
                            + ") 且当前无活跃视频流（可能紧接 take 之后）；重新声明 Controller 并重建 Stream SETUP /1");
                } else {
                    log.event("RTSP_CHANGE_MODES_RECEIVED", "收到车机模式释放/恢复通知 (transferType=" + transferType + ")；不重申抢屏，仅在推流就绪时刷新关键帧");
                    triggerBurstIfVideoReady(targetHost, st, log, "changeModes");
                }
            }
        } else if ("changeUIContext".equals(typeObj)) {
            st.carRequestedUiOrGrant.set(true);
            log.event("RTSP_CHANGE_UI_CONTEXT_RECEIVED", "车机已切换 CarPlay UI 上下文 (" + summarizeEventPayload(eventDict) + ")！仅连灌刷新 Codec Config 与 IDR，不回射 changeUIContext");
            if (!st.deferStreamSetupUntilEvent && !st.grantStreamSetupDone.get()) {
                st.pendingModesChanged.set(true);
            }
            triggerBurstIfVideoReady(targetHost, st, log, "changeUIContext");
        } else if ("modesChanged".equals(typeObj)) {
            log.event("RTSP_MODES_CHANGED_EVENT_RECEIVED", "车机在事件通道下发 modesChanged (" + summarizeEventPayload(eventDict) + ")！");
            if (!st.grantStreamSetupDone.get()) {
                st.pendingModesChanged.set(true);
            }
            triggerBurstIfVideoReady(targetHost, st, log, "modesChanged");
        } else if ("setNightMode".equals(typeObj)) {
            // Already dispatched via maybeDispatchNightMode above.
        } else if ("showUI".equals(typeObj)) {
            Object paramsObj = eventDict.get("params");
            String urlStr = null;
            String uuidStr = null;
            if (paramsObj instanceof Map) {
                Map<?, ?> pMap = (Map<?, ?>) paramsObj;
                Object u = pMap.get("url");
                if (u != null) urlStr = String.valueOf(u);
                Object id = pMap.get("uuid");
                if (id != null) uuidStr = String.valueOf(id);
            } else {
                if (eventDict.get("url") != null) urlStr = String.valueOf(eventDict.get("url"));
                if (eventDict.get("uuid") != null) uuidStr = String.valueOf(eventDict.get("uuid"));
            }
            if (DaemonRecoveryPolicy.shouldIgnoreAltScreenEventUuid(st.altDisplayUuid, uuidStr)) {
                log.event("RTSP_ALT_SCREEN_UUID_MISMATCH_IGNORED",
                    "event=showUI uuid=" + uuidStr + " expected=" + st.altDisplayUuid);
                return;
            }
            if (urlStr != null && !urlStr.trim().isEmpty()) {
                st.altShowUiOptions = ClusterMapLayout.parseShowUiOptions(urlStr);
            }
            st.clusterScene.incrementAndGet();
            boolean activeNow = st.altScreenActive.get();
            boolean wasPaused = st.altScreenPaused.getAndSet(false);
            st.altScreenPausedSinceMs.set(0L);
            if (activeNow) {
                if (wasPaused) {
                    st.altScreenIdrResetRequested.set(true);
                }
            } else {
                st.altScreenIdrResetRequested.set(false);
            }
            st.altScreenVisibleBeforePeerClose.set(false);
            st.altScreenShowUiReceived.set(true);
            st.altScreenKeyFrameRequested.set(true);
            st.altScreenNavEverActive = false;
            st.altScreenNavEndedSinceMs = 0L;
            st.altScreenClosedByStopUi.set(false);
            st.altScreenTornDownOnNavEnd.set(false);
            VideoFrameSource altSrc = st.altVideoSource;
            if (altSrc != null) {
                try { altSrc.requestKeyFrame(); } catch (Throwable ignored) {}
            }
            if (!st.altScreenActive.get() || st.altScreenTeardownPending.get() || st.altScreenStopRequested.get()) {
                st.altScreenReSuggestPending.set(false);
                st.altScreenReopenRequested.set(true);
            } else {
                st.altScreenStopRequested.set(false);
            }
            StreamSetupProbe.notifyClusterShowUi(st);
            log.event("RTSP_ALT_SCREEN_SHOW_UI",
                "收到车机 showUI：仪表盘副屏地图窗口已就绪 showCompass="
                    + st.altShowUiOptions.showCompass + " showEta=" + st.altShowUiOptions.showEta
                    + " active=" + st.altScreenActive.get()
                    + " wasPaused=" + wasPaused
                    + " teardownPending=" + st.altScreenTeardownPending.get()
                    + " uuid=" + (uuidStr != null ? uuidStr : "none")
                    + " url=" + (urlStr != null ? urlStr : "none"));
        } else if ("stopUI".equals(typeObj)) {
            Object paramsObj = eventDict.get("params");
            String urlStr = null;
            String uuidStr = null;
            if (paramsObj instanceof Map) {
                Map<?, ?> pMap = (Map<?, ?>) paramsObj;
                Object u = pMap.get("url");
                if (u != null) urlStr = String.valueOf(u);
                Object id = pMap.get("uuid");
                if (id != null) uuidStr = String.valueOf(id);
            } else {
                if (eventDict.get("url") != null) urlStr = String.valueOf(eventDict.get("url"));
                if (eventDict.get("uuid") != null) uuidStr = String.valueOf(eventDict.get("uuid"));
            }
            if (DaemonRecoveryPolicy.shouldIgnoreAltScreenEventUuid(st.altDisplayUuid, uuidStr)) {
                log.event("RTSP_ALT_SCREEN_UUID_MISMATCH_IGNORED",
                    "event=stopUI uuid=" + uuidStr + " expected=" + st.altDisplayUuid);
                return;
            }
            boolean activeNow = st.altScreenActive.get();
            // Keep the type=111 cluster stream and TCP 6031 alive across stopUI (Media<->Map switch):
            // across BMW iDrive 8.5 real-car logs, CarBridge's TEARDOWN type=111 permanently poisons
            // subsequent type=111 SETUPs for the session, whereas keepAlive=true resumes cleanly
            // via showUI + forceKeyFrame (avcC refresh + live IDR). Only set altScreenIdrResetRequested
            // when activeNow==true so an inactive stopUI never leaves a stale reset flag.
            st.altScreenPaused.set(true);
            st.altScreenPausedSinceMs.compareAndSet(0L, System.currentTimeMillis());
            st.clusterScene.incrementAndGet();
            st.altScreenIdrResetRequested.set(activeNow);
            st.altScreenReopenRequested.set(false);
            st.altScreenReSuggestPending.set(false);
            st.altScreenClosedByPeer.set(false);
            st.altScreenVisibleBeforePeerClose.set(false);
            st.altScreenReconnectNotBeforeMs.set(0L);
            st.altScreenReconnectAttempts.set(0);
            st.altScreenKeyFrameRequested.set(false);
            st.altScreenShowUiReceived.set(false);
            st.altScreenClosedByStopUi.set(true);
            st.altScreenTornDownOnNavEnd.set(false);
            log.event("RTSP_ALT_SCREEN_STOP_UI",
                "收到车机 stopUI：暂停仪表盘副屏地图推流并保持通道保活 (active=" + activeNow
                    + " paused=true teardownScheduled=false keepAlive=true"
                    + " idrReset=" + activeNow
                    + " uuid=" + (uuidStr != null ? uuidStr : "none")
                    + " url=" + (urlStr != null ? urlStr : "none") + ")");
        } else if ("requestSiri".equals(typeObj)) {
            int siriAction = -1;
            Object paramsObj = eventDict.get("params");
            if (paramsObj instanceof Map) {
                Object sa = ((Map<?, ?>) paramsObj).get("siriAction");
                if (sa instanceof Number) siriAction = ((Number) sa).intValue();
            } else if (eventDict.get("siriAction") instanceof Number) {
                siriAction = ((Number) eventDict.get("siriAction")).intValue();
            }
            log.event("RTSP_REQUEST_SIRI_RECEIVED", "siriAction=" + siriAction);
            StreamSetupProbe.requestCarMicOrVoiceAssist(st, siriAction, log);
        } else if ("iAPSendMessage".equals(typeObj)) {
            Object paramsObj = eventDict.get("params");
            Object dataObj = (paramsObj instanceof Map) ? ((Map<?, ?>) paramsObj).get("data") : null;
            if (dataObj instanceof byte[]) {
                st.getOrCreateIap2Bridge().onInboundPayload((byte[]) dataObj, log);
            } else {
                log.event("RTSP_IAP2_MSG_IGNORED", "reason=no_data");
            }
        }
    }

    private static String extractEventUuid(Map<String, Object> eventDict) {
        if (eventDict == null) return null;
        Object paramsObj = eventDict.get("params");
        if (paramsObj instanceof Map) {
            Object u = ((Map<?, ?>) paramsObj).get("uuid");
            if (u instanceof String && !((String) u).trim().isEmpty()) {
                return ((String) u).trim();
            }
        }
        Object top = eventDict.get("uuid");
        if (top instanceof String && !((String) top).trim().isEmpty()) {
            return ((String) top).trim();
        }
        return null;
    }

    private static void maybeDispatchNightMode(Map<String, Object> eventDict, ProbeSession.Log log) {
        if (eventDict == null) return;
        Object nm = eventDict.get("nightMode");
        if (nm == null) {
            Object paramsObj = eventDict.get("params");
            if (paramsObj instanceof Map) {
                nm = ((Map<?, ?>) paramsObj).get("nightMode");
            }
        }
        boolean night;
        if (nm instanceof Boolean) {
            night = ((Boolean) nm).booleanValue();
        } else if (nm instanceof Number) {
            night = ((Number) nm).intValue() != 0;
        } else {
            return;
        }
        if (log != null) {
            log.event("RTSP_NIGHT_MODE_CHANGED", "nightMode=" + night);
        }
        StreamSetupProbe.notifyNightMode(night);
    }

    private static void handleHidSendReport(
            String requestLine,
            Map<String, Object> eventDict,
            RtspRunState st,
            ProbeSession.Log log) {
        String pathTag = (requestLine != null && requestLine.contains("/hidSendReport"))
            ? "hidSendReport"
            : "command";
        Map<?, ?> params = (eventDict != null && eventDict.get("params") instanceof Map)
            ? (Map<?, ?>) eventDict.get("params")
            : null;
        String uuid = extractHidUuid(params);
        if (uuid == null && eventDict != null) {
            uuid = extractHidUuid(eventDict);
        }
        byte[] report = extractHidReportBytes(params);
        if (report == null && eventDict != null) {
            report = extractHidReportBytes(eventDict);
        }
        if (report != null && report.length > 0 && st != null) {
            st.anyHidInputReceived = true;
            st.videoStreamOpenedByStartupAutoJump.set(false);
            st.videoSyncDelayBuffer.notifyUserTouch();
        }
        st.hidDecoder.onReport(pathTag, uuid, report, System.currentTimeMillis(), log, st.hidEventListener);
    }

    private static String extractHidUuid(Map<?, ?> map) {
        if (map == null) return null;
        Object v = map.get("uuid");
        if (v == null) v = map.get("hidDeviceUUID");
        return v != null ? String.valueOf(v) : null;
    }

    private static byte[] extractHidReportBytes(Map<?, ?> map) {
        if (map == null) return null;
        Object v = map.get("hidReport");
        if (v == null) v = map.get("report");
        if (v == null) v = map.get("data");
        return (v instanceof byte[]) ? (byte[]) v : null;
    }

    /** Injects IDR burst only after video transport socket exists, using TCP alone when TCP is connected. */
    private static void triggerBurstIfVideoReady(String targetHost, RtspRunState st, ProbeSession.Log log, String triggerEvent) {
        if (st.pendingUnborrowRefresh.get()) {
            log.event("RTSP_EVENT_DEFER_KEYFRAME", "事件=" + triggerEvent
                + " 抵达时存在待执行的 unborrow 顺序刷新；交由视频泵线程先刷新 Codec Config 与 IDR");
            return;
        }
        java.net.Socket tcp = st.activeVideoTcp.get();
        boolean tcpActive = tcp != null && tcp.isConnected() && !tcp.isClosed();
        if (st.isEncryptedVideoPendingCipher(tcp)) {
            log.event("RTSP_EVENT_DEFER_KEYFRAME", "事件=" + triggerEvent
                + " 抵达时 ChaCha20 视频流密钥尚未绑定就绪；等待握手加密通道初始化");
            return;
        }
        java.net.DatagramSocket udp = tcpActive ? null : st.activeVideoUdp.get();
        if (udp == null && !tcpActive) {
            log.event("RTSP_EVENT_DEFER_KEYFRAME", "事件=" + triggerEvent
                + " 抵达时视频 Socket 尚未建立 (streamSetupSuccess=" + st.streamSetupSuccess.get()
                + ", port=" + st.activeVideoPort.get() + ")；延后至 Stream SETUP 就绪后推流");
            return;
        }
        try {
            java.net.InetAddress tAddr = java.net.InetAddress.getByName(targetHost);
            int burstCount = (tcpActive && "forceKeyFrame".equals(triggerEvent)) ? 2 : 5;
            H264VideoStreamer.injectBurstKeyFramesFromSource(
                udp, tcpActive ? tcp : null, tAddr, st.activeVideoPort.get(),
                st.activeDisplayWidth,
                st.activeDisplayHeight,
                burstCount, st.videoStream, log, tcpActive ? st.activeVideoCipher.get() : null);
        } catch (Exception ex) {
            log.event("RTSP_KEYFRAME_INJECT_ERR", "trigger=" + triggerEvent + " exception=" + ex.getClass().getSimpleName());
        }
    }

    /**
     * Reads one complete RTSP/HTTP event request (headers plus exact Content-Length body) from {@code is}.
     * Returns {@code null} on clean end-of-stream before the next request header.
     */
    static byte[] readNextEventMessage(InputStream is) throws IOException {
        ByteArrayOutputStream headerBuf = new ByteArrayOutputStream();
        int b;
        int matches = 0;
        while ((b = is.read()) != -1) {
            headerBuf.write(b);
            if (headerBuf.size() > RtspMessage.MAX_HEADER_BYTES) {
                throw new IOException("Event header limit exceeded (" + RtspMessage.MAX_HEADER_BYTES + " bytes)");
            }
            if (b == '\n') {
                byte[] raw = headerBuf.toByteArray();
                int len = raw.length;
                if (len >= 4 && raw[len - 4] == '\r' && raw[len - 3] == '\n' && raw[len - 2] == '\r' && raw[len - 1] == '\n') {
                    matches = 4;
                    break;
                } else if (len >= 2 && raw[len - 2] == '\n' && raw[len - 1] == '\n') {
                    matches = 2;
                    break;
                }
            }
        }
        if (matches == 0) {
            return headerBuf.size() == 0 ? null : headerBuf.toByteArray();
        }
        byte[] hdr = headerBuf.toByteArray();
        String hdrText = new String(hdr, 0, hdr.length - matches, StandardCharsets.US_ASCII);
        int contentLength = 0;
        for (String line : hdrText.split("\r?\n")) {
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase("Content-Length")) {
                try { contentLength = Integer.parseInt(line.substring(colon + 1).trim()); } catch (NumberFormatException ignored) {}
                break;
            }
        }
        if (contentLength <= 0) {
            return hdr;
        }
        if (contentLength > RtspMessage.MAX_BODY_BYTES) {
            throw new IOException("Event body exceeds limit: " + contentLength);
        }
        byte[] body = new byte[contentLength];
        HapStreamCipher.readFully(is, body);
        byte[] full = new byte[hdr.length + body.length];
        System.arraycopy(hdr, 0, full, 0, hdr.length);
        System.arraycopy(body, 0, full, hdr.length, body.length);
        return full;
    }

    public static byte[] buildAckForChangeModes(Map<String, Object> eventDict) {
        return buildAckForChangeModes(eventDict, false);
    }

    /**
     * Builds a protocol-compliant changeModes ACK reporting post-transfer entities per transferType:
     * 1 (take) -> Accessory(2) permanent & current; 3 (borrow) -> Accessory(2) current, Controller(1) permanent;
     * 2 (untake) / 4 (unborrow) -> Controller(1) current & permanent.
     */
    public static byte[] buildAckForChangeModes(Map<String, Object> eventDict, boolean audioControllerDefault) {
        return buildAckForChangeModes(eventDict, audioControllerDefault, false, false);
    }

    public static byte[] buildAckForChangeModes(
            Map<String, Object> eventDict,
            boolean audioControllerDefault,
            boolean phoneCallActive,
            boolean turnByTurnActive) {
        long screenEntity = 1L;
        long screenPerm = 1L;
        long audioEntity = audioControllerDefault ? 1L : 2L;
        long audioPerm = audioControllerDefault ? 1L : 2L;
        try {
            Object params = eventDict != null ? eventDict.get("params") : null;
            Object resources = (params instanceof Map) ? ((Map<?, ?>) params).get("resources") : null;
            if (resources instanceof List) {
                for (Object item : (List<?>) resources) {
                    if (!(item instanceof Map)) continue;
                    Map<?, ?> res = (Map<?, ?>) item;
                    Object ridObj = res.get("resourceID");
                    Object ttObj = res.get("transferType");
                    if (!(ridObj instanceof Number) || !(ttObj instanceof Number)) continue;
                    long rid = ((Number) ridObj).longValue();
                    long tt = ((Number) ttObj).longValue();
                    long entity = (tt == 1L || tt == 3L) ? 2L : 1L;
                    long perm = (tt == 1L) ? 2L : 1L;
                    if (rid == 1L) {
                        screenEntity = entity;
                        screenPerm = perm;
                    } else if (rid == 2L) {
                        audioEntity = entity;
                        audioPerm = perm;
                    }
                }
            }
        } catch (Exception ignored) {}
        return RtspMessage.buildChangeModesResponsePlist(
            screenEntity, screenPerm, audioEntity, audioPerm, phoneCallActive, turnByTurnActive);
    }

    public static String summarizeEventPayload(Map<String, Object> eventDict) {
        if (eventDict == null) return "none";
        java.util.List<String> rootKeys = new java.util.ArrayList<>(eventDict.keySet());
        java.util.Collections.sort(rootKeys);
        Object typeObj = eventDict.get("type");
        StringBuilder sb = new StringBuilder();
        sb.append("type=").append(typeObj instanceof String ? typeObj : "none");
        sb.append(" keys=").append(rootKeys);
        Object paramsObj = eventDict.get("params");
        if (paramsObj instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> pm = (Map<String, Object>) paramsObj;
            java.util.List<String> paramKeys = new java.util.ArrayList<>();
            for (Object k : pm.keySet()) {
                if (k != null) paramKeys.add(k.toString());
            }
            java.util.Collections.sort(paramKeys);
            sb.append(" param_keys=").append(paramKeys);
            Object u = pm.get("url");
            if (u instanceof String) {
                String uStr = ((String) u).trim();
                sb.append(" url_empty=").append(uStr.isEmpty());
                if (!uStr.isEmpty()) {
                    sb.append(" url_len=").append(uStr.length());
                    sb.append(" url_scheme=").append(classifyUrlScheme(uStr));
                }
            }
            Object reason = pm.get("reasonStr");
            if (reason instanceof String) {
                String rStr = ((String) reason).trim();
                if (!rStr.isEmpty()) {
                    sb.append(" reason_len=").append(rStr.length());
                    sb.append(" reason_tag=").append(classifyReasonTag(rStr));
                }
            }
            Object dataObj = pm.get("data");
            if (dataObj instanceof byte[]) {
                byte[] d = (byte[]) dataObj;
                sb.append(" data_len=").append(d.length);
                if (d.length >= 2) {
                    sb.append(" head2=").append(Iap2OverAirPlayBridge.formatHead2(d).toLowerCase(java.util.Locale.ROOT));
                }
            }
            Object hidRep = pm.get("hidReport");
            if (hidRep instanceof byte[]) {
                sb.append(" hid_report_len=").append(((byte[]) hidRep).length);
            }
        }
        Object rootHidRep = eventDict.get("hidReport");
        if (rootHidRep instanceof byte[]) {
            sb.append(" hid_report_len=").append(((byte[]) rootHidRep).length);
        }
        long tt = firstTransferType(eventDict);
        if (tt >= 0L) {
            sb.append(" transferType=").append(tt);
        }
        String resSummary = summarizeResources(eventDict);
        if (!resSummary.isEmpty()) {
            sb.append(" resources=[").append(resSummary).append(']');
        }
        return sb.toString();
    }

    private static final String[] ALLOWLISTED_URL_SCHEMES = new String[] {
        "mobilephone", "maps", "music", "messages", "nowplaying",
        "carplay", "bmw", "oem", "tel", "sms", "audio", "nav", "home", "menu"
    };

    private static final String[] ALLOWLISTED_REASON_TAGS = new String[] {
        "ScreenUnborrow", "ScreenUntake", "ScreenBorrow", "ScreenTake",
        "UserInitiated", "InitialModes", "NativeUI", "CarUI",
        "PhoneCall", "Siri", "Speech", "Reverse", "Camera", "Parking",
        "PDC", "Alert", "Popup", "Exit", "Timeout"
    };

    private static String classifyUrlScheme(String url) {
        int colonIdx = url.indexOf(':');
        if (colonIdx <= 0) return "other";
        String candidate = url.substring(0, colonIdx).trim().toLowerCase(java.util.Locale.ROOT);
        for (String allowed : ALLOWLISTED_URL_SCHEMES) {
            if (allowed.equals(candidate)) {
                return allowed;
            }
        }
        return "other";
    }

    private static String classifyReasonTag(String reason) {
        String lower = reason.toLowerCase(java.util.Locale.ROOT);
        for (String tag : ALLOWLISTED_REASON_TAGS) {
            if (lower.contains(tag.toLowerCase(java.util.Locale.ROOT))) {
                return tag;
            }
        }
        return "hash:" + shortSha256Hex(reason);
    }

    private static String shortSha256Hex(String raw) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(8);
            for (int i = 0; i < 4 && i < digest.length; i++) {
                int b = digest[i] & 0xFF;
                if (b < 16) hex.append('0');
                hex.append(Integer.toHexString(b));
            }
            return hex.toString();
        } catch (Exception ignored) {
            return "00000000";
        }
    }

    /**
     * Reads {@code params.resources[0].transferType} from a changeModes payload.
     *
     * @return the numeric transfer type, or -1 when the payload does not carry one
     */
    private static long firstTransferType(Map<String, Object> eventDict) {
        return resourceTransferType(eventDict, 1L);
    }

    /** Returns {@code transferType} for {@code targetResourceId} inside {@code params.resources}, or -1 if absent. */
    public static long resourceTransferType(Map<String, Object> eventDict, long targetResourceId) {
        try {
            Object params = eventDict.get("params");
            if (!(params instanceof Map)) return -1L;
            Object resources = ((Map<?, ?>) params).get("resources");
            if (!(resources instanceof List) || ((List<?>) resources).isEmpty()) return -1L;
            for (Object item : (List<?>) resources) {
                if (!(item instanceof Map)) continue;
                Map<?, ?> resource = (Map<?, ?>) item;
                Object resourceId = resource.get("resourceID");
                Object transferType = resource.get("transferType");
                if (resourceId instanceof Number && ((Number) resourceId).longValue() == targetResourceId) {
                    return (transferType instanceof Number) ? ((Number) transferType).longValue() : -1L;
                }
            }
            return -1L;
        } catch (Exception ignored) {
            return -1L;
        }
    }

    private static String summarizeResources(Map<String, Object> eventDict) {
        try {
            Object params = eventDict.get("params");
            if (!(params instanceof Map)) return "";
            Object resources = ((Map<?, ?>) params).get("resources");
            if (!(resources instanceof List) || ((List<?>) resources).isEmpty()) return "";
            StringBuilder sb = new StringBuilder();
            for (Object item : (List<?>) resources) {
                if (!(item instanceof Map)) continue;
                Map<?, ?> resource = (Map<?, ?>) item;
                Object ridObj = resource.get("resourceID");
                Object ttObj = resource.get("transferType");
                if (sb.length() > 0) sb.append(',');
                sb.append(ridObj instanceof Number ? ((Number) ridObj).longValue() : -1L)
                    .append(":tt=")
                    .append(ttObj instanceof Number ? ((Number) ttObj).longValue() : -1L);
            }
            return sb.toString();
        } catch (Exception ignored) {
            return "";
        }
    }
}
