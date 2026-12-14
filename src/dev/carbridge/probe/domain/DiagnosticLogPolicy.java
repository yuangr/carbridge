// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java diagnostic log bounding and sampling policies (zero {@code android.*} dependencies).
 *
 * <ul>
 *   <li>{@link BoundedEventBuffer} retains the first {@value #DEFAULT_HEAD_RESERVED} handshake
 *       events permanently and keeps the latest {@value #DEFAULT_TAIL_CAPACITY} events in a
 *       ring buffer so long sessions never drop disconnect/teardown root causes.</li>
 *   <li>{@link Iap2SendLogSampler} throttles high-frequency periodic {@code 0x5001}/{@code 0x5201}
 *       200-OK send logs while keeping handshake frames and non-200 errors unthrottled.</li>
 * </ul>
 */
public final class DiagnosticLogPolicy {

    public static final int DEFAULT_MAX_EVENTS = 4096;
    public static final int DEFAULT_HEAD_RESERVED = 1024;
    public static final int DEFAULT_TAIL_CAPACITY = DEFAULT_MAX_EVENTS - DEFAULT_HEAD_RESERVED;

    public static final int PERIODIC_FULL_LOG_PREFIX = 5;
    public static final int PERIODIC_SAMPLE_INTERVAL = 50;
    public static final int EVENT_IAP2_FULL_LOG_PREFIX = 20;
    public static final int EVENT_IAP2_SAMPLE_INTERVAL = 100;

    private DiagnosticLogPolicy() {}

    /**
     * Extracts the iAP2 Control Session message ID from either a link-framed ({@code FF 5A ... 40 40})
     * or bare control-framed ({@code 40 40}) outbound payload, or returns {@code -1} if not a
     * control message (for example File Transfer session payloads or pure link ACKs).
     */
    public static int extractOutboundIap2ControlMsgId(byte[] payload) {
        if (payload == null) {
            return -1;
        }
        if (payload.length >= 16
                && (payload[0] & 0xFF) == 0xFF
                && (payload[1] & 0xFF) == 0x5A
                && (payload[9] & 0xFF) == 0x40
                && (payload[10] & 0xFF) == 0x40) {
            return ((payload[13] & 0xFF) << 8) | (payload[14] & 0xFF);
        }
        if (payload.length >= 6
                && (payload[0] & 0xFF) == 0x40
                && (payload[1] & 0xFF) == 0x40) {
            return ((payload[4] & 0xFF) << 8) | (payload[5] & 0xFF);
        }
        return -1;
    }

    /** Returns true for high-frequency periodic iAP2 telemetry frames eligible for 200-OK sampling. */
    public static boolean isPeriodicIap2MessageId(int msgId) {
        return msgId == Iap2MediaHidHelper.MSG_NOW_PLAYING_UPDATES
            || msgId == Iap2RouteGuidanceHelper.MSG_ROUTE_GUIDANCE_UPDATE;
    }

    /** Stateful per-session sampler for {@code RTSP_IAP2_MSG_SENT}. */
    public static final class Iap2SendLogSampler {
        private long nowPlayingCount = 0L;
        private long routeGuidanceCount = 0L;
        private long suppressedCount = 0L;

        public static final class Decision {
            public final boolean shouldLog;
            public final boolean sampled;
            public final long periodicCount;
            public final long suppressedTotal;

            Decision(boolean shouldLog, boolean sampled, long periodicCount, long suppressedTotal) {
                this.shouldLog = shouldLog;
                this.sampled = sampled;
                this.periodicCount = periodicCount;
                this.suppressedTotal = suppressedTotal;
            }
        }

        public synchronized Decision evaluate(byte[] payload, int httpStatus) {
            int msgId = extractOutboundIap2ControlMsgId(payload);
            if (httpStatus != 200 || !isPeriodicIap2MessageId(msgId)) {
                return new Decision(true, false, 0L, suppressedCount);
            }
            long count;
            if (msgId == Iap2MediaHidHelper.MSG_NOW_PLAYING_UPDATES) {
                count = ++nowPlayingCount;
            } else {
                count = ++routeGuidanceCount;
            }
            if (count <= PERIODIC_FULL_LOG_PREFIX) {
                return new Decision(true, false, count, suppressedCount);
            }
            if ((count % PERIODIC_SAMPLE_INTERVAL) == 0L) {
                return new Decision(true, true, count, suppressedCount);
            }
            suppressedCount++;
            return new Decision(false, true, count, suppressedCount);
        }

        public synchronized long getNowPlayingCount() {
            return nowPlayingCount;
        }

        public synchronized long getRouteGuidanceCount() {
            return routeGuidanceCount;
        }

        public synchronized long getSuppressedCount() {
            return suppressedCount;
        }
    }

    /**
     * Stateful per-session sampler for inbound {@code POST /command} {@code type=iAPSendMessage}
     * events on the AirPlay event channel. Keeps the first {@value #EVENT_IAP2_FULL_LOG_PREFIX}
     * messages (full iAP2 handshake) verbatim and samples every {@value #EVENT_IAP2_SAMPLE_INTERVAL}th
     * message thereafter so high-rate {@code 0xFFFB} location frames do not fill the 4096-event buffer.
     */
    public static final class EventChannelIap2Sampler {
        private long iap2EventCount = 0L;
        private long suppressedCount = 0L;

        public synchronized boolean shouldLog(String eventType, boolean hasParseWarning) {
            if (hasParseWarning || !"iAPSendMessage".equals(eventType)) {
                return true;
            }
            long count = ++iap2EventCount;
            if (count <= EVENT_IAP2_FULL_LOG_PREFIX || (count % EVENT_IAP2_SAMPLE_INTERVAL) == 0L) {
                return true;
            }
            suppressedCount++;
            return false;
        }

        public synchronized long getIap2EventCount() {
            return iap2EventCount;
        }

        public synchronized long getSuppressedCount() {
            return suppressedCount;
        }
    }

    /**
     * Bounded head+tail event retention buffer. Keeps the first {@code headReserved} entries
     * intact and overwrites the oldest entries in the trailing ring buffer once total events
     * exceed {@code headReserved + tailCapacity}.
     */
    public static final class BoundedEventBuffer<T> {
        private final int headReserved;
        private final int tailCapacity;
        private final ArrayList<T> head;
        private final ArrayDeque<T> tail;
        private long droppedMiddleEvents = 0L;

        public BoundedEventBuffer() {
            this(DEFAULT_HEAD_RESERVED, DEFAULT_TAIL_CAPACITY);
        }

        public BoundedEventBuffer(int headReserved, int tailCapacity) {
            if (headReserved < 0 || tailCapacity < 0 || (headReserved + tailCapacity) <= 0) {
                throw new IllegalArgumentException("invalid buffer bounds");
            }
            this.headReserved = headReserved;
            this.tailCapacity = tailCapacity;
            this.head = new ArrayList<>(Math.min(headReserved, 64));
            this.tail = new ArrayDeque<>(Math.min(tailCapacity, 64));
        }

        public synchronized void add(T item) {
            if (item == null) {
                return;
            }
            if (head.size() < headReserved) {
                head.add(item);
                return;
            }
            if (tailCapacity == 0) {
                droppedMiddleEvents++;
                return;
            }
            if (tail.size() >= tailCapacity) {
                tail.pollFirst();
                droppedMiddleEvents++;
            }
            tail.addLast(item);
        }

        public synchronized void clear() {
            head.clear();
            tail.clear();
            droppedMiddleEvents = 0L;
        }

        public synchronized int size() {
            return head.size() + tail.size();
        }

        public synchronized int maxCapacity() {
            return headReserved + tailCapacity;
        }

        public synchronized long getDroppedMiddleEvents() {
            return droppedMiddleEvents;
        }

        public synchronized boolean isLimitReached() {
            return droppedMiddleEvents > 0L;
        }

        public synchronized List<T> snapshot() {
            ArrayList<T> out = new ArrayList<>(head.size() + tail.size());
            out.addAll(head);
            out.addAll(tail);
            return out;
        }
    }
}
