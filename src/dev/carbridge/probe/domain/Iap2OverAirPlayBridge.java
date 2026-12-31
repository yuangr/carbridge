// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Pure-Java stateful bridge for Apple CarPlay's AirPlay-tunneled iAP2 messages
 * ({@code POST /command} with {@code type="iAPSendMessage"} and {@code params.data}).
 *
 * <p>Auto-detects whether the head unit wraps {@code params.data} with iAP2 link-layer
 * framing ({@code FF 55} / {@code FF 5A}) or bare iAP2 Control Session packets ({@code 40 40}),
 * maintains the WLAN iAP2 identification and MFi/device declaration sequence, and enforces hard
 * bounds on payload size, total bytes, outbound queue depth, and sanitized diagnostic logging.
 */
public final class Iap2OverAirPlayBridge {
    public static final int MAX_PAYLOAD_BYTES = 16384;
    public static final int MAX_TOTAL_BYTES = 16 * 1024 * 1024;
    public static final int MAX_OUTBOUND_QUEUE = 48;
    public static final int MAX_EVENT_LOGS = 96;
    public static final int MAX_CONSUMER_KEY_LOGS = 64;
    public static final int MAX_ROUTE_GUIDANCE_LOGS = 64;
    public static final int MAX_FT_EVENT_LOGS = 48;
    public static final int MAX_LOCATION_TELEMETRY_LOGS = 48;
    public static final int MAX_DETECTION_ECHOES = 4;
    public static final long ROUTE_GUIDANCE_HEARTBEAT_MS = 10_000L;
    private static final int PRIMARY_MANEUVER_SLOT = 0;
    private static final int SECONDARY_MANEUVER_SLOT = 1;
    public static final int MAX_PREVIEW_MANEUVERS = 2;
    private static final int LANE_GUIDANCE_SLOT = 0;

    private final String effectivePairingId;
    private final Iap2Inspector linkParser = new Iap2Inspector(true);
    private final IdentificationInspector idInspector = new IdentificationInspector();
    private final Iap2MediaHidHelper.SessionState mediaHidState = new Iap2MediaHidHelper.SessionState();
    private final Iap2FileTransferSession fileTransferSession =
        new Iap2FileTransferSession(Iap2FileTransferSession.MIN_DEVICE_TRANSFER_ID);
    private final Iap2VehicleLocationHelper.LocationSession locationSession =
        new Iap2VehicleLocationHelper.LocationSession();
    private final ArrayDeque<byte[]> outboundQueue = new ArrayDeque<>();
    private volatile Consumer<Iap2MediaHidHelper.ConsumerAction> consumerKeyListener;
    private volatile Consumer<Iap2VehicleLocationHelper.VehicleLocationSnapshot> vehicleLocationListener;

    private String detectedFraming = "none";
    private int totalBytes = 0;
    private int eventLogCount = 0;
    private int consumerKeyLogCount = 0;
    private int routeGuidanceLogCount = 0;
    private int lastLoggedRouteGuidanceState = -1;
    private int ftEventLogCount = 0;
    private int locationTelemetryLogCount = 0;
    private int detectionEchoCount = 0;

    private boolean synAckSent = false;
    private boolean idReqSent = false;
    private boolean acceptedSent = false;
    private boolean handshakeCompleted = false;
    private boolean reliableZeroTimerLink = false;
    private boolean nowPlayingSubscribed = false;
    private boolean nowPlayingInitialPending = false;
    private boolean nowPlayingWantsArtwork = true;
    private boolean publishedRealArtwork = false;
    private long lastPublishedArtworkHash = 0L;
    private int peerLocationSelectorMask = 0;
    private boolean locationSubscribed = false;
    private long lastLocationTelemetryLogMs = 0L;
    private boolean locationFirstFixLogged = false;
    private boolean locationFirstWheelLogged = false;
    private boolean routeGuidanceSubscribed = false;
    private boolean callStateSubscribed = false;
    private String lastCallStateFingerprint = null;
    private boolean routeGuidanceInitialPending = false;
    private long routeGuidanceSubscribedAtMs = 0L;
    private boolean routeGuidancePublishedActive = false;
    private boolean routeGuidancePublishedLanes = false;
    private long lastRouteGuidanceSentMs = 0L;
    private Map<Integer, Iap2RouteGuidanceHelper.RouteGuidanceComponentCaps> peerRouteGuidanceCaps =
        Collections.emptyMap();
    private java.util.Set<Integer> peerDeclaredReceiveMsgIds = null;
    private int routeGuidanceComponentId = 1;
    private boolean routeGuidanceReqSourceName = true;
    private boolean routeGuidanceReqSupportsRg = true;
    private boolean lastControlStripMode = false;
    private String lastNowPlayingFingerprint = null;
    private long lastNowPlayingProgressSec = -1L;
    private String lastRouteGuidanceUpdateFp = null;
    private String lastRouteGuidanceManeuverFp = null;
    private String lastSecondaryManeuverFp = null;
    private String lastLaneGuidanceFp = null;
    private int currentManeuverIndex = 0;
    private int secondaryManeuverIndex = -1;
    private int currentLaneGuidanceIndex = -1;
    private int remoteCtrlSession = 1;
    private int remoteFileTransferSession = 0;
    private int peerMaxOutstanding = 0;
    private int lastPeerSeq = 0;
    private int lastPeerAck = 0;
    private int nextOutSeq = 2;

    public Iap2OverAirPlayBridge(String clientPairingId) {
        this.effectivePairingId = (clientPairingId != null && !clientPairingId.trim().isEmpty())
            ? clientPairingId.trim()
            : PairingProbe.DEFAULT_PERSISTENT_PAIRING_ID;
    }

    /** Returns true once the head unit has completed iAP2 identification or subscribed to RouteGuidance. */
    public synchronized boolean isPeerIdentified() {
        return acceptedSent || routeGuidanceSubscribed || handshakeCompleted;
    }

    /** True once iAP2 authentication has genuinely succeeded (not merely 0x1D01 IdentificationAccepted). */
    public synchronized boolean isAuthCompleted() {
        return handshakeCompleted || routeGuidanceSubscribed;
    }

    public void setConsumerKeyListener(Consumer<Iap2MediaHidHelper.ConsumerAction> listener) {
        this.consumerKeyListener = listener;
    }

    public void setVehicleLocationListener(Consumer<Iap2VehicleLocationHelper.VehicleLocationSnapshot> listener) {
        this.vehicleLocationListener = listener;
    }

    /**
     * Feeds one inbound {@code iAPSendMessage} {@code params.data} payload and returns the number
     * of outbound response payloads enqueued for transmission on RTSP TCP 7000.
     */
    public int onInboundPayload(byte[] data, ProbeSession.Log log) {
        final ProbeSession.Log effLog = log != null ? log : (stage, detail) -> {};
        final List<Iap2MediaHidHelper.ConsumerAction> dispatchedActions = new ArrayList<>();
        final int added;
        synchronized (this) {
            if (data == null || data.length == 0) {
                logBounded(effLog, "RTSP_IAP2_MSG_RECEIVED", "framing=unknown len=0 head2=none reason=empty");
                return 0;
            }
            if (data.length > MAX_PAYLOAD_BYTES) {
                logBounded(effLog, "RTSP_IAP2_MSG_IGNORED", "reason=payload_limit len=" + data.length + " max=" + MAX_PAYLOAD_BYTES);
                return 0;
            }
            if (totalBytes > MAX_TOTAL_BYTES - data.length) {
                logBounded(effLog, "RTSP_IAP2_MSG_IGNORED", "reason=session_byte_limit total_bytes=" + totalBytes + " max=" + MAX_TOTAL_BYTES);
                return 0;
            }
            totalBytes += data.length;

            String head2 = formatHead2(data);
            if (isLinkFraming(data)) {
                detectedFraming = "link";
                int embeddedMsgId = DiagnosticLogPolicy.extractOutboundIap2ControlMsgId(data);
                if (embeddedMsgId != Iap2VehicleLocationHelper.MSG_LOCATION_INFORMATION) {
                    logBounded(effLog, "RTSP_IAP2_MSG_RECEIVED", "framing=link len=" + data.length + " head2=" + head2);
                }
                added = processLinkPayload(data, effLog, dispatchedActions);
            } else if (isControlFraming(data)) {
                detectedFraming = "control";
                int msgId = ((data[4] & 0xFF) << 8) | (data[5] & 0xFF);
                if (msgId != Iap2VehicleLocationHelper.MSG_LOCATION_INFORMATION) {
                    logBounded(effLog, "RTSP_IAP2_MSG_RECEIVED", String.format(Locale.ROOT,
                        "framing=control len=%d head2=%s message_id=0x%04X", data.length, head2, msgId));
                }
                added = processRawControlPayload(data, effLog, dispatchedActions);
            } else {
                if ("none".equals(detectedFraming)) {
                    detectedFraming = "unknown";
                }
                logBounded(effLog, "RTSP_IAP2_MSG_RECEIVED", "framing=unknown len=" + data.length + " head2=" + head2);
                added = 0;
            }
        }
        Consumer<Iap2MediaHidHelper.ConsumerAction> listener = consumerKeyListener;
        if (listener != null && !dispatchedActions.isEmpty()) {
            for (Iap2MediaHidHelper.ConsumerAction action : dispatchedActions) {
                try {
                    listener.accept(action);
                } catch (Throwable ignored) {}
            }
        }
        return added;
    }

    public synchronized boolean isNowPlayingSubscribed() {
        return nowPlayingSubscribed;
    }

    public synchronized boolean isNowPlayingInitialPending() {
        return nowPlayingSubscribed && nowPlayingInitialPending;
    }

    public synchronized boolean hasPendingFileTransfer() {
        return remoteFileTransferSession > 0 && fileTransferSession.hasPending();
    }

    public synchronized boolean isLocationSubscribed() {
        return locationSubscribed;
    }

    public synchronized int getPeerLocationSelectorMask() {
        return peerLocationSelectorMask;
    }

    public synchronized Iap2VehicleLocationHelper.VehicleLocationSnapshot getVehicleLocationSnapshot() {
        return locationSession.snapshot();
    }

    public synchronized String getVehicleLocationSanitizedSummary() {
        return locationSession.sanitizedSummary();
    }

    /**
     * Enqueues an iAP2 {@code 0x5001 NowPlayingUpdates} control message when subscribed and track
     * metadata/state changes (plus up to {@code 2} pending File Transfer artwork packets per poll).
     */
    public synchronized boolean pushNowPlayingUpdate(
            Iap2MediaHidHelper.NowPlayingInfo info,
            ProbeSession.Log log) {
        return pushNowPlayingUpdate(info, false, log);
    }

    /**
     * Enqueues an iAP2 {@code 0x5001 NowPlayingUpdates} control message (with optional 1Hz
     * PlaybackAttributes-only progress ticks when {@code includeProgressUpdates} is true, plus
     * up to {@code 2} pending File Transfer album-artwork packets per poll).
     */
    public synchronized boolean pushNowPlayingUpdate(
            Iap2MediaHidHelper.NowPlayingInfo info,
            boolean includeProgressUpdates,
            ProbeSession.Log log) {
        if (!nowPlayingSubscribed) {
            return false;
        }
        Iap2MediaHidHelper.NowPlayingInfo effInfo = info != null
            ? info : Iap2MediaHidHelper.NowPlayingInfo.stopped();
        final ProbeSession.Log effLog = log != null ? log : (stage, detail) -> {};
        long nowMs = System.currentTimeMillis();
        String fp = effInfo.contentFingerprint();
        long progressSec = effInfo.progressBucketSec();
        boolean enqueuedAny = false;

        if (remoteFileTransferSession > 0
                && fileTransferSession.checkTimeout(nowMs, Iap2FileTransferSession.DEFAULT_RESPONSE_TIMEOUT_MS)) {
            lastPublishedArtworkHash = 0L;
            logBounded(effLog, "AIRPLAY_IAP2_FT_TIMEOUT", "reason=peer_response_timeout");
        }

        if (nowPlayingInitialPending || !fp.equals(lastNowPlayingFingerprint)) {
            int artTransferId = -1;
            boolean canTransferArtwork = remoteFileTransferSession > 0 && nowPlayingWantsArtwork && !lastControlStripMode;
            if (effInfo.hasSession && effInfo.artworkJpeg != null && canTransferArtwork) {
                long artHash = Iap2FileTransferSession.computeArtworkHash(effInfo.artworkJpeg);
                if (!publishedRealArtwork || artHash != lastPublishedArtworkHash) {
                    artTransferId = fileTransferSession.enqueueFile(effInfo.artworkJpeg, nowMs);
                    if (artTransferId >= Iap2FileTransferSession.MIN_DEVICE_TRANSFER_ID) {
                        publishedRealArtwork = true;
                        lastPublishedArtworkHash = artHash;
                    }
                }
            } else if (canTransferArtwork && publishedRealArtwork) {
                artTransferId = fileTransferSession.enqueueEmptyClear(nowMs);
                publishedRealArtwork = false;
                lastPublishedArtworkHash = 0L;
            } else {
                lastPublishedArtworkHash = 0L;
                byte[] cancelPkt = fileTransferSession.cancelActive();
                if (cancelPkt != null && remoteFileTransferSession > 0) {
                    int cancelSeq = nextOutSeq();
                    byte[] cancelFrame = IdentityProbe.wrapSessionPayload(
                        cancelSeq, lastPeerSeq, remoteFileTransferSession, cancelPkt);
                    if (enqueueBounded(cancelFrame, effLog)) {
                        enqueuedAny = true;
                    }
                }
            }
            byte[] ctrlPayload = Iap2MediaHidHelper.buildNowPlayingUpdateControlPayload(effInfo, artTransferId);
            int seq = nextOutSeq();
            byte[] linkFrame = IdentityProbe.wrapControlPayload(seq, lastPeerSeq, remoteCtrlSession, ctrlPayload);
            if (!enqueueControlFrame(linkFrame, lastControlStripMode, effLog)) {
                return false;
            }
            lastNowPlayingFingerprint = fp;
            lastNowPlayingProgressSec = progressSec;
            nowPlayingInitialPending = false;
            enqueuedAny = true;
            logBounded(effLog, "AIRPLAY_IAP2_NOW_PLAYING_SENT", String.format(Locale.ROOT,
                "seq=%d ack=%d playing=%s hasSession=%s ctrl_len=%d title_len=%d artist_len=%d art_ft_id=%d",
                seq, lastPeerSeq, effInfo.isPlaying, effInfo.hasSession, ctrlPayload.length,
                effInfo.title.length(), effInfo.artist.length(), artTransferId));
        } else if (includeProgressUpdates && effInfo.isPlaying && progressSec != lastNowPlayingProgressSec) {
            byte[] progPayload = Iap2MediaHidHelper.buildNowPlayingProgressUpdateControlPayload(effInfo);
            int seq = nextOutSeq();
            byte[] linkFrame = IdentityProbe.wrapControlPayload(seq, lastPeerSeq, remoteCtrlSession, progPayload);
            if (enqueueControlFrame(linkFrame, lastControlStripMode, effLog)) {
                lastNowPlayingProgressSec = progressSec;
                enqueuedAny = true;
            }
        }

        if (drainReadyFileTransferChunks(nowMs, effLog) > 0) {
            enqueuedAny = true;
        }
        return enqueuedAny;
    }

    /** Pumps ready File Transfer chunks immediately without waiting for the 1s NowPlaying poll. */
    public synchronized boolean drainPendingFileTransfer(ProbeSession.Log log) {
        final ProbeSession.Log effLog = log != null ? log : (stage, detail) -> {};
        long nowMs = System.currentTimeMillis();
        if (remoteFileTransferSession > 0
                && fileTransferSession.checkTimeout(nowMs, Iap2FileTransferSession.DEFAULT_RESPONSE_TIMEOUT_MS)) {
            lastPublishedArtworkHash = 0L;
            logBounded(effLog, "AIRPLAY_IAP2_FT_TIMEOUT", "reason=peer_response_timeout");
        }
        return drainReadyFileTransferChunks(nowMs, effLog) > 0;
    }

    private int drainReadyFileTransferChunks(long nowMs, ProbeSession.Log effLog) {
        if (remoteFileTransferSession <= 0 || !fileTransferSession.hasPending()
                || outboundQueue.size() >= MAX_OUTBOUND_QUEUE - 1) {
            return 0;
        }
        int room = Math.max(0, MAX_OUTBOUND_QUEUE - outboundQueue.size());
        List<byte[]> chunks = fileTransferSession.pollChunks(
            Math.min(Iap2FileTransferSession.MAX_CHUNKS_PER_POLL, room), nowMs);
        int sent = 0;
        for (byte[] chunk : chunks) {
            int ftSeq = nextOutSeq();
            byte[] ftFrame = IdentityProbe.wrapSessionPayload(
                ftSeq, lastPeerSeq, remoteFileTransferSession, chunk);
            if (enqueueBounded(ftFrame, effLog)) {
                sent++;
            }
        }
        return sent;
    }

    /**
     * Caps total maneuvers (primary + upcoming route preview) emitted in one RouteGuidance burst
     * so {@code N * 0x5202 + 0x5201} stays strictly within the peer's iAP2 {@code max_outstanding}
     * link window (e.g. BMW MGU {@code max_outstanding=5} -> at most 3 maneuvers + 1 update = 4 frames).
     */
    public static int resolveMaxPreviewManeuvers(int headUnitManeuverCap, int peerMaxOutstanding) {
        int cap = (headUnitManeuverCap > 0)
            ? Math.min(headUnitManeuverCap, MAX_PREVIEW_MANEUVERS)
            : 2;
        if (peerMaxOutstanding > 0) {
            int windowSafe = Math.max(1, peerMaxOutstanding - 2);
            cap = Math.min(cap, windowSafe);
        }
        return Math.max(1, cap);
    }

    public synchronized boolean isRouteGuidanceSubscribed() {
        return routeGuidanceSubscribed;
    }

    public synchronized boolean isRouteGuidanceInitialPending() {
        return routeGuidanceSubscribed && routeGuidanceInitialPending;
    }

    public synchronized long getRouteGuidanceSubscribedAtMs() {
        return routeGuidanceSubscribedAtMs;
    }

    /**
     * Gates {@code 0x5204} lane-guidance frames and {@code 0x5201} lane TLVs against both peer
     * {@code 0x001E} {@code laneGuidanceCapacity} and {@code 0x1D01 0x0007} received-message allowlists.
     */
    public static boolean shouldAllowLaneGuidance(
            Iap2RouteGuidanceHelper.RouteGuidanceComponentCaps compCaps,
            java.util.Set<Integer> declaredReceiveIds) {
        if (compCaps != null && compCaps.laneGuidanceCapacity == 0) {
            return false;
        }
        boolean msg5204Declared = declaredReceiveIds != null
            && declaredReceiveIds.contains(Iap2RouteGuidanceHelper.MSG_ROUTE_GUIDANCE_LANE_GUIDANCE_UPDATE);
        if (compCaps != null && compCaps.laneGuidanceCapacity > 0) {
            return declaredReceiveIds == null || msg5204Declared;
        }
        if (declaredReceiveIds != null) {
            return msg5204Declared;
        }
        return compCaps == null;
    }

    /**
     * Enqueues iAP2 RouteGuidance messages ({@code 0x5202} before {@code 0x5201} on maneuver change)
     * when the head unit has subscribed via {@code 0x5200} and guidance state has changed.
     */
    public synchronized boolean pushRouteGuidanceUpdate(
            Iap2RouteGuidanceHelper.RouteGuidanceSnapshot rawSnap,
            ProbeSession.Log log) {
        return pushRouteGuidanceUpdate(rawSnap, log, System.currentTimeMillis());
    }

    /** Returns true once the head unit has subscribed via {@code 0x4154 StartCallStateUpdates}. */
    public synchronized boolean isCallStateSubscribed() {
        return callStateSubscribed;
    }

    /**
     * Enqueues a privacy-safe iAP2 {@code 0x4155 CallStateUpdate} when the head unit has
     * subscribed via {@code 0x4154} and the snapshot has changed.
     */
    public synchronized boolean pushCallStateUpdate(
            Iap2CallStateHelper.CallStateSnapshot snap,
            ProbeSession.Log log) {
        if (!callStateSubscribed || snap == null) {
            return false;
        }
        String fp = snap.fingerprint();
        if (fp.equals(lastCallStateFingerprint)) {
            return false;
        }
        ProbeSession.Log effLog = log != null ? log : (stage, detail) -> {};
        byte[] ctrlPayload = Iap2CallStateHelper.buildCallStateUpdateControlPayload(snap);
        int seq = nextOutSeq();
        byte[] linkFrame = IdentityProbe.wrapControlPayload(seq, lastPeerSeq, remoteCtrlSession, ctrlPayload);
        if (!enqueueControlFrame(linkFrame, lastControlStripMode, effLog)) {
            return false;
        }
        lastCallStateFingerprint = fp;
        logBounded(effLog, "AIRPLAY_IAP2_CALL_STATE_SENT",
            "seq=" + seq + " status=" + snap.status + " dir=" + snap.direction);
        return true;
    }

    /**
     * Enqueues iAP2 RouteGuidance messages using fixed maneuver slots ({@code 0}=primary,
     * {@code 1}=secondary) and fixed lane slot ({@code 0}), suppressing fabricated initial
     * {@code state=0} packets, enforcing peer {@code 0x001E} limits, and sending a 10s heartbeat.
     */
    public synchronized boolean pushRouteGuidanceUpdate(
            Iap2RouteGuidanceHelper.RouteGuidanceSnapshot rawSnap,
            ProbeSession.Log log,
            long nowMs) {
        if (!routeGuidanceSubscribed) {
            return false;
        }
        Iap2RouteGuidanceHelper.RouteGuidanceSnapshot snap = rawSnap != null
            ? rawSnap : Iap2RouteGuidanceHelper.RouteGuidanceSnapshot.idle();
        String updateFp = snap.updateFingerprint();
        if (!snap.isActiveRoute() && !routeGuidancePublishedActive) {
            routeGuidanceInitialPending = false;
            lastRouteGuidanceUpdateFp = updateFp;
            return false;
        }
        boolean heartbeatDue = snap.isActiveRoute()
            && routeGuidancePublishedActive
            && lastRouteGuidanceSentMs > 0L
            && (nowMs - lastRouteGuidanceSentMs) >= ROUTE_GUIDANCE_HEARTBEAT_MS;
        if (!routeGuidanceInitialPending && !heartbeatDue && updateFp.equals(lastRouteGuidanceUpdateFp)) {
            return false;
        }

        final ProbeSession.Log effLog = log != null ? log : (stage, detail) -> {};
        int compId = routeGuidanceComponentId > 0 ? routeGuidanceComponentId : 1;
        Iap2RouteGuidanceHelper.RouteGuidanceComponentCaps compCaps = peerRouteGuidanceCaps.get(compId);
        boolean sentManeuver = false;
        byte[] sentPayload;
        int sentSeq = 0;

        if (snap.hasManeuver()) {
            boolean allowPrimaryManeuver = compCaps == null
                || compCaps.maneuverCapacity < 0 || compCaps.maneuverCapacity >= 1;
            boolean allowSecondaryManeuver = compCaps == null
                || compCaps.maneuverCapacity < 0 || compCaps.maneuverCapacity >= 2;
            boolean allowLanes = shouldAllowLaneGuidance(compCaps, peerDeclaredReceiveMsgIds);

            String maneuverFp = snap.maneuverFingerprint();
            boolean needPrimaryManeuver = allowPrimaryManeuver
                && (routeGuidanceInitialPending || !maneuverFp.equals(lastRouteGuidanceManeuverFp));

            int maxExtraManeuvers = 0;
            if (allowSecondaryManeuver) {
                int cap = resolveMaxPreviewManeuvers(
                    compCaps != null ? compCaps.maneuverCapacity : -1,
                    peerMaxOutstanding);
                maxExtraManeuvers = Math.max(0, cap - 1);
            }
            java.util.List<Iap2RouteGuidanceHelper.SecondaryManeuver> upcomingSegs = new java.util.ArrayList<>();
            if (maxExtraManeuvers > 0) {
                if (snap.routeSegments != null && !snap.routeSegments.isEmpty()) {
                    int startIdx = snap.currentSegmentIndex >= 0 ? (snap.currentSegmentIndex + 1) : 0;
                    for (int i = startIdx; i < snap.routeSegments.size() && upcomingSegs.size() < maxExtraManeuvers; i++) {
                        Iap2RouteGuidanceHelper.SecondaryManeuver seg = snap.routeSegments.get(i);
                        if (seg != null) {
                            upcomingSegs.add(seg);
                        }
                    }
                }
                if (upcomingSegs.isEmpty() && snap.hasSecondaryManeuver()) {
                    upcomingSegs.add(snap.secondaryManeuver);
                }
            }
            boolean hasSecondary = !upcomingSegs.isEmpty();
            StringBuilder secFpSb = new StringBuilder();
            for (int i = 0; i < upcomingSegs.size(); i++) {
                if (i > 0) secFpSb.append(';');
                secFpSb.append(upcomingSegs.get(i).fingerprint());
            }
            String secFp = secFpSb.toString();
            boolean needSecondaryManeuver = hasSecondary
                && (routeGuidanceInitialPending || !secFp.equals(lastSecondaryManeuverFp));

            boolean hasLanes = allowLanes && snap.hasLaneGuidance();
            String laneFp = snap.laneFingerprint();
            boolean needLanes = hasLanes
                && (routeGuidanceInitialPending || !laneFp.equals(lastLaneGuidanceFp));

            int baseFrames = 1 + (needPrimaryManeuver ? 1 : 0) + (needLanes ? 1 : 0);
            int availableForPreview = MAX_OUTBOUND_QUEUE - outboundQueue.size() - baseFrames;
            if (availableForPreview < 0) {
                logBounded(effLog, "AIRPLAY_IAP2_QUEUE_FULL",
                    "max=" + MAX_OUTBOUND_QUEUE + " drop_msg=0x5202+0x5204+0x5201");
                return false;
            }
            if (needSecondaryManeuver && upcomingSegs.size() > availableForPreview) {
                upcomingSegs = new java.util.ArrayList<>(upcomingSegs.subList(0, Math.max(0, availableForPreview)));
                hasSecondary = !upcomingSegs.isEmpty();
                needSecondaryManeuver = hasSecondary;
            }

            int effPrimaryIdx = allowPrimaryManeuver ? PRIMARY_MANEUVER_SLOT : -1;
            if (needPrimaryManeuver) {
                byte[] manPayload = Iap2RouteGuidanceHelper.buildManeuverUpdateControlPayload(
                    compId, PRIMARY_MANEUVER_SLOT, snap, compCaps);
                int manSeq = nextOutSeq();
                byte[] manFrame = IdentityProbe.wrapControlPayload(
                    manSeq, lastPeerSeq, remoteCtrlSession, manPayload);
                if (!enqueueControlFrame(manFrame, lastControlStripMode, effLog)) {
                    return false;
                }
                lastRouteGuidanceManeuverFp = maneuverFp;
                sentManeuver = true;
            } else if (!allowPrimaryManeuver) {
                lastRouteGuidanceManeuverFp = null;
            }
            currentManeuverIndex = effPrimaryIdx;

            java.util.List<Integer> maneuverIndices = new java.util.ArrayList<>(1 + upcomingSegs.size());
            if (effPrimaryIdx >= 0) {
                maneuverIndices.add(effPrimaryIdx);
            }
            if (hasSecondary) {
                if (needSecondaryManeuver) {
                    for (int i = 0; i < upcomingSegs.size(); i++) {
                        int slot = SECONDARY_MANEUVER_SLOT + i;
                        byte[] secPayload = Iap2RouteGuidanceHelper.buildSecondaryManeuverUpdateControlPayload(
                            compId, slot, upcomingSegs.get(i), compCaps);
                        int secSeq = nextOutSeq();
                        byte[] secFrame = IdentityProbe.wrapControlPayload(
                            secSeq, lastPeerSeq, remoteCtrlSession, secPayload);
                        if (!enqueueControlFrame(secFrame, lastControlStripMode, effLog)) {
                            return false;
                        }
                    }
                    lastSecondaryManeuverFp = secFp;
                }
                for (int i = 0; i < upcomingSegs.size(); i++) {
                    maneuverIndices.add(SECONDARY_MANEUVER_SLOT + i);
                }
                secondaryManeuverIndex = SECONDARY_MANEUVER_SLOT;
            } else {
                secondaryManeuverIndex = -1;
                lastSecondaryManeuverFp = null;
            }

            int effLaneIdx = hasLanes ? LANE_GUIDANCE_SLOT : -1;
            if (hasLanes) {
                if (needLanes) {
                    byte[] lanePayload = Iap2RouteGuidanceHelper.buildLaneGuidanceUpdateControlPayload(
                        compId, LANE_GUIDANCE_SLOT, snap.lanes, "");
                    int laneSeq = nextOutSeq();
                    byte[] laneFrame = IdentityProbe.wrapControlPayload(
                        laneSeq, lastPeerSeq, remoteCtrlSession, lanePayload);
                    if (!enqueueControlFrame(laneFrame, lastControlStripMode, effLog)) {
                        return false;
                    }
                    lastLaneGuidanceFp = laneFp;
                }
                currentLaneGuidanceIndex = effLaneIdx;
            } else {
                currentLaneGuidanceIndex = -1;
                lastLaneGuidanceFp = null;
            }

            boolean clearLanes = routeGuidancePublishedLanes && effLaneIdx < 0;
            byte[] rgPayload = Iap2RouteGuidanceHelper.buildRouteGuidanceUpdateControlPayload(
                compId, maneuverIndices, effLaneIdx, snap,
                routeGuidanceReqSourceName, routeGuidanceReqSupportsRg, clearLanes, compCaps);
            int rgSeq = nextOutSeq();
            byte[] rgFrame = IdentityProbe.wrapControlPayload(
                rgSeq, lastPeerSeq, remoteCtrlSession, rgPayload);
            if (!enqueueControlFrame(rgFrame, lastControlStripMode, effLog)) {
                return false;
            }
            routeGuidancePublishedActive = snap.isActiveRoute();
            routeGuidancePublishedLanes = (effLaneIdx >= 0);
            sentPayload = rgPayload;
            sentSeq = rgSeq;
        } else {
            boolean clearLanes = routeGuidancePublishedLanes;
            byte[] rgPayload = Iap2RouteGuidanceHelper.buildRouteGuidanceUpdateControlPayload(
                compId, -1, -1, -1, snap,
                routeGuidanceReqSourceName, routeGuidanceReqSupportsRg, clearLanes, compCaps);
            int rgSeq = nextOutSeq();
            byte[] rgFrame = IdentityProbe.wrapControlPayload(
                rgSeq, lastPeerSeq, remoteCtrlSession, rgPayload);
            if (!enqueueControlFrame(rgFrame, lastControlStripMode, effLog)) {
                return false;
            }
            lastRouteGuidanceManeuverFp = null;
            currentManeuverIndex = 0;
            secondaryManeuverIndex = -1;
            lastSecondaryManeuverFp = null;
            currentLaneGuidanceIndex = -1;
            lastLaneGuidanceFp = null;
            routeGuidancePublishedActive = snap.isActiveRoute();
            routeGuidancePublishedLanes = false;
            sentPayload = rgPayload;
            sentSeq = rgSeq;
        }

        lastRouteGuidanceSentMs = nowMs;
        lastRouteGuidanceUpdateFp = updateFp;
        routeGuidanceInitialPending = false;
        boolean stateChanged = (snap.routeState != lastLoggedRouteGuidanceState);
        if (routeGuidanceLogCount < MAX_ROUTE_GUIDANCE_LOGS || stateChanged) {
            routeGuidanceLogCount++;
            lastLoggedRouteGuidanceState = snap.routeState;
            effLog.event("AIRPLAY_IAP2_ROUTE_GUIDANCE_SENT", String.format(Locale.ROOT,
                "seq=%d ack=%d comp=%d state=%d mState=%d mType=%d mIdx=%d secIdx=%d laneIdx=%d laneCount=%d sentManeuver=%s hb=%s "
                    + "segDisM=%d remDisM=%d remTimeS=%d eta=%d dstLen=%d curLen=%d nextLen=%d ctrlLen=%d dstTlvBytes=%d maneuverCount=%d",
                sentSeq, lastPeerSeq, compId, snap.routeState, snap.maneuverState,
                snap.maneuverType, currentManeuverIndex, secondaryManeuverIndex,
                currentLaneGuidanceIndex, snap.lanes.size(), sentManeuver, heartbeatDue,
                snap.segRemainDisM, snap.routeRemainDisM, snap.routeRemainTimeSec,
                snap.etaEpochSec, snap.destinationName.length(),
                snap.currentRoadName.length(), snap.afterRoadName.length(), sentPayload.length,
                guidanceMetric(sentPayload, Iap2RouteGuidanceHelper.RGD_TLV_DESTINATION_NAME),
                guidanceMetric(sentPayload, Iap2RouteGuidanceHelper.RGD_TLV_MANEUVER_COUNT)));
        }
        return true;
    }

    public static int guidanceMetric(byte[] payload, int field) {
        if (payload == null) return -1;
        for (int pos = 6; pos <= payload.length - 4; ) {
            int length = ((payload[pos] & 255) << 8) | (payload[pos + 1] & 255);
            if (length < 4 || length > payload.length - pos) return -1;
            int type = ((payload[pos + 2] & 255) << 8) | (payload[pos + 3] & 255);
            if (type == field) {
                if (type == Iap2RouteGuidanceHelper.RGD_TLV_DESTINATION_NAME) return length - 4;
                if (type == Iap2RouteGuidanceHelper.RGD_TLV_MANEUVER_COUNT && length == 6)
                    return ((payload[pos + 4] & 255) << 8) | (payload[pos + 5] & 255);
                return -1;
            }
            pos += length;
        }
        return -1;
    }

    public synchronized byte[] pollOutbound() {
        return outboundQueue.poll();
    }

    public synchronized int pendingOutboundCount() {
        return outboundQueue.size();
    }

    public synchronized boolean isHandshakeCompleted() {
        return handshakeCompleted;
    }

    public synchronized String getDetectedFraming() {
        return detectedFraming;
    }

    public synchronized boolean isReliableZeroTimerLink() {
        return reliableZeroTimerLink;
    }

    private boolean isLinkFraming(byte[] data) {
        if ("link".equals(detectedFraming)) {
            return true;
        }
        if ("control".equals(detectedFraming)) {
            return false;
        }
        return data.length >= 2
            && (data[0] & 0xFF) == 0xFF
            && ((data[1] & 0xFF) == 0x55 || (data[1] & 0xFF) == 0x5A);
    }

    private boolean isControlFraming(byte[] data) {
        if ("control".equals(detectedFraming)) {
            return true;
        }
        return data.length >= 6
            && (data[0] & 0xFF) == 0x40
            && (data[1] & 0xFF) == 0x40;
    }

    private int processLinkPayload(
            byte[] data,
            final ProbeSession.Log effLog,
            final List<Iap2MediaHidHelper.ConsumerAction> dispatchedActions) {
        final int[] added = { 0 };
        linkParser.feed(data, data.length, new Iap2Inspector.Sink() {
            @Override
            public void marker() {
                logBounded(effLog, "AIRPLAY_IAP2_DETECTION_RECEIVED", "marker=FF550200EE10");
                if (!synAckSent && detectionEchoCount < MAX_DETECTION_ECHOES) {
                    detectionEchoCount++;
                    if (enqueueBounded(Iap2Inspector.DETECTION, effLog)) {
                        added[0]++;
                        logBounded(effLog, "AIRPLAY_IAP2_DETECTION_SENT",
                            "marker=FF550200EE10 echo_count=" + detectionEchoCount);
                    }
                }
            }

            @Override
            public void frame(Iap2Inspector.Frame frame) {}

            @Override
            public void payload(Iap2Inspector.Frame f, byte[] buf, int offset, int size) {
                if ((f.control & 0x10) != 0) {
                    synAckSent = false;
                    idReqSent = false;
                    acceptedSent = false;
                    reliableZeroTimerLink = false;
                    nowPlayingSubscribed = false;
                    nowPlayingInitialPending = false;
                    lastNowPlayingFingerprint = null;
                    lastNowPlayingProgressSec = -1L;
                    fileTransferSession.cancelActive();
                    routeGuidanceSubscribed = false;
                    callStateSubscribed = false;
                    lastCallStateFingerprint = null;
                    routeGuidanceInitialPending = false;
                    routeGuidanceSubscribedAtMs = 0L;
                    routeGuidancePublishedActive = false;
                    routeGuidancePublishedLanes = false;
                    lastRouteGuidanceSentMs = 0L;
                    peerRouteGuidanceCaps = Collections.emptyMap();
                    peerDeclaredReceiveMsgIds = null;
                    routeGuidanceComponentId = 1;
                    routeGuidanceReqSourceName = true;
                    routeGuidanceReqSupportsRg = true;
                    lastRouteGuidanceUpdateFp = null;
                    lastRouteGuidanceManeuverFp = null;
                    lastSecondaryManeuverFp = null;
                    lastLaneGuidanceFp = null;
                    currentManeuverIndex = 0;
                    secondaryManeuverIndex = -1;
                    currentLaneGuidanceIndex = -1;
                    remoteCtrlSession = 1;
                    remoteFileTransferSession = 0;
                    peerMaxOutstanding = 0;
                    nowPlayingWantsArtwork = true;
                    publishedRealArtwork = false;
                    lastPublishedArtworkHash = 0L;
                    peerLocationSelectorMask = 0;
                    locationSubscribed = false;
                    lastLocationTelemetryLogMs = 0L;
                    locationFirstFixLogged = false;
                    locationFirstWheelLogged = false;
                    lastPeerSeq = 0;
                    lastPeerAck = 0;
                    nextOutSeq = 2;
                    idInspector.clear();
                    mediaHidState.reset();
                    fileTransferSession.reset();
                    locationSession.reset();
                    logBounded(effLog, "AIRPLAY_IAP2_PEER_RESET", "seq=" + f.sequence);
                    return;
                }
                if ((f.control & 0x80) != 0) {
                    if (f.syn == null) {
                        logBounded(effLog, "AIRPLAY_IAP2_SYN_REJECTED", f.summary());
                        return;
                    }
                    logBounded(effLog, "AIRPLAY_IAP2_SYN_RECEIVED", f.syn.summary());
                    if (f.syn.maxOutstanding > 0) {
                        peerMaxOutstanding = f.syn.maxOutstanding;
                    }
                    int ctrlVer = f.syn.controlVersionForProbe();
                    if (ctrlVer == 0) {
                        ctrlVer = 2;
                    }
                    int ctrlSess = f.syn.controlSessionForProbe();
                    remoteCtrlSession = ctrlSess > 0 ? ctrlSess : 1;
                    remoteFileTransferSession = f.syn.fileTransferSessionForProbe();
                    if (f.syn.maxPacket > 16) {
                        fileTransferSession.setMaxLinkPayloadBytes(f.syn.maxPacket - 10);
                    }
                    lastPeerSeq = f.sequence;
                    reliableZeroTimerLink = (f.syn.retransmitMs == 0 && f.syn.ackMs == 0 && f.syn.maxAck == 0);
                    if (!synAckSent) {
                        synAckSent = true;
                        if (enqueueBounded(LinkProbeSession.wlanSynAckResponse(f.sequence, f.syn, ctrlVer), effLog)) {
                            added[0]++;
                        }
                        logBounded(effLog, "AIRPLAY_IAP2_SYN_ACK_SENT",
                            "seq=1 ack=" + f.sequence + " session=" + remoteCtrlSession + " ver=" + ctrlVer
                            + " zero_timer=" + reliableZeroTimerLink);
                    } else if (f.control == 0xC0 && f.acknowledgment == 1 && !idReqSent) {
                        idReqSent = true;
                        if (enqueueBounded(LinkProbeSession.acknowledgment(f.sequence), effLog)) {
                            added[0]++;
                        }
                        if (enqueueBounded(IdentityProbe.request(f.sequence, remoteCtrlSession), effLog)) {
                            added[0]++;
                        }
                        nextOutSeq = 3;
                        logBounded(effLog, "AIRPLAY_IAP2_ID_REQUEST_SENT", "seq=2 ack=" + f.sequence);
                    }
                    return;
                }
                if (f.control != 0x40) {
                    return;
                }
                if (size == 0) {
                    if (f.session == 0 && f.acknowledgment == 1 && synAckSent && !idReqSent) {
                        lastPeerSeq = f.sequence;
                        lastPeerAck = f.acknowledgment;
                        idReqSent = true;
                        if (enqueueBounded(IdentityProbe.request(lastPeerSeq, remoteCtrlSession), effLog)) {
                            added[0]++;
                        }
                        nextOutSeq = 3;
                        logBounded(effLog, "AIRPLAY_IAP2_ID_REQUEST_SENT", "seq=2 ack=" + lastPeerSeq);
                    }
                    return;
                }

                lastPeerSeq = f.sequence;
                lastPeerAck = f.acknowledgment;
                int controlAdded = 0;
                if (f.session == remoteCtrlSession) {
                    controlAdded = handleControlMessage(buf, offset, size, false, effLog, dispatchedActions);
                    added[0] += controlAdded;
                } else if (remoteFileTransferSession > 0 && f.session == remoteFileTransferSession) {
                    long nowMs = System.currentTimeMillis();
                    Iap2FileTransferSession.PeerEvent ftEv =
                        fileTransferSession.onPeerPacket(buf, offset, size, nowMs);
                    if (ftEv != null) {
                        if (ftEventLogCount < MAX_FT_EVENT_LOGS) {
                            ftEventLogCount++;
                            effLog.event("AIRPLAY_IAP2_FT_PEER_CMD", String.format(Locale.ROOT,
                                "id=0x%02X cmd=%s matched=%s state=%s",
                                ftEv.transferId, ftEv.commandName, ftEv.matchedActive, fileTransferSession.getState()));
                        }
                        if (ftEv.matchedActive && ftEv.terminal) {
                            if (ftEv.command != Iap2FileTransferSession.PEER_SUCCESS) {
                                lastPublishedArtworkHash = 0L;
                            }
                            if (ftEventLogCount < MAX_FT_EVENT_LOGS) {
                                ftEventLogCount++;
                                effLog.event("AIRPLAY_IAP2_FT_COMPLETE", String.format(Locale.ROOT,
                                    "id=0x%02X status=%s bytes=%d chunks=%d elapsed_ms=%d",
                                    ftEv.transferId, ftEv.commandName,
                                    ftEv.completedBytes, ftEv.completedChunks, ftEv.completedElapsedMs));
                            }
                        }
                        if (ftEv.matchedActive && ftEv.command == Iap2FileTransferSession.PEER_START) {
                            controlAdded = drainReadyFileTransferChunks(nowMs, effLog);
                            added[0] += controlAdded;
                        }
                    }
                }
                if (controlAdded == 0 && !reliableZeroTimerLink) {
                    int ackOutSeq = idReqSent ? ((nextOutSeq - 1) & 0xFF) : LinkProbeSession.LOCAL_SEQUENCE;
                    if (enqueueOrCoalesceLinkAck(IdentityProbe.acknowledgment(lastPeerSeq, ackOutSeq), effLog)) {
                        added[0]++;
                    }
                }
            }
        });
        return added[0];
    }

    private int processRawControlPayload(
            byte[] data,
            ProbeSession.Log effLog,
            List<Iap2MediaHidHelper.ConsumerAction> dispatchedActions) {
        return handleControlMessage(data, 0, data.length, true, effLog, dispatchedActions);
    }

    private int handleControlMessage(
            byte[] data,
            int offset,
            int size,
            boolean stripToControl,
            ProbeSession.Log effLog,
            List<Iap2MediaHidHelper.ConsumerAction> dispatchedActions) {
        int added = 0;
        boolean hasHeader = size >= 6 && (data[offset] & 0xFF) == 0x40 && (data[offset + 1] & 0xFF) == 0x40;
        int msgId = hasHeader ? (((data[offset + 4] & 0xFF) << 8) | (data[offset + 5] & 0xFF)) : -1;
        int declaredLen = hasHeader ? (((data[offset + 2] & 0xFF) << 8) | (data[offset + 3] & 0xFF)) : -1;

        if (!acceptedSent && (idInspector.received() > 0 || msgId == 0x1D01)) {
            int effId = msgId >= 0 ? msgId : 0x1D01;
            int effDecl = declaredLen >= 0 ? declaredLen : idInspector.declared();
            logBounded(effLog, "AIRPLAY_IAP2_CONTROL_MSG", String.format(Locale.ROOT,
                stripToControl
                    ? "framing=control message_id=0x%04X len=%d seq=%d"
                    : "framing=link message_id=0x%04X len=%d seq=%d peer_ack=" + lastPeerAck,
                effId, size, lastPeerSeq));
            idInspector.accept(data, offset, size, effLog);
            boolean idComplete = idInspector.complete();
            if (!idComplete && idInspector.error() != null) {
                logBounded(effLog, "AIRPLAY_IAP2_ID_INSPECT_WARN", "error=" + idInspector.error());
                if (effId == 0x1D01 && effDecl >= 6 && size >= effDecl) {
                    idComplete = true;
                }
            }
            if (idComplete) {
                acceptedSent = true;
                peerLocationSelectorMask = idInspector.locationSelectorMask();
                if (peerLocationSelectorMask == 0 && effId == 0x1D01) {
                    peerLocationSelectorMask =
                        Iap2VehicleLocationHelper.parseLocationSelectorMaskFromIdentification(data, offset, size);
                }
                peerRouteGuidanceCaps = idInspector.routeGuidanceCaps();
                if (peerRouteGuidanceCaps.isEmpty() && effId == 0x1D01) {
                    peerRouteGuidanceCaps =
                        Iap2RouteGuidanceHelper.parseRouteGuidanceCapsFromIdentification(data, offset, size);
                }
                if (!peerRouteGuidanceCaps.isEmpty()) {
                    for (Iap2RouteGuidanceHelper.RouteGuidanceComponentCaps caps : peerRouteGuidanceCaps.values()) {
                        logBounded(effLog, "AIRPLAY_IAP2_RG_CAPS", caps.sanitizedSummary());
                    }
                }
                if (idInspector.hasDeclaredReceiveMessageIds()) {
                    peerDeclaredReceiveMsgIds = idInspector.declaredReceiveMessageIds();
                } else if (effId == 0x1D01) {
                    peerDeclaredReceiveMsgIds =
                        Iap2RouteGuidanceHelper.parseDeclaredReceiveMessageIdsFromIdentification(data, offset, size);
                }
                if (peerDeclaredReceiveMsgIds != null) {
                    logBounded(effLog, "AIRPLAY_IAP2_RG_MSG_CAPS",
                        "count=" + peerDeclaredReceiveMsgIds.size()
                            + " has5201=" + peerDeclaredReceiveMsgIds.contains(
                                Iap2RouteGuidanceHelper.MSG_ROUTE_GUIDANCE_UPDATE)
                            + " has5202=" + peerDeclaredReceiveMsgIds.contains(
                                Iap2RouteGuidanceHelper.MSG_ROUTE_GUIDANCE_MANEUVER_UPDATE)
                            + " has5204=" + peerDeclaredReceiveMsgIds.contains(
                                Iap2RouteGuidanceHelper.MSG_ROUTE_GUIDANCE_LANE_GUIDANCE_UPDATE));
                }
                int seq1 = nextOutSeq();
                int seq2 = nextOutSeq();
                if (enqueueControlFrame(IdentityProbe.accept(seq1, lastPeerSeq, remoteCtrlSession), stripToControl, effLog)) {
                    added++;
                }
                if (enqueueControlFrame(IdentityProbe.certificateRequest(seq2, lastPeerSeq, remoteCtrlSession), stripToControl, effLog)) {
                    added++;
                }
                logBounded(effLog, "AIRPLAY_IAP2_ACCEPT_AND_CERT_SENT",
                    "accept_seq=" + seq1 + " cert_seq=" + seq2 + " ack=" + lastPeerSeq);
            }
            return added;
        }

        if (!hasHeader) {
            return 0;
        }

        if (msgId != Iap2VehicleLocationHelper.MSG_LOCATION_INFORMATION) {
            logBounded(effLog, "AIRPLAY_IAP2_CONTROL_MSG", String.format(Locale.ROOT,
                stripToControl
                    ? "framing=control message_id=0x%04X len=%d seq=%d"
                    : "framing=link message_id=0x%04X len=%d seq=%d peer_ack=" + lastPeerAck,
                msgId, size, lastPeerSeq));
        }

        if (msgId == Iap2MediaHidHelper.MSG_START_HID) {
            Iap2MediaHidHelper.StartHidResult res = mediaHidState.onStartHid(data, offset, size);
            String hexFull = formatHexPrefix(data, offset + 6, Math.max(0, size - 6), 96);
            logBounded(effLog, "AIRPLAY_IAP2_HID_MSG", String.format(Locale.ROOT,
                "msg_id=0x6800 name=StartHID size=%d %s hex=%s", size, res.summary(), hexFull));
        } else if (msgId == Iap2MediaHidHelper.MSG_ACCESSORY_HID_REPORT) {
            String hexPreview = formatHexPrefix(data, offset + 6, Math.max(0, size - 6), 16);
            logBounded(effLog, "AIRPLAY_IAP2_HID_MSG", String.format(Locale.ROOT,
                "msg_id=0x6802 name=AccessoryHIDReport size=%d hex=%s", size, hexPreview));
            Iap2MediaHidHelper.HidReportResult rep = mediaHidState.onAccessoryHidReport(data, offset, size);
            if (!rep.risingActions.isEmpty()) {
                dispatchedActions.addAll(rep.risingActions);
            }
            if (consumerKeyLogCount < MAX_CONSUMER_KEY_LOGS) {
                consumerKeyLogCount++;
                effLog.event("AIRPLAY_IAP2_CONSUMER_KEY", String.format(Locale.ROOT,
                    "comp=%d report=%s rising=%s active=%s",
                    rep.componentId, rep.reportHex, rep.risingActions, rep.activeActions));
            }
        } else if (msgId == Iap2MediaHidHelper.MSG_STOP_HID) {
            int stoppedComp = mediaHidState.onStopHid(data, offset, size);
            logBounded(effLog, "AIRPLAY_IAP2_HID_MSG", String.format(Locale.ROOT,
                "msg_id=0x6803 name=StopHID size=%d comp=%d", size, stoppedComp));
        } else if (msgId == Iap2MediaHidHelper.MSG_START_NOW_PLAYING_UPDATES) {
            nowPlayingSubscribed = true;
            nowPlayingInitialPending = true;
            nowPlayingWantsArtwork = Iap2MediaHidHelper.parseStartNowPlayingWantsArtwork(data, offset, size);
            lastControlStripMode = stripToControl;
            lastNowPlayingFingerprint = null;
            logBounded(effLog, "AIRPLAY_IAP2_NOW_PLAYING_SUBSCRIBED",
                "size=" + size + " framing=" + (stripToControl ? "control" : "link")
                + " wants_art=" + nowPlayingWantsArtwork);
        } else if (msgId == Iap2MediaHidHelper.MSG_STOP_NOW_PLAYING_UPDATES) {
            nowPlayingSubscribed = false;
            nowPlayingInitialPending = false;
            publishedRealArtwork = false;
            lastPublishedArtworkHash = 0L;
            lastNowPlayingFingerprint = null;
            lastNowPlayingProgressSec = -1L;
            fileTransferSession.cancelActive();
            logBounded(effLog, "AIRPLAY_IAP2_NOW_PLAYING_STOPPED", "size=" + size);
        } else if (msgId == Iap2VehicleLocationHelper.MSG_LOCATION_INFORMATION) {
            long nowMs = System.currentTimeMillis();
            boolean parsed = locationSession.onLocationInformation(data, offset, size, nowMs);
            if (parsed) {
                Iap2VehicleLocationHelper.VehicleLocationSnapshot locSnap = locationSession.snapshot();
                Consumer<Iap2VehicleLocationHelper.VehicleLocationSnapshot> locListener = vehicleLocationListener;
                if (locListener != null) {
                    try {
                        locListener.accept(locSnap);
                    } catch (Throwable ignored) {}
                }
                boolean firstFix = locSnap.hasFix && !locationFirstFixLogged;
                boolean firstWheel = locSnap.hasWheelSpeed && !locationFirstWheelLogged;
                if (firstFix || firstWheel || (nowMs - lastLocationTelemetryLogMs) >= 10_000L) {
                    if (firstFix) locationFirstFixLogged = true;
                    if (firstWheel) locationFirstWheelLogged = true;
                    lastLocationTelemetryLogMs = nowMs;
                    if (locationTelemetryLogCount < MAX_LOCATION_TELEMETRY_LOGS) {
                        locationTelemetryLogCount++;
                        effLog.event("AIRPLAY_IAP2_LOCATION_TELEMETRY", locationSession.sanitizedSummary());
                    }
                }
            }
        } else if (msgId == Iap2MediaHidHelper.MSG_START_ROUTE_GUIDANCE_UPDATES) {
            Iap2RouteGuidanceHelper.StartSubscription sub =
                Iap2RouteGuidanceHelper.parseRouteGuidanceStart(data, offset, size);
            routeGuidanceSubscribed = true;
            routeGuidanceInitialPending = true;
            routeGuidanceSubscribedAtMs = System.currentTimeMillis();
            routeGuidancePublishedActive = false;
            routeGuidancePublishedLanes = false;
            lastRouteGuidanceSentMs = 0L;
            lastControlStripMode = stripToControl;
            routeGuidanceComponentId = sub.componentId;
            routeGuidanceReqSourceName = sub.requestSourceName;
            routeGuidanceReqSupportsRg = sub.requestSourceSupportsRg;
            lastRouteGuidanceUpdateFp = null;
            lastRouteGuidanceManeuverFp = null;
            lastSecondaryManeuverFp = null;
            lastLaneGuidanceFp = null;
            currentManeuverIndex = 0;
            secondaryManeuverIndex = -1;
            currentLaneGuidanceIndex = -1;
            logBounded(effLog, "AIRPLAY_IAP2_ROUTE_GUIDANCE_START",
                Iap2MediaHidHelper.summarizeRouteGuidanceStart(data, offset, size));
        } else if (msgId == Iap2MediaHidHelper.MSG_STOP_ROUTE_GUIDANCE_UPDATES) {
            routeGuidanceSubscribed = false;
            routeGuidanceInitialPending = false;
            routeGuidanceSubscribedAtMs = 0L;
            routeGuidancePublishedActive = false;
            routeGuidancePublishedLanes = false;
            lastRouteGuidanceSentMs = 0L;
            lastRouteGuidanceUpdateFp = null;
            lastRouteGuidanceManeuverFp = null;
            lastSecondaryManeuverFp = null;
            lastLaneGuidanceFp = null;
            currentManeuverIndex = 0;
            secondaryManeuverIndex = -1;
            currentLaneGuidanceIndex = -1;
            logBounded(effLog, "AIRPLAY_IAP2_ROUTE_GUIDANCE_STOP", "size=" + size);
        } else if (msgId == Iap2CallStateHelper.MSG_START_CALL_STATE_UPDATES) {
            callStateSubscribed = true;
            lastCallStateFingerprint = null;
            lastControlStripMode = stripToControl;
            logBounded(effLog, "AIRPLAY_IAP2_CALL_STATE_START",
                "size=" + size + " framing=" + (stripToControl ? "control" : "link"));
        } else if (msgId == Iap2CallStateHelper.MSG_STOP_CALL_STATE_UPDATES) {
            callStateSubscribed = false;
            lastCallStateFingerprint = null;
            logBounded(effLog, "AIRPLAY_IAP2_CALL_STATE_STOP", "size=" + size);
        }

        if (msgId == 0xAA06) {
            int s = nextOutSeq();
            if (enqueueControlFrame(IdentityProbe.certificateRequest(s, lastPeerSeq, remoteCtrlSession), stripToControl, effLog)) {
                added++;
            }
        } else if (msgId == 0xAA01) {
            int s = nextOutSeq();
            if (enqueueControlFrame(IdentityProbe.challenge(s, lastPeerSeq, remoteCtrlSession), stripToControl, effLog)) {
                added++;
            }
            logBounded(effLog, "AIRPLAY_IAP2_CHALLENGE_SENT", "seq=" + s + " ack=" + lastPeerSeq);
        } else if (msgId == 0xAA03) {
            // WLAN iAP2 declares 0x4E0C, 0x4E0A, 0x4E09, 0x4E0B (omits BT-only 0x4E0D and 0x5702).
            int s1 = nextOutSeq();
            int s2 = nextOutSeq();
            int s3 = nextOutSeq();
            int s4 = nextOutSeq();
            int s5 = nextOutSeq();
            if (enqueueControlFrame(IdentityProbe.authSuccess(s1, lastPeerSeq, remoteCtrlSession), stripToControl, effLog)) added++;
            if (enqueueControlFrame(IdentityProbe.deviceUuid(s2, lastPeerSeq, remoteCtrlSession, effectivePairingId), stripToControl, effLog)) added++;
            if (enqueueControlFrame(IdentityProbe.deviceLanguage(s3, lastPeerSeq, remoteCtrlSession), stripToControl, effLog)) added++;
            if (enqueueControlFrame(IdentityProbe.deviceName(s4, lastPeerSeq, remoteCtrlSession, "iPhone"), stripToControl, effLog)) added++;
            if (enqueueControlFrame(IdentityProbe.deviceAppInfo(s5, lastPeerSeq, remoteCtrlSession), stripToControl, effLog)) added++;
            handshakeCompleted = true;
            logBounded(effLog, "AIRPLAY_IAP2_AUTH_SUCCEEDED_SENT",
                "seq_start=" + s1 + " seq_end=" + s5 + " ack=" + lastPeerSeq);
            if (peerLocationSelectorMask != 0 && !locationSubscribed) {
                byte[] locStartCtrl = Iap2VehicleLocationHelper.buildStartLocationControlPayload(peerLocationSelectorMask);
                if (locStartCtrl != null) {
                    int locSeq = nextOutSeq();
                    byte[] locFrame = IdentityProbe.wrapControlPayload(locSeq, lastPeerSeq, remoteCtrlSession, locStartCtrl);
                    if (enqueueControlFrame(locFrame, stripToControl, effLog)) {
                        added++;
                        locationSubscribed = true;
                        locationSession.setRequestedMask(peerLocationSelectorMask);
                        logBounded(effLog, "AIRPLAY_IAP2_LOCATION_SUBSCRIBED",
                            "seq=" + locSeq + " selectors="
                            + Iap2VehicleLocationHelper.describeSelectorMask(peerLocationSelectorMask));
                    }
                }
            }
        } else if (msgId == 0xAE00 || msgId == 0x4C00) {
            int s1 = nextOutSeq();
            int s2 = nextOutSeq();
            int s3 = nextOutSeq();
            if (enqueueControlFrame(IdentityProbe.vehicleInfoUpdate(s1, lastPeerSeq, remoteCtrlSession, 4, 1, 1), stripToControl, effLog)) added++;
            if (enqueueControlFrame(IdentityProbe.vehicleInfoUpdate(s2, lastPeerSeq, remoteCtrlSession, 5, 1, 1), stripToControl, effLog)) added++;
            if (enqueueControlFrame(IdentityProbe.vehicleInfoUpdate(s3, lastPeerSeq, remoteCtrlSession, 6, 0x0062, 2), stripToControl, effLog)) added++;
            logBounded(effLog, "AIRPLAY_IAP2_VEHICLE_STATUS_SENT", "seq_start=" + s1 + " seq_end=" + s3);
        }
        return added;
    }

    /**
     * Strips the 9-byte iAP2 link header and trailing 1-byte link payload checksum from an
     * {@code IdentityProbe} link frame to obtain bare {@code 40 40 ...} Control Session bytes.
     */
    public static byte[] stripLinkFrameToControl(byte[] linkFrame) {
        if (linkFrame == null || linkFrame.length < 16) {
            return null;
        }
        if ((linkFrame[0] & 0xFF) != 0xFF || (linkFrame[1] & 0xFF) != 0x5A) {
            return null;
        }
        return Arrays.copyOfRange(linkFrame, 9, linkFrame.length - 1);
    }

    private static String formatHexPrefix(byte[] data, int offset, int len, int maxBytes) {
        if (data == null || len <= 0 || offset < 0 || offset >= data.length || maxBytes <= 0) {
            return "none";
        }
        int limit = Math.min(Math.min(len, maxBytes), data.length - offset);
        StringBuilder sb = new StringBuilder(limit * 2);
        for (int i = 0; i < limit; i++) {
            int b = data[offset + i] & 0xFF;
            if (b < 16) sb.append('0');
            sb.append(Integer.toHexString(b));
        }
        return sb.toString();
    }

    public static boolean isPureLinkAck(byte[] frame) {
        return frame != null
            && frame.length == 9
            && (frame[0] & 0xFF) == 0xFF
            && (frame[1] & 0xFF) == 0x5A
            && (frame[4] & 0xFF) == 0x40
            && (frame[7] & 0xFF) == 0;
    }

    private boolean enqueueOrCoalesceLinkAck(byte[] ackFrame, ProbeSession.Log log) {
        if (isPureLinkAck(outboundQueue.peekLast())) {
            outboundQueue.pollLast();
            outboundQueue.addLast(ackFrame);
            return false;
        }
        return enqueueBounded(ackFrame, log);
    }

    private boolean enqueueControlFrame(byte[] linkFrame, boolean stripToControl, ProbeSession.Log log) {
        byte[] out = stripToControl ? stripLinkFrameToControl(linkFrame) : linkFrame;
        if (out == null) {
            return false;
        }
        if (!stripToControl && isPureLinkAck(outboundQueue.peekLast())) {
            outboundQueue.pollLast();
        }
        return enqueueBounded(out, log);
    }

    private boolean enqueueBounded(byte[] payload, ProbeSession.Log log) {
        if (payload == null || payload.length == 0) {
            return false;
        }
        if (outboundQueue.size() >= MAX_OUTBOUND_QUEUE) {
            logBounded(log, "AIRPLAY_IAP2_QUEUE_FULL", "max=" + MAX_OUTBOUND_QUEUE + " drop_len=" + payload.length);
            return false;
        }
        outboundQueue.add(payload);
        return true;
    }

    private int nextOutSeq() {
        int s = nextOutSeq & 0xFF;
        nextOutSeq = (nextOutSeq + 1) & 0xFF;
        return s;
    }

    private void logBounded(ProbeSession.Log log, String stage, String detail) {
        if (eventLogCount < MAX_EVENT_LOGS) {
            eventLogCount++;
            log.event(stage, detail);
        }
    }

    public static String summarizeOutboundFrame(byte[] payload) {
        if (payload == null || payload.length == 0) {
            return "head2=none";
        }
        if (Arrays.equals(payload, Iap2Inspector.DETECTION)) {
            return "head2=FF55 iap_kind=detection";
        }
        if (payload.length >= 9 && (payload[0] & 0xFF) == 0xFF && (payload[1] & 0xFF) == 0x5A) {
            int ctrl = payload[4] & 0xFF;
            int seq = payload[5] & 0xFF;
            int ack = payload[6] & 0xFF;
            int sess = payload[7] & 0xFF;
            if (isPureLinkAck(payload)) {
                return "head2=FF5A iap_kind=link_ack iap_seq=" + seq + " iap_ack=" + ack;
            }
            if ((ctrl & 0x80) != 0) {
                return String.format(Locale.ROOT,
                    "head2=FF5A iap_kind=syn_ack iap_ctrl=0x%02X iap_seq=%d iap_ack=%d",
                    ctrl, seq, ack);
            }
            if (payload.length >= 16 && (payload[9] & 0xFF) == 0x40 && (payload[10] & 0xFF) == 0x40) {
                int msgId = ((payload[13] & 0xFF) << 8) | (payload[14] & 0xFF);
                return String.format(Locale.ROOT,
                    "head2=FF5A iap_ctrl=0x%02X iap_seq=%d iap_ack=%d iap_sess=%d iap_msg=0x%04X",
                    ctrl, seq, ack, sess, msgId);
            }
            if (sess >= 2 && payload.length >= 12) {
                int ftId = payload[9] & 0xFF;
                int ftCmd = payload[10] & 0xFF;
                return String.format(Locale.ROOT,
                    "head2=FF5A iap_ctrl=0x%02X iap_seq=%d iap_ack=%d iap_sess=%d ft_id=0x%02X ft_cmd=%s",
                    ctrl, seq, ack, sess, ftId, Iap2FileTransferSession.describeOutboundCommand(ftCmd));
            }
            return String.format(Locale.ROOT,
                "head2=FF5A iap_ctrl=0x%02X iap_seq=%d iap_ack=%d iap_sess=%d",
                ctrl, seq, ack, sess);
        }
        if (payload.length >= 6 && (payload[0] & 0xFF) == 0x40 && (payload[1] & 0xFF) == 0x40) {
            int msgId = ((payload[4] & 0xFF) << 8) | (payload[5] & 0xFF);
            return String.format(Locale.ROOT, "head2=4040 iap_msg=0x%04X", msgId);
        }
        return "head2=" + formatHead2(payload);
    }

    static String formatHead2(byte[] data) {
        if (data == null || data.length == 0) {
            return "none";
        }
        if (data.length == 1) {
            return String.format(Locale.ROOT, "%02X", data[0] & 0xFF);
        }
        return String.format(Locale.ROOT, "%02X%02X", data[0] & 0xFF, data[1] & 0xFF);
    }
}
