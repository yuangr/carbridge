// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java parser &amp; shell command builder for Wireless ADB pairing and detached daemon spawn.
 * Zero {@code android.*} dependencies so it is fully covered by host-side {@code ProbeTests}.
 */
public final class AdbPairingParser {

    public static final class ParsedPairing {
        public final String code;
        public final String host;
        public final int port;

        public ParsedPairing(String code, String host, int port) {
            this.code = code == null ? "" : code;
            this.host = host == null ? "" : host;
            this.port = port;
        }

        public boolean hasEndpoint() {
            return !host.isEmpty() && port >= 1024 && port <= 65535;
        }
    }

    private static final Pattern SIX_DIGIT_STANDALONE = Pattern.compile("(?<!\\d)(\\d{6})(?!\\d)");
    private static final Pattern SIX_DIGIT_SPACED = Pattern.compile("(?<!\\d)(\\d{3})[\\s\\-](\\d{3})(?!\\d)");
    private static final Pattern IPV4_PORT = Pattern.compile(
        "(?<!\\d)((?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(?:\\.(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}):(\\d{4,5})(?!\\d)");

    private static final String[] PAIRING_CONTEXT_KEYWORDS = new String[] {
        "配对码", "配对设备", "无线调试", "配对", "ip 地址和端口", "ip地址和端口",
        "pairing code", "pair device", "wireless debugging", "ip address & port", "ip address and port"
    };

    private AdbPairingParser() {}

    /**
     * Parses user-submitted pairing input from notification {@code RemoteInput} or manual box.
     * Accepts {@code "123456"}, {@code "123 456"}, {@code "123-456"}, or {@code "ip:port@123456"}.
     * Returns {@code null} if no valid 6-digit pairing code is present.
     */
    public static ParsedPairing parseUserInput(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return null;

        String host = "";
        int port = 0;
        String codePart = trimmed;

        int atIdx = trimmed.indexOf('@');
        if (atIdx > 0 && trimmed.indexOf(':') > 0 && trimmed.indexOf(':') < atIdx) {
            String hp = trimmed.substring(0, atIdx).trim();
            codePart = trimmed.substring(atIdx + 1).trim();
            int colon = hp.lastIndexOf(':');
            if (colon > 0 && colon + 1 < hp.length()) {
                host = hp.substring(0, colon).trim();
                try {
                    int parsedPort = Integer.parseInt(hp.substring(colon + 1).trim());
                    if (parsedPort >= 1024 && parsedPort <= 65535) {
                        port = parsedPort;
                    }
                } catch (NumberFormatException ignored) {}
            }
        }

        String digitsOnly = codePart.replaceAll("[\\s\\-]+", "");
        if (!digitsOnly.matches("\\d{6}")) {
            return null;
        }
        return new ParsedPairing(digitsOnly, host, port);
    }

    /**
     * Extracts a 6-digit Wireless ADB pairing code (and optional {@code IPv4:port}) from text
     * nodes captured from an Android Settings window during an explicitly armed pairing session.
     *
     * <p>Requires explicit Wireless ADB pairing dialog context keywords to avoid false triggers
     * on unrelated settings screens.
     */
    public static ParsedPairing parseFromTextLines(List<String> lines) {
        if (lines == null || lines.isEmpty()) return null;

        boolean hasPairingContext = false;
        String foundCode = "";
        String foundHost = "";
        int foundPort = 0;

        for (String line : lines) {
            if (line == null) continue;
            String s = line.trim();
            if (s.isEmpty()) continue;

            String lower = s.toLowerCase(Locale.ROOT);
            if (!hasPairingContext) {
                for (String kw : PAIRING_CONTEXT_KEYWORDS) {
                    if (lower.contains(kw)) {
                        hasPairingContext = true;
                        break;
                    }
                }
            }

            if (foundHost.isEmpty()) {
                Matcher ipm = IPV4_PORT.matcher(s);
                if (ipm.find()) {
                    try {
                        int p = Integer.parseInt(ipm.group(2));
                        if (p >= 1024 && p <= 65535) {
                            foundHost = ipm.group(1);
                            foundPort = p;
                        }
                    } catch (NumberFormatException ignored) {}
                }
            }

            if (foundCode.isEmpty()) {
                // Skip lines containing IP:port when searching for the 6-digit pairing code
                String scrubbed = IPV4_PORT.matcher(s).replaceAll(" ");
                Matcher m6 = SIX_DIGIT_STANDALONE.matcher(scrubbed);
                if (m6.find()) {
                    foundCode = m6.group(1);
                } else {
                    Matcher ms = SIX_DIGIT_SPACED.matcher(scrubbed);
                    if (ms.find()) {
                        foundCode = ms.group(1) + ms.group(2);
                    }
                }
            }
        }

        if (!hasPairingContext || foundCode.isEmpty()) {
            return null;
        }
        return new ParsedPairing(foundCode, foundHost, foundPort);
    }

    /**
     * Builds a POSIX / Android toybox shell command that:
     * <ol>
     *   <li>Grants {@code WRITE_SECURE_SETTINGS} upfront so reboot auto-recovery works immediately;</li>
     *   <li>Safely terminates any stale prior {@code app_process ... CarDisplayDaemon} instances via
     *       an anchored {@code pgrep -f} loop skipping {@code $$} and {@code $PPID} (never {@code pkill -f},
     *       which on toybox kills the parent {@code /system/bin/sh -c} shell before launch);</li>
     *   <li>Launches {@code CarDisplayDaemon} in a detached session ({@code setsid} with {@code nohup}
     *       fallback + {@code trap '' HUP}) so closing the ADB {@code shell:} pty cannot SIGHUP-kill it;</li>
     *   <li>Waits briefly and echoes any immediate startup output/error from a tmp log for diagnostics.</li>
     * </ol>
     */
    public static String buildDetachedDaemonShellCmd(
            String apkPath, String daemonClass, String authority, String appPackage) {
        String safeApk = sanitizeShellToken(apkPath);
        String safeCls = sanitizeShellToken(daemonClass);
        String safeAuth = sanitizeShellToken(authority);
        String safePkg = sanitizeShellToken(appPackage);
        if (safeApk.isEmpty() || safeCls.isEmpty() || safeAuth.isEmpty()) {
            throw new IllegalArgumentException("Invalid daemon launch parameters");
        }

        StringBuilder sb = new StringBuilder();
        if (!safePkg.isEmpty()) {
            sb.append("pm grant ").append(safePkg)
              .append(" android.permission.WRITE_SECURE_SETTINGS >/dev/null 2>&1 || true; ");
        }
        sb.append("LOG=/data/local/tmp/carbridge_daemon.log; rm -f \"$LOG\"; ");
        String regexCls = safeCls.replace(".", "\\.").replace("+", "\\+");
        sb.append("for p in $(pgrep -f '^(/system/bin/)?app_process.*").append(regexCls)
          .append("' 2>/dev/null); do [ \"$p\" = \"$$\" ] || [ \"$p\" = \"$PPID\" ] || kill \"$p\" >/dev/null 2>&1 || true; done; sleep 0.2; ");
        sb.append("trap '' HUP; ");
        sb.append("if command -v setsid >/dev/null 2>&1; then ");
        sb.append("(setsid /system/bin/app_process -Djava.class.path='").append(safeApk)
          .append("' / ").append(safeCls).append(' ').append(safeAuth)
          .append(" </dev/null >\"$LOG\" 2>&1 &); ");
        sb.append("else ");
        sb.append("(nohup /system/bin/app_process -Djava.class.path='").append(safeApk)
          .append("' / ").append(safeCls).append(' ').append(safeAuth)
          .append(" </dev/null >\"$LOG\" 2>&1 &); ");
        sb.append("fi; ");
        sb.append("sleep 0.5; head -c 260 \"$LOG\" 2>/dev/null || true");
        return sb.toString();
    }

    /**
     * Validates an installed APK path before passing it to {@code CarDisplayDaemon} self-upgrade.
     * Restricts to sanitized {@code /data/app/.../*.apk} paths without {@code ..} traversal.
     */
    public static boolean isValidSelfUpgradeApkPath(String apkPath) {
        String safe = sanitizeShellToken(apkPath);
        if (safe.isEmpty() || !safe.equals(apkPath)) {
            return false;
        }
        if (!safe.startsWith("/data/app/") || !safe.endsWith(".apk")) {
            return false;
        }
        return !safe.contains("..") && !safe.contains("//");
    }

    private static String sanitizeShellToken(String s) {
        if (s == null) return "";
        String t = s.trim();
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9')
                || c == '/' || c == '.' || c == '_' || c == '-' || c == '=' || c == ':'
                || c == '~' || c == '+' || c == ',' || c == '@';
            if (!ok) return "";
        }
        return t;
    }
}
