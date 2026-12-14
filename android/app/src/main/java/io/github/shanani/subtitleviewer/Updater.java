package io.github.shanani.subtitleviewer;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.app.ProgressDialog;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks the latest GitHub Release of BuildConfig.UPDATE_REPO. Releases are tagged
 * "v1.0.<versionCode>"; if that number is higher than ours, offer to download the
 * attached .apk and install it with PackageInstaller (the user confirms the install).
 */
final class Updater {
    private static final String API = "https://api.github.com/repos/" + BuildConfig.UPDATE_REPO + "/releases/latest";

    private final Activity act;
    private volatile boolean busy;
    private String waitingForPermissionUrl;
    private String waitingForPermissionVersion;

    Updater(Activity act) { this.act = act; }

    void check(final boolean manual) {
        if (busy) return;
        busy = true;
        if (manual) toast("Checking for updates…");
        new Thread(() -> {
            try {
                JSONObject rel = new JSONObject(new String(get(API), "UTF-8"));
                String tag = rel.getString("tag_name");
                int code = codeOf(tag);
                String apkUrl = null;
                JSONArray assets = rel.optJSONArray("assets");
                for (int i = 0; assets != null && i < assets.length(); i++) {
                    JSONObject a = assets.getJSONObject(i);
                    if (a.getString("name").endsWith(".apk")) { apkUrl = a.getString("browser_download_url"); break; }
                }
                if (code > BuildConfig.VERSION_CODE && apkUrl != null) {
                    final String url = apkUrl, ver = tag.replaceFirst("^v", "");
                    act.runOnUiThread(() -> prompt(ver, url));
                } else if (manual) {
                    toast("You have the latest version (" + BuildConfig.VERSION_NAME + ")");
                }
            } catch (Exception e) {
                if (manual) toast("Update check failed: " + e.getMessage());
            } finally {
                busy = false;
            }
        }).start();
    }

    private static int codeOf(String tag) {
        Matcher m = Pattern.compile("(\\d+)$").matcher(tag);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    private void prompt(String version, String url) {
        if (act.isFinishing()) return;
        new AlertDialog.Builder(act)
                .setTitle("Update available")
                .setMessage("Version " + version + " is available (you have " + BuildConfig.VERSION_NAME + "). Install it now?")
                .setPositiveButton("Update", (d, w) -> startUpdate(version, url))
                .setNegativeButton("Later", null)
                .show();
    }

    private void startUpdate(String version, String url) {
        if (Build.VERSION.SDK_INT >= 26 && !act.getPackageManager().canRequestPackageInstalls()) {
            // Android 8+: the user must allow this app to install updates once.
            waitingForPermissionUrl = url;
            waitingForPermissionVersion = version;
            toast("Allow \"Install unknown apps\" for Subtitle Viewer, then go back");
            try {
                act.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + act.getPackageName())));
            } catch (Exception e) {
                waitingForPermissionUrl = null;
                toast("Open Settings › Apps › Subtitle Viewer and allow installing unknown apps");
            }
            return;
        }
        download(version, url);
    }

    /** Called from Activity.onResume: continue after the user granted the install permission. */
    void onResume() {
        if (waitingForPermissionUrl == null) return;
        String url = waitingForPermissionUrl, ver = waitingForPermissionVersion;
        waitingForPermissionUrl = null;
        if (Build.VERSION.SDK_INT < 26 || act.getPackageManager().canRequestPackageInstalls()) download(ver, url);
        else toast("Update cancelled: install permission not granted");
    }

    @SuppressWarnings("deprecation")
    private void download(String version, String url) {
        final ProgressDialog pd = new ProgressDialog(act);
        pd.setTitle("Downloading " + version);
        pd.setProgressStyle(ProgressDialog.STYLE_HORIZONTAL);
        pd.setProgressNumberFormat("%1d / %2d KB");
        pd.setCancelable(false);
        pd.show();
        new Thread(() -> {
            PackageInstaller.Session session = null;
            try {
                HttpURLConnection c = open(url);
                long total = c.getContentLengthLong();
                if (total > 0) act.runOnUiThread(() -> pd.setMax((int) (total / 1024)));

                PackageInstaller pi = act.getPackageManager().getPackageInstaller();
                PackageInstaller.SessionParams params =
                        new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                params.setAppPackageName(act.getPackageName());
                int id = pi.createSession(params);
                session = pi.openSession(id);

                try (InputStream in = c.getInputStream();
                     OutputStream out = session.openWrite("update.apk", 0, total > 0 ? total : -1)) {
                    byte[] buf = new byte[65536];
                    long done = 0;
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        done += n;
                        final int kb = (int) (done / 1024);
                        act.runOnUiThread(() -> pd.setProgress(kb));
                    }
                    session.fsync(out);
                }

                Intent cb = new Intent(act, InstallReceiver.class);
                int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
                PendingIntent pending = PendingIntent.getBroadcast(act, id, cb, flags);
                session.commit(pending.getIntentSender());
                session.close();
                session = null;
            } catch (Exception e) {
                if (session != null) session.abandon();
                toast("Update failed: " + e.getMessage());
            } finally {
                act.runOnUiThread(pd::dismiss);
            }
        }).start();
    }

    private static HttpURLConnection open(String url) throws Exception {
        // Follow redirects manually (GitHub release downloads redirect to a CDN host).
        for (int i = 0; i < 6; i++) {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setInstanceFollowRedirects(false);
            c.setRequestProperty("User-Agent", "SubtitleViewer/" + BuildConfig.VERSION_NAME);
            c.setRequestProperty("Accept", "application/vnd.github+json, application/octet-stream, */*");
            int code = c.getResponseCode();
            if (code >= 300 && code < 400) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null) throw new Exception("bad redirect");
                url = new URL(new URL(url), loc).toString();
                continue;
            }
            if (code != 200) { c.disconnect(); throw new Exception("HTTP " + code); }
            return c;
        }
        throw new Exception("too many redirects");
    }

    private static byte[] get(String url) throws Exception {
        HttpURLConnection c = open(url);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        } finally {
            c.disconnect();
        }
    }

    private void toast(String msg) {
        act.runOnUiThread(() -> Toast.makeText(act, msg, Toast.LENGTH_LONG).show());
    }
}
