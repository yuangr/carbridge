// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Pure Java geometry, touch mapping, hardkey conversion and app-whitelist policy for the
 * independent CarPlay {@code VirtualDisplay}. Contains zero {@code android.*} imports.
 */
public final class CarDisplayLayout {

    public static final int DEFAULT_VIRTUAL_DPI = 200;
    public static final int TARGET_LARGE_SCREEN_SW_DP = 608;
    public static final int TARGET_CAR_LARGE_SW_DP = 420;
    public static final int AMAP_CAR_DPI = 280;
    public static final int CAR_SCREEN_MODE_FULLSCREEN = 1;
    public static final int CAR_SCREEN_MODE_CARD = 2;
    public static final int DISPLAY_SCALE_MODE_CAR_LARGE = 0;
    public static final int DISPLAY_SCALE_MODE_TABLET_WIDE = 1;
    public static final String PKG_AMAP_PHONE = "com.autonavi.minimap";
    public static final String PKG_BAIDU_MAP = "com.baidu.BaiduMap";
    public static final String AMAP_UCAR_SPLASH_ACTIVITY = "com.autonavi.map.activity.UcarSplashActivity";
    public static final String AMAP_UCAR_MAP_ACTIVITY = "com.autonavi.map.activity.UcarMapActivity";
    public static final String BAIDU_HICAR_WELCOME_ACTIVITY = "com.baidu.hicar.HiCarWelcomeScreen";
    public static final String UCAR_ACTION = "com.ucar.intent.action.UCAR";
    public static final String UCAR_CATEGORY_FULLSCREEN = "com.ucar.intent.category.UCAR";
    public static final String UCAR_CATEGORY_CARD = "com.ucar.intent.category.MAP_PREVIEW";
    public static final float DEFAULT_CAR_FONT_SCALE = 1.35f;
    public static final float SPLIT_PRIMARY_RATIO = 0.62f;
    public static final float SPLIT_CAR_LARGE_PRIMARY_RATIO = 0.705f;
    public static final float SPLIT_APP_PRIMARY_RATIO = 0.46f;
    public static final float MEDIA_ASPECT = 16f / 9f;
    public static final int CARD_MARGIN_PX = 16;
    public static final int CARD_GAP_PX = 16;
    public static final int CARD_CORNER_RADIUS_PX = 24;
    public static final float APP_PILLARBOX_ASPECT_EPSILON = 0.03f;

    public static final int DOCK_SLOT_NONE = -1;
    public static final int DOCK_SLOT_HOME = 0;
    public static final int DOCK_SLOT_QUICK_1 = 1;
    public static final int DOCK_SLOT_QUICK_2 = 2;
    public static final int DOCK_SLOT_BACK = 3;
    public static final int DOCK_SLOT_SPLIT_TOGGLE = 4;

    public static final int SLOT_PRIMARY = 0;
    public static final int SLOT_SECONDARY = 1;

    public static final int MEDIA_BTN_NONE = -1;
    public static final int MEDIA_BTN_PREV = 0;
    public static final int MEDIA_BTN_PLAY_PAUSE = 1;
    public static final int MEDIA_BTN_NEXT = 2;
    public static final int MEDIA_BTN_EXPAND_APP = 3;
    public static final int MEDIA_BTN_SCREEN_POWER = 4;
    public static final int MEDIA_BTN_QUICK_MUSIC_1 = 5;
    public static final int MEDIA_BTN_QUICK_MUSIC_2 = 6;
    public static final int MEDIA_BTN_TOGGLE_LYRICS = 7;

    public static final int HOME_HIT_NONE = -1;
    public static final int HOME_HIT_SPLIT_TOGGLE = -2;
    public static final int HOME_HIT_STOP_SESSION = -3;
    public static final int HOME_HIT_CLOSE = -4;
    public static final int HOME_MAX_VISIBLE_APPS = 12;

    // Android KeyEvent keycodes mirrored here so domain stays 100% Android-free.
    public static final int ANDROID_KEYCODE_HOME = 3;
    public static final int ANDROID_KEYCODE_BACK = 4;
    public static final int ANDROID_KEYCODE_DPAD_UP = 19;
    public static final int ANDROID_KEYCODE_DPAD_DOWN = 20;
    public static final int ANDROID_KEYCODE_DPAD_LEFT = 21;
    public static final int ANDROID_KEYCODE_DPAD_RIGHT = 22;
    public static final int ANDROID_KEYCODE_DPAD_CENTER = 23;
    public static final int ANDROID_KEYCODE_TAB = 61;
    public static final int ANDROID_META_SHIFT_ON = 1;

    /** Android keycode + metaState pair produced from CarPlay iDrive / hardkey events. */
    public static final class HardKeyEventSpec {
        public final int keyCode;
        public final int metaState;

        public HardKeyEventSpec(int keyCode, int metaState) {
            this.keyCode = keyCode;
            this.metaState = metaState;
        }
    }

    private static final String[] PREFERRED_CAR_PACKAGES = new String[] {
        "com.autonavi.amapauto",
        "com.baidu.BaiduMap.auto",
        "com.autonavi.minimap",
        "com.baidu.BaiduMap",
        "com.tencent.map",
        "com.google.android.apps.maps",
        "com.spotify.music",
        "com.google.android.apps.youtube.music",
        "app.morphe.android.apps.youtube.music",
        "com.tencent.qqmusic",
        "com.netease.cloudmusic",
        "com.kugou.android",
        "cn.kuwo.player",
        "com.ximalaya.ting.android",
        "com.bilibili.app.in",
        "tv.danmaku.bili",
        "com.google.android.youtube",
        "app.morphe.android.youtube",
        "com.tencent.mm",
        "com.ss.android.ugc.aweme",
    };

    private CarDisplayLayout() {}

    public static String parseTopPackageFromDiag(String diagnostic) {
        if (diagnostic == null || diagnostic.isEmpty()) return "";
        int topIndex = diagnostic.indexOf("top=");
        if (topIndex < 0) return "";
        int start = topIndex + 4;
        int end = diagnostic.indexOf(' ', start);
        String component = diagnostic.substring(start, end < 0 ? diagnostic.length() : end).trim();
        int slash = component.indexOf('/');
        return slash <= 0 ? "" : component.substring(0, slash);
    }

    /** Layout geometry splitting the head-unit output frame into optional left Dock + VirtualDisplay. */
    public static final class Geometry {
        public final int outW;
        public final int outH;
        public final int dockWidth;
        public final int virtualWidth;
        public final int virtualHeight;
        public final int dpi;
        public final float contentLeftNdc;

        public Geometry(
                int outW,
                int outH,
                int dockWidth,
                int virtualWidth,
                int virtualHeight,
                int dpi,
                float contentLeftNdc) {
            this.outW = outW;
            this.outH = outH;
            this.dockWidth = dockWidth;
            this.virtualWidth = virtualWidth;
            this.virtualHeight = virtualHeight;
            this.dpi = dpi;
            this.contentLeftNdc = contentLeftNdc;
        }
    }

    /** Normalized touch target resolved either to a Dock button slot or VirtualDisplay pixels. */
    public static final class TouchTarget {
        public final boolean isDock;
        public final int dockSlot;
        public final float virtualX;
        public final float virtualY;

        public TouchTarget(boolean isDock, int dockSlot, float virtualX, float virtualY) {
            this.isDock = isDock;
            this.dockSlot = dockSlot;
            this.virtualX = virtualX;
            this.virtualY = virtualY;
        }
    }

    /** Axis-aligned card rectangle in compositor output pixel space. */
    public static final class CardRect {
        public final int x;
        public final int y;
        public final int width;
        public final int height;

        public CardRect(int x, int y, int width, int height) {
            this.x = x;
            this.y = y;
            this.width = width;
            this.height = height;
        }

        public float leftNdc(int outW) {
            return outW > 0 ? ((x / (float) outW) * 2.0f - 1.0f) : -1.0f;
        }

        public float rightNdc(int outW) {
            return outW > 0 ? (((x + width) / (float) outW) * 2.0f - 1.0f) : 1.0f;
        }

        public float topNdc(int outH) {
            return outH > 0 ? (1.0f - (y / (float) outH) * 2.0f) : 1.0f;
        }

        public float bottomNdc(int outH) {
            return outH > 0 ? (1.0f - ((y + height) / (float) outH) * 2.0f) : -1.0f;
        }
    }

    /** App Display touch inverse-mapping result distinguishing viewport hits from pillarbox margin hits. */
    public static final class AppTouchPoint {
        public final float surfaceX;
        public final float surfaceY;
        public final boolean insideViewport;

        public AppTouchPoint(float surfaceX, float surfaceY, boolean insideViewport) {
            this.surfaceX = surfaceX;
            this.surfaceY = surfaceY;
            this.insideViewport = insideViewport;
        }
    }

    /** Computes a centered, aspect-preserving viewport for an app surface inside a card. */
    public static CardRect computeAppViewportInCard(CardRect primaryCard, int appSurfaceW, int appSurfaceH) {
        if (primaryCard == null || primaryCard.width <= 0 || primaryCard.height <= 0
                || appSurfaceW <= 0 || appSurfaceH <= 0) {
            return primaryCard;
        }
        float cardAspect = primaryCard.width / (float) primaryCard.height;
        float appAspect = appSurfaceW / (float) appSurfaceH;
        if (Math.abs(cardAspect - appAspect) > APP_PILLARBOX_ASPECT_EPSILON) {
            int drawW;
            int drawH;
            if (cardAspect > appAspect) {
                drawH = primaryCard.height;
                drawW = Math.max(1, Math.min(primaryCard.width, Math.round(drawH * appAspect)) & ~1);
            } else {
                drawW = primaryCard.width;
                drawH = Math.max(1, Math.min(primaryCard.height, Math.round(drawW / appAspect)) & ~1);
            }
            int drawX = primaryCard.x + (primaryCard.width - drawW) / 2;
            int drawY = primaryCard.y + (primaryCard.height - drawH) / 2;
            return new CardRect(drawX, drawY, drawW, drawH);
        }
        return primaryCard;
    }

    /**
     * Maps primary-card local touch coordinates {@code (cardLocalX, cardLocalY)} into the dedicated
     * App Display surface coordinate space, accounting for any centered pillarbox margins.
     */
    public static AppTouchPoint mapCardTouchToAppSurface(
            float cardLocalX,
            float cardLocalY,
            CardRect primaryCard,
            int appSurfaceW,
            int appSurfaceH,
            boolean clampToViewport) {
        return mapCardTouchToAppSurface(cardLocalX, cardLocalY, primaryCard, appSurfaceW, appSurfaceH,
            clampToViewport, 0.5f, 1f);
    }

    public static AppTouchPoint mapCardTouchToAppSurface(
            float cardLocalX,
            float cardLocalY,
            CardRect primaryCard,
            int appSurfaceW,
            int appSurfaceH,
            boolean clampToViewport,
            float zoomCenterU,
            float zoom) {
        CardRect vp = computeAppViewportInCard(primaryCard, appSurfaceW, appSurfaceH);
        if (primaryCard == null || vp == null || vp.width <= 0 || vp.height <= 0
                || appSurfaceW <= 0 || appSurfaceH <= 0) {
            return new AppTouchPoint(Math.max(0f, cardLocalX), Math.max(0f, cardLocalY), true);
        }
        float relX = cardLocalX - (vp.x - primaryCard.x);
        float relY = cardLocalY - (vp.y - primaryCard.y);
        boolean inside = relX >= 0f && relX <= vp.width && relY >= 0f && relY <= vp.height;
        float clampedX = Math.max(0f, Math.min((float) vp.width, relX));
        float clampedY = Math.max(0f, Math.min((float) vp.height, relY));
        float safeZoom = Math.max(1f, zoom);
        float safeCenterU = Math.max(0.01f, Math.min(0.99f, zoomCenterU));
        float sx;
        float sy;
        if (safeZoom == 1f && safeCenterU == 0.5f) {
            sx = clampedX * (appSurfaceW / (float) Math.max(1, vp.width));
            sy = clampedY * (appSurfaceH / (float) Math.max(1, vp.height));
        } else {
            float sourceU = ((clampedX / (float) Math.max(1, vp.width) - safeCenterU) / safeZoom) + safeCenterU;
            float sourceV = ((clampedY / (float) Math.max(1, vp.height) - 0.5f) / safeZoom) + 0.5f;
            sx = sourceU * appSurfaceW;
            sy = sourceV * appSurfaceH;
        }
        sx = Math.max(0f, Math.min(appSurfaceW - 1f, sx));
        sy = Math.max(0f, Math.min(appSurfaceH - 1f, sy));
        return new AppTouchPoint(sx, sy, inside);
    }

    /** Dual-card CarPlay/Coolwalk layout geometry with instant split <-> fullscreen switching. */
    public static final class SplitGeometry {
        public final int outW;
        public final int outH;
        public final int dockWidth;
        public final int dpi;
        public final boolean splitMode;
        public final CardRect splitPrimaryCard;
        public final CardRect splitSecondaryCard;
        public final CardRect fullPrimaryCard;
        public final int safeOriginX;
        public final int safeOriginY;
        public final int safeWidth;
        public final int safeHeight;
        public final int displayScaleMode;
        public final boolean appDisplaySplit;

        public SplitGeometry(
                int outW,
                int outH,
                int dockWidth,
                int dpi,
                boolean splitMode,
                CardRect splitPrimaryCard,
                CardRect splitSecondaryCard,
                CardRect fullPrimaryCard) {
            this(outW, outH, dockWidth, dpi, splitMode, splitPrimaryCard, splitSecondaryCard, fullPrimaryCard,
                0, 0, outW, outH, DISPLAY_SCALE_MODE_TABLET_WIDE, false);
        }

        public SplitGeometry(
                int outW,
                int outH,
                int dockWidth,
                int dpi,
                boolean splitMode,
                CardRect splitPrimaryCard,
                CardRect splitSecondaryCard,
                CardRect fullPrimaryCard,
                int safeOriginX,
                int safeOriginY,
                int safeWidth,
                int safeHeight,
                int displayScaleMode) {
            this(outW, outH, dockWidth, dpi, splitMode, splitPrimaryCard, splitSecondaryCard, fullPrimaryCard,
                safeOriginX, safeOriginY, safeWidth, safeHeight, displayScaleMode, false);
        }

        private SplitGeometry(
                int outW,
                int outH,
                int dockWidth,
                int dpi,
                boolean splitMode,
                CardRect splitPrimaryCard,
                CardRect splitSecondaryCard,
                CardRect fullPrimaryCard,
                int safeOriginX,
                int safeOriginY,
                int safeWidth,
                int safeHeight,
                int displayScaleMode,
                boolean appDisplaySplit) {
            this.outW = outW;
            this.outH = outH;
            this.dockWidth = dockWidth;
            this.dpi = dpi;
            this.splitMode = splitMode && splitSecondaryCard != null && splitSecondaryCard.width >= 320;
            this.splitPrimaryCard = splitPrimaryCard;
            this.splitSecondaryCard = splitSecondaryCard;
            this.fullPrimaryCard = fullPrimaryCard;
            this.safeOriginX = safeOriginX;
            this.safeOriginY = safeOriginY;
            this.safeWidth = safeWidth > 0 ? safeWidth : outW;
            this.safeHeight = safeHeight > 0 ? safeHeight : outH;
            this.displayScaleMode = displayScaleMode;
            this.appDisplaySplit = appDisplaySplit;
        }

        public boolean supportsSplit() {
            return splitSecondaryCard != null && splitSecondaryCard.width >= 320;
        }

        public CardRect activePrimaryCard() {
            return (splitMode && supportsSplit()) ? splitPrimaryCard : fullPrimaryCard;
        }

        public SplitGeometry withSplitMode(boolean split) {
            if (!split && appDisplaySplit) return withAppDisplaySplit(false).withSplitMode(false);
            return new SplitGeometry(
                outW, outH, dockWidth, dpi,
                split && supportsSplit(),
                splitPrimaryCard, splitSecondaryCard, fullPrimaryCard,
                safeOriginX, safeOriginY, safeWidth, safeHeight, displayScaleMode, appDisplaySplit);
        }

        public boolean supportsAppSplit() {
            return supportsSplit() && fullPrimaryCard.width >= 1920
                && fullPrimaryCard.width >= 3 * fullPrimaryCard.height;
        }

        public boolean supportsMediaApp(String appPackage) {
            return supportsAppSplit()
                && (AppCatalog.isKnownVideoPackage(appPackage) || AppCatalog.isEligibleMediaCardPackage(appPackage));
        }

        public boolean canPair(String mapPackage, String appPackage) {
            return supportsMediaApp(appPackage) && ClusterMapLayout.isNavigationMapPackage(mapPackage);
        }

        public String firstMapForApp(String appPackage, List<String> installedWhitelist) {
            if (!supportsMediaApp(appPackage) || installedWhitelist == null) return null;
            for (String candidate : installedWhitelist) {
                if (ClusterMapLayout.isNavigationMapPackage(candidate)) return candidate;
            }
            return null;
        }

        public boolean allowsVideoKnob(int focusSlot) {
            return !appDisplaySplit || focusSlot == SLOT_SECONDARY;
        }

        public int displayForSlot(int slot, boolean appVisible, int mapId, int appId, int secondaryId) {
            if (appDisplaySplit) return slot == SLOT_SECONDARY ? appId : mapId;
            if (splitMode && slot == SLOT_SECONDARY) return secondaryId;
            return appVisible && appId > 0 ? appId : mapId;
        }

        public SplitGeometry withAppDisplaySplit(boolean appSplit) {
            if (appSplit == appDisplaySplit || !supportsAppSplit() || !splitMode) return this;
            float ratio = appSplit
                ? SPLIT_APP_PRIMARY_RATIO
                : (displayScaleMode == DISPLAY_SCALE_MODE_CAR_LARGE
                    ? SPLIT_CAR_LARGE_PRIMARY_RATIO : SPLIT_PRIMARY_RATIO);
            int gap = CARD_GAP_PX;
            int available = Math.max(0, fullPrimaryCard.width - gap);
            int primaryWidth = Math.max(480, Math.round(available * ratio)) & ~1;
            if (appSplit && (available - primaryWidth) / (float) fullPrimaryCard.height
                    < MEDIA_ASPECT - APP_PILLARBOX_ASPECT_EPSILON) {
                primaryWidth = (available - Math.round(fullPrimaryCard.height * MEDIA_ASPECT)) & ~1;
            }
            int secondaryWidth = Math.max(320, (available - primaryWidth) & ~1);
            int cardHeight = fullPrimaryCard.height;
            CardRect primary = new CardRect(fullPrimaryCard.x, fullPrimaryCard.y, primaryWidth, cardHeight);
            CardRect secondary = new CardRect(
                fullPrimaryCard.x + primaryWidth + gap, fullPrimaryCard.y, secondaryWidth, cardHeight);
            return new SplitGeometry(
                outW, outH, dockWidth, dpi, splitMode, primary, secondary, fullPrimaryCard,
                safeOriginX, safeOriginY, safeWidth, safeHeight, displayScaleMode, appSplit);
        }

        public float dockLeftNdc() {
            return outW > 0 ? ((safeOriginX / (float) outW) * 2.0f - 1.0f) : -1.0f;
        }

        public float dockRightNdc() {
            return outW > 0 ? (((safeOriginX + dockWidth) / (float) outW) * 2.0f - 1.0f) : -1.0f;
        }

        public float dockTopNdc() {
            return outH > 0 ? (1.0f - (safeOriginY / (float) outH) * 2.0f) : 1.0f;
        }

        public float dockBottomNdc() {
            return outH > 0 ? (1.0f - ((safeOriginY + safeHeight) / (float) outH) * 2.0f) : -1.0f;
        }
    }

    /** Touch hit target resolved either to a CarPlay Dock button slot or one of two cards. */
    public static final class SplitTouchTarget {
        public final boolean isDock;
        public final int dockSlot;
        public final int displaySlot;
        public final float virtualX;
        public final float virtualY;

        public SplitTouchTarget(boolean isDock, int dockSlot, int displaySlot, float virtualX, float virtualY) {
            this.isDock = isDock;
            this.dockSlot = dockSlot;
            this.displaySlot = displaySlot;
            this.virtualX = virtualX;
            this.virtualY = virtualY;
        }
    }

    /**
     * Computes a DPI capped low enough that {@code virtualHeight} crosses Android's {@code sw600dp}
     * large-screen threshold ({@code height * 160 / dpi >= 608}), unlocking tablet/car multi-window
     * and landscape orientation overrides.
     */
    public static int computeLargeScreenDpi(int virtualHeight, int requestedDpi) {
        int safeHeight = Math.max(240, virtualHeight);
        int maxLargeDpi = Math.max(160, (safeHeight * 160) / TARGET_LARGE_SCREEN_SW_DP);
        int baseDpi = requestedDpi > 0 ? requestedDpi : Math.min(DEFAULT_VIRTUAL_DPI, maxLargeDpi);
        return Math.max(160, Math.min(420, baseDpi));
    }

    /**
     * Computes automotive large-typography DPI (~420dp shortest width) so in-car navigation labels,
     * route cards, and touch targets scale ~1.45x larger than tablet density. Clamped to [220..360].
     */
    public static int computeCarLargeDpi(int cardW, int cardH) {
        int shortSide = Math.max(240, Math.min(Math.max(240, cardW), Math.max(240, cardH)));
        int raw = Math.round(shortSide * 160f / TARGET_CAR_LARGE_SW_DP);
        int clamped = Math.max(220, Math.min(360, raw));
        return (clamped + 2) & ~3;
    }

    /** Computes even-aligned compositor and VirtualDisplay dimensions for the negotiated head unit. */
    public static Geometry compute(int outW, int outH, boolean showDock, int dpi) {
        int safeOutW = Math.max(320, outW) & ~1;
        int safeOutH = Math.max(240, outH) & ~1;
        int safeDpi = computeLargeScreenDpi(safeOutH, dpi);

        int dockWidth = 0;
        if (showDock && safeOutW >= 800) {
            int rawDock = Math.round(safeOutW * 0.055f);
            dockWidth = Math.max(128, Math.min(180, rawDock)) & ~1;
        }
        int virtualWidth = Math.max(240, (safeOutW - dockWidth) & ~1);
        int virtualHeight = safeOutH;
        float contentLeftNdc = safeOutW > 0 ? ((dockWidth / (float) safeOutW) * 2.0f - 1.0f) : -1.0f;
        return new Geometry(safeOutW, safeOutH, dockWidth, virtualWidth, virtualHeight, safeDpi, contentLeftNdc);
    }

    /** Maps a raw CarPlay HID touch report onto either the left Dock or the VirtualDisplay canvas. */
    public static TouchTarget mapCarTouch(int touchX, int touchY, int maxX, int maxY, Geometry geo) {
        if (geo == null || geo.outW <= 0 || geo.outH <= 0) {
            return new TouchTarget(false, DOCK_SLOT_NONE, 0f, 0f);
        }
        int safeMaxX = Math.max(1, maxX);
        int safeMaxY = Math.max(1, maxY);
        float clampedInX = Math.max(0f, Math.min(safeMaxX, touchX));
        float clampedInY = Math.max(0f, Math.min(safeMaxY, touchY));

        float scaledX = (clampedInX / (float) safeMaxX) * geo.outW;
        float scaledY = (clampedInY / (float) safeMaxY) * geo.outH;

        if (geo.dockWidth > 0 && scaledX < geo.dockWidth) {
            float yFrac = scaledY / (float) geo.outH;
            int slot = DOCK_SLOT_NONE;
            if (yFrac >= 0.18f && yFrac < 0.37f) {
                slot = DOCK_SLOT_HOME;
            } else if (yFrac >= 0.38f && yFrac < 0.57f) {
                slot = DOCK_SLOT_QUICK_1;
            } else if (yFrac >= 0.58f && yFrac < 0.77f) {
                slot = DOCK_SLOT_QUICK_2;
            } else if (yFrac >= 0.78f && yFrac <= 0.98f) {
                slot = DOCK_SLOT_BACK;
            }
            return new TouchTarget(true, slot, 0f, 0f);
        }

        float vx = scaledX - geo.dockWidth;
        float vy = scaledY;
        float maxVx = Math.max(0f, geo.virtualWidth - 1f);
        float maxVy = Math.max(0f, geo.virtualHeight - 1f);
        vx = Math.max(0f, Math.min(maxVx, vx));
        vy = Math.max(0f, Math.min(maxVy, vy));
        return new TouchTarget(false, DOCK_SLOT_NONE, vx, vy);
    }

    /**
     * Computes Apple CarPlay / Coolwalk dual-card split geometry (`Left Map ~62% + Right Music ~38%`)
     * with a `168px` CarPlay left dock (on `2732x794`) and `16px` rounded-card gutters.
     */
    public static SplitGeometry computeSplit(int outW, int outH, boolean showDock, int dpi, boolean splitMode) {
        int safeOutW = Math.max(320, outW) & ~1;
        int safeOutH = Math.max(240, outH) & ~1;
        int safeDpi = computeLargeScreenDpi(safeOutH, dpi);

        int dockWidth = 0;
        if (showDock && safeOutW >= 800) {
            int rawDock = Math.round(safeOutW * 0.0615f);
            dockWidth = Math.max(148, Math.min(180, rawDock)) & ~1;
        }
        int margin = (safeOutW >= 1200) ? CARD_MARGIN_PX : 8;
        int gap = CARD_GAP_PX;
        int availW = Math.max(240, (safeOutW - dockWidth - margin * 2) & ~1);
        int cardH = Math.max(240, (safeOutH - margin * 2) & ~1);
        CardRect fullPrimary = new CardRect(dockWidth + margin, margin, availW, cardH);

        CardRect splitPrimary = fullPrimary;
        CardRect splitSecondary = null;
        if (safeOutW >= 1400 && availW >= 960) {
            int pW = Math.max(480, Math.round((availW - gap) * SPLIT_PRIMARY_RATIO)) & ~1;
            int sW = Math.max(320, (availW - gap - pW) & ~1);
            splitPrimary = new CardRect(dockWidth + margin, margin, pW, cardH);
            splitSecondary = new CardRect(dockWidth + margin + pW + gap, margin, sW, cardH);
        }
        boolean effSplit = splitMode && splitSecondary != null;
        return new SplitGeometry(
            safeOutW, safeOutH, dockWidth, safeDpi, effSplit,
            splitPrimary, splitSecondary, fullPrimary);
    }

    /**
     * Computes dual-card CarPlay split geometry constrained to the negotiated head-unit {@code safeArea}
     * (falling back to full canvas when absent/invalid) and applying automotive large-typography DPI
     * (~70% left map / ~30% right media card) or legacy tablet wide mode.
     */
    public static SplitGeometry computeSplitWithSafeArea(
            int outW,
            int outH,
            boolean showDock,
            int requestedDpi,
            boolean splitMode,
            int safeX,
            int safeY,
            int safeW,
            int safeH,
            int scaleMode) {
        int safeOutW = Math.max(320, outW) & ~1;
        int safeOutH = Math.max(240, outH) & ~1;
        boolean hasValidSafe = safeW >= 480 && safeH >= 240
            && safeX >= 0 && safeY >= 0
            && (safeX + safeW) <= safeOutW
            && (safeY + safeH) <= safeOutH;
        int effX = hasValidSafe ? (safeX & ~1) : 0;
        int effY = hasValidSafe ? (safeY & ~1) : 0;
        int effW = hasValidSafe ? (Math.min(safeOutW - effX, safeW) & ~1) : safeOutW;
        int effH = hasValidSafe ? (Math.min(safeOutH - effY, safeH) & ~1) : safeOutH;

        boolean carLarge = (scaleMode == DISPLAY_SCALE_MODE_CAR_LARGE);
        int dockWidth = 0;
        if (showDock && effW >= 800) {
            int rawDock = carLarge
                ? Math.round(effW * 0.068f)
                : Math.round(effW * 0.0615f);
            dockWidth = (carLarge
                ? Math.max(132, Math.min(184, rawDock))
                : Math.max(148, Math.min(180, rawDock))) & ~1;
        }
        int margin = (effW >= 1200) ? CARD_MARGIN_PX : 8;
        int gap = CARD_GAP_PX;
        int availW = Math.max(240, (effW - dockWidth - margin * 2) & ~1);
        int cardH = Math.max(240, (effH - margin * 2) & ~1);
        CardRect fullPrimary = new CardRect(effX + dockWidth + margin, effY + margin, availW, cardH);

        CardRect splitPrimary = fullPrimary;
        CardRect splitSecondary = null;
        if (effW >= 1400 && availW >= 960) {
            float ratio = carLarge ? SPLIT_CAR_LARGE_PRIMARY_RATIO : SPLIT_PRIMARY_RATIO;
            int pW = Math.max(480, Math.round((availW - gap) * ratio)) & ~1;
            int sW = Math.max(320, (availW - gap - pW) & ~1);
            splitPrimary = new CardRect(effX + dockWidth + margin, effY + margin, pW, cardH);
            splitSecondary = new CardRect(effX + dockWidth + margin + pW + gap, effY + margin, sW, cardH);
        }
        boolean effSplit = splitMode && splitSecondary != null;
        int targetCardW = effSplit ? splitPrimary.width : fullPrimary.width;
        int safeDpi;
        if (requestedDpi > 0) {
            safeDpi = Math.max(160, Math.min(480, requestedDpi));
        } else if (carLarge) {
            safeDpi = computeCarLargeDpi(targetCardW, cardH);
        } else {
            safeDpi = computeLargeScreenDpi(cardH, 0);
        }
        return new SplitGeometry(
            safeOutW, safeOutH, dockWidth, safeDpi, effSplit,
            splitPrimary, splitSecondary, fullPrimary,
            effX, effY, effW, effH, scaleMode);
    }

    /** Maps a raw CarPlay HID touch report onto either the 5-slot CarPlay Dock or active Left/Right card. */
    public static SplitTouchTarget mapCarTouchSplit(
            int touchX, int touchY, int maxX, int maxY, SplitGeometry geo) {
        return mapCarTouchSplit(touchX, touchY, maxX, maxY, geo, 1.0f);
    }

    /**
     * Maps a raw CarPlay HID touch report onto either the 5-slot CarPlay Dock or active Left/Right card,
     * applying exact inverse viewport zoom coordinates when {@code primaryZoom > 1.0f}.
     */
    public static SplitTouchTarget mapCarTouchSplit(
            int touchX, int touchY, int maxX, int maxY, SplitGeometry geo, float primaryZoom) {
        return mapCarTouchSplit(touchX, touchY, maxX, maxY, geo, primaryZoom, 0.5f);
    }

    public static SplitTouchTarget mapCarTouchSplit(
            int touchX, int touchY, int maxX, int maxY, SplitGeometry geo,
            float primaryZoom, float primaryZoomCenterU) {
        if (geo == null || geo.outW <= 0 || geo.outH <= 0) {
            return new SplitTouchTarget(false, DOCK_SLOT_NONE, SLOT_PRIMARY, 0f, 0f);
        }
        int safeMaxX = Math.max(1, maxX);
        int safeMaxY = Math.max(1, maxY);
        float clampedInX = Math.max(0f, Math.min(safeMaxX, touchX));
        float clampedInY = Math.max(0f, Math.min(safeMaxY, touchY));

        float scaledX = (clampedInX / (float) safeMaxX) * geo.outW;
        float scaledY = (clampedInY / (float) safeMaxY) * geo.outH;

        if (geo.dockWidth > 0 && scaledX >= geo.safeOriginX && scaledX < (geo.safeOriginX + geo.dockWidth)) {
            float yFrac = (scaledY - geo.safeOriginY) / (float) Math.max(1, geo.safeHeight);
            yFrac = Math.max(0f, Math.min(1f, yFrac));
            int slot = DOCK_SLOT_NONE;
            if (yFrac < 0.17f) {
                slot = DOCK_SLOT_NONE;
            } else if (yFrac < 0.33f) {
                slot = DOCK_SLOT_QUICK_1;
            } else if (yFrac < 0.49f) {
                slot = DOCK_SLOT_QUICK_2;
            } else if (yFrac < 0.65f) {
                slot = DOCK_SLOT_SPLIT_TOGGLE;
            } else if (yFrac < 0.81f) {
                slot = DOCK_SLOT_BACK;
            } else {
                slot = DOCK_SLOT_HOME;
            }
            return new SplitTouchTarget(true, slot, SLOT_PRIMARY, 0f, 0f);
        }

        CardRect targetCard = geo.fullPrimaryCard;
        int displaySlot = SLOT_PRIMARY;
        if (geo.splitMode && geo.supportsSplit()) {
            float splitBoundaryX = geo.splitSecondaryCard.x - (CARD_GAP_PX * 0.5f);
            if (scaledX < splitBoundaryX) {
                targetCard = geo.splitPrimaryCard;
                displaySlot = SLOT_PRIMARY;
            } else {
                targetCard = geo.splitSecondaryCard;
                displaySlot = SLOT_SECONDARY;
            }
        }
        float vx;
        float vy;
        if (displaySlot == SLOT_PRIMARY && primaryZoom > 1.001f) {
            float z = Math.max(1.0f, Math.min(ClusterMapLayout.MAX_CLUSTER_ALIGN_SCALE, primaryZoom));
            float span = 1.0f / z;
            float centerU = Math.max(0.01f, Math.min(0.99f, primaryZoomCenterU));
            float nx = Math.max(0f, Math.min(1f, (scaledX - targetCard.x) / (float) targetCard.width));
            float ny = Math.max(0f, Math.min(1f, (scaledY - targetCard.y) / (float) targetCard.height));
            vx = (centerU + (nx - centerU) * span) * targetCard.width;
            vy = (0.5f + (ny - 0.5f) * span) * targetCard.height;
        } else {
            vx = scaledX - targetCard.x;
            vy = scaledY - targetCard.y;
        }
        vx = Math.max(0f, Math.min(Math.max(0f, targetCard.width - 1f), vx));
        vy = Math.max(0f, Math.min(Math.max(0f, targetCard.height - 1f), vy));
        return new SplitTouchTarget(false, DOCK_SLOT_NONE, displaySlot, vx, vy);
    }

    /** Classifies an app package to Left Navigation/Primary slot or Right Music/Secondary slot. */
    public static int classifyAppSlot(String packageName) {
        if (packageName == null) return SLOT_PRIMARY;
        String lower = packageName.trim().toLowerCase();
        if (lower.isEmpty()) return SLOT_PRIMARY;
        if (lower.contains("qqmusic")
                || lower.contains("netease.cloudmusic")
                || lower.contains("spotify")
                || lower.contains("youtube.music")
                || lower.contains("kugou")
                || lower.contains("kuwo")
                || lower.contains("ximalaya")
                || lower.contains("apple.android.music")
                || lower.contains("luna.music")
                || lower.contains(".music")
                || lower.contains("qingting")
                || lower.contains("podcasts")) {
            return SLOT_SECONDARY;
        }
        return SLOT_PRIMARY;
    }

    /** Selects the best [Left Map, Right Music] launch pair from an installed whitelist. */
    public static String[] resolveDefaultSplitPair(List<String> installedWhitelist) {
        String primary = null;
        String secondary = null;
        if (installedWhitelist != null) {
            for (String pkg : installedWhitelist) {
                if (pkg == null || pkg.trim().isEmpty()) continue;
                String clean = pkg.trim();
                int slot = classifyAppSlot(clean);
                if (slot == SLOT_PRIMARY && primary == null) {
                    primary = clean;
                } else if (slot == SLOT_SECONDARY && secondary == null) {
                    secondary = clean;
                }
            }
            if (primary == null) {
                for (String pkg : installedWhitelist) {
                    if (pkg != null && !pkg.trim().isEmpty() && !pkg.trim().equals(secondary)) {
                        primary = pkg.trim();
                        break;
                    }
                }
            }
            if (secondary == null) {
                for (String pkg : installedWhitelist) {
                    if (pkg != null && !pkg.trim().isEmpty() && !pkg.trim().equals(primary)) {
                        secondary = pkg.trim();
                        break;
                    }
                }
            }
        }
        return new String[] { primary, secondary };
    }

    /** Returns an ordered, deduplicated default CarPlay app whitelist filtered by installed packages. */
    public static List<String> resolveDefaultWhitelist(List<String> installedPackages) {
        if (installedPackages == null || installedPackages.isEmpty()) {
            return Collections.emptyList();
        }
        Set<String> installedSet = new LinkedHashSet<>();
        for (String pkg : installedPackages) {
            if (pkg != null) {
                String trimmed = pkg.trim();
                if (!trimmed.isEmpty()) {
                    installedSet.add(trimmed);
                }
            }
        }
        List<String> out = new ArrayList<>();
        for (String preferred : PREFERRED_CAR_PACKAGES) {
            if (installedSet.contains(preferred)) {
                out.add(preferred);
            }
        }
        return Collections.unmodifiableList(out);
    }

    /** Returns true when {@code pkg} exposes an OEM UCar/HiCar native landscape head-unit activity. */
    public static boolean hasNativeCarMode(String pkg) {
        if (pkg == null) return false;
        String clean = pkg.trim();
        return PKG_AMAP_PHONE.equals(clean) || PKG_BAIDU_MAP.equals(clean);
    }

    /**
     * Returns true when {@code pkg} should launch directly into its OEM UCar/HiCar car-mode
     * entry by default. Phone Amap ({@code com.autonavi.minimap}) returns {@code false} because its
     * {@code UcarMapActivity} isolates itself from phone {@code NewMapActivity} routes without an
     * OEM-signed {@code UCarMapService} host and shares process density with phone Amap.
     */
    public static boolean shouldUseNativeCarModeByDefault(String pkg) {
        return shouldUseNativeCarMode(pkg, false);
    }

    /**
     * Returns true when {@code pkg} should launch into its OEM UCar/HiCar car-mode activity under
     * the current {@code amapUcarModeEnabled} setting (Baidu always uses HiCar; phone Amap uses
     * {@code UcarSplashActivity}/{@code UcarMapActivity} only when explicitly opted in).
     */
    public static boolean shouldUseNativeCarMode(String pkg, boolean amapUcarModeEnabled) {
        if (pkg == null) return false;
        String clean = pkg.trim();
        return PKG_BAIDU_MAP.equals(clean)
            || (amapUcarModeEnabled && PKG_AMAP_PHONE.equals(clean));
    }

    /**
     * Returns true when {@code pkg} shares a single application process across phone Display #0 and
     * the car VirtualDisplay and therefore requires host-matched {@code densityDpi} to prevent UI
     * density corruption on phone screens.
     */
    public static boolean requiresHostDensityMatch(String pkg) {
        if (pkg == null) return false;
        return PKG_AMAP_PHONE.equals(pkg.trim());
    }

    /** Returns true if an Activity class name belongs to Amap's isolated UCar task stack. */
    public static boolean isUcarTaskClassName(String className) {
        if (className == null) return false;
        return className.contains("UcarSplashActivity") || className.contains("UcarMapActivity");
    }

    /** Returns true when {@code pkg} is already a dedicated automotive APK (Amap Auto / Baidu Auto). */
    public static boolean isNativeAutoHeadunitPackage(String pkg) {
        if (pkg == null) return false;
        String clean = pkg.trim();
        return "com.autonavi.amapauto".equals(clean) || "com.baidu.BaiduMap.auto".equals(clean);
    }

    /**
     * Builds {@code /system/bin/cmd activity start-activity} arguments to launch a phone map app
     * into its native landscape car interface ({@code UcarSplashActivity}/{@code UcarMapActivity} at
     * {@code 280dpi} for Amap, or {@code HiCarWelcomeScreen} for Baidu). Always keeps
     * {@code isUCarNaviUseVerticalScreenLayout=false} so switching between card and fullscreen never
     * leaks vertical phone UI layouts. Returns {@code null} for packages without a native car mode.
     */
    public static String[] buildCarModeShellArgs(
            String pkg,
            int displayId,
            boolean splitCardMode,
            boolean initialLaunch) {
        if (pkg == null || displayId <= 0) return null;
        String clean = pkg.trim();
        String dispStr = Integer.toString(displayId);
        if (PKG_AMAP_PHONE.equals(clean)) {
            String component = initialLaunch ? AMAP_UCAR_SPLASH_ACTIVITY : AMAP_UCAR_MAP_ACTIVITY;
            String category = splitCardMode ? UCAR_CATEGORY_CARD : UCAR_CATEGORY_FULLSCREEN;
            int screenMode = splitCardMode ? CAR_SCREEN_MODE_CARD : CAR_SCREEN_MODE_FULLSCREEN;
            return new String[] {
                "/system/bin/cmd", "activity", "start-activity",
                "--activity-single-top",
                "-n", PKG_AMAP_PHONE + "/" + component,
                "-a", UCAR_ACTION,
                "-c", category,
                "--ez", "isUcarMode", "true",
                "--ei", "screenMode", Integer.toString(screenMode),
                "--ei", "displayId", dispStr,
                "--ez", "isUCarNaviUseVerticalScreenLayout", "false",
                "--display", dispStr
            };
        }
        if (PKG_BAIDU_MAP.equals(clean)) {
            return new String[] {
                "/system/bin/cmd", "activity", "start-activity",
                "--activity-single-top",
                "-n", PKG_BAIDU_MAP + "/" + BAIDU_HICAR_WELCOME_ACTIVITY,
                "-a", UCAR_ACTION,
                "-c", UCAR_CATEGORY_FULLSCREEN,
                "--ez", "isUcarMode", "true",
                "--ei", "screenMode", Integer.toString(CAR_SCREEN_MODE_FULLSCREEN),
                "--ei", "displayId", dispStr,
                "--ez", "isUCarNaviUseVerticalScreenLayout", "false",
                "--display", dispStr
            };
        }
        return null;
    }

    /**
     * Selects the VirtualDisplay base DPI for {@code pkg} so:
     * <ul>
     *   <li>Baidu HiCar gets native car typography ({@code 280dpi}),</li>
     *   <li>Phone Amap ({@code com.autonavi.minimap}) stays on {@code >=600dp} landscape layout
     *       (density-matched to the phone host DPI in {@link DaemonRecoveryPolicy}),</li>
     *   <li>Dedicated auto head-unit APKs get large-font {@code ~420dp} scaling, and</li>
     *   <li>Ordinary portrait-locked Android apps cross {@code sw600dp} into tablet landscape.</li>
     * </ul>
     */
    public static int computeOptimalDpiForPackage(String pkg, int cardW, int cardH, int scaleMode) {
        return computeOptimalDpiForPackage(pkg, cardW, cardH, scaleMode, false);
    }

    public static int computeOptimalDpiForPackage(
            String pkg, int cardW, int cardH, int scaleMode, boolean amapUcarModeEnabled) {
        if (scaleMode == DISPLAY_SCALE_MODE_TABLET_WIDE) {
            return computeLargeScreenDpi(cardH, 0);
        }
        if (shouldUseNativeCarMode(pkg, amapUcarModeEnabled)) {
            return AMAP_CAR_DPI;
        }
        if (isNativeAutoHeadunitPackage(pkg)) {
            return computeCarLargeDpi(cardW, cardH);
        }
        return computeLargeScreenDpi(cardH, 0);
    }

    /**
     * Maps local Right Media Card touch coordinates {@code (cardX, cardY)} in {@code [0..cardW, 0..cardH]}
     * onto the GL-rendered Apple CarPlay media control targets (active media session layout).
     */
    public static int mapRightMediaCardTouch(float cardX, float cardY, int cardW, int cardH) {
        return mapRightMediaCardTouch(cardX, cardY, cardW, cardH, false);
    }

    /**
     * Maps local Right Media Card touch coordinates {@code (cardX, cardY)} in {@code [0..cardW, 0..cardH]}
     * onto the GL-rendered Apple CarPlay media control targets, optionally exposing the 2 standby
     * quick-launch music pills when {@code standby} is {@code true} (no active MediaSession).
     */
    public static int mapRightMediaCardTouch(float cardX, float cardY, int cardW, int cardH, boolean standby) {
        if (cardW <= 0 || cardH <= 0 || cardX < 0f || cardY < 0f || cardX > cardW || cardY > cardH) {
            return MEDIA_BTN_NONE;
        }
        float nx = cardX / (float) cardW;
        float ny = cardY / (float) cardH;
        if (standby && ny >= 0.415f && ny <= 0.525f && nx >= 0.04f && nx <= 0.96f) {
            return (nx < 0.50f) ? MEDIA_BTN_QUICK_MUSIC_1 : MEDIA_BTN_QUICK_MUSIC_2;
        }
        if (!standby && ny >= 0.11f && ny <= 0.43f && nx >= 0.04f && nx <= 0.96f) {
            return MEDIA_BTN_TOGGLE_LYRICS;
        }
        if (ny >= 0.54f && ny <= 0.75f) {
            if (nx < 0.34f) {
                return MEDIA_BTN_PREV;
            }
            if (nx <= 0.66f) {
                return MEDIA_BTN_PLAY_PAUSE;
            }
            return MEDIA_BTN_NEXT;
        }
        if (ny >= 0.77f && ny <= 0.97f) {
            return (nx < 0.50f) ? MEDIA_BTN_EXPAND_APP : MEDIA_BTN_SCREEN_POWER;
        }
        return MEDIA_BTN_NONE;
    }

    /**
     * Maps local Primary Card coordinates {@code (cardX, cardY)} in {@code [0..cardW, 0..cardH]}
     * onto either a 0-based app tile index {@code [0..min(appCount,12)-1]} or a header action on the
     * 0ms GL-composited Apple CarPlay Home overlay.
     */
    public static int mapHomeOverlayTouch(float cardX, float cardY, int cardW, int cardH, int appCount) {
        if (cardW <= 0 || cardH <= 0 || cardX < 0f || cardY < 0f || cardX > cardW || cardY > cardH) {
            return HOME_HIT_NONE;
        }
        float nx = cardX / (float) cardW;
        float ny = cardY / (float) cardH;
        if (ny >= 0.03f && ny <= 0.19f) {
            if (nx >= 0.44f && nx <= 0.63f) {
                return HOME_HIT_SPLIT_TOGGLE;
            }
            if (nx >= 0.65f && nx <= 0.81f) {
                return HOME_HIT_STOP_SESSION;
            }
            if (nx >= 0.83f && nx <= 0.96f) {
                return HOME_HIT_CLOSE;
            }
            return HOME_HIT_NONE;
        }
        if (ny >= 0.21f && ny <= 0.96f && nx >= 0.03f && nx <= 0.97f) {
            int visibleCount = Math.min(Math.max(0, appCount), HOME_MAX_VISIBLE_APPS);
            if (visibleCount <= 0) {
                return HOME_HIT_NONE;
            }
            int cols = 4;
            int rows = (visibleCount > 8) ? 3 : 2;
            float gridL = cardW * 0.03f;
            float gridT = cardH * 0.21f;
            float cellW = (cardW * 0.94f) / cols;
            float cellH = (cardH * 0.75f) / rows;
            int col = Math.max(0, Math.min(cols - 1, (int) ((cardX - gridL) / cellW)));
            int row = Math.max(0, Math.min(rows - 1, (int) ((cardY - gridT) / cellH)));
            int idx = row * cols + col;
            if (idx < 0 || idx >= visibleCount) {
                return HOME_HIT_NONE;
            }
            float padX = Math.max(8f, cellW * 0.045f);
            float padY = Math.max(8f, cellH * 0.055f);
            float tileL = gridL + col * cellW + padX;
            float tileT = gridT + row * cellH + padY;
            float tileR = gridL + (col + 1) * cellW - padX;
            float tileB = gridT + (row + 1) * cellH - padY;
            float innerW = Math.max(1f, tileR - tileL);
            float innerH = Math.max(1f, tileB - tileT);
            float iconSize = Math.min(innerW * 0.50f, innerH * 0.56f);
            float iconL = (tileL + tileR) * 0.5f - iconSize * 0.5f;
            float iconT = tileT + innerH * 0.11f;
            float iconR = iconL + iconSize;
            float iconB = iconT + iconSize;
            float hitPad = Math.max(10f, iconSize * 0.10f);
            float hitL = Math.max(tileL, iconL - hitPad);
            float hitR = Math.min(tileR, iconR + hitPad);
            float hitT = Math.max(tileT, iconT - hitPad);
            float hitB = Math.min(tileB, iconB + (tileB - iconB) * 0.82f);
            return (cardX >= hitL && cardX <= hitR && cardY >= hitT && cardY <= hitB)
                ? idx
                : HOME_HIT_NONE;
        }
        return HOME_HIT_NONE;
    }

    /** Top-to-bottom rotary focus order for the 5 interactive Left Dock icons. */
    public static final int[] DOCK_FOCUS_ORDER = new int[] {
        DOCK_SLOT_QUICK_1,
        DOCK_SLOT_QUICK_2,
        DOCK_SLOT_SPLIT_TOGGLE,
        DOCK_SLOT_BACK,
        DOCK_SLOT_HOME
    };

    /**
     * Advances the BMW iDrive rotary/tilt focus across the 5 Left Dock icons
     * ({@code QUICK_1 -> QUICK_2 -> SPLIT_TOGGLE -> BACK -> HOME}).
     */
    public static int advanceDockFocusSlot(
            int currentSlot, CarPlayTouchMapper.HardKeyAction.Type type) {
        if (type == null) {
            return currentSlot;
        }
        int curIdx = -1;
        for (int i = 0; i < DOCK_FOCUS_ORDER.length; i++) {
            if (DOCK_FOCUS_ORDER[i] == currentSlot) {
                curIdx = i;
                break;
            }
        }
        if (curIdx < 0) {
            if (type == CarPlayTouchMapper.HardKeyAction.Type.SCROLL_UP
                    || type == CarPlayTouchMapper.HardKeyAction.Type.SWIPE_UP) {
                return DOCK_FOCUS_ORDER[DOCK_FOCUS_ORDER.length - 1];
            }
            return DOCK_FOCUS_ORDER[0];
        }
        switch (type) {
            case SCROLL_DOWN:
            case SWIPE_DOWN:
                return DOCK_FOCUS_ORDER[(curIdx + 1) % DOCK_FOCUS_ORDER.length];
            case SCROLL_UP:
            case SWIPE_UP:
                return DOCK_FOCUS_ORDER[(curIdx - 1 + DOCK_FOCUS_ORDER.length) % DOCK_FOCUS_ORDER.length];
            default:
                return currentSlot;
        }
    }

    /**
     * Advances the iDrive rotary/directional focus index inside the 4-column GL Home Overlay grid.
     */
    public static int advanceHomeOverlayFocus(
            int currentIndex, CarPlayTouchMapper.HardKeyAction.Type type, int appCount) {
        int visible = Math.min(Math.max(0, appCount), HOME_MAX_VISIBLE_APPS);
        if (visible <= 0) return HOME_HIT_NONE;
        if (currentIndex < 0 || currentIndex >= visible) {
            return 0;
        }
        if (type == null) return currentIndex;
        switch (type) {
            case SCROLL_DOWN:
            case SWIPE_RIGHT:
                return (currentIndex + 1) % visible;
            case SCROLL_UP:
            case SWIPE_LEFT:
                return (currentIndex - 1 + visible) % visible;
            case SWIPE_DOWN:
                return (currentIndex + 4 < visible) ? (currentIndex + 4) : (currentIndex % 4);
            case SWIPE_UP:
                return (currentIndex - 4 >= 0) ? (currentIndex - 4) : currentIndex;
            default:
                return currentIndex;
        }
    }

    /** Converts decoded iDrive / hardkey navigation actions into Android KeyEvent keycodes. */
    public static int mapHardKeyToAndroidKeyCode(CarPlayTouchMapper.HardKeyAction.Type type) {
        if (type == null) return 0;
        switch (type) {
            case BACK:
                return ANDROID_KEYCODE_BACK;
            case SELECT:
                return ANDROID_KEYCODE_DPAD_CENTER;
            case SCROLL_UP:
            case SWIPE_UP:
                return ANDROID_KEYCODE_DPAD_UP;
            case SCROLL_DOWN:
            case SWIPE_DOWN:
                return ANDROID_KEYCODE_DPAD_DOWN;
            case SWIPE_LEFT:
                return ANDROID_KEYCODE_DPAD_LEFT;
            case SWIPE_RIGHT:
                return ANDROID_KEYCODE_DPAD_RIGHT;
            default:
                return 0;
        }
    }

    /**
     * Converts iDrive / hardkey events into Android keycode + metaState pairs, mapping rotary
     * clockwise/counter-clockwise steps to {@code TAB} / {@code Shift+TAB} for Android focus traversal.
     */
    public static HardKeyEventSpec mapHardKeyToAndroidEvent(CarPlayTouchMapper.HardKeyAction.Type type) {
        if (type == null) return new HardKeyEventSpec(0, 0);
        switch (type) {
            case SCROLL_DOWN:
                return new HardKeyEventSpec(ANDROID_KEYCODE_TAB, 0);
            case SCROLL_UP:
                return new HardKeyEventSpec(ANDROID_KEYCODE_TAB, ANDROID_META_SHIFT_ON);
            default:
                return new HardKeyEventSpec(mapHardKeyToAndroidKeyCode(type), 0);
        }
    }

    /**
     * Returns {@code true} for mobile navigation apps that lock {@code screenOrientation=portrait}
     * in {@code WINDOWING_MODE_FULLSCREEN} on Android 16/17 non-debuggable user builds (where
     * {@code cmd activity compat enable} is rejected by PlatformCompat). Launching/resizing these
     * tasks in {@code WINDOWING_MODE_FREEFORM (5)} with explicit full-display landscape bounds
     * bypasses fixed-orientation portrait letterboxing.
     */
    public static boolean shouldUseFreeformLandscape(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        return PKG_AMAP_PHONE.equals(pkg)
            || "com.baidu.BaiduMap".equals(pkg)
            || "com.tencent.map".equals(pkg);
    }

    /**
     * Returns {@code true} only for packages that may receive CarBridge's package-wide
     * {@code PlatformCompat} landscape overrides.
     *
     * <p>These overrides persist across app restarts and daemon crashes/force-stops. Applying them
     * to ordinary media or system packages can leave those apps forced to {@code NOSENSOR};
     * therefore the allowlist stays limited to portrait-locked navigation apps.</p>
     */
    public static boolean shouldApplyLandscapeCompatOverrides(String pkg) {
        return shouldUseFreeformLandscape(pkg);
    }

    /**
     * Returns {@code true} for known video apps (such as Bilibili or YouTube) that need
     * lightweight non-{@code NOSENSOR} orientation/resize compat overrides so returning from
     * portrait sub-activities or moving a warm phone task onto the car display stays landscape.
     */
    public static boolean shouldApplyVideoLandscapeCompatOverrides(String pkg) {
        return AppCatalog.isKnownVideoPackage(pkg);
    }

    /**
     * Returns {@code true} for portrait-locked mobile music apps (NetEase Cloud Music, QQ Music,
     * Kugou, Kuwo, Soda Music) that need lightweight non-{@code NOSENSOR} PlatformCompat
     * orientation/resize overrides on the landscape car display.
     */
    public static boolean isRestrictiveCarOrientation(int screenOrientation) {
        return screenOrientation == 1    // SCREEN_ORIENTATION_PORTRAIT
            || screenOrientation == 3    // SCREEN_ORIENTATION_BEHIND
            || screenOrientation == 5    // SCREEN_ORIENTATION_NOSENSOR
            || screenOrientation == 7    // SCREEN_ORIENTATION_SENSOR_PORTRAIT
            || screenOrientation == 9    // SCREEN_ORIENTATION_REVERSE_PORTRAIT
            || screenOrientation == 12   // SCREEN_ORIENTATION_USER_PORTRAIT
            || screenOrientation == 14;  // SCREEN_ORIENTATION_LOCKED
    }

    public static boolean isNonResizeableActivityMode(int resizeMode) {
        return resizeMode == 0           // RESIZE_MODE_UNRESIZEABLE
            || resizeMode == 6;          // RESIZE_MODE_FORCE_RESIZABLE_PORTRAIT_ONLY
    }

    public static boolean shouldAutoApplyLightweightCompatFromManifest(
            int launcherOrientation,
            int launcherResizeMode,
            float launcherMaxAspectRatio,
            int totalActivities,
            int restrictiveOrientationActivities,
            int nonResizeableActivities) {
        if (isRestrictiveCarOrientation(launcherOrientation)
                || isNonResizeableActivityMode(launcherResizeMode)) {
            return true;
        }
        if (launcherMaxAspectRatio > 0f && launcherMaxAspectRatio < 3.3f) {
            return true;
        }
        return totalActivities >= 4
            && (restrictiveOrientationActivities * 2 >= totalActivities
                || nonResizeableActivities * 2 >= totalActivities);
    }

    public static boolean shouldApplyPortraitMusicLandscapeCompatOverrides(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        return AppCatalog.PKG_NETEASE_MUSIC.equals(pkg)
            || AppCatalog.PKG_QQ_MUSIC.equals(pkg)
            || "com.kugou.android".equals(pkg)
            || "com.kugou.android.lite".equals(pkg)
            || "cn.kuwo.player".equals(pkg)
            || "com.luna.music".equals(pkg);
    }

    /**
     * Returns {@code true} for video apps and portrait-locked music apps that receive lightweight
     * non-{@code NOSENSOR} PlatformCompat orientation/resize overrides.
     */
    public static boolean shouldApplyLightweightLandscapeCompatOverrides(String pkg) {
        return shouldApplyVideoLandscapeCompatOverrides(pkg)
            || shouldApplyPortraitMusicLandscapeCompatOverrides(pkg)
            || AppCatalog.PKG_WECHAT.equals(pkg);
    }

    public static boolean shouldPreserveBilibiliPlaybackTask(String pkg) {
        return "com.bilibili.app.in".equals(pkg) || "tv.danmaku.bili".equals(pkg);
    }

    /**
     * Returns {@code true} when a hot-migrated Bilibili task's top Activity is a portrait-locked
     * video detail page (e.g. {@code UnitedBizDetailsActivity}) that self-handles orientation and
     * screenSize without recreating its ViewTree when moved from the phone screen to the car display.
     */
    public static boolean isPortraitLockedVideoActivity(String pkg, String topClassName) {
        if (!shouldPreserveBilibiliPlaybackTask(pkg) || topClassName == null || topClassName.isEmpty()) {
            return false;
        }
        return topClassName.endsWith("UnitedBizDetailsActivity")
            || topClassName.endsWith("VideoDetailsActivity")
            || topClassName.endsWith("PlayerActivity");
    }

    /**
     * Returns {@code true} when an existing warm video task still in portrait should be restarted
     * so PlatformCompat orientation overrides (including those prewarmed with {@code --no-kill})
     * take effect on the landscape car display.
     */
    public static boolean shouldRestartWarmPortraitVideoTask(
            String pkg,
            String topClassName,
            boolean isPortrait,
            boolean forceStopPortraitVideo,
            boolean wasPrewarmedWithoutKill) {
        if (!shouldApplyVideoLandscapeCompatOverrides(pkg) || !forceStopPortraitVideo) {
            return false;
        }
        return isPortraitLockedVideoActivity(pkg, topClassName)
            || (isPortrait && wasPrewarmedWithoutKill);
    }

    /**
     * Compacts shell output from {@code cmd activity compat enable} into a single-line diagnostic
     * token (e.g. {@code ok=0/9 err=SecurityException}) for session logs.
     */
    public static String summarizeCompatShellOutput(String rawOutput, int appliedCount, int totalCount) {
        String base = "ok=" + Math.max(0, appliedCount) + "/" + Math.max(0, totalCount);
        if (rawOutput == null || rawOutput.trim().isEmpty()) {
            return base;
        }
        String single = rawOutput.replace('\r', ' ').replace('\n', ' ').trim();
        while (single.contains("  ")) {
            single = single.replace("  ", " ");
        }
        if (single.length() > 140) {
            single = single.substring(0, 140) + "...";
        }
        return base + " msg=" + single;
    }

    /** Resolves which voice assistant target handles steering-wheel voice button presses. */
    public static String resolveVoiceAssistRoute(
            int engineMode,
            boolean amapPhoneInstalled,
            boolean amapAutoInstalled) {
        if (engineMode == RtspRunState.VOICE_ENGINE_AMAP) {
            if (amapAutoInstalled) return "amap_auto";
            if (amapPhoneInstalled) return "amap_phone";
        }
        return "system";
    }
}
