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
}
