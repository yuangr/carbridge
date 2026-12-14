// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java iAP2 File Transfer session state machine for CarPlay {@code NowPlayingUpdates}
 * album artwork (Device -> Accessory transfer IDs {@code 0x80..0xFF}, 12-byte {@code SETUP} with
 * {@code 0x0002} artwork type suffix, peer {@code START/PAUSE/CANCEL/SUCCESS/FAILURE} handshake,
 * and bitflag data chunks {@code 0x80 / 0x00 / 0x40 / 0xC0}). Zero {@code android.*} dependencies.
 */
public final class Iap2FileTransferSession {

    public static final int MAX_ARTWORK_BYTES = 262_144;
    public static final int CHUNK_PAYLOAD_BYTES = 2000;
    public static final int MAX_CHUNKS_PER_POLL = 6;
    public static final long DEFAULT_RESPONSE_TIMEOUT_MS = 10_000L;

    public static final int MIN_DEVICE_TRANSFER_ID = 0x80;
    public static final int MAX_DEVICE_TRANSFER_ID = 0xFF;

    public static final int ARTWORK_TYPE_HI = 0x00;
    public static final int ARTWORK_TYPE_LO = 0x02;

    /** Outbound data packet bitflags (iAP2 File Transfer Datagram Type). */
    public static final int TYPE_DATA = 0x00;
    public static final int TYPE_FIRST_DATA = 0x80;
    public static final int TYPE_LAST_DATA = 0x40;
    public static final int TYPE_FIRST_AND_LAST = 0xC0;

    /** Outbound control datagram types. */
    public static final int TYPE_CANCEL = 0x02;
    public static final int TYPE_PAUSE = 0x03;
    public static final int TYPE_SETUP = 0x04;

    /** Inbound peer command types (2-byte {@code [transferId, cmd]}). */
    public static final int PEER_START = 0x01;
    public static final int PEER_CANCEL = 0x02;
    public static final int PEER_PAUSE = 0x03;
    public static final int PEER_SUCCESS = 0x05;
    public static final int PEER_FAILURE = 0x06;

    public enum State {
        IDLE,
        SETUP_QUEUED,
        AWAITING_START,
        SENDING,
        PAUSED,
        AWAITING_FINISH
    }

    public static final class PeerEvent {
        public final int transferId;
        public final int command;
        public final boolean matchedActive;
        public final String commandName;
        public final int completedBytes;
        public final int completedChunks;
        public final long completedElapsedMs;
        public final boolean terminal;

        PeerEvent(int transferId, int command, boolean matchedActive,
                  int completedBytes, int completedChunks, long completedElapsedMs, boolean terminal) {
            this.transferId = transferId;
            this.command = command;
            this.matchedActive = matchedActive;
            this.commandName = describePeerCommand(command);
            this.completedBytes = completedBytes;
            this.completedChunks = completedChunks;
            this.completedElapsedMs = completedElapsedMs;
            this.terminal = terminal;
        }
    }

    private final ArrayDeque<byte[]> controlPackets = new ArrayDeque<>();
    private int nextTransferId;
    private int activeTransferId = -1;
    private byte[] activeData = null;
    private int activeOffset = 0;
    private int activeChunksSent = 0;
    private long activeStartedAtMs = 0L;
    private boolean emptyClearTransfer = false;
    private boolean emptyEndSent = false;
    private int maxChunkBytes = CHUNK_PAYLOAD_BYTES;
    private State state = State.IDLE;
    private long stateSinceMs = 0L;

    public Iap2FileTransferSession() {
        this(MIN_DEVICE_TRANSFER_ID);
    }

    public Iap2FileTransferSession(int initialTransferId) {
        this.nextTransferId = normalizeDeviceTransferId(initialTransferId);
    }

    private static int normalizeDeviceTransferId(int id) {
        if (id >= MIN_DEVICE_TRANSFER_ID && id <= MAX_DEVICE_TRANSFER_ID) {
            return id;
        }
        return MIN_DEVICE_TRANSFER_ID | (id & 0x7F);
    }

    public synchronized void setMaxLinkPayloadBytes(int maxLinkPayload) {
        if (maxLinkPayload > 2) {
            this.maxChunkBytes = Math.max(64, Math.min(CHUNK_PAYLOAD_BYTES, maxLinkPayload - 2));
        } else {
            this.maxChunkBytes = CHUNK_PAYLOAD_BYTES;
        }
    }

    public synchronized int getMaxChunkBytes() {
        return maxChunkBytes;
    }

    /**
     * Stages {@code fileData} (JPEG album artwork, capped at {@value #MAX_ARTWORK_BYTES} bytes)
     * as a 12-byte {@link #TYPE_SETUP} packet. Data chunks are NOT emitted until the head unit
     * responds with {@link #PEER_START} ({@code 0x01}) on the File Transfer session.
     *
     * @return assigned Device->Accessory transfer ID {@code [0x80..0xFF]}, or {@code -1} if invalid.
     */
    public synchronized int enqueueFile(byte[] fileData) {
        return enqueueFile(fileData, 0L);
    }

    /** Fast deterministic 64-bit FNV-1a content hash for artwork deduplication across play/pause. */
    public static long computeArtworkHash(byte[] fileData) {
        if (fileData == null || fileData.length == 0) {
            return 0L;
        }
        long hash = 0xcbf29ce484222325L;
        for (int i = 0; i < fileData.length; i++) {
            hash ^= (fileData[i] & 0xFFL);
            hash *= 0x100000001b3L;
        }
        hash ^= fileData.length;
        return hash == 0L ? 1L : hash;
    }

    public synchronized int enqueueFile(byte[] fileData, long nowMs) {
        if (fileData == null || fileData.length == 0 || fileData.length > MAX_ARTWORK_BYTES) {
            return -1;
        }
        queueCancelIfActive();
        int transferId = allocateTransferId();
        activeTransferId = transferId;
        activeData = fileData.clone();
        activeOffset = 0;
        activeChunksSent = 0;
        activeStartedAtMs = nowMs;
        emptyClearTransfer = false;
        emptyEndSent = false;
        state = State.SETUP_QUEUED;
        stateSinceMs = nowMs;
        controlPackets.add(buildSetupPacket(transferId, activeData.length));
        return transferId;
    }

    /**
     * Stages a zero-byte artwork transfer to clear stale head-unit cover art.
     * Upon peer {@link #PEER_START}, emits a 2-byte {@code [id, 0xC0]} packet.
     */
    public synchronized int enqueueEmptyClear(long nowMs) {
        queueCancelIfActive();
        int transferId = allocateTransferId();
        activeTransferId = transferId;
        activeData = new byte[0];
        activeOffset = 0;
        activeChunksSent = 0;
        activeStartedAtMs = nowMs;
        emptyClearTransfer = true;
        emptyEndSent = false;
        state = State.SETUP_QUEUED;
        stateSinceMs = nowMs;
        controlPackets.add(buildSetupPacket(transferId, 0L));
        return transferId;
    }

    /**
     * Processes a 2-byte inbound File Transfer control datagram from the head unit
     * ({@code [transferId, cmd]}).
     */
    public synchronized PeerEvent onPeerPacket(byte[] data, int offset, int size, long nowMs) {
        if (data == null || offset < 0 || size < 2 || offset > data.length - size) {
            return null;
        }
        int id = data[offset] & 0xFF;
        int cmd = data[offset + 1] & 0xFF;
        boolean matched = (activeTransferId >= 0 && id == activeTransferId);
        if (!matched) {
            return new PeerEvent(id, cmd, false, 0, 0, 0L, false);
        }
        if (cmd == PEER_START) {
            if (state == State.AWAITING_START || state == State.SETUP_QUEUED || state == State.PAUSED) {
                state = State.SENDING;
                stateSinceMs = nowMs;
            }
            return new PeerEvent(id, cmd, true, 0, 0, 0L, false);
        } else if (cmd == PEER_PAUSE) {
            if (state == State.SENDING) {
                state = State.PAUSED;
                stateSinceMs = nowMs;
            }
            return new PeerEvent(id, cmd, true, 0, 0, 0L, false);
        } else if (cmd == PEER_SUCCESS || cmd == PEER_CANCEL || cmd == PEER_FAILURE) {
            int bytes = activeData != null ? activeData.length : 0;
            int chunks = activeChunksSent;
            long elapsed = (nowMs > 0L && activeStartedAtMs > 0L && nowMs >= activeStartedAtMs)
                ? (nowMs - activeStartedAtMs) : 0L;
            clearActiveTransfer();
            return new PeerEvent(id, cmd, true, bytes, chunks, elapsed, true);
        }
        return new PeerEvent(id, cmd, true, 0, 0, 0L, false);
    }

    /**
     * Polls up to {@code maxChunks} ready File Transfer packets (capped by {@link #MAX_CHUNKS_PER_POLL}).
     * Control packets ({@code CANCEL} / {@code SETUP}) are drained first; data chunks are only
     * produced while in {@link State#SENDING}.
     */
    public synchronized List<byte[]> pollChunks(int maxChunks) {
        return pollChunks(maxChunks, 0L);
    }

    public synchronized List<byte[]> pollChunks(int maxChunks, long nowMs) {
        int cap = Math.max(1, Math.min(maxChunks, MAX_CHUNKS_PER_POLL));
        List<byte[]> out = new ArrayList<>(cap);
        while (out.size() < cap && !controlPackets.isEmpty()) {
            byte[] pkt = controlPackets.poll();
            out.add(pkt);
            if (pkt.length >= 2 && (pkt[1] & 0xFF) == TYPE_SETUP
                    && (pkt[0] & 0xFF) == activeTransferId && state == State.SETUP_QUEUED) {
                state = State.AWAITING_START;
                stateSinceMs = nowMs;
            }
        }
        while (out.size() < cap && state == State.SENDING && activeTransferId >= 0) {
            if (emptyClearTransfer) {
                if (!emptyEndSent) {
                    emptyEndSent = true;
                    activeChunksSent++;
                    out.add(new byte[] { (byte) (activeTransferId & 0xFF), (byte) TYPE_FIRST_AND_LAST });
                }
                state = State.AWAITING_FINISH;
                stateSinceMs = nowMs;
                break;
            }
            if (activeData == null || activeOffset >= activeData.length) {
                state = State.AWAITING_FINISH;
                stateSinceMs = nowMs;
                break;
            }
            int total = activeData.length;
            int chunkLen = Math.min(maxChunkBytes, total - activeOffset);
            boolean isFirst = (activeOffset == 0);
            boolean isLast = (activeOffset + chunkLen >= total);
            int flags;
            if (isFirst && isLast) {
                flags = TYPE_FIRST_AND_LAST;
            } else if (isFirst) {
                flags = TYPE_FIRST_DATA;
            } else if (isLast) {
                flags = TYPE_LAST_DATA;
            } else {
                flags = TYPE_DATA;
            }
            byte[] pkt = new byte[2 + chunkLen];
            pkt[0] = (byte) (activeTransferId & 0xFF);
            pkt[1] = (byte) (flags & 0xFF);
            System.arraycopy(activeData, activeOffset, pkt, 2, chunkLen);
            activeOffset += chunkLen;
            activeChunksSent++;
            out.add(pkt);
            if (isLast) {
                state = State.AWAITING_FINISH;
                stateSinceMs = nowMs;
            }
        }
        return out;
    }

    /**
     * Checks whether an in-flight transfer waiting for peer {@code START} or {@code SUCCESS} has
     * exceeded {@code timeoutMs}. If so, aborts the transfer and queues a {@link #TYPE_CANCEL} frame.
     */
    public synchronized boolean checkTimeout(long nowMs, long timeoutMs) {
        if (timeoutMs <= 0L || nowMs <= 0L || stateSinceMs <= 0L) {
            return false;
        }
        if ((state == State.AWAITING_START || state == State.AWAITING_FINISH || state == State.PAUSED)
                && (nowMs - stateSinceMs) >= timeoutMs) {
            queueCancelIfActive();
            return true;
        }
        return false;
    }

    /** True when there is at least one packet ready to transmit immediately. */
    public synchronized boolean hasPending() {
        if (!controlPackets.isEmpty()) {
            return true;
        }
        if (state == State.SENDING && activeTransferId >= 0) {
            if (emptyClearTransfer) {
                return !emptyEndSent;
            }
            return activeData != null && activeOffset < activeData.length;
        }
        return false;
    }

    public synchronized int pendingCount() {
        int count = controlPackets.size();
        if (state == State.SENDING && activeTransferId >= 0) {
            if (emptyClearTransfer) {
                if (!emptyEndSent) count++;
            } else if (activeData != null && activeOffset < activeData.length) {
                int rem = activeData.length - activeOffset;
                count += (rem + maxChunkBytes - 1) / maxChunkBytes;
            }
        }
        return count;
    }

    public synchronized int getActiveTransferId() {
        return activeTransferId;
    }

    public synchronized State getState() {
        return state;
    }

    public synchronized byte[] cancelActive() {
        controlPackets.clear();
        if (activeTransferId < 0) {
            state = State.IDLE;
            return null;
        }
        int id = activeTransferId;
        clearActiveTransfer();
        return new byte[] { (byte) (id & 0xFF), (byte) TYPE_CANCEL };
    }

    public synchronized void reset() {
        controlPackets.clear();
        clearActiveTransfer();
    }

    private void queueCancelIfActive() {
        if (activeTransferId >= 0) {
            int oldId = activeTransferId;
            clearActiveTransfer();
            controlPackets.add(new byte[] { (byte) (oldId & 0xFF), (byte) TYPE_CANCEL });
        }
    }

    private void clearActiveTransfer() {
        activeTransferId = -1;
        activeData = null;
        activeOffset = 0;
        activeChunksSent = 0;
        activeStartedAtMs = 0L;
        emptyClearTransfer = false;
        emptyEndSent = false;
        state = State.IDLE;
        stateSinceMs = 0L;
    }

    private int allocateTransferId() {
        int id = nextTransferId;
        nextTransferId = (nextTransferId >= MAX_DEVICE_TRANSFER_ID)
            ? MIN_DEVICE_TRANSFER_ID
            : (nextTransferId + 1);
        return id;
    }

    /**
     * Builds the 12-byte iAP2 File Transfer {@code SETUP} datagram required by BMW MGU:
     * {@code [transferId, 0x04, u64 totalBytes (BE), 0x00, 0x02]}.
     */
    public static byte[] buildSetupPacket(int transferId, long totalBytes) {
        byte[] pkt = new byte[12];
        pkt[0] = (byte) (transferId & 0xFF);
        pkt[1] = (byte) TYPE_SETUP;
        for (int i = 0; i < 8; i++) {
            pkt[2 + i] = (byte) ((totalBytes >>> ((7 - i) * 8)) & 0xFF);
        }
        pkt[10] = (byte) ARTWORK_TYPE_HI;
        pkt[11] = (byte) ARTWORK_TYPE_LO;
        return pkt;
    }

    public static String describePeerCommand(int cmd) {
        switch (cmd) {
            case PEER_START: return "START";
            case PEER_CANCEL: return "CANCEL";
            case PEER_PAUSE: return "PAUSE";
            case PEER_SUCCESS: return "SUCCESS";
            case PEER_FAILURE: return "FAILURE";
            default: return "0x" + Integer.toHexString(cmd & 0xFF);
        }
    }

    public static String describeOutboundCommand(int cmd) {
        switch (cmd) {
            case TYPE_SETUP: return "SETUP";
            case TYPE_CANCEL: return "CANCEL";
            case TYPE_PAUSE: return "PAUSE";
            case TYPE_FIRST_AND_LAST: return "DATA_FIRST_LAST";
            case TYPE_FIRST_DATA: return "DATA_FIRST";
            case TYPE_LAST_DATA: return "DATA_LAST";
            case TYPE_DATA: return "DATA";
            default: return "0x" + Integer.toHexString(cmd & 0xFF);
        }
    }
}
