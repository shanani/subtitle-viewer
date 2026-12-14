package io.github.shanani.subtitleviewer;

import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Minimal OpenSubtitles.com REST API v1 client (search + download).
 * The user's own API key / account are stored in app preferences – nothing is baked into the APK.
 */
final class OpenSubs {
    static final class Item {
        int fileId, downloads;
        long legacyId;
        String name = "", release = "", lang = "", title = "", pageUrl = "";
        boolean hearingImpaired;
    }

    static final class Err extends Exception {
        final int code;
        String step = "";          // which request failed: search / download request / file
        String detail = "";        // server header + body snippet, for diagnosis
        Err(int code, String msg) { super(msg); this.code = code; }
    }

    private static final String HOST = "api.opensubtitles.com";
    private static final long TOKEN_TTL_MS = 20L * 3600 * 1000;
    private static final int MAX_BYTES = 5 * 1024 * 1024;

    private final SharedPreferences prefs;

    OpenSubs(SharedPreferences prefs) { this.prefs = prefs; }

    String key() { return prefs.getString("osKey", ""); }
    boolean hasKey() { return !key().trim().isEmpty(); }
    boolean hasLogin() { return !prefs.getString("osUser", "").isEmpty() && !prefs.getString("osPass", "").isEmpty(); }

    void saveAccount(String key, String user, String pass) {
        prefs.edit().putString("osKey", key.trim()).putString("osUser", user.trim()).putString("osPass", pass)
                .remove("osToken").remove("osTokenT").remove("osBase").apply();
    }

    // ---------- search ----------
    List<Item> search(String query, String langs) throws Exception {
        // params lower-case and alphabetical, as the API docs ask (avoids redirects)
        StringBuilder u = new StringBuilder("https://" + HOST + "/api/v1/subtitles?");
        if (langs != null && !langs.isEmpty()) u.append("languages=").append(langs).append('&');
        u.append("order_by=download_count&query=")
                .append(URLEncoder.encode(query.toLowerCase(Locale.ROOT).trim(), "UTF-8"));
        JSONObject r = new JSONObject(new String(req("search", "GET", u.toString(), null, null, true), "UTF-8"));
        JSONArray data = r.optJSONArray("data");
        List<Item> out = new ArrayList<>();
        for (int i = 0; data != null && i < data.length() && out.size() < 40; i++) {
            JSONObject a = data.getJSONObject(i).optJSONObject("attributes");
            if (a == null) continue;
            JSONArray files = a.optJSONArray("files");
            if (files == null || files.length() == 0) continue;
            JSONObject f = files.getJSONObject(0);
            Item it = new Item();
            it.fileId = f.optInt("file_id");
            it.name = f.optString("file_name", "subtitle.srt");
            it.release = a.optString("release", it.name);
            it.lang = a.optString("language", "");
            it.downloads = a.optInt("download_count");
            it.hearingImpaired = a.optBoolean("hearing_impaired");
            it.pageUrl = a.optString("url", "");
            it.legacyId = a.optLong("legacy_subtitle_id", 0);
            JSONObject fd = a.optJSONObject("feature_details");
            if (fd != null) it.title = fd.optString("title", "") + (fd.optInt("year") > 0 ? " (" + fd.optInt("year") + ")" : "");
            if (it.fileId > 0) out.add(it);
        }
        return out;
    }

    // ---------- download ----------
    /** @param nameOut receives the suggested file name in [0] */
    byte[] download(int fileId, String[] nameOut) throws Exception {
        // Every POST /download is counted against the user's daily quota, so it is sent ONCE (no 5xx retries).
        String body = new JSONObject().put("file_id", fileId).put("sub_format", "srt").toString();
        JSONObject r;
        try {
            r = new JSONObject(new String(req("download", "POST", "https://" + base() + "/api/v1/download", body, token(), true, false), "UTF-8"));
        } catch (Err e) {
            if (e.code != 401 || !hasLogin()) throw e;
            prefs.edit().remove("osToken").remove("osTokenT").apply();           // token expired: log in again, once
            r = new JSONObject(new String(req("download", "POST", "https://" + base() + "/api/v1/download", body, token(), true, false), "UTF-8"));
        }
        String link = r.optString("link", "");
        if (link.isEmpty()) throw new Err(0, r.optString("message", "no download link"));
        nameOut[0] = r.optString("file_name", "subtitle.srt");
        return req("file", "GET", link, null, null, false);     // file host: no API key / token sent
    }

    // ---------- direct (legacy) download: no API, no login, no quota ----------
    static String directUrl(long legacyId) { return "https://dl.opensubtitles.org/en/download/sub/" + legacyId; }

    byte[] downloadDirect(long legacyId, String[] nameOut) throws Exception {
        return extract(req("direct", "GET", directUrl(legacyId), null, null, false), nameOut);
    }

    /** The direct link serves a zip (or gzip / plain .srt). Returns the subtitle bytes. */
    static byte[] extract(byte[] d, String[] nameOut) throws Exception {
        if (d.length > 3 && d[0] == 'P' && d[1] == 'K') {
            byte[] best = null;
            String bestName = null;
            try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(d))) {
                ZipEntry e;
                while ((e = z.getNextEntry()) != null) {
                    String n = e.getName().toLowerCase(Locale.ROOT);
                    if (e.isDirectory() || !(n.endsWith(".srt") || n.endsWith(".sub") || n.endsWith(".txt") || n.endsWith(".ass") || n.endsWith(".ssa") || n.endsWith(".vtt") || n.endsWith(".sbv"))) continue;
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buf = new byte[16384];
                    int k;
                    while ((k = z.read(buf)) > 0) out.write(buf, 0, k);
                    if (best == null || out.size() > best.length) { best = out.toByteArray(); bestName = e.getName(); }
                }
            }
            if (best == null) throw new Err(0, "no subtitle inside the zip");
            nameOut[0] = bestName;
            return best;
        }
        if (d.length > 2 && (d[0] & 0xFF) == 0x1F && (d[1] & 0xFF) == 0x8B) {
            try (GZIPInputStream g = new GZIPInputStream(new ByteArrayInputStream(d))) { return readAll(g); }
        }
        int i = 0;
        while (i < d.length && (d[i] == ' ' || d[i] == '\n' || d[i] == '\r' || d[i] == '\t')) i++;
        if (i < d.length && d[i] == '<') throw new Err(0, "the site returned a web page instead of the file");
        return d;
    }

    private String base() {
        String b = prefs.getString("osBase", "");
        return b.isEmpty() ? HOST : b;
    }

    private String token() throws Exception {
        String t = prefs.getString("osToken", "");
        long when = prefs.getLong("osTokenT", 0);
        if (!t.isEmpty() && System.currentTimeMillis() - when < TOKEN_TTL_MS) return t;
        if (!hasLogin()) return null;          // anonymous: API key only
        JSONObject body = new JSONObject().put("username", prefs.getString("osUser", "")).put("password", prefs.getString("osPass", ""));
        JSONObject r = new JSONObject(new String(req("login", "POST", "https://" + HOST + "/api/v1/login", body.toString(), null, true), "UTF-8"));
        t = r.optString("token", "");
        if (t.isEmpty()) throw new Err(401, "login failed");
        String b = r.optString("base_url", "");
        prefs.edit().putString("osToken", t).putLong("osTokenT", System.currentTimeMillis()).putString("osBase", b).apply();
        return t;
    }

    // ---------- http ----------
    private byte[] req(String step, String method, String url, String body, String bearer, boolean api) throws Exception {
        return req(step, method, url, body, bearer, api, true);
    }

    /** @param retry retry on 502/503/504 (never for requests that consume quota) */
    private byte[] req(String step, String method, String url, String body, String bearer, boolean api, boolean retry) throws Exception {
        Err last = null;
        for (int attempt = 0; attempt < (retry ? 3 : 1); attempt++) {
            try {
                return request(method, url, body, bearer, api);
            } catch (Err e) {
                e.step = step;
                last = e;
                if (e.code != 502 && e.code != 503 && e.code != 504) throw e;     // only retry "server busy"
                try { Thread.sleep(1500L * (attempt + 1)); } catch (InterruptedException ie) { throw e; }
            }
        }
        throw last;
    }

    private byte[] request(String method, String url, String body, String bearer, boolean api) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        // the API wants "AppName vX"; the file host is a plain download server, so look like a normal client there
        c.setRequestProperty("User-Agent", api ? "SubtitleViewer v" + BuildConfig.VERSION_NAME
                : "Mozilla/5.0 (Linux; Android 14) SubtitleViewer/" + BuildConfig.VERSION_NAME);
        c.setRequestProperty("Accept", api ? "application/json, */*" : "*/*");
        if (api) c.setRequestProperty("Api-Key", key());
        if (bearer != null) c.setRequestProperty("Authorization", "Bearer " + bearer);
        if (body != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            try (OutputStream o = c.getOutputStream()) { o.write(body.getBytes("UTF-8")); }
        }
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        byte[] data = in == null ? new byte[0] : readAll(in);
        String srv = c.getHeaderField("Server");
        c.disconnect();
        if (code >= 400) {
            String msg = "HTTP " + code, detail = "";
            String text = new String(data, "UTF-8");
            try {
                JSONObject j = new JSONObject(text);
                msg = j.optString("message", msg);
                if (j.has("errors")) detail = j.optString("errors");
            } catch (Exception ex) {
                detail = text.replaceAll("<[^>]*>", " ").replaceAll("\\s+", " ").trim();
                if (detail.length() > 100) detail = detail.substring(0, 100);
            }
            Err e = new Err(code, msg);
            e.detail = ((srv != null ? "srv=" + srv + " " : "") + detail).trim();
            throw e;
        }
        return data;
    }

    private static byte[] readAll(InputStream in) throws Exception {
        try (InputStream i = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = i.read(buf)) > 0) {
                out.write(buf, 0, n);
                if (out.size() > MAX_BYTES) throw new Err(0, "file too large");
            }
            return out.toByteArray();
        }
    }

    // ---------- title cleanup ----------
    private static final Pattern TAGS = Pattern.compile(
            "(?i)\\b(2160p|1080p|1080i|720p|480p|4k|uhd|web-?dl|web-?rip|blu-?ray|br-?rip|bd-?rip|hd-?rip|hdtv|dvd-?rip|x264|x265|h\\.?264|h\\.?265|hevc|aac|ddp?5|amzn|nf|hdr)\\b");

    /** "Some.Movie.2019.1080p.WEB-DL.x264.mkv" -> "Some Movie 2019" */
    static String cleanTitle(String s) {
        if (s == null) return "";
        s = s.replaceAll("(?i)\\.(srt|mkv|mp4|avi|m4v|webm|mov)$", "");
        s = s.replaceAll("(?i)[ ._-](ar|en|eng|ara|arabic|english)$", "");   // trailing language tag of subtitle files
        s = s.replaceAll("\\[[^\\]]*\\]", " ").replaceAll("[._]+", " ");
        Matcher m = TAGS.matcher(s);
        if (m.find()) s = s.substring(0, m.start());
        return s.replaceAll("\\s+", " ").trim();
    }
}
