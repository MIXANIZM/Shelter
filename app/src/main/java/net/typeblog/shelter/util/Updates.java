package net.typeblog.shelter.util;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

// New versions of this fork. A small file in its public repository says what the latest one is.
// Nothing about the user or the device is sent. Installing is up to the user, and Android itself
// refuses anything that is not signed with the same key.
public class Updates {
    private static final String LATEST = "https://raw.githubusercontent.com/MIXANIZM/Shelter/main/latest.json";
    // Nothing from anywhere else is accepted
    private static final String DOWNLOADS = "https://github.com/MIXANIZM/Shelter/releases/download/";
    private static final int MAX_INFO = 64 << 10;
    private static final int MAX_APK = 100 << 20;

    public static class Release {
        public final String version;
        final long versionCode;
        final String url;
        final String sha256;

        Release(JSONObject json) throws JSONException {
            version = json.getString("version");
            versionCode = json.getLong("versionCode");
            url = json.getString("url");
            sha256 = json.getString("sha256");
            if (!url.startsWith(DOWNLOADS) || url.contains("..") || !url.endsWith(".apk") || !sha256.matches("[0-9a-f]{64}"))
                throw new JSONException("Not a release of ours");
        }
    }

    // The latest release if it is newer than this app, else null. Not for the main thread.
    public static Release find(Context context) throws IOException {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        download(LATEST, data, MAX_INFO);
        try {
            Release release = new Release(new JSONObject(new String(data.toByteArray(), StandardCharsets.UTF_8)));
            PackageInfo own = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            return release.versionCode > own.versionCode ? release : null;
        } catch (JSONException | PackageManager.NameNotFoundException e) {
            throw new IOException(e);
        }
    }

    // Returns the APK, which is exactly what was announced. Not for the main thread.
    public static File fetch(Context context, Release release) throws IOException {
        File apk = new File(context.getCacheDir(), "update.apk");
        boolean good = false;
        try {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            try (OutputStream file = new FileOutputStream(apk)) {
                download(release.url, new OutputStream() {
                    @Override
                    public void write(int b) throws IOException {
                        write(new byte[]{(byte) b}, 0, 1);
                    }

                    @Override
                    public void write(byte[] b, int off, int len) throws IOException {
                        hash.update(b, off, len);
                        file.write(b, off, len);
                    }
                }, MAX_APK);
            }
            StringBuilder sum = new StringBuilder();
            for (byte b : hash.digest()) sum.append(String.format("%02x", b));
            if (!sum.toString().equals(release.sha256)) throw new IOException("Wrong checksum");
            PackageInfo info = context.getPackageManager().getPackageArchiveInfo(apk.getPath(), 0);
            if (info == null || !context.getPackageName().equals(info.packageName))
                throw new IOException("Another app");
            good = true;
            return apk;
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        } finally {
            if (!good) apk.delete();
        }
    }

    private static void download(String url, OutputStream out, int limit) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        try {
            connection.setConnectTimeout(15_000);
            connection.setReadTimeout(30_000);
            connection.setUseCaches(false);
            if (connection.getResponseCode() != 200)
                throw new IOException("HTTP " + connection.getResponseCode());
            try (InputStream in = connection.getInputStream()) {
                byte[] buffer = new byte[65536];
                int all = 0;
                for (int n; (n = in.read(buffer)) >= 0; ) {
                    if ((all += n) > limit) throw new IOException("Too large");
                    out.write(buffer, 0, n);
                }
            }
        } finally {
            connection.disconnect();
        }
    }
}
