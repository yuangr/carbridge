// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.ui;

import android.app.Activity;
import android.app.Dialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

import dev.carbridge.probe.Version;
import dev.carbridge.probe.data.AppPreferences;
import dev.carbridge.probe.data.GitHubReleaseUpdater;
import dev.carbridge.probe.data.UpdateApkProvider;
import dev.carbridge.probe.domain.UpdateCheckerPolicy;

/**
 * Pure Android SDK Material 3 update prompt dialog supporting both direct in-app APK download
 * + system installer launch (via {@link UpdateApkProvider}) and browser fallback.
 */
public final class UpdateDialogHelper {

    private UpdateDialogHelper() {}

    public static Dialog show(Activity host, UiTheme theme, UpdateCheckerPolicy.ReleaseInfo info) {
        if (host == null || host.isFinishing() || host.isDestroyed() || info == null) {
            return null;
        }

        Dialog dialog = new Dialog(host);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(true);

        LinearLayout card = new LinearLayout(host);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(theme.roundedBg(host, theme.card, Color.TRANSPARENT, 0, 28));
        card.setElevation(UiTheme.dp(host, 8));
        int p = UiTheme.dp(host, 24);
        card.setPadding(p, p, p, UiTheme.dp(host, 20));

        // Top M3 icon tile + Title
        LinearLayout head = new LinearLayout(host);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout iconBox = new LinearLayout(host);
        iconBox.setGravity(Gravity.CENTER);
        iconBox.setBackground(theme.roundedBg(host, theme.primaryContainer, Color.TRANSPARENT, 0, 14));
        ImageView icon = new ImageView(host);
        icon.setImageDrawable(CarBridgeIcons.create(
            host, CarBridgeIcons.Kind.UPDATE, 22, theme.onPrimaryContainer));
        iconBox.addView(icon, new LinearLayout.LayoutParams(UiTheme.dp(host, 22), UiTheme.dp(host, 22)));
        LinearLayout.LayoutParams iLp = new LinearLayout.LayoutParams(UiTheme.dp(host, 44), UiTheme.dp(host, 44));
        iLp.rightMargin = UiTheme.dp(host, 14);
        head.addView(iconBox, iLp);

        LinearLayout titleCol = new LinearLayout(host);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        titleCol.addView(theme.label(host, "发现新版本", 20, theme.textPrimary, 700));
        TextView verSub = theme.label(
            host, "v" + Version.NAME + "  →  v" + info.version, 13, theme.primary, 600);
        verSub.setPadding(0, UiTheme.dp(host, 2), 0, 0);
        titleCol.addView(verSub);
        head.addView(titleCol, new LinearLayout.LayoutParams(0, -2, 1f));
        card.addView(head);

        // Release notes surface container
        ScrollView notesScroll = new ScrollView(host);
        notesScroll.setVerticalScrollBarEnabled(false);
        notesScroll.setBackground(theme.roundedBg(host, theme.surfaceLow, Color.TRANSPARENT, 0, 16));
        int np = UiTheme.dp(host, 14);
        notesScroll.setPadding(np, np, np, np);

        String notesText = UpdateCheckerPolicy.formatReleaseNotesPreview(info.releaseNotes, 10, 480);
        TextView notesTv = theme.label(host, notesText, 13, theme.textSecondary, 400);
        notesTv.setLineSpacing(UiTheme.dp(host, 4), 1f);
        notesScroll.addView(notesTv, new ScrollView.LayoutParams(-1, -2));

        LinearLayout.LayoutParams nsLp = new LinearLayout.LayoutParams(-1, -2);
        nsLp.topMargin = UiTheme.dp(host, 16);
        nsLp.bottomMargin = UiTheme.dp(host, 14);
        card.addView(notesScroll, nsLp);
        notesScroll.post(() -> {
            int maxH = UiTheme.dp(host, 210);
            if (notesScroll.getHeight() > maxH) {
                LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) notesScroll.getLayoutParams();
                lp.height = maxH;
                notesScroll.setLayoutParams(lp);
            }
        });

        // In-app download progress panel (hidden until download starts)
        LinearLayout progressBox = new LinearLayout(host);
        progressBox.setOrientation(LinearLayout.VERTICAL);
        progressBox.setVisibility(View.GONE);
        TextView progressText = theme.label(host, "正在准备下载...", 12, theme.primary, 600);
        UiTheme.applyTabularNums(progressText);
        progressBox.addView(progressText);

        FrameLayout track = new FrameLayout(host);
        track.setBackground(theme.roundedBg(host, theme.surfaceLow, Color.TRANSPARENT, 0, 99));
        View progressFill = new View(host);
        progressFill.setBackground(theme.roundedBg(host, theme.primary, Color.TRANSPARENT, 0, 99));
        track.addView(progressFill, new FrameLayout.LayoutParams(0, -1));
        LinearLayout.LayoutParams trLp = new LinearLayout.LayoutParams(-1, UiTheme.dp(host, 6));
        trLp.topMargin = UiTheme.dp(host, 6);
        progressBox.addView(track, trLp);

        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(-1, -2);
        pbLp.bottomMargin = UiTheme.dp(host, 14);
        card.addView(progressBox, pbLp);

        // Bottom M3 Actions
        LinearLayout actions = new LinearLayout(host);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);

        final AtomicBoolean[] cancelHolder = new AtomicBoolean[1];
        final boolean[] readyToInstall = new boolean[] { false };
        final boolean[] downloading = new boolean[] { false };

        Button browserBtn = theme.capsuleButton(
            host, "浏览器", Color.TRANSPARENT, Color.TRANSPARENT, theme.textSecondary, 40);
        browserBtn.setTextSize(13);
        browserBtn.setPadding(UiTheme.dp(host, 10), 0, UiTheme.dp(host, 10), 0);
        browserBtn.setOnClickListener(v -> {
            if (cancelHolder[0] != null) cancelHolder[0].set(true);
            dialog.dismiss();
            openUrl(host, info.htmlUrl.isEmpty() ? info.preferredDownloadUrl() : info.htmlUrl);
        });
        actions.addView(browserBtn, new LinearLayout.LayoutParams(-2, UiTheme.dp(host, 40)));
        actions.addView(new View(host), new LinearLayout.LayoutParams(0, 1, 1f));

        Button laterBtn = theme.capsuleButton(
            host, "稍后", Color.TRANSPARENT, Color.TRANSPARENT, theme.textSecondary, 42);
        laterBtn.setMinWidth(UiTheme.dp(host, 68));
        laterBtn.setPadding(UiTheme.dp(host, 14), 0, UiTheme.dp(host, 14), 0);
        laterBtn.setOnClickListener(v -> {
            if (cancelHolder[0] != null) cancelHolder[0].set(true);
            if (!downloading[0]) {
                AppPreferences.saveDismissedUpdateVersion(host, info.version);
            }
            dialog.dismiss();
        });
        LinearLayout.LayoutParams lLp = new LinearLayout.LayoutParams(-2, UiTheme.dp(host, 42));
        lLp.rightMargin = UiTheme.dp(host, 8);
        actions.addView(laterBtn, lLp);

        Button downloadBtn = theme.primaryButton(host, info.hasDirectApkAsset() ? "立即更新" : "去下载");
        downloadBtn.setMinWidth(UiTheme.dp(host, 104));
        downloadBtn.setPadding(UiTheme.dp(host, 20), 0, UiTheme.dp(host, 20), 0);
        downloadBtn.setOnClickListener(v -> {
            if (!info.hasDirectApkAsset()) {
                dialog.dismiss();
                openUrl(host, info.preferredDownloadUrl());
                return;
            }
            if (readyToInstall[0]) {
                if (launchApkInstaller(host)) {
                    dialog.dismiss();
                }
                return;
            }
            if (downloading[0]) return;
            downloading[0] = true;
            dialog.setCanceledOnTouchOutside(false);
            progressBox.setVisibility(View.VISIBLE);
            progressText.setText("正在下载更新包...");
            progressText.setTextColor(theme.primary);
            downloadBtn.setEnabled(false);
            downloadBtn.setText("下载中...");
            laterBtn.setText("取消");

            cancelHolder[0] = GitHubReleaseUpdater.downloadApkAsync(
                host, info.apkDownloadUrl, new GitHubReleaseUpdater.DownloadCallback() {
                    @Override
                    public void onProgress(long downloadedBytes, long totalBytes) {
                        if (host.isFinishing() || host.isDestroyed() || !dialog.isShowing()) return;
                        if (totalBytes > 0L) {
                            int pct = (int) Math.min(100L, (downloadedBytes * 100L) / totalBytes);
                            progressText.setText(String.format(Locale.ROOT,
                                "正在下载 %d%% (%.1f / %.1f MB)",
                                pct, downloadedBytes / 1048576.0, totalBytes / 1048576.0));
                            int trackW = track.getWidth();
                            if (trackW > 0) {
                                FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) progressFill.getLayoutParams();
                                lp.width = Math.max(UiTheme.dp(host, 8), Math.round(trackW * (pct / 100f)));
                                progressFill.setLayoutParams(lp);
                            }
                        } else {
                            progressText.setText(String.format(Locale.ROOT,
                                "正在下载 %.1f MB...", downloadedBytes / 1048576.0));
                        }
                    }

                    @Override
                    public void onCompleted(File apkFile) {
                        downloading[0] = false;
                        readyToInstall[0] = true;
                        if (host.isFinishing() || host.isDestroyed() || !dialog.isShowing()) return;
                        progressText.setText("下载完成，正在打开系统安装器...");
                        progressText.setTextColor(theme.success);
                        int trackW = track.getWidth();
                        if (trackW > 0) {
                            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) progressFill.getLayoutParams();
                            lp.width = trackW;
                            progressFill.setLayoutParams(lp);
                        }
                        downloadBtn.setEnabled(true);
                        downloadBtn.setText("立即安装");
                        laterBtn.setText("关闭");
                        if (launchApkInstaller(host)) {
                            dialog.dismiss();
                        }
                    }

                    @Override
                    public void onFailed(String message) {
                        downloading[0] = false;
                        if (host.isFinishing() || host.isDestroyed() || !dialog.isShowing()) return;
                        progressText.setText(message);
                        progressText.setTextColor(theme.danger);
                        downloadBtn.setEnabled(true);
                        downloadBtn.setText("重试下载");
                        laterBtn.setText("稍后");
                        dialog.setCanceledOnTouchOutside(true);
                    }
                });
        });
        actions.addView(downloadBtn, new LinearLayout.LayoutParams(-2, UiTheme.dp(host, 42)));

        card.addView(actions);

        dialog.setOnDismissListener(d -> {
            if (cancelHolder[0] != null && downloading[0]) {
                cancelHolder[0].set(true);
            }
        });

        LinearLayout outer = new LinearLayout(host);
        outer.setOrientation(LinearLayout.VERTICAL);
        int margin = UiTheme.dp(host, 24);
        outer.setPadding(margin, margin, margin, margin);
        outer.addView(card, new LinearLayout.LayoutParams(-1, -2));

        dialog.setContentView(outer);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setGravity(Gravity.CENTER);
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT);
            w.setDimAmount(0.45f);
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        }
        dialog.show();
        return dialog;
    }

    /**
     * Launches Android's system PackageInstaller for the downloaded update APK, or directs the user
     * to grant "Install unknown apps" permission first if not yet allowed.
     */
    public static boolean launchApkInstaller(Activity host) {
        if (host == null || host.isFinishing() || host.isDestroyed()) return false;
        try {
            if (!host.getPackageManager().canRequestPackageInstalls()) {
                Toast.makeText(host,
                    "请允许 CarBridge「安装未知应用」，授权后返回点「立即安装」",
                    Toast.LENGTH_LONG).show();
                Intent perm = new Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + host.getPackageName()));
                host.startActivity(perm);
                return false;
            }
            Uri apkUri = UpdateApkProvider.buildUpdateApkUri();
            Intent install = new Intent(Intent.ACTION_VIEW);
            install.setDataAndType(apkUri, UpdateApkProvider.APK_MIME_TYPE);
            install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            host.startActivity(install);
            return true;
        } catch (Throwable t) {
            Toast.makeText(host, "无法启动安装器，请点「浏览器」下载安装", Toast.LENGTH_LONG).show();
            return false;
        }
    }

    public static void openUrl(Activity host, String url) {
        if (host == null || url == null || url.trim().isEmpty()) return;
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url.trim()));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            host.startActivity(intent);
        } catch (Throwable t) {
            Toast.makeText(host, "无法打开浏览器，请访问：" + url, Toast.LENGTH_LONG).show();
        }
    }
}
