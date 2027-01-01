// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Pure-Java connection self-check &amp; troubleshooting rule engine (zero {@code android.*}
 * dependencies). Evaluates runtime permissions, engine health, audio/cluster toggles, and the
 * latest {@link SessionHealthSummary} into actionable consumer guidance plus a sanitized Markdown
 * snippet suitable for GitHub issues.
 */
public final class SelfCheckDiagnostics {

    public enum Severity {
        OK,
        WARN,
        ACTION_REQUIRED
    }

    public enum ActionKind {
        NONE,
        OPEN_VEHICLES,
        OPEN_ENV_PREP,
        OPEN_BATTERY,
        OPEN_NOTIFICATIONS,
        OPEN_MEDIA_LISTENER,
        OPEN_ACCESSIBILITY,
        OPEN_AUDIO_SETTINGS,
        EXPORT_LOG
    }

    public static final class Snapshot {
        public final String appVersion;
        public final int sdkInt;
        public final String headunitProfileLabel;
        public final boolean virtualDisplayMode;
        public final boolean bluetoothPermGranted;
        public final boolean hasSelectedCar;
        public final String selectedCarLabel;
        public final boolean daemonConnected;
        public final boolean daemonProtocolOutdated;
        public final boolean notificationsEnabled;
        public final boolean batteryOptimizationIgnored;
        public final boolean accessibilityEnabled;
        public final boolean mediaListenerEnabled;
        public final boolean clusterMapEnabled;
        public final boolean independentNavAudio;
        public final String lastHealthSummaryRaw;

        public Snapshot(
                String appVersion,
                int sdkInt,
                String headunitProfileLabel,
                boolean virtualDisplayMode,
                boolean bluetoothPermGranted,
                boolean hasSelectedCar,
                String selectedCarLabel,
                boolean daemonConnected,
                boolean daemonProtocolOutdated,
                boolean notificationsEnabled,
                boolean batteryOptimizationIgnored,
                boolean accessibilityEnabled,
                boolean mediaListenerEnabled,
                boolean clusterMapEnabled,
                boolean independentNavAudio,
                String lastHealthSummaryRaw) {
            this.appVersion = appVersion == null ? "" : appVersion.trim();
            this.sdkInt = sdkInt;
            this.headunitProfileLabel = headunitProfileLabel == null ? "" : headunitProfileLabel.trim();
            this.virtualDisplayMode = virtualDisplayMode;
            this.bluetoothPermGranted = bluetoothPermGranted;
            this.hasSelectedCar = hasSelectedCar;
            this.selectedCarLabel = selectedCarLabel == null ? "" : selectedCarLabel.trim();
            this.daemonConnected = daemonConnected;
            this.daemonProtocolOutdated = daemonProtocolOutdated;
            this.notificationsEnabled = notificationsEnabled;
            this.batteryOptimizationIgnored = batteryOptimizationIgnored;
            this.accessibilityEnabled = accessibilityEnabled;
            this.mediaListenerEnabled = mediaListenerEnabled;
            this.clusterMapEnabled = clusterMapEnabled;
            this.independentNavAudio = independentNavAudio;
            this.lastHealthSummaryRaw = lastHealthSummaryRaw == null ? "" : lastHealthSummaryRaw.trim();
        }
    }

    public static final class CheckItem {
        public final String id;
        public final String title;
        public final String detail;
        public final Severity severity;
        public final String actionLabel;
        public final ActionKind actionKind;

        public CheckItem(
                String id,
                String title,
                String detail,
                Severity severity,
                String actionLabel,
                ActionKind actionKind) {
            this.id = id;
            this.title = title;
            this.detail = detail;
            this.severity = severity;
            this.actionLabel = actionLabel == null ? "" : actionLabel;
            this.actionKind = actionKind == null ? ActionKind.NONE : actionKind;
        }
    }

    public static final class Report {
        public final int passCount;
        public final int warnCount;
        public final int failCount;
        public final String overallTitle;
        public final String overallSubtitle;
        public final List<CheckItem> items;
        public final String sanitizedIssueText;

        public Report(
                int passCount,
                int warnCount,
                int failCount,
                String overallTitle,
                String overallSubtitle,
                List<CheckItem> items,
                String sanitizedIssueText) {
            this.passCount = passCount;
            this.warnCount = warnCount;
            this.failCount = failCount;
            this.overallTitle = overallTitle;
            this.overallSubtitle = overallSubtitle;
            this.items = Collections.unmodifiableList(new ArrayList<>(items));
            this.sanitizedIssueText = sanitizedIssueText;
        }
    }

    private SelfCheckDiagnostics() {}

    public static Report evaluate(Snapshot s) {
        if (s == null) {
            throw new IllegalArgumentException("Snapshot must not be null");
        }
        List<CheckItem> items = new ArrayList<>();

        // 1. Bluetooth permission & paired vehicle
        if (!s.bluetoothPermGranted) {
            items.add(new CheckItem(
                "bluetooth_car",
                "蓝牙权限与车机配对",
                "尚未授予蓝牙权限，无法探测或自动连接车机。",
                Severity.ACTION_REQUIRED,
                "去授权",
                ActionKind.OPEN_ENV_PREP));
        } else if (!s.hasSelectedCar) {
            items.add(new CheckItem(
                "bluetooth_car",
                "蓝牙权限与车机配对",
                "蓝牙已授权，但还未选择默认连接的车辆。",
                Severity.ACTION_REQUIRED,
                "选车机",
                ActionKind.OPEN_VEHICLES));
        } else {
            String safeCar = s.selectedCarLabel.isEmpty() ? "默认车辆已就绪" : ("已选：" + sanitizeCarLabel(s.selectedCarLabel));
            items.add(new CheckItem(
                "bluetooth_car",
                "蓝牙权限与车机配对",
                safeCar,
                Severity.OK,
                "",
                ActionKind.NONE));
        }

        // 2. VirtualDisplay engine health
        if (s.virtualDisplayMode) {
            if (!s.daemonConnected) {
                items.add(new CheckItem(
                    "display_engine",
                    "独立车机屏服务",
                    "独立车机屏引擎未激活，连接后将无法显示双屏与应用独立窗口。",
                    Severity.ACTION_REQUIRED,
                    "去开启",
                    ActionKind.OPEN_ENV_PREP));
            } else if (s.daemonProtocolOutdated) {
                items.add(new CheckItem(
                    "display_engine",
                    "独立车机屏服务",
                    "后台引擎版本过旧，请升级后再连接车机以避免异常。",
                    Severity.ACTION_REQUIRED,
                    "去升级",
                    ActionKind.OPEN_ENV_PREP));
            } else {
                items.add(new CheckItem(
                    "display_engine",
                    "独立车机屏服务",
                    "引擎在线且协议版本匹配。",
                    Severity.OK,
                    "",
                    ActionKind.NONE));
            }
        } else {
            items.add(new CheckItem(
                "display_engine",
                "投屏模式",
                "当前为直接投屏模式（免无线调试），如需双屏可随时切换独立车机屏。",
                Severity.OK,
                "",
                ActionKind.NONE));
        }

        // 3. Background keepalive (battery + notifications)
        if (!s.batteryOptimizationIgnored) {
            items.add(new CheckItem(
                "background_keepalive",
                "后台保活与通知",
                "电池优化未设为「不受限制」，锁屏行驶时可能被系统中断。",
                Severity.WARN,
                "去设置",
                ActionKind.OPEN_BATTERY));
        } else if (!s.notificationsEnabled) {
            items.add(new CheckItem(
                "background_keepalive",
                "后台保活与通知",
                "未开启通知权限，前台保活状态与来电提醒可能无法正常显示。",
                Severity.WARN,
                "去开启",
                ActionKind.OPEN_NOTIFICATIONS));
        } else {
            items.add(new CheckItem(
                "background_keepalive",
                "后台保活与通知",
                "电池无限制与通知权限均已就绪。",
                Severity.OK,
                "",
                ActionKind.NONE));
        }

        // 4. Media notification listener & accessibility keepalive
        if (!s.mediaListenerEnabled) {
            items.add(new CheckItem(
                "media_and_control",
                "媒体信息与旋钮控制",
                "尚未开启媒体通知读取，车机侧可能无法显示歌名、歌词或控制播停。",
                Severity.WARN,
                "去开启",
                ActionKind.OPEN_MEDIA_LISTENER));
        } else if (s.virtualDisplayMode && !s.accessibilityEnabled) {
            items.add(new CheckItem(
                "media_and_control",
                "媒体信息与旋钮控制",
                "建议开启无障碍保活服务，以提升旋钮操控与息屏恢复稳定性。",
                Severity.WARN,
                "去开启",
                ActionKind.OPEN_ACCESSIBILITY));
        } else {
            items.add(new CheckItem(
                "media_and_control",
                "媒体信息与旋钮控制",
                "媒体卡片读取与控制服务已就绪。",
                Severity.OK,
                "",
                ActionKind.NONE));
        }

        // 5. Audio & cluster config summary
        String clusterState = s.clusterMapEnabled ? "已开启" : "已关闭";
        String navAudioState = s.independentNavAudio ? "独立导航通道 (type=101)" : "随主音量统一控制";
        items.add(new CheckItem(
            "audio_and_cluster",
            "音频与仪表盘配置",
            "仪表盘投屏：" + clusterState + " · 导航音频：" + navAudioState + " · 通话优先原车 HFP。",
            Severity.OK,
            "音频设置",
            ActionKind.OPEN_AUDIO_SETTINGS));

        // 6. Latest session health summary (when present)
        SessionHealthSummary.CardDisplay lastCard = SessionHealthSummary.parseForHomeCard(s.lastHealthSummaryRaw);
        if (lastCard != null) {
            if (lastCard.healthy) {
                items.add(new CheckItem(
                    "last_session",
                    lastCard.headline,
                    lastCard.plainSummary,
                    Severity.OK,
                    "",
                    ActionKind.NONE));
            } else if (!lastCard.degraded) {
                items.add(new CheckItem(
                    "last_session",
                    lastCard.headline,
                    lastCard.plainSummary,
                    Severity.WARN,
                    "导出日志",
                    ActionKind.EXPORT_LOG));
            } else {
                items.add(new CheckItem(
                    "last_session",
                    lastCard.headline,
                    lastCard.plainSummary,
                    Severity.ACTION_REQUIRED,
                    "导出日志",
                    ActionKind.EXPORT_LOG));
            }
        }

        int passCount = 0;
        int warnCount = 0;
        int failCount = 0;
        for (CheckItem item : items) {
            switch (item.severity) {
                case OK:
                    passCount++;
                    break;
                case WARN:
                    warnCount++;
                    break;
                case ACTION_REQUIRED:
                    failCount++;
                    break;
            }
        }

        String overallTitle;
        String overallSubtitle;
        if (failCount > 0) {
            overallTitle = "发现 " + failCount + " 项必选配置未完成";
            overallSubtitle = "按下方提示逐项处理后，再连接车机即可。";
        } else if (warnCount > 0) {
            overallTitle = "基础可用 · 有 " + warnCount + " 项体验建议";
            overallSubtitle = "已可正常连接车机，补齐建议项会更稳定。";
        } else {
            overallTitle = "连接环境全部就绪";
            overallSubtitle = "权限、服务与最近会话均未发现异常。";
        }

        String sanitizedIssueText = buildSanitizedIssueText(s, items, passCount, warnCount, failCount);
        return new Report(passCount, warnCount, failCount, overallTitle, overallSubtitle, items, sanitizedIssueText);
    }

    private static String buildSanitizedIssueText(
            Snapshot s, List<CheckItem> items, int passCount, int warnCount, int failCount) {
        StringBuilder sb = new StringBuilder();
        sb.append("### CarBridge 连接体检摘要（已脱敏）\n");
        sb.append("- App Version: ").append(s.appVersion.isEmpty() ? "unknown" : s.appVersion).append('\n');
        sb.append("- Android SDK: ").append(s.sdkInt).append('\n');
        sb.append("- Projection Mode: ").append(s.virtualDisplayMode ? "virtual_display" : "direct_mirror").append('\n');
        sb.append("- Headunit Profile: ")
            .append(s.headunitProfileLabel.isEmpty() ? "auto" : stripMacLikeTokens(s.headunitProfileLabel))
            .append('\n');
        sb.append("- Summary: ok=").append(passCount)
            .append(" warn=").append(warnCount)
            .append(" action=").append(failCount)
            .append('\n');
        for (CheckItem item : items) {
            String tag = item.severity == Severity.OK
                ? "[OK]"
                : (item.severity == Severity.WARN ? "[WARN]" : "[ACTION]");
            String detail = "bluetooth_car".equals(item.id)
                ? stripMacLikeTokens(item.detail)
                : item.detail;
            sb.append("- ").append(tag).append(' ').append(item.title).append(": ").append(detail).append('\n');
        }
        if (!s.lastHealthSummaryRaw.isEmpty()) {
            sb.append("- Last Health: `").append(s.lastHealthSummaryRaw).append("`\n");
        }
        return sb.toString();
    }

    private static String sanitizeCarLabel(String label) {
        return stripMacLikeTokens(label);
    }

    private static String stripMacLikeTokens(String text) {
        if (text == null || text.isEmpty()) return "";
        return text.replaceAll("(?i)\\b[0-9a-f]{2}(:[0-9a-f]{2}){5}\\b", "[MAC]");
    }
}
