package local.bilimp4.app;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.core.content.FileProvider;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.progressindicator.LinearProgressIndicator;

import java.io.File;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;

final class UpdatePrompt {
    static AlertDialog create(MainActivity activity, AppUpdate.Release release, Runnable handled) {
        String notes = release.notes();
        if (notes.length() > 1500) notes = notes.substring(0, 1500).trim() + "…";
        String message = "当前版本 " + BuildConfig.VERSION_NAME + "，最新版本 " + release.version();
        message += notes.isEmpty() ? "\n\n更新说明和下载地址可以在发布页查看。" : "\n\n" + notes;
        MaterialAlertDialogBuilder dialog = new MaterialAlertDialogBuilder(activity)
                .setTitle("发现新版本 " + release.version())
                .setMessage(message)
                .setCancelable(false)
                .setNegativeButton("稍后", (view, which) -> {
                    UpdateCheck.skip(activity.getPreferences(0), release);
                    handled.run();
                });
        if (release.hasApk()) {
            dialog.setNeutralButton("发布页", (view, which) -> {
                handled.run();
                open(activity, release.page());
            }).setPositiveButton("立即更新", (view, which) -> {
                handled.run();
                activity.startUpdateDownload(release);
            });
        } else {
            dialog.setPositiveButton("发布页", (view, which) -> {
                handled.run();
                open(activity, release.page());
            });
        }
        return dialog.create();
    }

    static void askInstallPermission(MainActivity activity, Runnable openSettings) {
        new MaterialAlertDialogBuilder(activity)
                .setTitle("\u9700\u8981\u5141\u8bb8\u5b89\u88c5\u5e94\u7528")
                .setMessage("\u5141\u8bb8 BiliView \u5b89\u88c5\u672a\u77e5\u6765\u6e90\u7684\u5e94\u7528\u540e\uff0c\u8fd4\u56de\u5373\u53ef\u7ee7\u7eed\u66f4\u65b0\u3002")
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("\u53bb\u8bbe\u7f6e", (dialog, which) -> openSettings.run())
                .show();
    }

    static void installPermissionUnavailable(MainActivity activity, AppUpdate.Release release) {
        new MaterialAlertDialogBuilder(activity)
                .setTitle("\u65e0\u6cd5\u6253\u5f00\u5b89\u88c5\u8bbe\u7f6e")
                .setMessage("\u53ef\u4ee5\u5728\u7cfb\u7edf\u8bbe\u7f6e\u4e2d\u5141\u8bb8\u5b89\u88c5\uff0c\u6216\u5230\u53d1\u5e03\u9875\u624b\u52a8\u4e0b\u8f7d\u3002")
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("\u53d1\u5e03\u9875", (view, which) -> open(activity, release.page()))
                .show();
    }

    static final class DownloadProgress {
        private final TextView label;
        private final LinearProgressIndicator bar;
        private final AlertDialog dialog;

        DownloadProgress(MainActivity activity, AppUpdate.Release release) {
            LinearLayout body = activity.column();
            body.setPadding(activity.dp(24), activity.dp(8), activity.dp(24), activity.dp(8));
            label = activity.text("\u6b63\u5728\u4e0b\u8f7d\u5b89\u88c5\u5305\u2026", 14, true);
            bar = new LinearProgressIndicator(activity);
            bar.setTrackThickness(activity.dp(4));
            bar.setIndeterminate(true);
            body.addView(label);
            body.addView(bar, activity.spacing(14));
            dialog = new MaterialAlertDialogBuilder(activity)
                    .setTitle("\u6b63\u5728\u66f4\u65b0\u5230 " + release.version())
                    .setView(body)
                    .setCancelable(false)
                    .show();
        }

        void render(UpdateCheck.Progress progress) {
            if (progress == null || progress.percent() < 0) return;
            // setProgressCompat handles the transition from indeterminate while visible.
            bar.setProgressCompat(progress.percent(), true);
            label.setText(progress.total() > 0
                    ? "\u6b63\u5728\u4e0b\u8f7d\u5b89\u88c5\u5305 \u00b7 " + progress.percent() + "%\uff08"
                    + Math.max(1, progress.done() / 1024 / 1024) + " / "
                    + Math.max(1, progress.total() / 1024 / 1024) + " MB\uff09"
                    : "\u6b63\u5728\u4e0b\u8f7d\u5b89\u88c5\u5305 \u00b7 " + progress.percent() + "%");
        }

        void dismiss() { dialog.dismiss(); }
    }

    static void downloadFailed(MainActivity activity, AppUpdate.Release release, Exception failure) {
        new MaterialAlertDialogBuilder(activity)
                .setTitle("\u66f4\u65b0\u5931\u8d25")
                .setMessage(downloadErrorMessage(activity, failure))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("\u53d1\u5e03\u9875", (view, which) -> open(activity, release.page()))
                .show();
    }

    private static String downloadErrorMessage(MainActivity activity, Exception error) {
        if (error instanceof UnknownHostException || error instanceof SocketTimeoutException) {
            return activity.getString(R.string.about_update_download_network);
        }
        String detail = error.getMessage();
        return detail == null || detail.trim().isEmpty()
                ? activity.getString(R.string.about_update_download_failed) : detail;
    }

    static void install(MainActivity activity, File apk) {
        try {
            Uri uri = FileProvider.getUriForFile(activity, activity.getPackageName() + ".updates", apk);
            Intent intent = new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(intent);
        } catch (IllegalArgumentException | ActivityNotFoundException | SecurityException error) {
            Toast.makeText(activity, "没有找到可用的安装程序，请到发布页手动下载", Toast.LENGTH_LONG).show();
        }
    }

    private static void open(MainActivity activity, String url) {
        try {
            activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (ActivityNotFoundException error) {
            Toast.makeText(activity, "没有可打开链接的浏览器", Toast.LENGTH_SHORT).show();
        }
    }
}