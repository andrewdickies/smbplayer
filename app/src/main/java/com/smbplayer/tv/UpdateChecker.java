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

/** Manual update check against the project's Gitee releases. */
final class UpdateChecker {
    static final int INSTALL_STARTED = 0;
    static final int INSTALL_NEED_PERMISSION = 1;
    static final int INSTALL_FAILED = 2;

    private static final String API = "https://gitee.com/api/v5/repos/suhangdd/smbplayer/releases?per_page=50";
    private static final String USER_AGENT = "smbplayer-updater";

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
        HttpURLConnection connection = open(API);
        try {
            int code = connection.getResponseCode();
            String body = read(connection.getInputStream(), 2 * 1024 * 1024);
            if (code != 200) throw new IOException("Gitee 返回 " + code);
            JSONArray releases = new JSONArray(body);
            Release best = null;
            for (int i = 0; i < releases.length(); i++) {
                JSONObject json = releases.getJSONObject(i);
                if (json.optBoolean("prerelease", false)) continue;
                Release release;
                try {
                    release = parse(json);
                } catch (RuntimeException broken) {
                    continue;
                }
                if (release != null && (best == null || isNewer(release.version, best.version))) best = release;
            }
            if (best == null) throw new IOException("没有可用的发行版");
            return best;
        } catch (org.json.JSONException error) {
            throw new IOException("更新信息解析失败", error);
        } finally {
            connection.disconnect();
        }
    }

    private static Release parse(JSONObject json) throws org.json.JSONException {
        Release release = new Release();
        release.version = json.optString("tag_name", "").replaceFirst("^[vV]", "");
        release.notes = json.optString("body", "").trim();
        JSONArray assets = json.optJSONArray("assets");
        if (assets == null) return null;
        for (int i = 0; i < assets.length(); i++) {
            JSONObject asset = assets.getJSONObject(i);
            String name = asset.optString("name", "");
            if (name.endsWith("-armeabi-v7a.apk")) {
                release.apkName = name;
                release.apkUrl = asset.optString("browser_download_url", "");
                release.apkSize = asset.optLong("size", 0);
            } else if ("SHA256SUMS".equals(name) || name.startsWith("SHA256SUMS")) {
                if (release.sumsUrl == null || "SHA256SUMS".equals(name)) release.sumsUrl = asset.optString("browser_download_url", "");
            }
        }
        if (isBlank(release.version) || isBlank(release.apkUrl) || isBlank(release.sumsUrl)) return null;
        return release;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isEmpty();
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
        HttpURLConnection connection = open(release.apkUrl);
        try {
            int code = connection.getResponseCode();
            if (code != 200) throw new IOException("下载返回 " + code);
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
        } finally {
            connection.disconnect();
        }
        String actual = sha256(temp);
        if (!expected.equalsIgnoreCase(actual)) {
            temp.delete();
            throw new IOException("更新包校验失败");
        }
        if (!temp.renameTo(target)) {
            temp.delete();
            throw new IOException("无法保存更新包");
        }
        return target;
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
        HttpURLConnection connection = open(release.sumsUrl);
        try {
            if (connection.getResponseCode() != 200) return null;
            String sums = read(connection.getInputStream(), 64 * 1024);
            for (String line : sums.split("\\r?\\n")) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length >= 2 && parts[1].equalsIgnoreCase(release.apkName)) return parts[0];
            }
            return null;
        } finally {
            connection.disconnect();
        }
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

    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(30000);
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
