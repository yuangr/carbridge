// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

/**
 * Pure-domain readiness & onboarding evaluator for the CarBridge consumer UI.
 * Computes the 4 health pills (Bluetooth, Display Engine, Notifications, Battery Whitelist),
 * 3-step Shizuku progression stage, next recommended action, and Hero card headline.
 */
public final class OnboardingEvaluator {

    public enum ConnectionPhase {
        IDLE,
        CONNECTING_BT,
        WAITING_CAR_CONFIRM,
        CONNECTING_WIFI,
        STREAMING
    }

    public enum ShizukuStage {
        DISABLED_BY_USER,
        READY,
        NEEDS_SPAWN,
        NEEDS_PERMISSION,
        NEEDS_START_WIFI_REQUIRED,
        NEEDS_START,
        NOT_INSTALLED
    }

    public enum NextAction {
        GRANT_BT_PERMISSION,
        ENABLE_BT,
        PAIR_CAR,
        INSTALL_SHIZUKU,
        CONNECT_WIFI_FOR_SHIZUKU,
        START_SHIZUKU,
        GRANT_SHIZUKU_PERMISSION,
        SPAWN_DAEMON,
        GRANT_NOTIFICATIONS,
        DISABLE_BATTERY_OPTIMIZATION,
        READY_TO_CONNECT
    }

    public static final class HealthInput {
        public final boolean btPermissionGranted;
        public final boolean btEnabled;
        public final boolean hasPairedCar;
        public final boolean shizukuInstalled;
        public final boolean shizukuRunning;
        public final boolean shizukuPermissionGranted;
        public final boolean daemonConnected;
        public final boolean virtualDisplayEnabled;
        public final boolean notificationGranted;
        public final boolean batteryUnrestricted;
        public final boolean wifiConnected;

        public HealthInput(
                boolean btPermissionGranted,
                boolean btEnabled,
                boolean hasPairedCar,
                boolean shizukuInstalled,
                boolean shizukuRunning,
                boolean shizukuPermissionGranted,
                boolean daemonConnected,
                boolean virtualDisplayEnabled,
                boolean notificationGranted,
                boolean batteryUnrestricted,
                boolean wifiConnected) {
            this.btPermissionGranted = btPermissionGranted;
            this.btEnabled = btEnabled;
            this.hasPairedCar = hasPairedCar;
            this.shizukuInstalled = shizukuInstalled;
            this.shizukuRunning = shizukuRunning;
            this.shizukuPermissionGranted = shizukuPermissionGranted;
            this.daemonConnected = daemonConnected;
            this.virtualDisplayEnabled = virtualDisplayEnabled;
            this.notificationGranted = notificationGranted;
            this.batteryUnrestricted = batteryUnrestricted;
            this.wifiConnected = wifiConnected;
        }
    }

    public static final class ReadinessReport {
        public final ShizukuStage shizukuStage;
        public final NextAction nextAction;
        public final boolean btReady;
        public final boolean displayEngineReady;
        public final boolean notificationReady;
        public final boolean batteryReady;
        public final int readyPillCount;

        public ReadinessReport(
                ShizukuStage shizukuStage,
                NextAction nextAction,
                boolean btReady,
                boolean displayEngineReady,
                boolean notificationReady,
                boolean batteryReady,
                int readyPillCount) {
            this.shizukuStage = shizukuStage;
            this.nextAction = nextAction;
            this.btReady = btReady;
            this.displayEngineReady = displayEngineReady;
            this.notificationReady = notificationReady;
            this.batteryReady = batteryReady;
            this.readyPillCount = readyPillCount;
        }
    }

    private OnboardingEvaluator() {}

    public static ReadinessReport evaluate(HealthInput in) {
        if (in == null) {
            return new ReadinessReport(
                ShizukuStage.NOT_INSTALLED,
                NextAction.GRANT_BT_PERMISSION,
                false, false, false, false, 0);
        }

        boolean btReady = in.btPermissionGranted && in.btEnabled && in.hasPairedCar;
        ShizukuStage shizukuStage = resolveShizukuStage(in);
        boolean displayEngineReady = !in.virtualDisplayEnabled || in.daemonConnected;
        boolean notificationReady = in.notificationGranted;
        boolean batteryReady = in.batteryUnrestricted;

        int pills = 0;
        if (btReady) pills++;
        if (displayEngineReady) pills++;
        if (notificationReady) pills++;
        if (batteryReady) pills++;

        NextAction nextAction = resolveNextAction(in, shizukuStage);
        return new ReadinessReport(
            shizukuStage, nextAction, btReady, displayEngineReady,
            notificationReady, batteryReady, pills);
    }

    private static ShizukuStage resolveShizukuStage(HealthInput in) {
        if (!in.virtualDisplayEnabled) {
            return ShizukuStage.DISABLED_BY_USER;
        }
        if (in.daemonConnected) {
            return ShizukuStage.READY;
        }
        if (in.shizukuRunning && in.shizukuPermissionGranted) {
            return ShizukuStage.NEEDS_SPAWN;
        }
        if (in.shizukuRunning) {
            return ShizukuStage.NEEDS_PERMISSION;
        }
        if (!in.shizukuInstalled) {
            return ShizukuStage.NOT_INSTALLED;
        }
        if (!in.wifiConnected) {
            return ShizukuStage.NEEDS_START_WIFI_REQUIRED;
        }
        return ShizukuStage.NEEDS_START;
    }

    private static NextAction resolveNextAction(HealthInput in, ShizukuStage stage) {
        if (!in.btPermissionGranted) {
            return NextAction.GRANT_BT_PERMISSION;
        }
        if (!in.btEnabled) {
            return NextAction.ENABLE_BT;
        }
        if (!in.hasPairedCar) {
            return NextAction.PAIR_CAR;
        }
        if (in.virtualDisplayEnabled) {
            switch (stage) {
                case NOT_INSTALLED:
                    return NextAction.INSTALL_SHIZUKU;
                case NEEDS_START_WIFI_REQUIRED:
                    return NextAction.CONNECT_WIFI_FOR_SHIZUKU;
                case NEEDS_START:
                    return NextAction.START_SHIZUKU;
                case NEEDS_PERMISSION:
                    return NextAction.GRANT_SHIZUKU_PERMISSION;
                case NEEDS_SPAWN:
                    return NextAction.SPAWN_DAEMON;
                default:
                    break;
            }
        }
        if (!in.notificationGranted) {
            return NextAction.GRANT_NOTIFICATIONS;
        }
        if (!in.batteryUnrestricted) {
            return NextAction.DISABLE_BATTERY_OPTIMIZATION;
        }
        return NextAction.READY_TO_CONNECT;
    }

    public static final class SetupChecklist {
        public final boolean notifOk;
        public final boolean batteryOk;
        public final boolean accessibilityOk;
        public final boolean mediaAccessOk;
        public final boolean engineOk;
        public final boolean btCarOk;
        public final int readyCount;
        public final int totalCount;
        public final int nextStepNumber;
        public final String nextStepHint;

        public SetupChecklist(
                boolean notifOk,
                boolean batteryOk,
                boolean accessibilityOk,
                boolean mediaAccessOk,
                boolean engineOk,
                boolean btCarOk,
                int readyCount,
                int totalCount,
                int nextStepNumber,
                String nextStepHint) {
            this.notifOk = notifOk;
            this.batteryOk = batteryOk;
            this.accessibilityOk = accessibilityOk;
            this.mediaAccessOk = mediaAccessOk;
            this.engineOk = engineOk;
            this.btCarOk = btCarOk;
            this.readyCount = readyCount;
            this.totalCount = totalCount;
            this.nextStepNumber = nextStepNumber;
            this.nextStepHint = nextStepHint;
        }
    }

    /**
     * Evaluates the ordered 6-step user setup checklist:
     * 1. Notifications -> 2. Battery Whitelist -> 3. Accessibility (before VirtualDisplay pairing)
     * -> 4. Media Notification Listener -> 5. VirtualDisplay Engine -> 6. Paired Bluetooth Car.
     */
    public static SetupChecklist evaluateSetupChecklist(
            boolean notifOk,
            boolean batteryOk,
            boolean accessibilityOk,
            boolean mediaAccessOk,
            boolean engineOk,
            boolean btCarOk) {
        int ready = 0;
        if (notifOk) ready++;
        if (batteryOk) ready++;
        if (accessibilityOk) ready++;
        if (mediaAccessOk) ready++;
        if (engineOk) ready++;
        if (btCarOk) ready++;

        int nextStep = 0;
        String hint = "全部 6 项准备就绪，上车点下方「一键连接 CarPlay」即可";
        if (!notifOk) {
            nextStep = 1;
            hint = "第 1 步：请先点击「1. 状态栏通知」开启通知权限";
        } else if (!batteryOk) {
            nextStep = 2;
            hint = "第 2 步：请点击「2. 后台防杀」将电池设为不受限制";
        } else if (!accessibilityOk) {
            nextStep = 3;
            hint = "第 3 步：请先点击「3. 无障碍服务」开启自动读配对码（必须在配对虚拟屏前开启）";
        } else if (!mediaAccessOk) {
            nextStep = 4;
            hint = "第 4 步：请点击「4. 媒体通知读取」开启歌名、切歌与导航采样同步";
        } else if (!engineOk) {
            nextStep = 5;
            hint = "第 5 步：请点击「5. 虚拟屏引擎」完成一次无线调试配对或唤醒";
        } else if (!btCarOk) {
            nextStep = 6;
            hint = "第 6 步：请点击「6. 蓝牙车机」配对或选择你的宝马车机";
        }
        return new SetupChecklist(
            notifOk, batteryOk, accessibilityOk, mediaAccessOk, engineOk, btCarOk,
            ready, 6, nextStep, hint);
    }

    public static String resolveHeroHeadline(
            ConnectionPhase phase,
            boolean daemonConnected,
            boolean virtualDisplayEnabled,
            boolean physicalScreenOff) {
        ConnectionPhase p = phase != null ? phase : ConnectionPhase.IDLE;
        switch (p) {
            case CONNECTING_BT:
                return "正在唤醒车载蓝牙 CarPlay";
            case WAITING_CAR_CONFIRM:
                return "等待宝马车机确认 CarPlay";
            case CONNECTING_WIFI:
                return "正在建立车载 Wi-Fi 音视频通道";
            case STREAMING:
                if (physicalScreenOff && daemonConnected) {
                    return "手机已熄屏 · 车机虚拟屏运行中";
                }
                if (daemonConnected) {
                    return "已连接宝马 CarPlay · 独立虚拟屏";
                }
                return "已连接宝马 CarPlay · 画面投射中";
            case IDLE:
            default:
                if (!virtualDisplayEnabled) {
                    return "准备就绪 · 整机屏幕镜像模式";
                }
                if (daemonConnected) {
                    return "准备就绪 · 独立车机虚拟屏";
                }
                return "准备就绪 · 镜像回退（引擎未启）";
        }
    }

    public enum ProjectionMode {
        VIRTUAL_DISPLAY,
        PURE_MIRROR
    }

    public static final class ModeEnvReport {
        public final ProjectionMode mode;
        public final int readyCount;
        public final int totalCount;
        public final int nextStepNumber;
        public final String nextStepTitle;
        public final String nextStepSubtitle;
        public final boolean requiresWirelessAdbFirst;
        public final boolean oneClickGrantAvailable;
        public final boolean canSwitchToVirtualDirectly;

        public ModeEnvReport(
                ProjectionMode mode,
                int readyCount,
                int totalCount,
                int nextStepNumber,
                String nextStepTitle,
                String nextStepSubtitle,
                boolean requiresWirelessAdbFirst,
                boolean oneClickGrantAvailable,
                boolean canSwitchToVirtualDirectly) {
            this.mode = mode;
            this.readyCount = readyCount;
            this.totalCount = totalCount;
            this.nextStepNumber = nextStepNumber;
            this.nextStepTitle = nextStepTitle;
            this.nextStepSubtitle = nextStepSubtitle;
            this.requiresWirelessAdbFirst = requiresWirelessAdbFirst;
            this.oneClickGrantAvailable = oneClickGrantAvailable;
            this.canSwitchToVirtualDirectly = canSwitchToVirtualDirectly;
        }
    }

    /**
     * Evaluates mode-aware environment readiness:
     * - Virtual Display: Step 1 MUST be Wi-Fi + Wireless Debugging daemon ready; once ready,
     *   one-click silent grant can complete BT MAC, base permissions, battery, media &amp; accessibility.
     * - Pure Mirroring: Never requires Wireless Debugging; only evaluates base permissions,
     *   recommended battery/accessibility, and paired car. Switching to Virtual Display requires
     *   daemonReady or pops up mandatory wireless debugging authorization.
     */
    public static ModeEnvReport evaluateModeEnvironment(
            boolean virtualDisplayEnabled,
            boolean daemonReady,
            boolean btMacReady,
            boolean basePermReady,
            boolean batteryReady,
            boolean mediaAccessReady,
            boolean accessibilityReady,
            boolean btCarReady) {
        if (virtualDisplayEnabled) {
            int ready = 0;
            if (daemonReady) ready++;
            if (btMacReady) ready++;
            if (basePermReady) ready++;
            if (batteryReady) ready++;
            if (mediaAccessReady) ready++;
            if (accessibilityReady) ready++;

            int total = 6;
            boolean needsWirelessFirst = !daemonReady;
            boolean oneClickAvail = daemonReady && ready < total;
            int nextStep = 0;
            String title = "运行环境已全部就绪";
            String sub = btCarReady
                ? "所有核心授权与蓝牙 MAC 已就绪，上车即可连接"
                : "环境已就绪，请点击下方「目标车机」配对宝马";
            if (!daemonReady) {
                nextStep = 1;
                title = "第 1 步：连接 Wi-Fi 完成无线调试授权";
                sub = "激活虚拟屏引擎后，后续权限与本机蓝牙 MAC 均可一键全自动完成";
            } else if (ready < total) {
                nextStep = 2;
                title = "第 2 步：一键静默授权全部运行环境";
                sub = "1 秒自动补齐防杀、媒体卡片、无障碍并自动识别本机蓝牙 MAC";
            }
            return new ModeEnvReport(
                ProjectionMode.VIRTUAL_DISPLAY,
                ready,
                total,
                nextStep,
                title,
                sub,
                needsWirelessFirst,
                oneClickAvail,
                daemonReady);
        }

        int ready = 0;
        if (basePermReady) ready++;
        if (batteryReady) ready++;
        if (accessibilityReady) ready++;
        if (btCarReady) ready++;

        int total = 4;
        int nextStep = 0;
        String title = "纯投屏运行环境已就绪";
        String sub = "免无线调试，随时可在「投屏方案」中升级独立虚拟屏";
        if (!basePermReady) {
            nextStep = 1;
            title = "第 1 步：授予蓝牙与状态栏通知权限";
            sub = "纯投屏免无线调试，授权基础权限即可连接宝马";
        } else if (!batteryReady) {
            nextStep = 2;
            title = "第 2 步：关闭电池优化（后台防杀）";
            sub = "防止锁屏或后台切换时投屏断开";
        } else if (!accessibilityReady) {
            nextStep = 3;
            title = "第 3 步：开启无障碍触控反控（推荐）";
            sub = "支持车机触摸屏反向操作手机画面";
        } else if (!btCarReady) {
            nextStep = 4;
            title = "第 4 步：配对并选择目标宝马车机";
            sub = "点击「目标车机」开启 CarPlay 蓝牙配对";
        }
        return new ModeEnvReport(
            ProjectionMode.PURE_MIRROR,
            ready,
            total,
            nextStep,
            title,
            sub,
            false,
            false,
            daemonReady);
    }

    /** Next recommended step for the 5-step linear first-run setup UX. */
    public static final class LinearSetupStep {
        public final int stepNumber;
        public final String title;
        public final String subtitle;

        public LinearSetupStep(int stepNumber, String title, String subtitle) {
            this.stepNumber = stepNumber;
            this.title = title;
            this.subtitle = subtitle;
        }
    }

    /**
     * Evaluates the smooth linear onboarding order:
     * 1) Bluetooth + Notifications (in-app dialogs)
     * 2) Accessibility (recommended before wireless pairing for auto code read; skippable)
     * 3) Wi-Fi + Wireless Debugging pairing (or upgrade when daemon is outdated)
     * 4) Auto-grant remaining permissions (WRITE_SECURE, battery, media card, BT MAC)
     * 5) Pair / select target vehicle
     * 0) Ready to connect
     */
    public static LinearSetupStep evaluateLinearSetupStep(
            boolean virtualDisplayEnabled,
            boolean basePermReady,
            boolean accessibilityReady,
            boolean daemonReady,
            boolean daemonOutdated,
            boolean allRemainingReady,
            boolean hasCar) {
        if (!basePermReady) {
            return new LinearSetupStep(
                1,
                "第 1 步：允许蓝牙与通知权限",
                "通知权限用于无线调试填码提示，蓝牙用于发现车机。");
        }
        if (virtualDisplayEnabled && !daemonReady && !accessibilityReady && !daemonOutdated) {
            return new LinearSetupStep(
                2,
                "第 2 步：开启无障碍服务（推荐，自动读配对码）",
                "先开启无障碍，下一步无线调试可自动识别 6 位配对码；也可跳过改为手动输入。");
        }
        if (virtualDisplayEnabled && !daemonReady) {
            return new LinearSetupStep(
                3,
                daemonOutdated ? "第 3 步：一键升级独立车机屏服务" : "第 3 步：连一次 Wi-Fi 完成无线调试配对",
                "只需配对一次，激活后剩余权限将全自动静默完成。");
        }
        if (virtualDisplayEnabled && !allRemainingReady) {
            return new LinearSetupStep(
                4,
                "第 4 步：一键补全自启与后台权限",
                "补齐自启权限、后台防杀、音乐卡片同步与蓝牙识别码。");
        }
        if (!hasCar) {
            return new LinearSetupStep(
                5,
                "第 5 步：配对或选择你的车机",
                "在「我的车机」里选好常用车辆，以后上车一点就通。");
        }
        return new LinearSetupStep(
            0,
            "准备就绪，上车即连",
            "所有权限与车机配置已完成。");
    }
}
