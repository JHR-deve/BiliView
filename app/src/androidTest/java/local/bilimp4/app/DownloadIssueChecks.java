package local.bilimp4.app;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.res.AssetFileDescriptor;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.database.sqlite.SQLiteDatabase;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.TextView;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public final class DownloadIssueChecks extends Instrumentation {
    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        start();
    }

    @Override public void onStart() {
        Bundle report = new Bundle();
        try {
            verifyRetry();
            verifyHistory();
            verifyHistoryButton();
            verifyExports();
            report.putString("stream", "\nPASS: 184 -> 185 (two retries) -> 186; retry limit; cancellation; non-retryable errors; v4 migration; persistent cleanup; remove button in downloads screen; public link and collection; film/episode; MP4/M4A; local conversion and danmaku; cleanup\n");
            finish(Activity.RESULT_OK, report);
        } catch (Throwable error) {
            report.putString("stream", "\nFAIL: " + android.util.Log.getStackTraceString(error));
            finish(Activity.RESULT_CANCELED, report);
        }
    }

    private void verifyRetry() throws Exception {
        List<String> stages = new ArrayList<>();
        ExportTask task = new ExportTask(getTargetContext(), null, (stage, value) -> stages.add(stage));
        for (int episode = 184; episode <= 186; episode++) {
            int number = episode;
            AtomicInteger calls = new AtomicInteger();
            long start = SystemClock.elapsedRealtime();
            BiliClient.Streams result = task.retryPlaybackLookup(() -> {
                int attempt = calls.incrementAndGet();
                if (number == 185 && attempt == 1) throw new BiliPgc.MissingEpisode();
                if (number == 185 && attempt == 2) throw new SocketTimeoutException();
                return new BiliClient.Streams("EP " + number, "", 0, number, 0, "", List.of(), List.of());
            });
            require(result.cid() == number && calls.get() == (number == 185 ? 3 : 1), "Episode order/count");
            if (number == 185) require(SystemClock.elapsedRealtime() - start >= 6950, "2s + 5s backoff");
        }
        require(stages.stream().filter(s -> s.contains("重试")).count() == 2, "Retry progress");
        AtomicInteger alwaysMissing = new AtomicInteger();
        try {
            task.retryPlaybackLookup(() -> {
                alwaysMissing.incrementAndGet();
                throw new BiliPgc.MissingEpisode();
            });
            throw new AssertionError("Accepted permanent missing episode");
        } catch (BiliPgc.MissingEpisode expected) {
            require(alwaysMissing.get() == 3, "Maximum attempts");
        }

        AtomicInteger restricted = new AtomicInteger();
        try {
            task.retryPlaybackLookup(() -> {
                restricted.incrementAndGet();
                throw new BiliPgc.Unavailable("restricted");
            });
            throw new AssertionError("Accepted restricted content");
        } catch (BiliPgc.Unavailable expected) {
            require(restricted.get() == 1, "Retried permanent restriction");
        }

        CountDownLatch waiting = new CountDownLatch(1);
        ExportTask cancelTask = new ExportTask(getTargetContext(), null, (stage, value) -> {
            if (stage.contains("重试")) waiting.countDown();
        });
        AtomicReference<Throwable> error = new AtomicReference<>();
        AtomicInteger attempts = new AtomicInteger();
        Thread retry = new Thread(() -> {
            try {
                cancelTask.retryPlaybackLookup(() -> {
                    attempts.incrementAndGet();
                    throw new BiliPgc.MissingEpisode();
                });
            } catch (Throwable stopped) {
                error.set(stopped);
            }
        });
        retry.start();
        require(waiting.await(2, TimeUnit.SECONDS), "No retry wait");
        cancelTask.cancel();
        retry.join(1000);
        require(!retry.isAlive() && error.get() instanceof ExportTask.Cancelled && attempts.get() == 1,
                "Cancel did not wake retry");
    }

    private void verifyHistory() {
        Context target = getTargetContext();
        String dbName = "video-history.db";
        File file = target.getDatabasePath("download-issues-regression.db");
        Context context = new ContextWrapper(target) {
            @Override public File getDatabasePath(String name) {
                return file;
            }

            @Override public boolean deleteDatabase(String name) {
                return SQLiteDatabase.deleteDatabase(file);
            }
        };
        require(!file.equals(target.getDatabasePath(dbName)), "DB isolation");
        require(file.getParentFile().isDirectory() || file.getParentFile().mkdirs(), "Create DB directory");
        SQLiteDatabase.deleteDatabase(file);
        try {
            var episode = new BiliPgc.Episode(323269, 40001, 10001, "185", "cover", 120000, false);
            var download = new VideoHistory.Download(episode.link(), 32, true, false, episode);
            long old;
            try (var history = new VideoHistory(context)) {
                old = history.enqueue("old", VideoHistory.DOWNLOAD, null, null,
                        new VideoHistory.Download(episode.link(), 32, false, false));
                history.end(old, VideoHistory.State.FAILED, "old");
            }
            try (SQLiteDatabase db = SQLiteDatabase.openDatabase(file.getPath(), null, SQLiteDatabase.OPEN_READWRITE)) {
                db.execSQL("ALTER TABLE videos DROP COLUMN pgc_episode");
                db.setVersion(4);
            }
            try (var history = new VideoHistory(context)) {
                var oldEntry = byId(history, old);
                require(oldEntry.download().episode() == null && oldEntry.canRetry(), "Old record compatibility");
                long running = history.enqueue("running", VideoHistory.DOWNLOAD, null, null, download);
                history.progress(running, "active", 0);
                require(!history.removeUnfinished(byId(history, running)), "Active removal");
                history.recover();
                var interrupted = byId(history, running);
                require(interrupted.state() == VideoHistory.State.INTERRUPTED, "Recover running job");
                require(episode.equals(interrupted.download().episode()), "Episode round trip");
                require(history.removeUnfinished(interrupted), "Remove interrupted");
                for (var state : List.of(VideoHistory.State.CANCELLED, VideoHistory.State.FAILED)) {
                    long id = history.enqueue(state.name(), VideoHistory.DOWNLOAD, null, null, download);
                    history.end(id, state, null);
                    var stale = byId(history, id);
                    require(history.requeue(stale), "Manual retry");
                    require(!history.removeUnfinished(stale), "Removed newly requeued task");
                    history.end(id, state, null);
                    require(history.removeUnfinished(byId(history, id)), "Remove " + state);
                }
                require(history.removeUnfinished(oldEntry), "Remove old failed task");
            }
            try (var reopened = new VideoHistory(context)) {
                require(reopened.entries().isEmpty(), "Removed entries reappeared");
            }
        } finally {
            context.deleteDatabase(dbName);
        }
    }

    private static VideoHistory.Entry byId(VideoHistory history, long id) {
        return history.entries().stream().filter(entry -> entry.id() == id).findFirst().orElseThrow();
    }

    private void verifyHistoryButton() {
        Context context = getTargetContext();
        String title = "BiliView issue 3 regression " + SystemClock.elapsedRealtime();
        try (var history = new VideoHistory(context)) {
            long id = history.enqueue(title, VideoHistory.DOWNLOAD, null, null,
                    new VideoHistory.Download("BV1MD4y1g7xB", 16, false, false));
            history.end(id, VideoHistory.State.CANCELLED, null);
            try {
                Intent launch = new Intent(context, MainActivity.class).setAction(ExportService.SHOW_HISTORY)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                Activity screen = startActivitySync(launch);
                runOnMainSync(() -> {
                    View rowTitle = findText(screen.getWindow().getDecorView(), title);
                    require(rowTitle != null, "Cancelled row is missing");
                    View row = (View) rowTitle.getParent();
                    View remove = findText(row, screen.getString(R.string.history_remove_record));
                    require(remove instanceof Button && remove.performClick(), "Remove record button is missing");
                    require(findText(screen.getWindow().getDecorView(), title) == null, "Cancelled row stayed visible");
                });
                require(history.entries().stream().noneMatch(entry -> entry.id() == id), "UI did not remove DB row");
            } finally {
                history.entries().stream().filter(entry -> entry.id() == id && title.equals(entry.title()))
                        .findFirst().ifPresent(history::removeUnfinished);
            }
        }
    }

    private static View findText(View view, String label) {
        if (view instanceof TextView text && label.contentEquals(text.getText())) return view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View match = findText(group.getChildAt(i), label);
                if (match != null) return match;
            }
        }
        return null;
    }

    private void verifyExports() throws Exception {
        Context context = getTargetContext();
        String title = "BiliView QA " + SystemClock.elapsedRealtime();
        List<ExportTask.Result> outputs = new ArrayList<>();
        File xml = File.createTempFile("bili-qa-", ".xml", context.getCacheDir());
        try {
            var task = new ExportTask(context, null, (stage, value) -> {});
            var ordinary = task.inspectLink("BV1MD4y1g7xB", null);
            require(ordinary.streams() != null && !ordinary.collections().isEmpty(), "BV link with collection");
            var episodic = task.inspectLink("https://www.bilibili.com/bangumi/play/ep331357", null);
            var episode = episodic.collections().get(0).videos().get(0).episode();
            require(episode != null && episode.cid() > 0, "Public episode metadata");
            var playback = task.prepareLink(new VideoHistory.Download(episode.link(), 16, false, false, episode), null);
            require(playback.cid() == episode.cid(), "Playback using saved episode metadata");
            var film = task.inspectLink("https://www.bilibili.com/bangumi/play/ss32518", null);
            require(film.streams() != null, "Public film");

            var original = ordinary.streams();
            var streams = new BiliClient.Streams(title, original.referer(), original.aid(), original.cid(),
                    original.seconds(), original.cover(), original.video(), original.audio());
            var quality = streams.video().get(streams.video().size() - 1);
            var mp4 = task.fromLink(streams, quality, null, null, false);
            outputs.add(mp4);
            require(!mp4.audio() && mp4.name().endsWith(".mp4"), "MP4 export");
            var audio = task.fromLink(streams, quality, null, null, true);
            outputs.add(audio);
            require(audio.audio() && audio.name().endsWith(".m4a"), "M4A export");

            Files.write(xml.toPath(), "<i><d p=\"0.25,1,25,16777215,0,0,qa,1\">QA</d></i>"
                    .getBytes(StandardCharsets.UTF_8));
            ExportTask.Source video = () -> context.getContentResolver().openAssetFileDescriptor(mp4.uri(), "r");
            ExportTask.Source sound = () -> context.getContentResolver().openAssetFileDescriptor(audio.uri(), "r");
            ExportTask.Source comments = () -> new AssetFileDescriptor(
                    ParcelFileDescriptor.open(xml, ParcelFileDescriptor.MODE_READ_ONLY), 0, xml.length());
            var cache = new CacheEntry(title, title, "QA", video, sound, 0, 0, comments, null);
            var converted = task.fromFiles(cache, new DanmakuStyle.Options(false, DanmakuStyle.DEFAULT), null);
            outputs.add(converted);
            require(converted.burned() && converted.name().endsWith(".mp4"), "Cache conversion with danmaku");
            for (var output : outputs) require(VideoHistory.available(context, output.uri()), "Export not readable");
        } finally {
            for (var output : outputs) {
                context.getContentResolver().delete(output.uri(), null, null);
            }
            Files.deleteIfExists(xml.toPath());
            for (var output : outputs) require(!VideoHistory.available(context, output.uri()), "Test file not deleted");
        }
    }

    private static void require(boolean matched, String message) {
        if (!matched) throw new AssertionError(message);
    }
}
