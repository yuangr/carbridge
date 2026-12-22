// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Pure-domain semantic version comparison, GitHub Releases JSON parsing, and startup
 * auto-check throttling policy. Zero {@code android.*} imports so it runs directly inside
 * {@code ProbeTests} on the JVM.
 */
public final class UpdateCheckerPolicy {

    public static final String AUTHOR_NAME = "yuangr";
    public static final String REPO_OWNER = "yuangr";
    public static final String REPO_NAME = "carbridge";
    public static final String REPO_WEB_URL = buildRepoWebUrl(REPO_OWNER, REPO_NAME);
    public static final String RELEASES_WEB_URL = buildReleasesWebUrl(REPO_OWNER, REPO_NAME);
    public static final String LATEST_RELEASE_API_URL = buildLatestReleaseApiUrl(REPO_OWNER, REPO_NAME);

    public static String buildRepoWebUrl(String owner, String repo) {
        String o = (owner == null || owner.trim().isEmpty()) ? REPO_OWNER : owner.trim();
        String r = (repo == null || repo.trim().isEmpty()) ? REPO_NAME : repo.trim();
        return "https://github.com/" + o + "/" + r;
    }

    public static String buildReleasesWebUrl(String owner, String repo) {
        return buildRepoWebUrl(owner, repo) + "/releases";
    }

    public static String buildLatestReleaseApiUrl(String owner, String repo) {
        String o = (owner == null || owner.trim().isEmpty()) ? REPO_OWNER : owner.trim();
        String r = (repo == null || repo.trim().isEmpty()) ? REPO_NAME : repo.trim();
        return "https://api.github.com/repos/" + o + "/" + r + "/releases/latest";
    }

    /** Minimum interval between automatic cold-start update checks (6 hours). */
    public static final long AUTO_CHECK_COOLDOWN_MS = 6L * 60L * 60L * 1000L;

    public static final class ReleaseInfo {
        public final String tagName;
        public final String version;
        public final String title;
        public final String htmlUrl;
        public final String apkDownloadUrl;
        public final String releaseNotes;
        public final String publishedAt;

        public ReleaseInfo(
                String tagName,
                String version,
                String title,
                String htmlUrl,
                String apkDownloadUrl,
                String releaseNotes,
                String publishedAt) {
            this.tagName = safe(tagName);
            this.version = safe(version);
            this.title = safe(title);
            this.htmlUrl = safe(htmlUrl);
            this.apkDownloadUrl = safe(apkDownloadUrl);
            this.releaseNotes = safe(releaseNotes);
            this.publishedAt = safe(publishedAt);
        }

        /** Prefers direct Release page URL or APK download URL when present. */
        public String preferredDownloadUrl() {
            if (!apkDownloadUrl.isEmpty()) {
                return apkDownloadUrl;
            }
            if (!htmlUrl.isEmpty()) {
                return htmlUrl;
            }
            return RELEASES_WEB_URL;
        }

        public boolean hasDirectApkAsset() {
            return !apkDownloadUrl.isEmpty();
        }
    }

    private UpdateCheckerPolicy() {}

    /** Returns true when {@code host} is an official GitHub / Release asset download host. */
    public static boolean isTrustedDownloadHost(String host) {
        if (host == null) return false;
        String h = host.trim().toLowerCase(Locale.ROOT);
        if (h.isEmpty()) return false;
        return "github.com".equals(h)
            || "api.github.com".equals(h)
            || h.endsWith(".github.com")
            || h.endsWith(".githubusercontent.com");
    }

    /** Strips leading {@code v}/{@code V} and surrounding whitespace. */
    public static String normalizeVersion(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        while (!s.isEmpty() && (s.charAt(0) == 'v' || s.charAt(0) == 'V')) {
            s = s.substring(1).trim();
        }
        return s;
    }

    /**
     * Compares two semantic version strings (e.g. {@code "v0.6.0"} vs {@code "0.5.1"}).
     * Returns positive if {@code a > b}, negative if {@code a < b}, and {@code 0} if equal.
     * Stable releases sort newer than prereleases with the same numeric core (e.g. {@code 0.6.0 > 0.6.0-rc1}).
     */
    public static int compareVersions(String a, String b) {
        String na = normalizeVersion(a);
        String nb = normalizeVersion(b);
        if (na.equals(nb)) return 0;
        if (na.isEmpty()) return -1;
        if (nb.isEmpty()) return 1;

        String coreA = stripSuffix(na);
        String coreB = stripSuffix(nb);
        int[] pa = parseCoreParts(coreA);
        int[] pb = parseCoreParts(coreB);
        int max = Math.max(pa.length, pb.length);
        for (int i = 0; i < max; i++) {
            int va = i < pa.length ? pa[i] : 0;
            int vb = i < pb.length ? pb[i] : 0;
            if (va != vb) {
                return Integer.compare(va, vb);
            }
        }

        boolean preA = hasPrereleaseSuffix(na);
        boolean preB = hasPrereleaseSuffix(nb);
        if (preA != preB) {
            return preA ? -1 : 1;
        }
        return na.compareTo(nb);
    }

    public static boolean isNewerVersion(String remoteVersion, String currentVersion) {
        String normRemote = normalizeVersion(remoteVersion);
        if (normRemote.isEmpty()) return false;
        return compareVersions(normRemote, currentVersion) > 0;
    }

    public static boolean shouldRunAutoCheck(long nowMs, long lastSuccessfulCheckMs, boolean manual) {
        if (manual) return true;
        if (lastSuccessfulCheckMs <= 0L) return true;
        if (nowMs < lastSuccessfulCheckMs) return true;
        return (nowMs - lastSuccessfulCheckMs) >= AUTO_CHECK_COOLDOWN_MS;
    }

    public static boolean shouldPromptUpdate(
            String remoteVersion,
            String currentVersion,
            String dismissedVersion,
            boolean manual) {
        if (!isNewerVersion(remoteVersion, currentVersion)) {
            return false;
        }
        if (manual) {
            return true;
        }
        String normDismissed = normalizeVersion(dismissedVersion);
        if (!normDismissed.isEmpty() && compareVersions(remoteVersion, normDismissed) <= 0) {
            return false;
        }
        return true;
    }

    /**
     * Parses a GitHub {@code /releases/latest} JSON payload without external JSON libraries.
     * Ignores nested keys when reading top-level fields ({@code tag_name}, {@code name},
     * {@code html_url}, {@code body}, {@code published_at}) and extracts the first {@code .apk}
     * {@code browser_download_url} from {@code assets}.
     */
    public static ReleaseInfo parseLatestReleaseJson(String json) {
        if (json == null || json.trim().isEmpty()) {
            return null;
        }
        String tagName = "";
        String name = "";
        String htmlUrl = "";
        String body = "";
        String publishedAt = "";
        String apkUrl = "";
        boolean draft = false;
        boolean prerelease = false;

        int len = json.length();
        int i = skipWs(json, 0);
        if (i >= len || json.charAt(i) != '{') {
            return null;
        }
        int depth = 0;
        boolean inAssetsArray = false;
        int assetsArrayDepth = -1;

        while (i < len) {
            char c = json.charAt(i);
            if (c == '{') {
                depth++;
                i++;
            } else if (c == '}') {
                depth--;
                i++;
            } else if (c == '[') {
                depth++;
                i++;
            } else if (c == ']') {
                if (inAssetsArray && depth == assetsArrayDepth) {
                    inAssetsArray = false;
                    assetsArrayDepth = -1;
                }
                depth--;
                i++;
            } else if (c == '"') {
                int[] next = new int[1];
                String token = readJsonString(json, i, next);
                i = next[0];
                int afterKey = skipWs(json, i);
                if (afterKey < len && json.charAt(afterKey) == ':') {
                    int valStart = skipWs(json, afterKey + 1);
                    if (depth == 1) {
                        if ("assets".equals(token) && valStart < len && json.charAt(valStart) == '[') {
                            inAssetsArray = true;
                            assetsArrayDepth = depth + 1;
                            i = valStart;
                            continue;
                        }
                        if (valStart < len && json.charAt(valStart) == '"') {
                            String val = readJsonString(json, valStart, next);
                            i = next[0];
                            if ("tag_name".equals(token)) {
                                tagName = val;
                            } else if ("name".equals(token)) {
                                name = val;
                            } else if ("html_url".equals(token)) {
                                htmlUrl = val;
                            } else if ("body".equals(token)) {
                                body = val;
                            } else if ("published_at".equals(token)) {
                                publishedAt = val;
                            }
                            continue;
                        } else if (valStart < len && (json.charAt(valStart) == 't' || json.charAt(valStart) == 'f')) {
                            boolean boolVal = json.startsWith("true", valStart);
                            if ("draft".equals(token)) {
                                draft = boolVal;
                            } else if ("prerelease".equals(token)) {
                                prerelease = boolVal;
                            }
                            i = valStart + (boolVal ? 4 : 5);
                            continue;
                        }
                    } else if (inAssetsArray && depth == assetsArrayDepth + 1
                            && "browser_download_url".equals(token)
                            && valStart < len && json.charAt(valStart) == '"') {
                        String val = readJsonString(json, valStart, next);
                        i = next[0];
                        if (apkUrl.isEmpty() && val.toLowerCase(Locale.ROOT).endsWith(".apk")) {
                            apkUrl = val;
                        }
                        continue;
                    }
                    i = valStart;
                }
            } else {
                i++;
            }
        }

        if (draft || prerelease) {
            return null;
        }
        String version = normalizeVersion(tagName);
        if (version.isEmpty()) {
            return null;
        }
        if (htmlUrl.isEmpty()) {
            htmlUrl = RELEASES_WEB_URL + "/tag/" + tagName;
        }
        return new ReleaseInfo(tagName, version, name, htmlUrl, apkUrl, body, publishedAt);
    }

    /**
     * Converts GitHub Release Markdown into concise plain-language lines for the Material 3 update dialog.
     */
    public static String formatReleaseNotesPreview(String markdownBody, int maxLines, int maxChars) {
        if (markdownBody == null || markdownBody.trim().isEmpty()) {
            return "包含体验优化与问题修复，建议更新至最新版本。";
        }
        int lineLimit = Math.max(1, maxLines);
        int charLimit = Math.max(40, maxChars);
        String normalized = markdownBody.replace("\r\n", "\n").replace('\r', '\n');
        String[] rawLines = normalized.split("\n");
        List<String> cleaned = new ArrayList<>();
        int totalChars = 0;
        boolean truncated = false;

        for (String raw : rawLines) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("<!--") || line.startsWith("---") || line.startsWith("===")) continue;
            if (line.startsWith("```")) continue;
            // Strip markdown heading prefixes
            while (line.startsWith("#")) {
                line = line.substring(1).trim();
            }
            if (line.isEmpty()) continue;
            // Convert list bullets
            if (line.startsWith("- ") || line.startsWith("* ")) {
                line = "• " + line.substring(2).trim();
            }
            // Strip bold/code markers
            line = line.replace("**", "").replace("__", "").replace("`", "");
            if (line.isEmpty()) continue;

            if (cleaned.size() >= lineLimit || totalChars + line.length() > charLimit) {
                truncated = true;
                break;
            }
            cleaned.add(line);
            totalChars += line.length() + 1;
        }

        if (cleaned.isEmpty()) {
            return "包含体验优化与问题修复，建议更新至最新版本。";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cleaned.size(); i++) {
            if (i > 0) sb.append('\n');
            sb.append(cleaned.get(i));
        }
        if (truncated) {
            sb.append("\n…更多内容请在下载页查看");
        }
        return sb.toString();
    }

    private static String stripSuffix(String v) {
        int dash = v.indexOf('-');
        int plus = v.indexOf('+');
        int cut = -1;
        if (dash >= 0 && plus >= 0) cut = Math.min(dash, plus);
        else if (dash >= 0) cut = dash;
        else if (plus >= 0) cut = plus;
        return cut >= 0 ? v.substring(0, cut) : v;
    }

    private static boolean hasPrereleaseSuffix(String v) {
        int dash = v.indexOf('-');
        int plus = v.indexOf('+');
        return dash >= 0 && (plus < 0 || dash < plus);
    }

    private static int[] parseCoreParts(String core) {
        if (core == null || core.isEmpty()) return new int[]{0};
        String[] segs = core.split("\\.");
        int[] out = new int[segs.length];
        for (int i = 0; i < segs.length; i++) {
            out[i] = parseLeadingInt(segs[i]);
        }
        return out;
    }

    private static int parseLeadingInt(String s) {
        if (s == null || s.isEmpty()) return 0;
        int val = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') break;
            val = val * 10 + (c - '0');
            if (val > 100_000_000) break;
        }
        return val;
    }

    private static int skipWs(String s, int i) {
        int len = s.length();
        while (i < len) {
            char c = s.charAt(i);
            if (c != ' ' && c != '\t' && c != '\n' && c != '\r') break;
            i++;
        }
        return i;
    }

    private static String readJsonString(String s, int startQuote, int[] nextOut) {
        int len = s.length();
        int i = startQuote + 1;
        StringBuilder sb = new StringBuilder();
        while (i < len) {
            char c = s.charAt(i++);
            if (c == '"') {
                break;
            }
            if (c == '\\' && i < len) {
                char esc = s.charAt(i++);
                switch (esc) {
                    case '"': sb.append('"'); break;
                    case '\\': sb.append('\\'); break;
                    case '/': sb.append('/'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'u':
                        if (i + 4 <= len) {
                            try {
                                int cp = Integer.parseInt(s.substring(i, i + 4), 16);
                                sb.append((char) cp);
                                i += 4;
                            } catch (NumberFormatException ignored) {
                                sb.append("\\u");
                            }
                        }
                        break;
                    default:
                        sb.append(esc);
                        break;
                }
            } else {
                sb.append(c);
            }
        }
        nextOut[0] = i;
        return sb.toString();
    }

    private static String safe(String s) {
        return s == null ? "" : s.trim();
    }
}
