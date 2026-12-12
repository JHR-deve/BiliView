package local.bilimp4.app;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.Set;

final class AppUpdate {
    static final String PAGE = "https://github.com/JHR-deve/BiliView/releases";
    private static final String LATEST = "https://api.github.com/repos/JHR-deve/BiliView/releases/latest";
    private static final Set<String> FEED_HOSTS = Set.of("api.github.com");
    private static final Set<String> DOWNLOAD_HOSTS = Set.of("github.com", "release-assets.githubusercontent.com",
            "objects.githubusercontent.com", "github-releases.githubusercontent.com");
    private static final int MAX_DOWNLOAD_REDIRECTS = 5;
    private static final long MAX_APK_BYTES = 250L * 1024 * 1024;
    private static final String MSG_SIZE = "安装包大小不符合预期，请到发布页手动下载。";
    private static final String MSG_CANCELLED = "下载已取消。";
    private static final String MSG_ADDRESS = "安装包下载地址无效，请前往发布页。";
    private static final int MAX_FEED_BYTES = 256 * 1024;

    record Release(String version, String notes, String apkUrl, long apkSize, String digest, String page) {
        boolean hasApk() {
            return apkAsset(apkUrl) && apkSize >= 0 && apkSize <= MAX_APK_BYTES
                    && digest != null && digest.matches("(?i)sha256:[0-9a-f]{64}");
        }
    }

    interface Progress {
        void update(int percent, long done, long total);
    }

    @FunctionalInterface
    interface ReleaseSource {
        Release load() throws IOException;
    }

    static Release latest() throws IOException {
        return latest(AppUpdate::apiRelease, AppUpdate::tagRelease);
    }

    static Release latest(ReleaseSource apiSource, ReleaseSource tagSource) throws IOException {
        IOException failure = new IOException("暂时无法获取 GitHub 发布记录。");
        Release api = tryRelease(apiSource, failure);
        Release tag = tryRelease(tagSource, failure);
        if (api == null && tag == null) throw failure;
        if (api == null) return tag;
        if (tag == null) return api;
        // Only the matching API release supplies authoritative APK metadata and its digest.
        return compare(tag.version(), api.version()) > 0 ? tag : api;
    }

    private static Release tryRelease(ReleaseSource source, IOException failure) {
        try {
            return source.load();
        } catch (IOException error) {
            failure.addSuppressed(error);
            return null;
        }
    }

    private static Release apiRelease() {
        try {
            JSONObject json = fetch(LATEST);
            String version = version(json.optString("tag_name", json.optString("name")));
            if (version.isEmpty()) return null;
            String page = json.optString("html_url", PAGE);
            if (!releasePage(page)) page = PAGE;
            String apk = null;
            long size = 0;
            String digest = null;
            JSONArray assets = json.optJSONArray("assets");
            if (assets != null) {
                for (int i = 0; i < assets.length(); i++) {
                    JSONObject asset = assets.optJSONObject(i);
                    if (asset == null) continue;
                    String name = asset.optString("name");
                    if (!name.toLowerCase(Locale.ROOT).endsWith(".apk")) continue;
                    String url = asset.optString("browser_download_url");
                    if (!apkAsset(url)) continue;
                    if (apk != null) {
                        // No ABI-specific APK selection is implemented here.
                        return new Release(version, json.optString("body", "").trim(), null, 0, null, page);
                    }
                    apk = url;
                    size = asset.optLong("size");
                    digest = asset.optString("digest", null);
                }
            }
            return new Release(version, json.optString("body", "").trim(), apk, size, digest, page);
        } catch (Exception error) {
            return null;
        }
    }

    // GitHub 的接口对未登录请求限流，这里改用发布页的重定向来确定最新版本。
    static Release tagRelease() throws IOException {
        String address = PAGE + "/latest";
        if (!secure(address, DOWNLOAD_HOSTS)) throw new IOException("更新地址无效。");
        HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(8000);
        connection.setReadTimeout(8000);
        connection.setRequestProperty("User-Agent", "BiliView/" + BuildConfig.VERSION_NAME);
        try {
            int status = connection.getResponseCode();
            String location = connection.getHeaderField("Location");
            if (status < 300 || status >= 400 || location == null) {
                throw new IOException("暂时无法获取发布记录，请稍后重试。");
            }
            String tag = location.substring(location.lastIndexOf('/') + 1);
            String version = version(tag);
            if (version.isEmpty() || !releasePage(location)) {
                throw new IOException("发布记录里没有可识别的版本号。");
            }
            // The redirect gives a version and a page, not an APK or its expected checksum.
            return new Release(version, "", null, 0, null, location);
        } finally {
            connection.disconnect();
        }
    }

    static boolean newer(String remote) {
        return compare(remote, BuildConfig.VERSION_NAME) > 0;
    }

    static File download(Context context, Release release, Progress progress) throws IOException {
        if (!release.hasApk()) throw new IOException("这个版本没有提供安装包。");
        HttpURLConnection connection = openApk(release.apkUrl());
        File partial = null;
        boolean verified = false;
        try {
            int status = connection.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) {
                throw new IOException("下载安装包失败，服务器返回 HTTP " + status + "。");
            }
            File directory = new File(context.getCacheDir(), "updates");
            if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("无法创建更新目录。");
            long headerSize = connection.getContentLengthLong();
            if (headerSize > MAX_APK_BYTES
                    || (headerSize >= 0 && release.apkSize() > 0 && headerSize != release.apkSize())) {
                throw new IOException(MSG_SIZE);
            }
            long total = release.apkSize() > 0 ? release.apkSize() : headerSize;
            partial = File.createTempFile("BiliView-", ".apk", directory);
            MessageDigest sha = sha256();
            try (InputStream input = connection.getInputStream();
                 FileOutputStream output = new FileOutputStream(partial)) {
                byte[] buffer = new byte[64 * 1024];
                long done = 0;
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (Thread.currentThread().isInterrupted()) throw new IOException(MSG_CANCELLED);
                    done += count;
                    if (done > MAX_APK_BYTES || (total >= 0 && done > total)) throw new IOException(MSG_SIZE);
                    output.write(buffer, 0, count);
                    sha.update(buffer, 0, count);
                    progress.update(total > 0 ? (int) Math.min(100, done * 100 / total) : -1, done, total);
                }
            }
            String actual = hex(sha.digest());
            String expected = release.digest();
            if (!actual.equalsIgnoreCase(expected.substring(7))) {
                throw new IOException("安装包校验失败，请稍后重试。");
            }
            verified = true;
            return partial;
        } finally {
            connection.disconnect();
            if (!verified && partial != null) partial.delete();
        }
    }

    private static HttpURLConnection openApk(String address) throws IOException {
        for (int i = 0; i <= MAX_DOWNLOAD_REDIRECTS; i++) {
            if (!secure(address, DOWNLOAD_HOSTS)) throw new IOException(MSG_ADDRESS);
            HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection();
            boolean handoff = false;
            try {
                connection.setInstanceFollowRedirects(false);
                connection.setConnectTimeout(15000);
                connection.setReadTimeout(30000);
                connection.setRequestProperty("Accept", "application/octet-stream");
                connection.setRequestProperty("User-Agent", "BiliView/" + BuildConfig.VERSION_NAME);
                int status = connection.getResponseCode();
                if (status != 301 && status != 302 && status != 303 && status != 307 && status != 308) {
                    handoff = true;
                    return connection;
                }
                String location = connection.getHeaderField("Location");
                if (location == null) throw new IOException(MSG_ADDRESS);
                address = new URL(connection.getURL(), location).toString();
            } finally {
                if (!handoff) connection.disconnect();
            }
        }
        throw new IOException(MSG_ADDRESS);
    }

    private static boolean apkAsset(String address) {
        return secure(address, Set.of("github.com"))
                && address.startsWith(PAGE + "/download/")
                && URI.create(address).getPath().toLowerCase(Locale.ROOT).endsWith(".apk");
    }

    private static boolean releasePage(String address) {
        return secure(address, Set.of("github.com"))
                && (PAGE.equals(address) || address.startsWith(PAGE + "/tag/"));
    }

    private static JSONObject fetch(String address) throws IOException, JSONException {
        if (!secure(address, FEED_HOSTS)) throw new IOException("更新地址无效。");
        HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection();
        connection.setConnectTimeout(8000);
        connection.setReadTimeout(8000);
        connection.setRequestProperty("Accept", "application/vnd.github+json");
        connection.setRequestProperty("User-Agent", "BiliView/" + BuildConfig.VERSION_NAME);
        try {
            int status = connection.getResponseCode();
            if (status == 404) throw new IOException("还没有发布过可用的版本。");
            if (status != HttpURLConnection.HTTP_OK) {
                throw new IOException("暂时无法获取发布记录，服务器返回 HTTP " + status + "。");
            }
            try (InputStream input = connection.getInputStream();
                 ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (output.size() + count > MAX_FEED_BYTES) throw new IOException("发布记录过大。");
                    output.write(buffer, 0, count);
                }
                return new JSONObject(output.toString(StandardCharsets.UTF_8.name()));
            }
        } finally {
            connection.disconnect();
        }
    }

    private static boolean secure(String address, Set<String> hosts) {
        if (address == null || address.isEmpty()) return false;
        try {
            URI uri = URI.create(address);
            return "https".equalsIgnoreCase(uri.getScheme())
                    && uri.getUserInfo() == null
                    && (uri.getPort() == -1 || uri.getPort() == 443)
                    && hosts.contains(String.valueOf(uri.getHost()).toLowerCase(Locale.ROOT));
        } catch (IllegalArgumentException error) {
            return false;
        }
    }

    static String version(String tag) {
        String clean = tag == null ? "" : tag.trim().replaceFirst("^[vV]", "");
        StringBuilder digits = new StringBuilder();
        for (char letter : clean.toCharArray()) {
            if (Character.isDigit(letter) || letter == '.') digits.append(letter);
            else break;
        }
        String result = digits.toString().replaceAll("\\.+$", "");
        return result.matches("\\d+(\\.\\d+)*") ? result : "";
    }

    static int compare(String left, String right) {
        String[] a = left.split("\\.");
        String[] b = right.split("\\.");
        for (int i = 0; i < Math.max(a.length, b.length); i++) {
            int x = i < a.length ? number(a[i]) : 0;
            int y = i < b.length ? number(b[i]) : 0;
            if (x != y) return x > y ? 1 : -1;
        }
        return 0;
    }

    private static int number(String value) {
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException error) {
            return 0;
        }
    }

    private static MessageDigest sha256() throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException error) {
            throw new IOException("当前系统不支持安装包校验。", error);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder text = new StringBuilder();
        for (byte value : bytes) text.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        return text.toString();
    }
}