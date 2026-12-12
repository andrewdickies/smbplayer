package com.smbplayer.tv;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;

/** Manual update check: Gitee first, GitHub as a mirror; both are compared by version. */
final class UpdateChecker {
    static final int INSTALL_STARTED = 0;
    static final int INSTALL_NEED_PERMISSION = 1;
    static final int INSTALL_FAILED = 2;

    private static final String[] SOURCES = {
            "https://gitee.com/api/v5/repos/suhangdd/smbplayer/releases?per_page=50",
            "https://api.github.com/repos/andrewdickies/smbplayer/releases?per_page=50"
    };
    private static final String USER_AGENT = "smbplayer-updater";
    private static final String TAG = "SmbPlayerUpdate";
    private static final String NETWORK_ERROR = "网络连接不可用，请检查网络后重试";
    private static final String SERVER_ERROR = "更新服务器暂时无响应，请稍后重试";
    private static final String PARSE_ERROR = "更新信息暂时无法读取，请稍后重试";
    private static final String EMPTY_ERROR = "暂时没有可用的发行版";

    interface Progress { void onProgress(long read, long total); }

    static final class Release {
        String version;
        String notes;
        String apkName;
        String apkUrl;
        String sumsUrl;
        long apkSize;
    }

    static Release latest() throws IOException {
        Release best = null;
        IOException failure = null;
        for (String source : SOURCES) {
            try {
                Release found = newest(load(source));
                if (found != null && (best == null || isNewer(found.version, best.version))) best = found;
                else if (found != null) log(host(source) + " older " + found.version);
            } catch (IOException error) {
                log(host(source) + " failed: " + error.getMessage());
                failure = error;
            }
        }
        if (best != null) return best;
        throw failure != null ? failure : new IOException(EMPTY_ERROR);
    }

    private static Release newest(java.util.List<Release> releases) {
        Release best = null;
        for (Release release : releases) {
            if (best == null || isNewer(release.version, best.version)) best = release;
        }
        return best;
    }

    private static java.util.List<Release> load(String api) throws IOException {
        String body = fetch(api);
        java.util.List<Release> releases = new java.util.ArrayList<>();
        try {
            JSONArray array = new JSONArray(body);
            for (int i = 0; i < array.length(); i++) {
                JSONObject json = array.optJSONObject(i);
                if (json == null || json.optBoolean("prerelease", false)) continue;
                try {
                    Release release = parse(json);
                    if (release != null) releases.add(release);
                    else log("skip " + json.optString("tag_name", "?") + " (no usable apk/sums)");
                } catch (RuntimeException | org.json.JSONException broken) {
                    log("skip release: " + broken);
                }
            }
        } catch (org.json.JSONException error) {
            throw new IOException(PARSE_ERROR, error);
        }
        log(host(api) + " releases=" + releases.size());
        if (releases.isEmpty()) throw new IOException(EMPTY_ERROR);
        return releases;
    }

    private static Release parse(JSONObject json) throws org.json.JSONException {
        String version = json.optString("tag_name", "").replaceFirst("^[vV]", "").trim();
        if (isBlank(version) || version.indexOf('-') >= 0) return null;
        Release release = new Release();
        release.version = version;
        release.notes = json.optString("body", "").trim();
        JSONArray assets = json.optJSONArray("assets");
        if (assets == null) return null;
        int bestRank = Integer.MAX_VALUE;
        for (int i = 0; i < assets.length(); i++) {
            JSONObject asset = assets.optJSONObject(i);
            if (asset == null) continue;
            String name = asset.optString("name", "");
            if (name.endsWith(".apk")) {
                int rank = abiRank(name);
                String url = asset.optString("browser_download_url", "");
                if (rank < 0 || rank >= bestRank || isBlank(url)) continue;
                bestRank = rank;
                release.apkName = name;
                release.apkUrl = url;
                release.apkSize = asset.optLong("size", 0);
            } else if (name.startsWith("SHA256SUMS")) {
                if (release.sumsUrl == null || "SHA256SUMS".equals(name))
                    release.sumsUrl = asset.optString("browser_download_url", "");
            }
        }
        if (isBlank(release.apkUrl) || isBlank(release.sumsUrl)) return null;
        return release;
    }

    /** Assets are named smbplayer-v1.3.2-&lt;abi&gt;.apk; rank the ones this device can run. */
    private static int abiRank(String name) {
        String base = name.endsWith(".apk") ? name.substring(0, name.length() - 4) : name;
        String[] supported = android.os.Build.SUPPORTED_ABIS;
        if (supported != null) {
            // ABI names can contain '-', so match the whole supported suffix instead of splitting.
            for (int i = 0; i < supported.length; i++)
                if (base.endsWith("-" + supported[i])) return i;
        }
        return -1;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isEmpty();
    }

    private static String host(String url) {
        try {
            String value = url.replaceFirst("^https?://", "");
            int cut = value.indexOf('/');
            return cut > 0 ? value.substring(0, cut) : value;
        } catch (RuntimeException ignored) {
            return url;
        }
    }

    private static void log(String message) {
        android.util.Log.println(android.util.Log.VERBOSE, TAG, message);
    }

    static boolean isNewer(String remote, String current) {
        int[] left = parse(remote), right = parse(current);
        if (left == null || right == null) return false;
        for (int i = 0; i < 3; i++) {
            if (left[i] != right[i]) return left[i] > right[i];
        }
        return false;
    }

    static String currentVersion(Context context) {
        try {
            return context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName;
        } catch (Exception ignored) {
            return "1.0.0";
        }
    }

    static File download(Context context, Release release, Progress progress) throws IOException {
        File directory = new File(context.getCacheDir(), "updates");
        if (!directory.exists() && !directory.mkdirs()) throw new IOException("无法创建下载目录");
        File target = new File(directory, release.apkName);
        String expected = expectedHash(release);
        if (expected == null) throw new IOException("更新包缺少校验文件");
        if (target.isFile() && target.length() == release.apkSize && expected.equalsIgnoreCase(sha256(target)))
            return target;
        if (target.exists()) target.delete();
        File temp = new File(directory, release.apkName + ".part");
        IOException failure = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                fetchApk(release, temp, progress);
                failure = null;
                break;
            } catch (IOException error) {
                failure = error;
                log("download attempt " + (attempt + 1) + " failed: " + error.getMessage());
                if (temp.exists() && !temp.delete()) temp.deleteOnExit();
                sleep(700);
            }
        }
        if (failure != null) throw failure;
        String actual = sha256(temp);
        if (!expected.equalsIgnoreCase(actual)) {
            temp.delete();
            throw new IOException("更新包校验失败，请重试");
        }
        if (!temp.renameTo(target)) {
            temp.delete();
            throw new IOException("无法保存更新包");
        }
        return target;
    }

    private static void fetchApk(Release release, File temp, Progress progress) throws IOException {
        HttpURLConnection connection = null;
        try {
            connection = open(release.apkUrl);
            int code = connection.getResponseCode();
            if (code != 200) throw new IOException(SERVER_ERROR);
            long total = connection.getContentLength();
            if (total <= 0) total = release.apkSize;
            if (release.apkSize <= 0) release.apkSize = total;
            try (InputStream in = connection.getInputStream(); OutputStream out = new FileOutputStream(temp)) {
                byte[] buffer = new byte[16384];
                long read = 0;
                long reported = 0;
                int count;
                while ((count = in.read(buffer)) != -1) {
                    out.write(buffer, 0, count);
                    read += count;
                    if (progress != null && (read - reported >= 256 * 1024 || read == total)) {
                        reported = read;
                        progress.onProgress(read, total);
                    }
                }
            }
        } catch (java.net.UnknownHostException | java.net.ConnectException | java.net.SocketTimeoutException
                | javax.net.ssl.SSLException error) {
            throw new IOException(NETWORK_ERROR, error);
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    static int install(Context context, File apk) {
        if (Build.VERSION.SDK_INT >= 26 && !context.getPackageManager().canRequestPackageInstalls()) {
            openInstallPermission(context);
            return INSTALL_NEED_PERMISSION;
        }
        try {
            Uri uri = UpdateFileProvider.uriFor(context, apk);
            Intent intent = new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            return INSTALL_STARTED;
        } catch (Exception ignored) {
            return INSTALL_FAILED;
        }
    }

    static void openInstallPermission(Context context) {
        try {
            Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + context.getPackageName()));
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception ignored) {
        }
    }

    private static String expectedHash(Release release) throws IOException {
        String sums = fetch(release.sumsUrl);
        for (String line : sums.split("\\r?\\n")) {
            String[] parts = line.trim().split("\\s+");
            if (parts.length >= 2 && parts[1].equalsIgnoreCase(release.apkName)) return parts[0];
        }
        return null;
    }

    private static String sha256(File file) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[16384];
            int count;
            while ((count = in.read(buffer)) != -1) digest.update(buffer, 0, count);
            StringBuilder hex = new StringBuilder();
            for (byte value : digest.digest()) hex.append(String.format(Locale.ROOT, "%02x", value));
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException error) {
            throw new IOException("校验算法不可用", error);
        }
    }

    private static int[] parse(String version) {
        if (version == null) return null;
        String[] parts = version.trim().replaceFirst("^[vV]", "").split("\\.");
        if (parts.length == 0) return null;
        int[] result = new int[3];
        try {
            for (int i = 0; i < result.length; i++)
                result[i] = i < parts.length ? Integer.parseInt(parts[i].replaceAll("[^0-9].*$", "")) : 0;
            return result;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static String fetch(String url) throws IOException {
        IOException failure = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                return fetchOnce(url);
            } catch (IOException error) {
                failure = error;
                if (attempt == 0) sleep(700);
            }
        }
        throw failure != null ? failure : new IOException(NETWORK_ERROR);
    }

    private static String fetchOnce(String url) throws IOException {
        HttpURLConnection connection = null;
        try {
            connection = open(url);
            int code = connection.getResponseCode();
            if (code != 200) throw new IOException(SERVER_ERROR);
            return read(connection.getInputStream(), 2 * 1024 * 1024);
        } catch (java.net.UnknownHostException | java.net.ConnectException | java.net.SocketTimeoutException
                | javax.net.ssl.SSLException error) {
            throw new IOException(NETWORK_ERROR, error);
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(8000);
        connection.setReadTimeout(20000);
        connection.setRequestProperty("User-Agent", USER_AGENT);
        connection.setRequestProperty("Accept", "application/json");
        connection.setInstanceFollowRedirects(true);
        return connection;
    }

    private static String read(InputStream in, int limit) throws IOException {
        try (InputStream input = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (out.size() + count > limit) throw new IOException("响应过大");
                out.write(buffer, 0, count);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
