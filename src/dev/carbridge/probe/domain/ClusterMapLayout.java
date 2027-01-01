// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Pure-Java instrument cluster map layout, {@code showUI} option parser, and navigation HUD
 * banner formatter (zero {@code android.*} dependencies).
 */
public final class ClusterMapLayout {

    public static final int MAX_CLUSTER_LANES = 8;
    public static final float MAX_CLUSTER_ALIGN_SCALE = 1.65f;
    public static final float MAX_CLUSTER_HALF_H = 1.72f;
    public static final float MAX_MAIN_MAP_SPLIT_ZOOM = 1.0f;
    public static final float MAX_MAIN_MAP_FULL_ZOOM = 1.0f;
    public static final float AMAP_NAV_CLUSTER_ANCHOR_U_WIDE = 0.66f;
    public static final float AMAP_NAV_CLUSTER_ANCHOR_U_SPLIT = 0.70f;
    public static final float AMAP_NAV_CLUSTER_ANCHOR_V = 0.75f;
    public static final float CLUSTER_SAFE_RIGHT_WING_RATIO = 0.60f;
    public static final float CLUSTER_SAFE_LEFT_WING_RATIO = CLUSTER_SAFE_RIGHT_WING_RATIO;
    public static final float CLUSTER_INSET_GUIDANCE_MIN_HALF_H = 0.92f;
    public static final int CLUSTER_CROP_OFFSET_MAX_STEPS = 25;
    public static final int CLUSTER_ZOOM_WIDE = 0;
    public static final int CLUSTER_ZOOM_STANDARD = 1;
    public static final int CLUSTER_ZOOM_LARGE = 2;
    public static final int CLUSTER_ZOOM_DEFAULT = CLUSTER_ZOOM_WIDE;
    public static final float CLUSTER_ZOOM_WIDE_HALF_H = 0.72f;
    public static final float CLUSTER_ZOOM_STANDARD_HALF_H = 0.84f;
    public static final float CLUSTER_ZOOM_LARGE_HALF_H = 1.00f;
    public static final float CLUSTER_SLIDING_ANCHOR_MAX_SAFE_FRAC = 0.75f;
    public static final float CLUSTER_ZOOM_WIDE_WING_CAP_HALF_H = 0.90f;
    public static final float CLUSTER_ZOOM_STANDARD_WING_CAP_HALF_H = 0.96f;
    public static final float CLUSTER_ZOOM_LARGE_WING_CAP_HALF_H = 1.08f;

    public static float resolveClusterWingFillCapHalfH(int tier) {
        switch (clampClusterZoomTier(tier)) {
            case CLUSTER_ZOOM_STANDARD:
                return CLUSTER_ZOOM_STANDARD_WING_CAP_HALF_H;
            case CLUSTER_ZOOM_LARGE:
                return CLUSTER_ZOOM_LARGE_WING_CAP_HALF_H;
            case CLUSTER_ZOOM_WIDE:
            default:
                return CLUSTER_ZOOM_WIDE_WING_CAP_HALF_H;
        }
    }

    /**
     * Maps the full cluster canvas ({@code [-1, +1]}) into the foreground map quad's UV space
     * so the ambient soft-blur backdrop continues seamlessly from the map's edges.
     */
    public static float[] computeClusterAmbientBackdropUv(ClusterMapQuad quad) {
        if (quad == null) {
            return new float[] { 0f, 1f, 0f, 1f };
        }
        float spanX = quad.ndcRight - quad.ndcLeft;
        float spanY = quad.ndcTop - quad.ndcBottom;
        if (spanX < 1e-4f || spanY < 1e-4f) {
            return new float[] { 0f, 1f, 0f, 1f };
        }
        return new float[] {
            (-1f - quad.ndcLeft) / spanX,
            (1f - quad.ndcLeft) / spanX,
            (-1f - quad.ndcBottom) / spanY,
            (1f - quad.ndcBottom) / spanY
        };
    }

    public static int clampClusterZoomTier(int tier) {
        return Math.max(CLUSTER_ZOOM_WIDE, Math.min(CLUSTER_ZOOM_LARGE, tier));
    }

    public static float resolveClusterZoomTargetHalfH(int tier) {
        switch (clampClusterZoomTier(tier)) {
            case CLUSTER_ZOOM_STANDARD:
                return CLUSTER_ZOOM_STANDARD_HALF_H;
            case CLUSTER_ZOOM_LARGE:
                return CLUSTER_ZOOM_LARGE_HALF_H;
            case CLUSTER_ZOOM_WIDE:
            default:
                return CLUSTER_ZOOM_WIDE_HALF_H;
        }
    }

    /**
     * Returns the fraction of the cluster quad width to smoothly fade into the ambient backdrop
     * on its left edge when {@code quad.ndcLeft > -1.0f}.
     */
    public static float resolveClusterLeftFadeFrac(
            ClusterMapQuad quad, int outW, int safeX, int safeW) {
        if (quad == null || quad.ndcLeft <= -0.999f || outW <= 0) return 0.0f;
        float quadW = (quad.ndcRight - quad.ndcLeft) * 0.5f * outW;
        if (quadW <= 1.0f) return 0.0f;
        float quadLeftPx = (quad.ndcLeft + 1.0f) * 0.5f * outW;
        float safeLeftPx = (safeW > 0 && safeX >= 0 && (safeX + safeW) <= outW)
            ? safeX : 0f;
        float marginPx = Math.max(0.0f, safeLeftPx - quadLeftPx);
        float fadePx = Math.max(40.0f, Math.min(140.0f, marginPx * 0.55f));
        return Math.max(0.0f, Math.min(0.22f, fadePx / quadW));
    }

    /** Clamps user horizontal cluster crop offset steps to {@code [-25, +25]} ({@code ±12.5%}). */
    public static int clampClusterCropOffsetSteps(int steps) {
        return Math.max(-CLUSTER_CROP_OFFSET_MAX_STEPS, Math.min(CLUSTER_CROP_OFFSET_MAX_STEPS, steps));
    }

    /** Applies user horizontal anchor trim ({@code 0.5%} per step) bounded to {@code [0.20, 0.85]}. */
    public static float applyClusterAnchorOffset(float baseAnchorU, int offsetSteps) {
        return Math.max(0.20f, Math.min(0.85f, baseAnchorU + clampClusterCropOffsetSteps(offsetSteps) * 0.005f));
    }

    private ClusterMapLayout() {}

    /**
     * Normalized NDC placement quad for the live cluster map texture. Covers the full canvas
     * ({@code [-1, +1]}) for cruise/non-inset clusters, and on inset guidance safeAreas allows the
     * right wing to end beyond {@code safeRight} so the car stays centered with bounded zoom.
     */
    public static final class ClusterMapQuad {
        public final float ndcLeft;
        public final float ndcBottom;
        public final float ndcRight;
        public final float ndcTop;
        public final float anchorU;
        public final float scale;

        public ClusterMapQuad(
                float ndcLeft,
                float ndcBottom,
                float ndcRight,
                float ndcTop,
                float anchorU,
                float scale) {
            this.ndcLeft = ndcLeft;
            this.ndcBottom = ndcBottom;
            this.ndcRight = ndcRight;
            this.ndcTop = ndcTop;
            this.anchorU = anchorU;
            this.scale = scale;
        }
    }

    public static float resolveMapFocalAnchorU(
            String primaryPackage,
            boolean activeGuidance,
            boolean splitMode,
            int srcW,
            int srcH,
            int outW,
            int outH) {
        if (!AppCatalog.isAmapPackage(primaryPackage) || !activeGuidance) return 0.50f;
        float srcAspect = Math.max(1, srcW) / (float) Math.max(1, srcH);
        float outAspect = Math.max(1, outW) / (float) Math.max(1, outH);
        return srcAspect < outAspect && srcAspect < 2f ? 0.68f : 0.99f;
    }

    public static float resolveMapFocalZoom(float anchorU) {
        float safeAnchor = Math.max(0.01f, Math.min(0.99f, anchorU));
        float required = Math.max(0.5f / safeAnchor, 0.5f / (1f - safeAnchor));
        return Math.max(1f, Math.min(MAX_CLUSTER_ALIGN_SCALE, required));
    }

    public static float resolveClusterMapFocalAnchorU(String primaryPackage, boolean activeGuidance) {
        return AppCatalog.isAmapPackage(primaryPackage) && activeGuidance ? AMAP_NAV_CLUSTER_ANCHOR_U_WIDE : 0.50f;
    }

    public static float resolveClusterMapFocalAnchorU(
            String primaryPackage, boolean activeGuidance, int srcW, int srcH) {
        if (!AppCatalog.isAmapPackage(primaryPackage) || !activeGuidance) return 0.50f;
        float srcAspect = Math.max(1, srcW) / (float) Math.max(1, srcH);
        return srcAspect >= 1.8f ? AMAP_NAV_CLUSTER_ANCHOR_U_WIDE : AMAP_NAV_CLUSTER_ANCHOR_U_SPLIT;
    }

    public static float resolveMainMapFocalZoom(float anchorU, float userZoom) {
        return resolveMainMapFocalZoom(anchorU, userZoom, false);
    }

    public static float resolveMainMapFocalZoom(float anchorU, float userZoom, boolean splitMode) {
        return Math.max(1f, Math.min(1.30f, userZoom));
    }

    /**
     * Main-screen forced focal zoom is disabled (v0.9.19); any manual user zoom (>1.0x)
     * scales symmetrically around the horizontal center (0.5f) rather than pinning to 0.99f.
     */
    public static float resolveMainMapZoomCenterU(float focalAnchorU, float effectiveZoom) {
        return 0.50f;
    }

    /**
     * Minimum NDC right edge required for the cluster map quad. On inset clusters (such as BMW
     * {@code safe=612x526+514+192}) during Amap guidance, covering out to
     * {@code safeRight + safeW * CLUSTER_SAFE_RIGHT_WING_RATIO} keeps the entire visible trapezoid
     * and upper flared gauge wing filled without creating a mathematical zoom deadlock against the
     * occluded far-right gauge area.
     */
    public static float resolveClusterMinRightNdc(
            int outW, int safeX, int safeW, boolean aMapGuidance) {
        int ow = Math.max(1, outW);
        if (aMapGuidance && safeW > 0 && safeX >= 0 && (safeX + safeW) < ow) {
            int minRightPx = Math.min(ow, safeX + safeW + Math.round(safeW * CLUSTER_SAFE_RIGHT_WING_RATIO));
            return (minRightPx / (float) ow) * 2.0f - 1.0f;
        }
        return 1.0f;
    }

    /**
     * Returns the fraction of the cluster quad width to smoothly fade to black on its right edge
     * when {@code quad.ndcRight < 1.0f}, keeping the fade strictly outside {@code safeRight}.
     */
    public static float resolveClusterRightFadeFrac(
            ClusterMapQuad quad, int outW, int safeX, int safeW) {
        if (quad == null || quad.ndcRight >= 0.999f || outW <= 0) return 0.0f;
        float quadW = (quad.ndcRight - quad.ndcLeft) * 0.5f * outW;
        if (quadW <= 1.0f) return 0.0f;
        float quadRightPx = (quad.ndcRight + 1.0f) * 0.5f * outW;
        float safeRightPx = (safeW > 0 && safeX >= 0 && (safeX + safeW) <= outW)
            ? (safeX + safeW) : outW;
        float marginPx = Math.max(0.0f, quadRightPx - safeRightPx);
        float fadePx = Math.max(40.0f, Math.min(180.0f, marginPx * 0.55f));
        return Math.max(0.0f, Math.min(0.25f, fadePx / quadW));
    }

    /**
     * Returns the fraction of the cluster quad height to smoothly fade to black at its bottom edge
     * when {@code quad.ndcBottom > -1.0f} (inset guidance windows fading into the bottom bar).
     */
    public static float resolveClusterBottomFadeFrac(
            ClusterMapQuad quad, int outH, int safeY, int safeH) {
        if (quad == null || quad.ndcBottom <= -0.999f || outH <= 0) return 0.0f;
        float quadH = (quad.ndcTop - quad.ndcBottom) * 0.5f * outH;
        if (quadH <= 1.0f) return 0.0f;
        float quadBotPx = (1.0f - quad.ndcBottom) * 0.5f * outH;
        float safeBotPx = (safeH > 0 && safeY >= 0 && (safeY + safeH) <= outH)
            ? (safeY + safeH) : outH;
        float marginPx = Math.max(0.0f, quadBotPx - safeBotPx);
        float fadePx = Math.max(28.0f, Math.min(80.0f, marginPx * 0.85f));
        return Math.max(0.0f, Math.min(0.18f, fadePx / quadH));
    }

    /**
     * Returns the fraction of the cluster quad height to smoothly fade to black at its top edge
     * when {@code quad.ndcTop < 1.0f} (inset guidance windows fading into the upper bezel).
     */
    public static float resolveClusterTopFadeFrac(
            ClusterMapQuad quad, int outH, int safeY, int safeH) {
        if (quad == null || quad.ndcTop >= 0.999f || outH <= 0) return 0.0f;
        float quadH = (quad.ndcTop - quad.ndcBottom) * 0.5f * outH;
        if (quadH <= 1.0f) return 0.0f;
        float quadTopPx = (1.0f - quad.ndcTop) * 0.5f * outH;
        float safeTopPx = (safeH > 0 && safeY >= 0 && (safeY + safeH) <= outH)
            ? safeY : 0f;
        float marginPx = Math.max(0.0f, safeTopPx - quadTopPx);
        float fadePx = Math.max(28.0f, Math.min(80.0f, marginPx * 0.45f));
        return Math.max(0.0f, Math.min(0.18f, fadePx / quadH));
    }

    /**
     * Computes a live map placement quad for the cluster display that aligns the navigation focal
     * anchor with the head unit's {@code safeArea} horizontal center. Non-guidance and full-width
     * clusters cover the entire {@code [-1, +1]} canvas; inset Amap guidance clusters guarantee
     * coverage past {@code safeRight} via {@link #resolveClusterMinRightNdc(int, int, int, boolean)}
     * so the car marker remains centered without excessive zoom, paired with a smooth right-edge
     * vignette fade in the compositor when {@code ndcRight < 1.0f}.
     */
    public static ClusterMapQuad computeClusterMapQuad(
            int srcW,
            int srcH,
            int outW,
            int outH,
            int safeX,
            int safeY,
            int safeW,
            int safeH,
            String primaryPackage,
            boolean activeGuidance,
            boolean splitMode) {
        return computeClusterMapQuad(
            srcW, srcH, outW, outH, safeX, safeY, safeW, safeH,
            primaryPackage, activeGuidance, splitMode, 0);
    }

    /**
     * Computes a live map placement quad with optional horizontal crop trim ({@code offsetSteps} in
     * {@code 0.5%} increments, clamped to {@code ±25} steps / {@code ±12.5%}).
     */
    public static ClusterMapQuad computeClusterMapQuad(
            int srcW,
            int srcH,
            int outW,
            int outH,
            int safeX,
            int safeY,
            int safeW,
            int safeH,
            String primaryPackage,
            boolean activeGuidance,
            boolean splitMode,
            int offsetSteps) {
        int sw = Math.max(1, srcW);
        int sh = Math.max(1, srcH);
        int ow = Math.max(1, outW);
        int oh = Math.max(1, outH);
        float srcAspect = sw / (float) sh;
        float dstAspect = ow / (float) oh;
        float baseHalfW = srcAspect > dstAspect ? (srcAspect / dstAspect) : 1.0f;
        float baseHalfH = srcAspect < dstAspect ? (dstAspect / srcAspect) : 1.0f;

        boolean validSafe = safeW > 0 && safeX >= 0 && (safeX + safeW) <= ow;
        boolean validSafeY = safeH > 0 && safeY >= 0 && (safeY + safeH) <= oh;
        boolean insetX = validSafe && (safeX + safeW) < ow;
        boolean insetY = validSafeY && safeY > 0 && (safeY + safeH) < oh;
        float safeCenterPx = validSafe ? (safeX + safeW * 0.5f) : (ow * 0.5f);
        float targetNdcX = (safeCenterPx / (float) ow) * 2.0f - 1.0f;

        boolean aMapGuidance = AppCatalog.isAmapPackage(primaryPackage) && activeGuidance;
        float anchorU = resolveClusterMapFocalAnchorU(primaryPackage, activeGuidance, sw, sh);
        if (offsetSteps != 0 && (aMapGuidance || insetX)) {
            anchorU = applyClusterAnchorOffset(anchorU, offsetSteps);
        }
        float minRightNdc = resolveClusterMinRightNdc(ow, safeX, safeW, aMapGuidance);

        boolean allowInsetShrink = aMapGuidance && insetX && insetY;
        float minHalfWByHeight = CLUSTER_INSET_GUIDANCE_MIN_HALF_H * (srcAspect / dstAspect);
        float floorHalfW = allowInsetShrink ? minHalfWByHeight : baseHalfW;

        float needLeft = (targetNdcX + 1.0f) / (2.0f * anchorU);
        float needRight = (minRightNdc - targetNdcX) / (2.0f * (1.0f - anchorU));
        float reqHalfW = Math.max(floorHalfW, Math.max(needLeft, needRight));
        float maxHalfWByHeight = MAX_CLUSTER_HALF_H * (srcAspect / dstAspect);
        float maxHalfWByScale = baseHalfW * MAX_CLUSTER_ALIGN_SCALE;
        float halfW = Math.min(reqHalfW, Math.min(maxHalfWByHeight, maxHalfWByScale));
        float halfH = halfW * (dstAspect / srcAspect);
        float scale = halfW / baseHalfW;

        float ndcLeft = targetNdcX - anchorU * 2.0f * halfW;
        float ndcRight = ndcLeft + 2.0f * halfW;
        if (ndcLeft > -1.0f) {
            ndcLeft = -1.0f;
            ndcRight = -1.0f + 2.0f * halfW;
        }
        if (ndcRight < minRightNdc) {
            ndcRight = minRightNdc;
            ndcLeft = minRightNdc - 2.0f * halfW;
        }

        float ndcBottom = -halfH;
        float ndcTop = halfH;
        if (aMapGuidance) {
            float safeCarY = validSafeY ? (safeY + safeH * AMAP_NAV_CLUSTER_ANCHOR_V) : (oh * 0.68f);
            float targetNdcY = 1.0f - (safeCarY / (float) oh) * 2.0f;
            ndcTop = targetNdcY + AMAP_NAV_CLUSTER_ANCHOR_V * 2.0f * halfH;
            ndcBottom = ndcTop - 2.0f * halfH;
            if (halfH >= 1.0f) {
                if (ndcTop < 1.0f) {
                    ndcTop = 1.0f;
                    ndcBottom = 1.0f - 2.0f * halfH;
                }
                if (ndcBottom > -1.0f) {
                    ndcBottom = -1.0f;
                    ndcTop = -1.0f + 2.0f * halfH;
                }
            } else if (validSafeY) {
                float safeTopNdc = 1.0f - (safeY / (float) oh) * 2.0f;
                float safeBotNdc = 1.0f - ((safeY + safeH) / (float) oh) * 2.0f;
                if (ndcTop < safeTopNdc) {
                    ndcTop = safeTopNdc;
                    ndcBottom = ndcTop - 2.0f * halfH;
                }
                if (ndcBottom > safeBotNdc) {
                    ndcBottom = safeBotNdc;
                    ndcTop = ndcBottom + 2.0f * halfH;
                }
            }
        }
        return new ClusterMapQuad(ndcLeft, ndcBottom, ndcRight, ndcTop, anchorU, scale);
    }

    public static ClusterMapQuad computeClusterMapQuad(
            int srcW,
            int srcH,
            int outW,
            int outH,
            int safeX,
            int safeY,
            int safeW,
            int safeH,
            String primaryPackage,
            boolean activeGuidance,
            boolean splitMode,
            int offsetSteps,
            int zoomTier) {
        int sw = Math.max(1, srcW);
        int sh = Math.max(1, srcH);
        int ow = Math.max(1, outW);
        int oh = Math.max(1, outH);
        boolean validSafe = safeW > 0 && safeX >= 0 && (safeX + safeW) <= ow;
        boolean validSafeY = safeH > 0 && safeY >= 0 && (safeY + safeH) <= oh;
        boolean insetX = validSafe && (safeX + safeW) < ow;
        boolean insetY = validSafeY && safeY > 0 && (safeY + safeH) < oh;
        if (!insetX || !insetY) {
            return computeClusterMapQuad(
                srcW, srcH, outW, outH, safeX, safeY, safeW, safeH,
                primaryPackage, activeGuidance, splitMode, offsetSteps);
        }

        float srcAspect = sw / (float) sh;
        float dstAspect = ow / (float) oh;
        float baseHalfW = srcAspect > dstAspect ? (srcAspect / dstAspect) : 1.0f;
        float safeCenterPx = safeX + safeW * 0.5f;
        float targetNdcX = (safeCenterPx / (float) ow) * 2.0f - 1.0f;
        float safeLeftNdc = (safeX / (float) ow) * 2.0f - 1.0f;
        float safeRightNdc = ((safeX + safeW) / (float) ow) * 2.0f - 1.0f;
        float safeTopNdc = 1.0f - (safeY / (float) oh) * 2.0f;
        float safeBotNdc = 1.0f - ((safeY + safeH) / (float) oh) * 2.0f;

        boolean aMapGuidance = AppCatalog.isAmapPackage(primaryPackage) && activeGuidance;
        float anchorU = resolveClusterMapFocalAnchorU(primaryPackage, activeGuidance, sw, sh);
        if (offsetSteps != 0) {
            anchorU = applyClusterAnchorOffset(anchorU, offsetSteps);
        }

        float targetHalfH = resolveClusterZoomTargetHalfH(zoomTier);
        float maxWingBoostHalfH = resolveClusterWingFillCapHalfH(zoomTier);
        float maxCarPx = safeX + safeW * CLUSTER_SLIDING_ANCHOR_MAX_SAFE_FRAC;
        float wingLeftPx = Math.max(0f, safeX - Math.round(safeW * CLUSTER_SAFE_LEFT_WING_RATIO));
        float wingRightPx = Math.min(ow, safeX + safeW + Math.round(safeW * CLUSTER_SAFE_RIGHT_WING_RATIO));
        float minHalfHBySafeY = safeH / (float) oh;
        float halfSafeW = safeW * 0.5f;
        float minQuadWBySafeX = Math.max(
            halfSafeW / Math.max(0.05f, anchorU),
            halfSafeW / Math.max(0.05f, 1.0f - anchorU));
        float minHalfHBySafeX = (minQuadWBySafeX / srcAspect) / (float) oh;
        float baseMinHalfH = Math.max(targetHalfH, Math.max(minHalfHBySafeY, minHalfHBySafeX));
        float needQuadWRight = Math.max(0f, wingRightPx - maxCarPx) / Math.max(0.05f, 1.0f - anchorU);
        float needQuadWLeft = Math.max(0f, safeCenterPx - wingLeftPx) / Math.max(0.05f, anchorU);
        float needQuadWSpan = Math.max(0f, wingRightPx - wingLeftPx);
        float needQuadWForWing = Math.max(needQuadWRight, Math.max(needQuadWLeft, needQuadWSpan));
        float needHalfHForWing = (needQuadWForWing / srcAspect) / (float) oh;
        float halfH = Math.max(baseMinHalfH, Math.min(needHalfHForWing, maxWingBoostHalfH));
        float halfW = halfH * (srcAspect / dstAspect);
        float scale = halfW / baseHalfW;

        float quadW = halfW * ow;
        float carPx = safeCenterPx;
        float leftPx = carPx - anchorU * quadW;
        float rightPx = leftPx + quadW;
        if (rightPx < wingRightPx) {
            float needShift = wingRightPx - rightPx;
            float maxShiftByCar = Math.max(0f, maxCarPx - carPx);
            float maxShiftByLeft = Math.max(0f, wingLeftPx - leftPx);
            float shift = Math.min(needShift, Math.min(maxShiftByCar, maxShiftByLeft));
            leftPx += shift;
            rightPx += shift;
        }
        float ndcLeft = (leftPx / (float) ow) * 2.0f - 1.0f;
        float ndcRight = (rightPx / (float) ow) * 2.0f - 1.0f;
        if (ndcLeft > safeLeftNdc) {
            ndcLeft = safeLeftNdc;
            ndcRight = ndcLeft + 2.0f * halfW;
        }
        if (ndcRight < safeRightNdc) {
            ndcRight = safeRightNdc;
            ndcLeft = ndcRight - 2.0f * halfW;
        }

        float anchorY = aMapGuidance ? AMAP_NAV_CLUSTER_ANCHOR_V : 0.50f;
        float safeTargetY = safeY + safeH * anchorY;
        float targetNdcY = 1.0f - (safeTargetY / (float) oh) * 2.0f;
        float ndcTop = targetNdcY + anchorY * 2.0f * halfH;
        float ndcBottom = ndcTop - 2.0f * halfH;
        if (ndcTop < safeTopNdc) {
            ndcTop = safeTopNdc;
            ndcBottom = ndcTop - 2.0f * halfH;
        }
        if (ndcBottom > safeBotNdc) {
            ndcBottom = safeBotNdc;
            ndcTop = ndcBottom + 2.0f * halfH;
        }
        return new ClusterMapQuad(ndcLeft, ndcBottom, ndcRight, ndcTop, anchorU, scale);
    }

    /** Geometry derived from the secondary {@code type=111} display and its visible {@code safeArea}. */
    public static final class Layout {
        public final int viewW;
        public final int viewH;
        public final int safeX;
        public final int safeY;
        public final int safeW;
        public final int safeH;
        public final float bannerTop;
        public final float bannerBottom;
        public final float bannerHeight;
        public final float textSize;
        public final float padding;
        public final float compassRadius;
        public final float compassY;
        public final boolean topBanner;

        public Layout(
                int viewW,
                int viewH,
                int safeX,
                int safeY,
                int safeW,
                int safeH,
                float bannerTop,
                float bannerBottom,
                float bannerHeight,
                float textSize,
                float padding,
                float compassRadius,
                float compassY,
                boolean topBanner) {
            this.viewW = viewW;
            this.viewH = viewH;
            this.safeX = safeX;
            this.safeY = safeY;
            this.safeW = safeW;
            this.safeH = safeH;
            this.bannerTop = bannerTop;
            this.bannerBottom = bannerBottom;
            this.bannerHeight = bannerHeight;
            this.textSize = textSize;
            this.padding = padding;
            this.compassRadius = compassRadius;
            this.compassY = compassY;
            this.topBanner = topBanner;
        }
    }

    /** Display toggles extracted from the head unit's {@code showUI} query string. */
    public static final class ShowUiOptions {
        public static final ShowUiOptions DEFAULT = new ShowUiOptions(false, true, false);

        public final boolean showCompass;
        public final boolean showEta;
        public final boolean hideSpeedLimit;

        public ShowUiOptions(boolean showCompass, boolean showEta, boolean hideSpeedLimit) {
            this.showCompass = showCompass;
            this.showEta = showEta;
            this.hideSpeedLimit = hideSpeedLimit;
        }
    }

    /** Normalized navigation HUD banner model for the secondary cluster overlay. */
    public static final class BannerModel {
        public final boolean activeRoute;
        public final int maneuverType;
        public final String distanceText;
        public final String roadText;
        public final String remainingText;
        public final String etaText;
        public final List<Iap2RouteGuidanceHelper.LaneInfo> lanes;
        public final String fingerprint;

        public BannerModel(
                boolean activeRoute,
                int maneuverType,
                String distanceText,
                String roadText,
                String remainingText,
                String etaText,
                List<Iap2RouteGuidanceHelper.LaneInfo> lanes,
                String fingerprint) {
            this.activeRoute = activeRoute;
            this.maneuverType = maneuverType;
            this.distanceText = distanceText != null ? distanceText : "";
            this.roadText = roadText != null ? roadText : "";
            this.remainingText = remainingText != null ? remainingText : "";
            this.etaText = etaText != null ? etaText : "";
            this.lanes = lanes != null
                ? Collections.unmodifiableList(new ArrayList<>(lanes))
                : Collections.emptyList();
            this.fingerprint = fingerprint != null ? fingerprint : "";
        }
    }

    /** Computes banner placement and typography sizes inside {@code safeArea}. */
    public static float liveBannerHeight(Layout layout) {
        float minHeight = Math.min(76f, Math.max(52f, layout.safeH * 0.18f));
        return Math.max(minHeight, layout.bannerHeight);
    }

    public static Layout compute(int viewW, int viewH, int safeX, int safeY, int safeW, int safeH) {
        int vw = Math.max(1, viewW);
        int vh = Math.max(1, viewH);
        int sx = (safeX >= 0 && safeX < vw) ? safeX : 0;
        int sy = (safeY >= 0 && safeY < vh) ? safeY : 0;
        int sw = (safeW > 0 && sx + safeW <= vw) ? safeW : (vw - sx);
        int sh = (safeH > 0 && sy + safeH <= vh) ? safeH : (vh - sy);

        float baseSize = Math.min(sh * 0.36f, sw * 0.22f);
        float normalHeight = Math.min(baseSize, Math.max(52f, baseSize * 0.76f));
        float bannerHeight = (sw < vw) ? Math.min(normalHeight, Math.max(52f, sw / 8f)) : normalHeight;
        boolean topBanner = (sy + sh) < vh;
        float bannerTop = topBanner ? sy : (sy + sh - bannerHeight);
        float bannerBottom = topBanner ? (sy + bannerHeight) : (sy + sh);
        float textSize = bannerHeight * 0.44f;
        float padding = bannerHeight * 0.16f;
        float compassRadius = baseSize * 0.38f;
        float compassY = (topBanner ? bannerBottom : sy) + compassRadius * 1.25f;

        return new Layout(vw, vh, sx, sy, sw, sh,
            bannerTop, bannerBottom, bannerHeight, textSize, padding, compassRadius, compassY, topBanner);
    }

    /** Parses optional query flags on CarPlay {@code showUI} URLs (defaults: compass off, ETA on). */
    public static ShowUiOptions parseShowUiOptions(String url) {
        if (url == null || url.trim().isEmpty()) {
            return ShowUiOptions.DEFAULT;
        }
        int q = url.indexOf('?');
        if (q < 0 || q + 1 >= url.length()) {
            return ShowUiOptions.DEFAULT;
        }
        boolean showCompass = false;
        boolean showEta = true;
        boolean hideSpeedLimit = false;
        String query = url.substring(q + 1);
        String[] parts = query.split("&");
        for (String part : parts) {
            if ("showCompass=user".equals(part)) {
                showCompass = true;
            } else if ("showETA=yes".equals(part)) {
                showEta = true;
            } else if ("showETA=no".equals(part)) {
                showEta = false;
            } else if ("showSpeedLimit=no".equals(part)) {
                hideSpeedLimit = true;
            }
        }
        return new ShowUiOptions(showCompass, showEta, hideSpeedLimit);
    }

    /** Formats distance in meters cleanly for cluster HUD overlays. */
    public static String formatDistanceMeters(int meters) {
        if (meters <= 0) {
            return "前方";
        }
        if (meters < 1000) {
            int rounded = meters > 100 ? ((meters + 5) / 10) * 10 : meters;
            return rounded + " 米";
        }
        return String.format(Locale.ROOT, "%.1f 公里", meters / 1000.0);
    }

    /** Splits distance into {@code [number, unit]} for large hero typography. */
    public static String[] splitDistance(int meters) {
        if (meters <= 0) {
            return new String[] { "前方", "" };
        }
        if (meters < 1000) {
            int rounded = meters > 100 ? ((meters + 5) / 10) * 10 : meters;
            return new String[] { String.valueOf(rounded), "米" };
        }
        return new String[] { String.format(Locale.ROOT, "%.1f", meters / 1000.0), "公里" };
    }

    /** Formats remaining route duration concisely in Chinese. */
    public static String formatRemainTimeMinutes(int seconds) {
        if (seconds <= 0) return "";
        int totalMin = Math.max(1, Math.round(seconds / 60.0f));
        if (totalMin < 60) {
            return totalMin + " 分钟";
        }
        int hours = totalMin / 60;
        int remMin = totalMin % 60;
        return remMin > 0 ? (hours + " 小时 " + remMin + " 分") : (hours + " 小时");
    }

    /** Formats upcoming secondary maneuver preview text for the cluster card. */
    public static String formatSecondaryManeuver(Iap2RouteGuidanceHelper.SecondaryManeuver sm) {
        if (sm == null) return "";
        String turn;
        switch (sm.maneuverType) {
            case Iap2RouteGuidanceHelper.MAN_TYPE_LEFT_TURN:
            case Iap2RouteGuidanceHelper.MAN_TYPE_SHARP_LEFT_TURN:
                turn = "左转";
                break;
            case Iap2RouteGuidanceHelper.MAN_TYPE_RIGHT_TURN:
            case Iap2RouteGuidanceHelper.MAN_TYPE_SHARP_RIGHT_TURN:
                turn = "右转";
                break;
            case Iap2RouteGuidanceHelper.MAN_TYPE_SLIGHT_LEFT_TURN:
            case Iap2RouteGuidanceHelper.MAN_TYPE_KEEP_LEFT:
                turn = "靠左";
                break;
            case Iap2RouteGuidanceHelper.MAN_TYPE_SLIGHT_RIGHT_TURN:
            case Iap2RouteGuidanceHelper.MAN_TYPE_KEEP_RIGHT:
            case Iap2RouteGuidanceHelper.MAN_TYPE_OFF_RAMP:
                turn = "靠右";
                break;
            case Iap2RouteGuidanceHelper.MAN_TYPE_U_TURN:
                turn = "掉头";
                break;
            case Iap2RouteGuidanceHelper.MAN_TYPE_ENTER_ROUNDABOUT:
            case Iap2RouteGuidanceHelper.MAN_TYPE_EXIT_ROUNDABOUT:
                turn = "环岛";
                break;
            case Iap2RouteGuidanceHelper.MAN_TYPE_ARRIVE_AT_DESTINATION:
                turn = "到达终点";
                break;
            default:
                turn = "直行";
                break;
        }
        String distPart = sm.distanceBetweenM > 0 ? (formatDistanceMeters(sm.distanceBetweenM) + " ") : "";
        return "随后 " + distPart + turn;
    }

    /** Human-readable cluster banner label for the foreground map app package. */
    public static String clusterMapLabel(String primaryPackage) {
        if (AppCatalog.isAmapPackage(primaryPackage)) return "高德地图 · 仪表盘";
        if (AppCatalog.PKG_BAIDU_MAP.equals(primaryPackage)) return "百度地图 · 仪表盘";
        if (AppCatalog.PKG_TENCENT_MAP.equals(primaryPackage)) return "腾讯地图 · 仪表盘";
        if (AppCatalog.PKG_GOOGLE_MAPS.equals(primaryPackage)) return "Google 地图 · 仪表盘";
        return "地图 · 仪表盘";
    }

    /** Converts a route-guidance snapshot into an immutable cluster overlay model with fingerprint. */
    public static BannerModel fromSnapshot(
            Iap2RouteGuidanceHelper.RouteGuidanceSnapshot snap,
            boolean showEta,
            String formattedEtaClock) {
        return fromSnapshot(snap, showEta, formattedEtaClock, "高德地图 · 仪表盘");
    }

    /** Same as {@link #fromSnapshot(RouteGuidanceSnapshot, boolean, String)} with an explicit cruise label. */
    public static BannerModel fromSnapshot(
            Iap2RouteGuidanceHelper.RouteGuidanceSnapshot snap,
            boolean showEta,
            String formattedEtaClock,
            String cruiseLabel) {
        if (snap == null || !snap.isActiveRoute()) {
            String label = (cruiseLabel != null && !cruiseLabel.trim().isEmpty())
                ? cruiseLabel.trim() : "高德地图 · 仪表盘";
            String fp = "cruise|" + label + "|" + (formattedEtaClock != null ? formattedEtaClock : "");
            return new BannerModel(false, Iap2RouteGuidanceHelper.MAN_TYPE_NO_TURN,
                "", label, "", formattedEtaClock != null ? formattedEtaClock : "",
                Collections.<Iap2RouteGuidanceHelper.LaneInfo>emptyList(), fp);
        }

        String dist = formatDistanceMeters(snap.segRemainDisM);
        String road = (snap.afterRoadName != null && !snap.afterRoadName.trim().isEmpty())
            ? snap.afterRoadName.trim()
            : ((snap.currentRoadName != null && !snap.currentRoadName.trim().isEmpty())
                ? snap.currentRoadName.trim()
                : "沿当前道路行驶");
        String rem = snap.routeRemainDisM > 0
            ? ("剩余 " + formatDistanceMeters(snap.routeRemainDisM))
            : "";
        String eta = (showEta && formattedEtaClock != null && !formattedEtaClock.trim().isEmpty())
            ? ("预计 " + formattedEtaClock.trim() + " 到达")
            : "";

        List<Iap2RouteGuidanceHelper.LaneInfo> lanes = new ArrayList<>();
        StringBuilder laneFp = new StringBuilder();
        if (snap.lanes != null) {
            int limit = Math.min(MAX_CLUSTER_LANES, snap.lanes.size());
            for (int i = 0; i < limit; i++) {
                Iap2RouteGuidanceHelper.LaneInfo li = snap.lanes.get(i);
                if (li != null) {
                    lanes.add(li);
                    if (laneFp.length() > 0) laneFp.append(',');
                    laneFp.append(li.fingerprint());
                }
            }
        }

        String fp = "nav|" + snap.maneuverType + "|" + dist + "|" + road + "|"
            + rem + "|" + eta + "|" + laneFp.toString();
        return new BannerModel(true, snap.maneuverType, dist, road, rem, eta, lanes, fp);
    }

    /** Returns true when {@code packageName} is a supported navigation map app eligible for cluster map mirror. */
    public static boolean isNavigationMapPackage(String packageName) {
        if (packageName == null) return false;
        String pkg = packageName.trim().toLowerCase(Locale.ROOT);
        return "com.autonavi.minimap".equals(pkg)
            || "com.autonavi.amapauto".equals(pkg)
            || "com.baidu.baidumap".equals(pkg)
            || "com.tencent.map".equals(pkg)
            || "com.google.android.apps.maps".equals(pkg);
    }

    /**
     * Decides whether the cluster {@code type=111} surface should mirror the live map app.
     * When card-only mode is enabled, non-Amap map apps (e.g. Baidu Map) without active structured
     * TBT guidance automatically fall back to live map mirroring instead of staying on standby.
     */
    public static boolean shouldShowClusterLiveMap(
            boolean cardOnlyMode,
            boolean primaryIsMapApp,
            String primaryPackage,
            boolean hasActiveStructuredGuidance,
            boolean homeOverlayVisible,
            boolean hasFirstFrame) {
        if (!primaryIsMapApp || homeOverlayVisible || !hasFirstFrame) {
            return false;
        }
        if (!cardOnlyMode) {
            return true;
        }
        return !hasActiveStructuredGuidance && !AppCatalog.isAmapPackage(primaryPackage);
    }
}
