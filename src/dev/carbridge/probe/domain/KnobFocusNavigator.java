// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Pure-Java BMW iDrive rotary-knob / tilt focus navigator for projected Android apps on a
 * VirtualDisplay. Filters and sorts clickable/focusable view bounds, tracks active focus across
 * rotary CW/CCW steps and directional tilts, and expires cleanly after inactivity or touch input.
 * Zero {@code android.*} dependencies.
 */
public final class KnobFocusNavigator {

    public static final long DEFAULT_TIMEOUT_MS = 5_000L;
    private static final int MIN_NODE_PX = 24;
    private static final int ROW_BAND_PX = 48;
    private static final int DEDUP_TOLERANCE_PX = 10;
    private static final int CONTAINER_CONTAIN_TOLERANCE_PX = 12;

    /** Immutable bounding box of a focusable/clickable UI node on the VirtualDisplay. */
    public static final class FocusNode {
        public final int left;
        public final int top;
        public final int right;
        public final int bottom;
        public final String label;

        public FocusNode(int left, int top, int right, int bottom, String label) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
            this.label = label != null ? label : "";
        }

        public int width() {
            return Math.max(0, right - left);
        }

        public int height() {
            return Math.max(0, bottom - top);
        }

        public long area() {
            return (long) width() * (long) height();
        }

        public float centerX() {
            return (left + right) * 0.5f;
        }

        public float centerY() {
            return (top + bottom) * 0.5f;
        }

        public boolean nearlySameBounds(FocusNode other) {
            if (other == null) return false;
            return Math.abs(left - other.left) <= DEDUP_TOLERANCE_PX
                && Math.abs(top - other.top) <= DEDUP_TOLERANCE_PX
                && Math.abs(right - other.right) <= DEDUP_TOLERANCE_PX
                && Math.abs(bottom - other.bottom) <= DEDUP_TOLERANCE_PX;
        }
    }

    private List<FocusNode> nodes = Collections.emptyList();
    private int activeIndex = -1;
    private int activeDisplayId = -1;
    private long lastInteractionMs = 0L;

    /** Filters, deduplicates, and sorts raw accessibility bounds in natural reading order. */
    public static List<FocusNode> sortAndFilterNodes(List<FocusNode> raw, int displayW, int displayH) {
        if (raw == null || raw.isEmpty() || displayW <= 0 || displayH <= 0) {
            return Collections.emptyList();
        }
        long displayArea = (long) displayW * (long) displayH;
        long maxNodeArea = (displayArea * 7L) / 20L; // Exclude >35% full-map / background containers
        List<FocusNode> filtered = new ArrayList<>(raw.size());
        for (FocusNode n : raw) {
            if (n == null) continue;
            int cl = Math.max(0, Math.min(displayW, n.left));
            int ct = Math.max(0, Math.min(displayH, n.top));
            int cr = Math.max(0, Math.min(displayW, n.right));
            int cb = Math.max(0, Math.min(displayH, n.bottom));
            FocusNode clamped = new FocusNode(cl, ct, cr, cb, n.label);
            if (clamped.width() < MIN_NODE_PX || clamped.height() < MIN_NODE_PX) continue;
            if (clamped.area() > maxNodeArea) continue;
            if (clamped.width() > (displayW * 80) / 100) continue;
            boolean dup = false;
            for (FocusNode existing : filtered) {
                if (existing.nearlySameBounds(clamped)) {
                    dup = true;
                    break;
                }
            }
            if (!dup) {
                filtered.add(clamped);
            }
        }
        // Prune composite horizontal control bars (e.g. bottom mini-player bars or wide search strips)
        // that enclose smaller clickable buttons, while preserving 2D video/content cards (aspect < 3:1)
        // and pruning tiny nested sub-links (e.g. author name / avatar / overflow icon) inside them.
        boolean[] drop = new boolean[filtered.size()];
        for (int i = 0; i < filtered.size(); i++) {
            FocusNode a = filtered.get(i);
            long aArea = a.area();
            boolean isElongatedBar = a.height() > 0 && a.width() >= a.height() * 3;
            int containedChildren = 0;
            boolean barEnclosesChild = false;
            List<Integer> tinyChildIndices = null;
            for (int j = 0; j < filtered.size(); j++) {
                if (i == j) continue;
                FocusNode b = filtered.get(j);
                if (b.left >= a.left - CONTAINER_CONTAIN_TOLERANCE_PX
                        && b.top >= a.top - CONTAINER_CONTAIN_TOLERANCE_PX
                        && b.right <= a.right + CONTAINER_CONTAIN_TOLERANCE_PX
                        && b.bottom <= a.bottom + CONTAINER_CONTAIN_TOLERANCE_PX
                        && b.area() < (aArea * 85L) / 100L) {
                    containedChildren++;
                    if (isElongatedBar && b.area() < (aArea * 65L) / 100L) {
                        barEnclosesChild = true;
                    }
                    if (!isElongatedBar && b.area() < (aArea * 25L) / 100L) {
                        if (tinyChildIndices == null) tinyChildIndices = new ArrayList<>();
                        tinyChildIndices.add(j);
                    }
                }
            }
            if (isElongatedBar) {
                if (containedChildren >= 2 || barEnclosesChild) {
                    drop[i] = true;
                }
            } else if (containedChildren >= 2) {
                // Keep the 2D video/content card itself; drop tiny nested author/menu links inside it
                // so BMW iDrive rotary focus selects the video card directly.
                if (tinyChildIndices != null) {
                    for (int idx : tinyChildIndices) {
                        drop[idx] = true;
                    }
                }
            }
        }
        List<FocusNode> pruned = new ArrayList<>(filtered.size());
        for (int i = 0; i < filtered.size(); i++) {
            if (!drop[i]) {
                pruned.add(filtered.get(i));
            }
        }
        pruned.sort(new Comparator<FocusNode>() {
            @Override
            public int compare(FocusNode a, FocusNode b) {
                int rowA = a.top / ROW_BAND_PX;
                int rowB = b.top / ROW_BAND_PX;
                if (rowA != rowB) return Integer.compare(rowA, rowB);
                int cxCmp = Integer.compare(a.left, b.left);
                if (cxCmp != 0) return cxCmp;
                return Integer.compare(a.top, b.top);
            }
        });
        return pruned;
    }

    /** Clears active focus immediately (e.g. on touch input, Home overlay open, or Back). */
    public synchronized void clear() {
        nodes = Collections.emptyList();
        activeIndex = -1;
        activeDisplayId = -1;
        lastInteractionMs = 0L;
    }

    /** Returns the currently focused node if still within the inactivity timeout, else null. */
    public synchronized FocusNode currentNode(long nowMs) {
        if (activeIndex < 0 || activeIndex >= nodes.size()) return null;
        if (lastInteractionMs > 0L && (nowMs - lastInteractionMs) > DEFAULT_TIMEOUT_MS) {
            clear();
            return null;
        }
        return nodes.get(activeIndex);
    }

    public synchronized int getActiveDisplayId() {
        return activeDisplayId;
    }

    public synchronized int getActiveIndex() {
        return activeIndex;
    }

    public synchronized int getNodeCount() {
        return nodes.size();
    }

    /**
     * Refreshes the focusable node list for {@code displayId} and advances focus according to an
     * iDrive rotary or directional-tilt {@link CarPlayTouchMapper.HardKeyAction.Type}.
     */
    public synchronized FocusNode move(
            int displayId,
            List<FocusNode> refreshedNodes,
            CarPlayTouchMapper.HardKeyAction.Type action,
            int steps,
            long nowMs) {
        if (refreshedNodes == null || refreshedNodes.isEmpty() || action == null) {
            clear();
            return null;
        }
        FocusNode prevNode = (activeDisplayId == displayId && activeIndex >= 0 && activeIndex < nodes.size()
            && (lastInteractionMs == 0L || (nowMs - lastInteractionMs) <= DEFAULT_TIMEOUT_MS))
            ? nodes.get(activeIndex)
            : null;

        this.nodes = refreshedNodes;
        this.activeDisplayId = displayId;
        this.lastInteractionMs = nowMs;

        int prevIdx = -1;
        if (prevNode != null) {
            prevIdx = findBestMatchingIndex(refreshedNodes, prevNode);
        }

        int count = refreshedNodes.size();
        int stepCount = Math.max(1, Math.min(4, steps));

        if (prevIdx < 0) {
            activeIndex = (action == CarPlayTouchMapper.HardKeyAction.Type.SCROLL_UP
                || action == CarPlayTouchMapper.HardKeyAction.Type.SWIPE_LEFT
                || action == CarPlayTouchMapper.HardKeyAction.Type.SWIPE_UP)
                ? (count - 1) : 0;
            return refreshedNodes.get(activeIndex);
        }

        switch (action) {
            case SCROLL_DOWN:
                activeIndex = (prevIdx + stepCount) % count;
                return refreshedNodes.get(activeIndex);
            case SCROLL_UP:
                activeIndex = ((prevIdx - stepCount) % count + count) % count;
                return refreshedNodes.get(activeIndex);
            case SWIPE_RIGHT:
                activeIndex = findDirectionalNeighbor(refreshedNodes, prevIdx, 1, 0);
                return refreshedNodes.get(activeIndex);
            case SWIPE_LEFT: {
                int nextLeft = findDirectionalNeighbor(refreshedNodes, prevIdx, -1, 0);
                if (nextLeft < 0) {
                    clear();
                    return null;
                }
                activeIndex = nextLeft;
                return refreshedNodes.get(activeIndex);
            }
            case SWIPE_DOWN:
                activeIndex = findDirectionalNeighbor(refreshedNodes, prevIdx, 0, 1);
                return refreshedNodes.get(activeIndex);
            case SWIPE_UP:
                activeIndex = findDirectionalNeighbor(refreshedNodes, prevIdx, 0, -1);
                return refreshedNodes.get(activeIndex);
            default:
                activeIndex = prevIdx;
                return refreshedNodes.get(activeIndex);
        }
    }

    private static int findBestMatchingIndex(List<FocusNode> list, FocusNode target) {
        int bestIdx = -1;
        float bestDistSq = Float.MAX_VALUE;
        for (int i = 0; i < list.size(); i++) {
            FocusNode cand = list.get(i);
            if (cand.nearlySameBounds(target)) {
                return i;
            }
            float dx = cand.centerX() - target.centerX();
            float dy = cand.centerY() - target.centerY();
            float d2 = dx * dx + dy * dy;
            if (d2 < bestDistSq) {
                bestDistSq = d2;
                bestIdx = i;
            }
        }
        return bestDistSq <= (96f * 96f) ? bestIdx : -1;
    }

    /**
     * Returns {@code true} when rotating counter-clockwise ({@code SCROLL_UP}) from the first
     * focusable app node ({@code index == 0}) should exit the app content back into the Left Dock
     * rather than wrapping to the bottom-right of the app.
     */
    public static boolean shouldExitToLeftDockOnScrollUp(
            int prevActiveIndex, CarPlayTouchMapper.HardKeyAction.Type action) {
        return prevActiveIndex == 0 && action == CarPlayTouchMapper.HardKeyAction.Type.SCROLL_UP;
    }

    public enum VideoKnobAction {
        NONE,
        PLAY_PAUSE,
        SEEK_FORWARD,
        SEEK_BACKWARD
    }

    public static VideoKnobAction resolveVideoPlaybackKnobAction(
            boolean featureEnabled,
            boolean videoPlayingInFront,
            CarPlayTouchMapper.HardKeyAction.Type actionType) {
        if (!featureEnabled || !videoPlayingInFront || actionType == null) {
            return VideoKnobAction.NONE;
        }
        if (actionType == CarPlayTouchMapper.HardKeyAction.Type.SCROLL_DOWN) {
            return VideoKnobAction.SEEK_FORWARD;
        }
        if (actionType == CarPlayTouchMapper.HardKeyAction.Type.SCROLL_UP) {
            return VideoKnobAction.SEEK_BACKWARD;
        }
        if (actionType == CarPlayTouchMapper.HardKeyAction.Type.SELECT) {
            return VideoKnobAction.PLAY_PAUSE;
        }
        return VideoKnobAction.NONE;
    }

    private static int findDirectionalNeighbor(List<FocusNode> list, int curIdx, int dirX, int dirY) {
        FocusNode cur = list.get(curIdx);
        float cx = cur.centerX();
        float cy = cur.centerY();
        int bestIdx = -1;
        double bestScore = Double.MAX_VALUE;
        for (int i = 0; i < list.size(); i++) {
            if (i == curIdx) continue;
            FocusNode cand = list.get(i);
            float dx = cand.centerX() - cx;
            float dy = cand.centerY() - cy;
            float primary = (dirX != 0) ? (dx * dirX) : (dy * dirY);
            float minPrimary = Math.max(24f, (dirX != 0 ? cur.width() : cur.height()) * 0.25f);
            if (primary <= minPrimary) continue;
            float ortho = (dirX != 0) ? Math.abs(dy) : Math.abs(dx);
            // When tilting LEFT to return toward the Left Dock, stay within the current horizontal
            // band so a leftmost button on row 1 never jumps 600px down to an unrelated bottom edge.
            if (dirX < 0) {
                float maxLeftBand = Math.max(180f, Math.max(cur.height(), cand.height()) * 2.0f);
                if (ortho > maxLeftBand) continue;
            }
            double score = primary + ortho * 2.5;
            if (score < bestScore) {
                bestScore = score;
                bestIdx = i;
            }
        }
        if (bestIdx >= 0) {
            return bestIdx;
        }
        // Never wrap around on SWIPE_LEFT: signal left-edge exit so caller jumps back to Left Dock.
        if (dirX < 0) {
            return -1;
        }
        int delta = (dirX > 0 || dirY > 0) ? 1 : -1;
        return ((curIdx + delta) % list.size() + list.size()) % list.size();
    }
}
