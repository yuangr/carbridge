// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.security.SecureRandom;

/**
 * Pure-Java IPC access-control and input-validation policy shared across
 * {@code CarDisplayDaemon}, {@code ShizukuBridgeProvider}, and {@code CarDisplayController}.
 * Zero {@code android.*} dependencies.
 */
public final class IpcSecurityPolicy {

    public static final String APP_PACKAGE = "dev.carbridge.probe";
    public static final int UID_ROOT = 0;
    public static final int UID_SHELL = 2000;
    public static final String ARG_TOKEN_PREFIX = "--token=";
    public static final long TOKEN_TTL_MS = 30_000L;
    private static final int MAX_IDENTIFIER_LEN = 256;
    private static final SecureRandom RNG = new SecureRandom();
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private IpcSecurityPolicy() {}

    /**
     * Authorizes Binder callers invoking {@code CarDisplayDaemon}.
     * Only root (0), ADB/Shizuku shell (2000), or the verified CarBridge app UID may transact.
     */
    public static boolean isAllowedDaemonCallerUid(int callingUid, int expectedAppUid) {
        if (callingUid == UID_ROOT || callingUid == UID_SHELL) {
            return true;
        }
        return expectedAppUid > 0 && callingUid == expectedAppUid;
    }

    /**
     * Authorizes {@code ContentProvider.call()} invocations on {@code ShizukuBridgeProvider}.
     * <ul>
     *   <li>{@code sendBinder}: root, shell, self, or installed Shizuku Manager UID.</li>
     *   <li>{@code registerDisplayDaemon}: root, shell, or self only.</li>
     * </ul>
     */
    public static boolean isAllowedProviderCallerUid(
            int callingUid,
            int selfUid,
            int shizukuUid,
            boolean isSendBinder) {
        if (callingUid == UID_ROOT || callingUid == UID_SHELL) {
            return true;
        }
        if (selfUid > 0 && callingUid == selfUid) {
            return true;
        }
        return isSendBinder && shizukuUid > 0 && callingUid == shizukuUid;
    }

    /** Generates a 128-bit lowercase hex one-time registration token for daemon spawns. */
    public static String generateOneTimeToken() {
        byte[] bytes = new byte[16];
        RNG.nextBytes(bytes);
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = HEX[v >>> 4];
            out[i * 2 + 1] = HEX[v & 0x0F];
        }
        return new String(out);
    }

    /** Extracts an optional {@code --token=<hex>} argument from daemon CLI args. */
    public static String extractTokenArg(String[] args) {
        if (args == null) return null;
        for (String a : args) {
            if (a != null && a.startsWith(ARG_TOKEN_PREFIX)) {
                String tok = a.substring(ARG_TOKEN_PREFIX.length()).trim();
                if (isWellFormedToken(tok)) {
                    return tok;
                }
            }
        }
        return null;
    }

    public static boolean isWellFormedToken(String token) {
        if (token == null || token.length() < 16 || token.length() > 128) {
            return false;
        }
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            boolean hex = (c >= '0' && c <= '9')
                || (c >= 'a' && c <= 'f')
                || (c >= 'A' && c <= 'F');
            if (!hex) return false;
        }
        return true;
    }

    /**
     * Validates a daemon registration token in constant time.
     * When {@code tokenRequired} is false (e.g. manual {@code adb shell app_process} start with
     * no pending in-app spawn), registration still relies on UID 0/2000 verification.
     */
    public static boolean isValidRegistrationToken(
            String expectedToken,
            String providedToken,
            boolean tokenRequired) {
        if (expectedToken == null || expectedToken.isEmpty()) {
            return !tokenRequired;
        }
        if (providedToken == null || providedToken.length() != expectedToken.length()) {
            return false;
        }
        int diff = 0;
        for (int i = 0; i < expectedToken.length(); i++) {
            diff |= (expectedToken.charAt(i) ^ providedToken.charAt(i));
        }
        return diff == 0;
    }

    /** Outcome of validating an in-app daemon registration token with explicit TTL enforcement. */
    public enum TokenValidationOutcome {
        ALLOW_MANUAL_NO_TOKEN,
        VALID_MATCH,
        REJECT_EXPIRED,
        REJECT_MISMATCH
    }

    /**
     * Distinguishes manual ADB launches (no token issued) from expired or mismatched in-app tokens
     * so an expired spawn token never silently falls back to bypassing token validation.
     */
    public static TokenValidationOutcome evaluateRegistrationTokenWithTtl(
            String expectedToken,
            String providedToken,
            long nowMs,
            long expiryMs) {
        if (expectedToken == null || expectedToken.isEmpty()) {
            return TokenValidationOutcome.ALLOW_MANUAL_NO_TOKEN;
        }
        if (expiryMs > 0L && nowMs > expiryMs) {
            return TokenValidationOutcome.REJECT_EXPIRED;
        }
        return isValidRegistrationToken(expectedToken, providedToken, true)
            ? TokenValidationOutcome.VALID_MATCH
            : TokenValidationOutcome.REJECT_MISMATCH;
    }

    /** Returns {@code true} only for local loopback hosts permitted for built-in Wireless ADB TLS. */
    public static boolean isLoopbackAdbHost(String host) {
        if (host == null) return false;
        String h = stripIpv6Scope(host);
        return "127.0.0.1".equals(h)
            || "localhost".equalsIgnoreCase(h)
            || "::1".equals(h)
            || "0:0:0:0:0:0:0:1".equals(h);
    }

    /**
     * Returns {@code true} when {@code host} is either loopback or matches one of this device's
     * local network interface addresses (after stripping any IPv6 {@code %scope} suffix).
     */
    public static boolean isLocalDeviceAdbHost(String host, java.util.Collection<String> localInterfaceHosts) {
        String normalized = stripIpv6Scope(host);
        if (normalized.isEmpty()) {
            return false;
        }
        if (isLoopbackAdbHost(normalized)) {
            return true;
        }
        if (localInterfaceHosts == null || localInterfaceHosts.isEmpty()) {
            return false;
        }
        for (String candidate : localInterfaceHosts) {
            String local = stripIpv6Scope(candidate);
            if (!local.isEmpty() && local.equalsIgnoreCase(normalized)) {
                return true;
            }
        }
        return false;
    }

    private static String stripIpv6Scope(String host) {
        if (host == null) return "";
        String trimmed = host.trim();
        int pct = trimmed.indexOf('%');
        return pct >= 0 ? trimmed.substring(0, pct).trim() : trimmed;
    }

    /** Validates allowlisted navigation voice deep-link URIs before daemon-side launch. */
    public static boolean isSafeNavigationVoiceUri(String uri) {
        if (uri == null || uri.length() < 10 || uri.length() > 256) {
            return false;
        }
        boolean allowedScheme = uri.startsWith("amapuri://")
            || uri.startsWith("androidamap://")
            || uri.startsWith("amapauto://");
        if (!allowedScheme) {
            return false;
        }
        for (int i = 0; i < uri.length(); i++) {
            char c = uri.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9')
                || c == ':' || c == '/' || c == '?' || c == '&'
                || c == '=' || c == '_' || c == '-' || c == '.';
            if (!ok) return false;
        }
        return true;
    }

    /** Validates an Android package name (at least one dot, safe ASCII identifier chars only). */
    public static boolean isSafePackageName(String pkg) {
        if (pkg == null || pkg.length() < 3 || pkg.length() > MAX_IDENTIFIER_LEN) {
            return false;
        }
        if (pkg.charAt(0) == '.' || pkg.charAt(pkg.length() - 1) == '.' || pkg.indexOf('.') < 0) {
            return false;
        }
        for (int i = 0; i < pkg.length(); i++) {
            char c = pkg.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9')
                || c == '.' || c == '_';
            if (!ok) return false;
            if (c == '.' && i > 0 && pkg.charAt(i - 1) == '.') return false;
        }
        return true;
    }

    /** Validates an optional Activity class name (may start with '.', or contain '$' inner class). */
    public static boolean isSafeClassName(String cls) {
        if (cls == null || cls.isEmpty()) {
            return true;
        }
        if (cls.length() > MAX_IDENTIFIER_LEN || cls.charAt(cls.length() - 1) == '.') {
            return false;
        }
        for (int i = 0; i < cls.length(); i++) {
            char c = cls.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9')
                || c == '.' || c == '_' || c == '$';
            if (!ok) return false;
            if (c == '.' && i > 0 && cls.charAt(i - 1) == '.') return false;
        }
        return true;
    }

    /** Validates {@code TX_LAUNCH_ACTIVITY} target package and optional Activity class name. */
    public static boolean isSafeActivityTarget(String pkg, String cls) {
        return isSafePackageName(pkg) && isSafeClassName(cls);
    }

    /** Restricts {@code TX_SELF_UPGRADE} strictly to CarBridge's own package name. */
    public static boolean isSafeUpgradePackage(String appPackage) {
        return APP_PACKAGE.equals(appPackage);
    }
}
