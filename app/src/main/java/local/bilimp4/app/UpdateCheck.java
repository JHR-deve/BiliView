package local.bilimp4.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import androidx.lifecycle.ViewModel;

import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** One check at a time; retain the result when Android recreates the screen. */
public final class UpdateCheck extends ViewModel {
    private static final long INTERVAL = 24 * 60 * 60 * 1000L;
    private static final String CHECKED_AT = "updateCheckedAt";
    private static final String SKIPPED = "updateSkipped";

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private Runnable listener;
    private boolean cleared;
    private boolean checking;
    private boolean manual;
    private boolean manualResult;
    private boolean failed;
    private boolean promptPending;
    private AppUpdate.Release release;
    private final ExecutorService downloader = Executors.newSingleThreadExecutor();
    private AppUpdate.Release awaitingPermission;
    private AppUpdate.Release downloadRelease;
    private boolean downloading;
    private Progress progress;
    private File readyApk;
    private Exception downloadFailure;

    record Progress(int percent, long done, long total) {}

    boolean installationPending() {
        return awaitingPermission != null || downloading || readyApk != null || downloadFailure != null;
    }

    void awaitingPermission(AppUpdate.Release release) {
        awaitingPermission = release;
    }

    AppUpdate.Release takePermissionRequest() {
        AppUpdate.Release result = awaitingPermission;
        awaitingPermission = null;
        return result;
    }

    void download(Context context, AppUpdate.Release release) {
        if (installationPending()) return;
        Context app = context.getApplicationContext();
        downloadRelease = release;
        progress = null;
        downloading = true;
        changed();
        downloader.execute(() -> {
            final long[] last = {0};
            try {
                File apk = AppUpdate.download(app, release, (percent, done, total) -> {
                    long now = System.nanoTime();
                    if (now - last[0] < 100_000_000 && percent != 100) return;
                    last[0] = now;
                    main.post(() -> {
                        if (cleared || !downloading) return;
                        progress = new Progress(percent, done, total);
                        changed();
                    });
                });
                main.post(() -> finishDownload(apk, null));
            } catch (Exception failure) {
                main.post(() -> finishDownload(null, failure));
            }
        });
    }

    private void finishDownload(File apk, Exception failure) {
        if (cleared) {
            if (apk != null) apk.delete();
            return;
        }
        downloading = false;
        readyApk = apk;
        downloadFailure = failure;
        changed();
    }

    boolean downloading() { return downloading; }
    Progress progress() { return progress; }
    AppUpdate.Release downloadRelease() { return downloadRelease; }

    File takeApk() {
        File apk = readyApk;
        readyApk = null;
        return apk;
    }

    Exception takeDownloadFailure() {
        Exception failure = downloadFailure;
        downloadFailure = null;
        return failure;
    }

    void attach(Runnable listener) {
        this.listener = listener;
        changed();
    }

    void detach() {
        listener = null;
    }

    void check(SharedPreferences prefs, boolean userRequested) {
        if (checking) {
            if (userRequested && !manual) {
                manual = true;
                changed();
            }
            return;
        }
        long now = System.currentTimeMillis();
        if (!userRequested && now - prefs.getLong(CHECKED_AT, 0) < INTERVAL) return;
        prefs.edit().putLong(CHECKED_AT, now).apply();
        checking = true;
        manual = userRequested;
        changed();
        worker.execute(() -> {
            AppUpdate.Release found = null;
            try {
                found = AppUpdate.latest();
            } catch (Exception ignored) {
                // The about page distinguishes a failed manual check from "up to date".
            }
            AppUpdate.Release result = found;
            main.post(() -> finish(prefs, result));
        });
    }

    private void finish(SharedPreferences prefs, AppUpdate.Release result) {
        if (cleared) return;
        checking = false;
        manualResult = manual;
        failed = result == null;
        if (result != null) {
            release = AppUpdate.newer(result.version()) ? result : null;
            promptPending = release != null
                    && (manual || !release.version().equals(prefs.getString(SKIPPED, "")));
        }
        changed();
    }

    boolean manualChecking() { return checking && manual; }
    boolean manualResult() { return manualResult; }
    boolean failed() { return failed; }
    AppUpdate.Release release() { return release; }
    boolean promptPending() { return promptPending; }

    static void skip(SharedPreferences prefs, AppUpdate.Release release) {
        prefs.edit().putString(SKIPPED, release.version()).apply();
    }

    void handled() {
        promptPending = false;
    }

    private void changed() {
        if (listener != null) listener.run();
    }

    @Override protected void onCleared() {
        cleared = true;
        listener = null;
        worker.shutdownNow();
        downloader.shutdownNow();
        if (readyApk != null) readyApk.delete();
    }
}
