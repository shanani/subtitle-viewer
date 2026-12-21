package io.github.shanani.subtitleviewer;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.util.TypedValue;
import android.view.DisplayCutout;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.view.ViewGroup;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Native full-screen SRT subtitle player (phones, tablets, Android TV). */
public class MainActivity extends Activity {
    private static final int REQ_PICK = 1;
    private static final int MAX_FILE = 20 * 1024 * 1024;
    private static final float LSM = 1.2f;       // line-spacing multiplier
    private static final double STEP = 5;         // seconds per seek tap
    private static final long HIDE_MS = 4000;

    // views
    private View root, topBar, bottomBar;
    private TextView sub, fname, curT, durT, offV, badgeL, badgeR, flash;
    private Button playBtn, openBtn;
    private SeekBar seekBar;

    // state
    private SharedPreferences prefs;
    private List<Srt.Cue> cues = new ArrayList<>();
    private Srt.Info info = new Srt.Info();
    private String curName = "";
    private double dur, offset, base;
    private boolean playing, dragging;
    private long t0;
    private int curIdx = -2;
    private float baseFs = 40;
    private int lastW, lastH;
    private boolean hintShown = true;

    // settings
    private int scale = 100;
    private int color = Color.WHITE;
    private String dirMode = "auto", fixMode = "auto";

    private final Handler h = new Handler(Looper.getMainLooper());
    private Updater updater;
    private android.app.Dialog settingsDialog;
    private PlayerSync sync;
    private byte[] rawBytes;          // the loaded file as bytes, so it can be re-decoded with another encoding
    private OpenSubs subs;
    private View syncBtn;
    private boolean pendingSync, unknownWarned;
    private int saveTick;
    private long lastActiveAt;
    private boolean keepOn;
    private static final long AWAKE_GRACE_MS = 2 * 60 * 1000;

    private final Runnable hideRunnable = this::hideUI;
    private final Runnable loop = new Runnable() {
        @Override public void run() {
            if (sync != null && sync.active()) syncTick();
            if (sync != null && sync.isWanted()) autoSwitchTick();
            updateKeepAwake();
            render();
            if (++saveTick >= 40) { saveTick = 0; savePos(); }
            h.postDelayed(this, 50);
        }
    };

    // ---------- lifecycle ----------
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        lastActiveAt = SystemClock.uptimeMillis();       // keep-awake is managed in updateKeepAwake()
        setContentView(R.layout.activity_main);
        prefs = getSharedPreferences("srtViewer", MODE_PRIVATE);
        scale = prefs.getInt("scale", 100);
        color = prefs.getInt("color", Color.WHITE);
        dirMode = prefs.getString("dir", "auto");
        fixMode = prefs.getString("fix", "auto");

        root = findViewById(R.id.root);
        topBar = findViewById(R.id.top);
        bottomBar = findViewById(R.id.bar);
        sub = findViewById(R.id.sub);
        fname = findViewById(R.id.fname);
        curT = findViewById(R.id.cur);
        durT = findViewById(R.id.dur);
        offV = findViewById(R.id.offV);
        badgeL = findViewById(R.id.seekL);
        badgeR = findViewById(R.id.seekR);
        flash = findViewById(R.id.flash);
        playBtn = findViewById(R.id.play);
        openBtn = findViewById(R.id.open);
        seekBar = findViewById(R.id.seek);
        sub.setLineSpacing(0, LSM);
        sub.setGravity(Gravity.CENTER);
        sub.setTextAlignment(View.TEXT_ALIGNMENT_CENTER);
        if (Build.VERSION.SDK_INT >= 23) {
            sub.setBreakStrategy(Layout.BREAK_STRATEGY_BALANCED);          // two lines of similar width look centred
            sub.setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE);
        }
        sub.setTextColor(color);

        keepClearOfCutout();
        hideSystemBars();
        wireControls();
        updater = new Updater(this);
        syncBtn = findViewById(R.id.syncBtn);
        sync = new PlayerSync(this, h, new PlayerSync.Host() {
            @Override public void onSyncChanged() { syncBtn.setSelected(sync.active()); }
            @Override public void onSessionsChanged() { if (sync.isWanted() && !sync.active()) chooseAndAttach(false); }
        });
        syncBtn.setOnClickListener(v -> onSyncClicked());
        syncBtn.setOnLongClickListener(v -> { showPlayerPicker(); return true; });      // long-press: switch player
        subs = new OpenSubs(prefs);
        findViewById(R.id.searchBtn).setOnClickListener(v -> onSearchClicked());

        root.addOnLayoutChangeListener((v, l, t, r, bt, ol, ot, or, ob) -> {
            int w = r - l, hh = bt - t;
            if (w != lastW || hh != lastH) { lastW = w; lastH = hh; root.post(this::relayout); }
        });

        showHint(getString(R.string.pick_hint));
        byte[] last = readLast();
        if (last != null) {
            rawBytes = last;
            loadText(prefs.getString("srtName", "subtitle.srt"), Srt.decode(last, prefs.getString("enc", "auto")), true);
        } else {
            String savedText = prefs.getString("srtText", null);       // older versions stored the text itself
            if (savedText != null) loadText(prefs.getString("srtName", "subtitle.srt"), savedText, true);
        }
        handleIntent(getIntent());
        showUI();
        updater.check(false);
        // re-arm sync from last time (only if the permission is still granted)
        if (prefs.getBoolean("syncOn", false) && PlayerSync.hasAccess(this)) { sync.setWanted(); chooseAndAttach(false); }
    }

    @Override protected void onResume() {
        super.onResume();
        lastActiveAt = SystemClock.uptimeMillis();
        hideSystemBars();
        updater.onResume();
        if (pendingSync && PlayerSync.hasAccess(this)) { pendingSync = false; startSync(); }
        h.post(loop);
    }

    @Override protected void onPause() {
        h.removeCallbacks(loop);
        savePos();
        super.onPause();
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        setIntent(i);
        handleIntent(i);
    }

    /** Fold / unfold / rotate / split-screen: re-fit everything to the new window size. */
    @Override public void onConfigurationChanged(android.content.res.Configuration c) {
        super.onConfigurationChanged(c);
        hideSystemBars();
        root.post(this::relayout);
        if (settingsDialog != null && settingsDialog.isShowing()) root.post(this::showSettings);  // rebuild at the new width
    }

    @Override public void onWindowFocusChanged(boolean f) {
        super.onWindowFocusChanged(f);
        if (f) hideSystemBars();
    }

    // ---------- wiring ----------
    private void wireControls() {
        openBtn.setOnClickListener(v -> openPicker());
        openBtn.setOnLongClickListener(v -> { showHistory(); return true; });
        fname.setClickable(true);
        fname.setOnClickListener(v -> showHistory());
        findViewById(R.id.gear).setOnClickListener(v -> showSettings());
        findViewById(R.id.restart).setOnClickListener(v -> { seek(0); showUI(); });
        playBtn.setOnClickListener(v -> toggle());
        for (int[] o : new int[][]{{R.id.offM2, -20}, {R.id.offM05, -5}, {R.id.offP05, 5}, {R.id.offP2, 20}}) {
            final int d = o[1];
            findViewById(o[0]).setOnClickListener(v -> { offset = Math.round((offset + d / 10.0) * 10) / 10.0; offsetChanged(); });
        }
        findViewById(R.id.offReset).setOnClickListener(v -> { offset = 0; offsetChanged(); });

        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                if (fromUser) { seek(p / 10.0); showUI(); }
            }
            @Override public void onStartTrackingTouch(SeekBar s) { dragging = true; }
            @Override public void onStopTrackingTouch(SeekBar s) { dragging = false; }
        });

        // taps on the subtitle area: show controls; double tap left/right = -/+5s (keep tapping to add more)
        sub.setOnTouchListener(new View.OnTouchListener() {
            private long lastTapT; private int lastSide;
            @Override public boolean onTouch(View v, MotionEvent e) {
                if (e.getAction() == MotionEvent.ACTION_DOWN) return true;
                if (e.getAction() != MotionEvent.ACTION_UP) return true;
                showUI();
                float x = e.getX() / Math.max(1, v.getWidth());
                int side = x < 0.35f ? -1 : x > 0.65f ? 1 : 0;
                long t = SystemClock.uptimeMillis();
                if (side == 0) { lastSide = 0; return true; }
                if (streakSide == side && t < streakUntil) { stepSeek(side); return true; }
                if (lastSide == side && t - lastTapT < 300) { lastSide = 0; streakUntil = 0; stepSeek(side); return true; }
                lastSide = side; lastTapT = t;
                return true;
            }
        });
    }

    private int streakSide;
    private long streakUntil;
    private double streakTotal;

    // ---------- file loading ----------
    private void openPicker() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
        try { startActivityForResult(i, REQ_PICK); return; } catch (ActivityNotFoundException ignored) { }
        i = new Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
        try { startActivityForResult(i, REQ_PICK); }
        catch (ActivityNotFoundException e) { toast(getString(R.string.no_picker)); }
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        if (req == REQ_PICK && res == RESULT_OK && data != null && data.getData() != null) openUri(data.getData());
        else super.onActivityResult(req, res, data);
    }

    private void handleIntent(Intent in) {
        if (in == null) return;
        Uri u = null;
        if (Intent.ACTION_VIEW.equals(in.getAction())) u = in.getData();
        else if (Intent.ACTION_SEND.equals(in.getAction())) u = in.getParcelableExtra(Intent.EXTRA_STREAM);
        if (u != null) openUri(u);
    }

    private void openUri(final Uri u) {
        new Thread(() -> {
            try {
                String name = displayName(u);
                String[] nm = new String[1];
                final byte[] data = OpenSubs.extract(readAll(u), nm);          // opens .zip / .gz too
                final String fn = nm[0] != null ? nm[0].substring(nm[0].lastIndexOf('/') + 1) : name;
                runOnUiThread(() -> loadBytes(fn, data, false));
            } catch (Exception e) {
                runOnUiThread(() -> toast(getString(R.string.open_failed) + ": " + e.getMessage()));
            }
        }).start();
    }

    private String displayName(Uri u) {
        String name = null;
        if ("content".equals(u.getScheme())) {
            try (Cursor c = getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst()) name = c.getString(0);
            } catch (Exception ignored) { }
        }
        if (name == null) name = u.getLastPathSegment();
        return name != null ? name : "subtitle.srt";
    }

    private byte[] readAll(Uri u) throws Exception {
        try (InputStream in = getContentResolver().openInputStream(u)) {
            if (in == null) throw new Exception("cannot read file");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                if (out.size() > MAX_FILE) throw new Exception("file too large");
            }
            return out.toByteArray();
        }
    }

    private boolean loadBytes(String name, byte[] data, boolean restore) {
        boolean ok = loadText(name, Srt.decode(data, prefs.getString("enc", "auto")), restore);
        if (ok && !restore) {
            rawBytes = data;
            addHistory(name, data);
            try (java.io.FileOutputStream o = openFileOutput("last.bin", MODE_PRIVATE)) { o.write(data); } catch (Exception ignored) { }
        }
        return ok;
    }

    // ---------- history (last 10 subtitles, kept in app storage) ----------
    private static final int HISTORY_MAX = 10;

    private java.io.File historyDir() {
        java.io.File d = new java.io.File(getFilesDir(), "history");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private void addHistory(String name, byte[] data) {
        try {
            String key = name + "|" + data.length + "|" + java.util.Arrays.hashCode(data);
            String file = "h" + Integer.toHexString(key.hashCode()) + "_" + data.length + ".bin";
            org.json.JSONArray old = new org.json.JSONArray(prefs.getString("history", "[]"));
            org.json.JSONArray neu = new org.json.JSONArray();
            neu.put(new org.json.JSONObject().put("k", key).put("n", name).put("t", System.currentTimeMillis()).put("f", file));
            List<String> drop = new ArrayList<>();
            for (int i = 0; i < old.length(); i++) {
                org.json.JSONObject o = old.getJSONObject(i);
                if (o.getString("k").equals(key)) continue;                   // same file again: moves to the top
                if (neu.length() < HISTORY_MAX) neu.put(o); else drop.add(o.getString("f"));
            }
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(new java.io.File(historyDir(), file))) { out.write(data); }
            for (String f : drop) new java.io.File(historyDir(), f).delete();
            prefs.edit().putString("history", neu.toString()).apply();
        } catch (Exception ignored) { }
    }

    private void showHistory() {
        final org.json.JSONArray a;
        try { a = new org.json.JSONArray(prefs.getString("history", "[]")); } catch (Exception e) { toast(getString(R.string.history_empty)); return; }
        if (a.length() == 0) { toast(getString(R.string.history_empty)); return; }
        int n = a.length();
        String[] labels = new String[n + 2];
        Runnable[] acts = new Runnable[n + 2];
        for (int i = 0; i < n; i++) {
            try {
                final org.json.JSONObject o = a.getJSONObject(i);
                final String name = o.getString("n"), file = o.getString("f");
                labels[i] = (name.equals(curName) ? "✓  " : "") + name;
                acts[i] = () -> {
                    try (InputStream in = new java.io.FileInputStream(new java.io.File(historyDir(), file))) {
                        ByteArrayOutputStream out = new ByteArrayOutputStream();
                        byte[] buf = new byte[16384];
                        int k;
                        while ((k = in.read(buf)) > 0) out.write(buf, 0, k);
                        loadBytes(name, out.toByteArray(), false);
                    } catch (Exception e) { toast(getString(R.string.open_failed)); }
                };
            } catch (Exception e) { labels[i] = "?"; }
        }
        labels[n] = getString(R.string.history_clear);
        acts[n] = () -> {
            java.io.File[] fs = historyDir().listFiles();
            if (fs != null) for (java.io.File f : fs) f.delete();
            prefs.edit().remove("history").apply();
        };
        labels[n + 1] = getString(R.string.cancel);
        cardDialog(getString(R.string.history_title), null, labels, acts, -1);
    }

    private byte[] readLast() {
        try (InputStream in = openFileInput("last.bin")) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.size() > 0 ? out.toByteArray() : null;
        } catch (Exception e) {
            return null;
        }
    }

    private boolean loadText(String name, String text, boolean restore) {
        List<Srt.Cue> parsed = Srt.parse(text);
        if (parsed.isEmpty()) { showHint(getString(R.string.no_subs)); return false; }
        cues = parsed;
        curName = name;
        fname.setText(name);
        dur = cues.get(cues.size() - 1).e + 2;
        seekBar.setMax((int) Math.round(dur * 10));
        durT.setText(fmt(dur));
        info = Srt.prepare(cues, dirMode, fixMode);
        hintShown = false;

        double pos = 0;
        offset = 0;
        if (restore || name.equals(prefs.getString("posName", ""))) {
            if (name.equals(prefs.getString("posName", ""))) {
                pos = prefs.getFloat("posT", 0);
                offset = prefs.getFloat("posOffset", 0);
            }
        }
        if (!restore) {
            prefs.edit().putString("srtName", name).remove("srtText").apply();
        }
        offV(); pause(); seekLocal(pos);
        relayout();
        return true;
    }

    private void savePos() {
        if (cues.isEmpty()) return;
        prefs.edit().putString("posName", curName).putFloat("posT", (float) now()).putFloat("posOffset", (float) offset).apply();
    }

    // ---------- layout / font ----------
    private void showHint(String msg) {
        hintShown = true;
        cues = new ArrayList<>();
        curIdx = -2;
        sub.setTextDirection(View.TEXT_DIRECTION_RTL);
        sub.setTextColor(0xFF777777);
        sub.setTypeface(null, android.graphics.Typeface.NORMAL);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_PX, Math.min(root.getWidth() > 0 ? root.getWidth() : 1000,
                root.getHeight() > 0 ? root.getHeight() : 1000) * 0.05f);
        sub.setText(msg);
    }

    private float availW() { return sub.getWidth() - sub.getPaddingLeft() - sub.getPaddingRight(); }
    private float availH() { return sub.getHeight() - sub.getPaddingTop() - sub.getPaddingBottom(); }

    @SuppressWarnings("deprecation")
    private boolean fits(CharSequence text, float px) {
        TextPaint p = new TextPaint(sub.getPaint());
        p.setTextSize(px);
        StaticLayout l = new StaticLayout(text, p, (int) availW(), Layout.Alignment.ALIGN_CENTER, LSM, 0f, false);
        return l.getLineCount() <= 2 && l.getHeight() <= availH() + 2;
    }

    private float maxFit(CharSequence text, float hi) {
        int lo = 6, high = (int) hi;
        while (lo < high) {
            int mid = (lo + high + 1) / 2;
            if (fits(text, mid)) lo = mid; else high = mid - 1;
        }
        return lo;
    }

    /** Biggest size where the longest lines still fit in 2 rows; recomputed only when the screen size changes. */
    private void computeBase() {
        float fs = (float) Math.floor(availH() / (LSM * 2));
        if (!cues.isEmpty()) {
            List<Srt.Cue> a = new ArrayList<>(cues), c2 = new ArrayList<>(cues);
            Collections.sort(a, (x, y) -> y.maxLen - x.maxLen);
            Collections.sort(c2, (x, y) -> y.text.length() - x.text.length());
            List<Srt.Cue> top = new ArrayList<>(a.subList(0, Math.min(30, a.size())));
            for (Srt.Cue c : c2.subList(0, Math.min(30, c2.size()))) if (!top.contains(c)) top.add(c);
            for (Srt.Cue c : top) fs = Math.min(fs, maxFit(c.text, fs));
        }
        baseFs = Math.max(6, fs);
    }

    private void relayout() {
        if (root.getWidth() == 0) return;
        int pad = Math.max(dp(8), (int) (root.getWidth() * 0.02f));
        int padV = Math.max(dp(8), (int) (root.getHeight() * 0.02f));
        sub.setPadding(pad, padV, pad, padV);
        if (hintShown) { showHint(sub.getText().length() > 0 ? sub.getText().toString() : getString(R.string.pick_hint)); return; }
        sub.post(() -> { computeBase(); curIdx = -2; render(); });
    }

    private void applyFont() {
        if (hintShown) return;
        sub.setTextColor(color);
        sub.setTypeface(null, android.graphics.Typeface.BOLD);
        float fs = Math.max(6, Math.round(baseFs * scale / 100f));
        if (!fits(sub.getText(), fs)) fs = maxFit(sub.getText(), fs);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_PX, fs);
    }

    /** Screen stays on while playing (or following a playing player) and for 2 minutes after; then the normal timeout applies. */
    private void updateKeepAwake() {
        long now = SystemClock.uptimeMillis();
        if (playing) lastActiveAt = now;
        boolean want = playing || now - lastActiveAt < AWAKE_GRACE_MS;
        if (want == keepOn) return;
        keepOn = want;
        if (want) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    // ---------- playback ----------
    private double now() { return playing ? base + (SystemClock.elapsedRealtime() - t0) / 1000.0 : base; }

    private void render() {
        if (cues.isEmpty()) return;
        double t = now();
        if (playing && t >= dur && !sync.active()) { pause(); base = t = dur; }
        int i = Srt.find(cues, t - offset);
        if (i != curIdx) {
            curIdx = i;
            boolean rtl = i >= 0 ? cues.get(i).rtl : info.fileRtl;
            sub.setTextDirection(rtl ? View.TEXT_DIRECTION_RTL : View.TEXT_DIRECTION_LTR);
            sub.setText(i >= 0 ? cues.get(i).text : "");
            applyFont();
        }
        if (!dragging) seekBar.setProgress((int) Math.round(t * 10));
        curT.setText(fmt(t));
    }

    private void play() {
        if (cues.isEmpty()) return;
        if (base >= dur) base = 0;
        t0 = SystemClock.elapsedRealtime();
        playing = true;
        playBtn.setText("❚❚");
        showUI();
    }

    private void pause() {
        base = now();
        playing = false;
        playBtn.setText("▶");
        showUI();
        savePos();
    }

    private void toggle() {
        if (sync.active()) { sync.playPause(); showUI(); return; }   // the player is the master
        if (playing) pause(); else play();
    }

    private void seek(double t) {
        if (sync.active()) sync.seekTo(t);
        seekLocal(t);
    }

    private void seekLocal(double t) {
        base = Math.max(0, Math.min(dur, t));
        t0 = SystemClock.elapsedRealtime();
        curIdx = -2;
        render();
    }

    private void offV() { offV.setText((offset > 0 ? "+" : "") + String.format(Locale.US, "%.1fs", offset)); }

    private void offsetChanged() {
        offV(); curIdx = -2; render(); savePos(); showUI();
        showBadge(flash, "Timing " + offV.getText(), 900);
    }

    private void stepSeek(int side) {
        if (cues.isEmpty()) return;
        double d = side * STEP;
        seek(now() + d);
        long t = SystemClock.uptimeMillis();
        if (streakSide != side || t > streakUntil) streakTotal = 0;
        streakSide = side;
        streakTotal += d;
        streakUntil = t + 700;
        if (side < 0) showBadge(badgeL, "⏪ " + (int) (-streakTotal) + "s", 700);
        else showBadge(badgeR, (int) streakTotal + "s ⏩", 700);
    }

    private void showBadge(TextView v, String text, long ms) {
        v.setText(text);
        v.animate().cancel();
        v.setAlpha(1f);
        v.animate().alpha(0f).setStartDelay(ms).setDuration(250).start();
    }

    // ---------- controls visibility ----------
    private boolean uiVisible() { return topBar.getVisibility() == View.VISIBLE; }

    private void showUI() {
        topBar.setVisibility(View.VISIBLE);
        bottomBar.setVisibility(View.VISIBLE);
        h.removeCallbacks(hideRunnable);
        h.postDelayed(hideRunnable, HIDE_MS);
    }

    private void hideUI() {
        if (!playing) { h.postDelayed(hideRunnable, HIDE_MS); return; }
        topBar.setVisibility(View.INVISIBLE);
        bottomBar.setVisibility(View.INVISIBLE);
        View f = getCurrentFocus();
        if (f != null) f.clearFocus();
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        if (e.getAction() == KeyEvent.ACTION_DOWN) {
            int k = e.getKeyCode();
            switch (k) {
                case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE: case KeyEvent.KEYCODE_SPACE: toggle(); return true;
                case KeyEvent.KEYCODE_MEDIA_PLAY: play(); return true;
                case KeyEvent.KEYCODE_MEDIA_PAUSE: case KeyEvent.KEYCODE_MEDIA_STOP: pause(); return true;
                case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD: stepSeek(1); return true;
                case KeyEvent.KEYCODE_MEDIA_REWIND: stepSeek(-1); return true;
                default: break;
            }
            if (!uiVisible()) {
                // controls hidden: the remote works like a player
                switch (k) {
                    case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: case KeyEvent.KEYCODE_NUMPAD_ENTER:
                        toggle(); return true;
                    case KeyEvent.KEYCODE_DPAD_LEFT: stepSeek(-1); return true;
                    case KeyEvent.KEYCODE_DPAD_RIGHT: stepSeek(1); return true;
                    case KeyEvent.KEYCODE_DPAD_UP: case KeyEvent.KEYCODE_DPAD_DOWN:
                        showUI(); playBtn.requestFocus(); return true;
                    case KeyEvent.KEYCODE_BACK: break;
                    default: showUI(); return true;
                }
            } else {
                showUI();
            }
        }
        return super.dispatchKeyEvent(e);
    }

    // ---------- subtitle search (OpenSubtitles) ----------
    private void onSearchClicked() {
        if (!subs.hasKey()) showAccountDialog(true); else showSearchDialog(guessQuery());
    }

    /**
     * What the search box starts with: a NEW video in the synced player (different from the one we last
     * used), otherwise the last thing the user searched for, otherwise the loaded file's name.
     */
    private String guessQuery() {
        String player = sync.active() ? OpenSubs.cleanTitle(sync.title()) : "";
        if (!player.isEmpty() && !player.equals(prefs.getString("osPlayerTitle", ""))) {
            prefs.edit().putString("osPlayerTitle", player).apply();
            return player;
        }
        String last = prefs.getString("osQuery", "");
        if (!last.isEmpty()) return last;
        return OpenSubs.cleanTitle(curName);
    }

    private String explain(Exception e) {
        if (e instanceof OpenSubs.Err) {
            OpenSubs.Err oe = (OpenSubs.Err) e;
            int c = oe.code;
            if ((c == 502 || c == 503 || c == 504) && oe.detail.toLowerCase(Locale.ROOT).contains("cloudflare"))
                return getString(R.string.os_cf) + "\n[" + c + " · " + oe.step + "]";
            if (c == 502 || c == 503 || c == 504)
                return getString(R.string.os_busy) + " [" + c + " · " + oe.step + " · login=" + (subs.hasLogin() ? "✔" : "✘")
                        + (oe.getMessage() == null ? "" : " · " + oe.getMessage()) + (oe.detail.isEmpty() ? "" : " · " + oe.detail) + "]" + (subs.hasLogin() ? "" : "\n" + getString(R.string.os_busy_hint));
            if ((c == 401 || c == 403 || c == 406) && !subs.hasLogin()) return getString(R.string.os_need_login);
            if (c == 401 || c == 403) return getString(R.string.os_bad_login);
            if (c == 406) return getString(R.string.os_quota);
            if (c == 429) return getString(R.string.os_rate);
            return String.valueOf(e.getMessage());
        }
        if (e instanceof java.io.IOException) return getString(R.string.os_net);
        return String.valueOf(e.getMessage());
    }

    private LinearLayout newCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        card.setBackground(shape(C_CARD, 22, 0, 0));
        card.setPadding(dp(22), dp(18), dp(22), dp(20));
        return card;
    }

    private void present(android.app.Dialog d, LinearLayout card, boolean keyboard) {
        int screenW = root.getWidth() > 0 ? root.getWidth() : getResources().getDisplayMetrics().widthPixels;
        ScrollView sv = capScroll();
        sv.setVerticalScrollBarEnabled(false);
        sv.setFillViewport(false);
        sv.addView(card, new ScrollView.LayoutParams(-1, -2));
        d.setContentView(sv);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setLayout(Math.min(dp(480), (int) (screenW * 0.94f)), ViewGroup.LayoutParams.WRAP_CONTENT);
            w.setDimAmount(0.65f);
            w.setSoftInputMode(keyboard ? WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                    : WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        }
        d.show();
    }

    private android.widget.EditText field(String hint, String value, boolean secret) {
        android.widget.EditText e = new android.widget.EditText(this);
        e.setHint(hint);
        e.setText(value);
        e.setSingleLine(true);
        e.setTextColor(Color.WHITE);
        e.setHintTextColor(0xFF777B80);
        e.setTextSize(16);
        e.setBackground(shape(C_FIELD, 12, 0, 0));
        e.setPadding(dp(14), dp(12), dp(14), dp(12));
        e.setInputType(secret ? (android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD)
                : android.text.InputType.TYPE_CLASS_TEXT);
        return e;
    }

    private LinearLayout.LayoutParams mt(int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(topDp);
        return lp;
    }

    private void openUrl(String url) {
        try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); } catch (Exception e) { toast(url); }
    }

    private void showAccountDialog(final boolean thenSearch) {
        final android.app.Dialog d = new android.app.Dialog(this, android.R.style.Theme_Material_Dialog_NoActionBar);
        LinearLayout card = newCard();
        card.addView(text(getString(R.string.os_account), 20, Color.WHITE, true));
        TextView msg = text(getString(R.string.os_need_msg), 14, C_TEXT, false);
        msg.setLineSpacing(0, 1.25f);
        card.addView(msg, mt(12));
        final android.widget.EditText key = field(getString(R.string.os_key), subs.key(), false);
        final android.widget.EditText user = field(getString(R.string.os_user), prefs.getString("osUser", ""), false);
        final android.widget.EditText pass = field(getString(R.string.os_pass), prefs.getString("osPass", ""), true);
        key.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        user.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        card.addView(key, mt(14));
        card.addView(user, mt(10));
        card.addView(pass, mt(10));

        TextView keys = chip(getString(R.string.os_open_keys), -1, 46, 15, v -> openUrl("https://www.opensubtitles.com/consumers"));
        keys.setBackground(chipBg(C_FIELD, C_ACCENT, 12));
        keys.setLayoutParams(mt0(46, 16));
        card.addView(keys);
        TextView save = chip(getString(R.string.save), -1, 48, 16, v -> {
            if (key.getText().toString().trim().isEmpty()) { key.requestFocus(); return; }
            subs.saveAccount(key.getText().toString(), user.getText().toString(), pass.getText().toString());
            d.dismiss();
            if (thenSearch) showSearchDialog(guessQuery());
        });
        save.setBackground(chipBg(C_ACCENT, C_ACCENT, 12));
        save.setLayoutParams(mt0(48, 10));
        card.addView(save);
        TextView cancel = chip(getString(R.string.cancel), -1, 46, 15, v -> d.dismiss());
        cancel.setBackground(chipBg(Color.TRANSPARENT, C_ACCENT, 12));
        cancel.setLayoutParams(mt0(46, 6));
        card.addView(cancel);
        present(d, card, true);
    }

    private LinearLayout.LayoutParams mt0(int heightDp, int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(heightDp));
        lp.topMargin = dp(topDp);
        return lp;
    }

    private void showSearchDialog(String initial) {
        final android.app.Dialog d = new android.app.Dialog(this, android.R.style.Theme_Material_Dialog_NoActionBar);
        LinearLayout card = newCard();

        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(text(getString(R.string.search_title), 20, Color.WHITE, true), new LinearLayout.LayoutParams(0, -2, 1f));
        TextView hist = chip("🕘", dp(44), 44, 18, v -> { d.dismiss(); showHistory(); });
        hist.setBackground(chipBg(Color.TRANSPARENT, C_ACCENT, 22));
        head.addView(hist);
        TextView acct = chip("👤", dp(44), 44, 18, v -> { d.dismiss(); showAccountDialog(true); });
        acct.setBackground(chipBg(Color.TRANSPARENT, C_ACCENT, 22));
        head.addView(acct);
        TextView close = chip("✕", dp(44), 44, 18, v -> d.dismiss());
        close.setBackground(chipBg(Color.TRANSPARENT, C_ACCENT, 22));
        head.addView(close);
        card.addView(head, mt(0));

        final android.widget.EditText q = field(getString(R.string.search_hint), initial, false);
        q.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        card.addView(q, mt(14));

        final String[] langCode = {prefs.getString("osLang", "ar")};
        final LinearLayout langBox = segmented(new String[]{getString(R.string.lang_ar), getString(R.string.lang_en), getString(R.string.lang_other)}, 0, i -> { });
        if (!"ar".equals(langCode[0]) && !"en".equals(langCode[0]) && prefs.getString("osLangOther", null) == null)
            prefs.edit().putString("osLangOther", langCode[0]).apply();           // from an older version
        final Runnable applyLang = () -> {
            String c = langCode[0];
            int sel = "ar".equals(c) ? 0 : "en".equals(c) ? 1 : 2;
            for (int j = 0; j < langBox.getChildCount(); j++) langBox.getChildAt(j).setSelected(j == sel);
            String other = prefs.getString("osLangOther", null);                   // the last non-Arabic/English choice stays on the button
            ((TextView) langBox.getChildAt(2)).setText(other != null ? languageName(other) : getString(R.string.lang_other));
        };
        applyLang.run();
        card.addView(langBox, mt(10));

        final TextView status = text("", 13, C_MUTED, false);
        final LinearLayout results = new LinearLayout(this);
        results.setOrientation(LinearLayout.VERTICAL);

        final int[] gen = {0};
        final Runnable doSearch = () -> {
            final String query = q.getText().toString().trim();
            if (query.isEmpty()) return;
            prefs.edit().putString("osQuery", query).apply();
            final int my = ++gen[0];
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(q.getWindowToken(), 0);
            status.setText(R.string.searching);
            results.removeAllViews();
            final String lang = langCode[0];
            new Thread(() -> {
                try {
                    final List<OpenSubs.Item> found = subs.search(query, lang);
                    runOnUiThread(() -> {
                        if (my != gen[0]) return;          // a newer search was started meanwhile
                        status.setText(found.isEmpty() ? getString(R.string.no_results) : "");
                        for (final OpenSubs.Item it : found) {
                            android.text.SpannableStringBuilder sb = new android.text.SpannableStringBuilder();
                            span(sb, it.release + (it.hearingImpaired ? "  🦻" : ""), 13, C_TEXT, false);
                            span(sb, "\n", 6, C_TEXT, false);
                            span(sb, it.lang.toUpperCase(Locale.ROOT), 11, C_ACCENT, true);
                            span(sb, "   ↓" + it.downloads, 11, 0xFF7BD88F, false);
                            if (!it.title.isEmpty()) span(sb, "   " + it.title, 11, C_MUTED, false);
                            TextView row = text("", 13, C_TEXT, false);
                            row.setText(sb);
                            row.setPadding(dp(14), dp(9), dp(14), dp(9));
                            row.setClickable(true);
                            row.setFocusable(true);
                            row.setBackground(chipBg(C_FIELD, C_ACCENT, 12));
                            row.setOnClickListener(v -> downloadSubtitle(it, d, status, results));
                            results.addView(row, mt(8));
                        }
                    });
                } catch (Exception e) {
                    runOnUiThread(() -> { if (my == gen[0]) status.setText(explain(e)); });
                }
            }).start();
        };

        final Runnable pickOther = () -> {
            android.app.Dialog pd = showLanguagePicker(code -> {
                langCode[0] = code;
                prefs.edit().putString("osLang", code).putString("osLangOther", code).apply();
                applyLang.run();
                doSearch.run();
            });
            pd.setOnDismissListener(x -> applyLang.run());          // cancelled: show the real selection again
        };
        for (int j = 0; j < 2; j++) {
            final int jj = j;
            langBox.getChildAt(j).setOnClickListener(v -> {
                langCode[0] = jj == 0 ? "ar" : "en";
                prefs.edit().putString("osLang", langCode[0]).apply();   // osLangOther is kept
                applyLang.run();
                doSearch.run();
            });
        }
        langBox.getChildAt(2).setOnClickListener(v -> {
            String other = prefs.getString("osLangOther", null);
            boolean selected = !"ar".equals(langCode[0]) && !"en".equals(langCode[0]);
            if (other != null && !selected) {                           // go straight back to the remembered language
                langCode[0] = other;
                prefs.edit().putString("osLang", other).apply();
                applyLang.run();
                doSearch.run();
            } else {
                pickOther.run();                                        // nothing remembered / already on it: choose a language
            }
        });
        langBox.getChildAt(2).setOnLongClickListener(v -> { pickOther.run(); return true; });   // long-press: always change it

        TextView go = chip(getString(R.string.search_go), -1, 48, 16, v -> doSearch.run());
        go.setBackground(chipBg(C_ACCENT, C_ACCENT, 12));
        go.setLayoutParams(mt0(48, 12));
        card.addView(go);
        q.setOnEditorActionListener((v, actionId, ev) -> { doSearch.run(); return true; });
        card.addView(status, mt(12));
        card.addView(results, mt(0));

        present(d, card, true);
        if (!initial.isEmpty()) doSearch.run();
    }

    /** Appends text with its own size (sp), colour and weight. */
    private void span(android.text.SpannableStringBuilder sb, String t, int sizeSp, int color, boolean bold) {
        int start = sb.length();
        sb.append(t);
        sb.setSpan(new android.text.style.AbsoluteSizeSpan(sizeSp, true), start, sb.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.setSpan(new android.text.style.ForegroundColorSpan(color), start, sb.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (bold) sb.setSpan(new android.text.style.StyleSpan(android.graphics.Typeface.BOLD), start, sb.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    private long apiDownUntil;     // after an API 5xx, go straight to the direct link for a while

    /** API download first (if logged in), then the direct link; on total failure offer the file/page in the browser. */
    private void downloadSubtitle(final OpenSubs.Item it, final android.app.Dialog d, final TextView status, final LinearLayout results) {
        status.setText(R.string.downloading);
        new Thread(() -> {
            String[] nm = new String[1];
            byte[] b = null;
            Exception firstErr = null;
            if (subs.hasLogin() && System.currentTimeMillis() > apiDownUntil) {
                try {
                    b = subs.download(it.fileId, nm);
                } catch (Exception e) {
                    firstErr = e;
                    if (e instanceof OpenSubs.Err && ((OpenSubs.Err) e).code >= 500) apiDownUntil = System.currentTimeMillis() + 10 * 60 * 1000L;
                }
            }
            if (b == null && it.legacyId > 0) {
                try {
                    b = subs.downloadDirect(it.legacyId, nm);
                } catch (Exception e) {
                    if (firstErr == null) firstErr = e;
                }
            }
            final byte[] data = b;
            final Exception err = firstErr != null ? firstErr : new OpenSubs.Err(0, getString(R.string.no_direct_link));
            final String name = nm[0] != null ? nm[0] : it.name;
            runOnUiThread(() -> {
                if (data != null) {
                    if (loadBytes(name, data, false)) { d.dismiss(); toast(getString(R.string.subtitle_loaded) + ": " + name); }
                    else status.setText(R.string.no_subs);
                    return;
                }
                status.setText(explain(err));
                // last resort: the exact file / its page in the browser (then Open with › Subtitle Viewer)
                if (!it.pageUrl.isEmpty()) {
                    TextView web = chip(getString(R.string.open_in_browser), -1, 46, 15, v -> openUrl(it.pageUrl));
                    web.setBackground(chipBg(C_FIELD, C_ACCENT, 12));
                    web.setLayoutParams(mt0(46, 8));
                    results.addView(web, 0);
                }
                if (it.legacyId > 0) {
                    TextView direct = chip(getString(R.string.open_direct), -1, 46, 15, v -> openUrl(OpenSubs.directUrl(it.legacyId)));
                    direct.setBackground(chipBg(C_ACCENT, C_ACCENT, 12));
                    direct.setLayoutParams(mt0(46, 8));
                    results.addView(direct, 0);
                }
            });
        }).start();
    }

    // ---------- player sync ----------
    private void syncTick() {
        PlayerSync.Pos p = sync.read();
        if (p == null || cues.isEmpty()) return;
        if (p.unknown) {
            if (!unknownWarned) { unknownWarned = true; toast(getString(R.string.sync_no_position)); }
            return;
        }
        unknownWarned = false;
        base = p.t;
        t0 = SystemClock.elapsedRealtime();
        if (p.playing != playing) {
            playing = p.playing;
            playBtn.setText(playing ? "❚❚" : "▶");
            showUI();
        }
    }

    private void onSyncClicked() {
        if (sync.active() || sync.isWanted()) showSyncStatus(); else startSync();
    }

    /** Asks for the permission the right way if missing, otherwise connects. */
    private void startSync() {
        if (!PlayerSync.hasAccess(this)) {
            pendingSync = true;       // onResume continues automatically once the user returns with access granted
            showAccessDialog();
            return;
        }
        prefs.edit().putBoolean("syncOn", true).apply();
        sync.setWanted();
        chooseAndAttach(true);
    }

    private void stopSync() {
        pendingSync = false;
        prefs.edit().putBoolean("syncOn", false).apply();
        sync.stop();
        playing = false;
        playBtn.setText("▶");
        toast(getString(R.string.sync_off));
    }

    private boolean isPlaying(android.media.session.MediaController m) {
        android.media.session.PlaybackState st = m.getPlaybackState();
        return st != null && st.getState() == android.media.session.PlaybackState.STATE_PLAYING;
    }

    private boolean syncPinned() { return prefs.getBoolean("syncPinned", false); }

    /**
     * Picks a player. Pinned (the user chose one by hand): only that app. Otherwise: the one that is playing
     * (preferring the last used), else the last used, else the only one.
     */
    private void chooseAndAttach(boolean allowDialog) {
        List<android.media.session.MediaController> c = sync.candidates();
        if (c.isEmpty()) { if (allowDialog) toast(getString(R.string.sync_waiting)); return; }
        String pref = prefs.getString("syncPkg", null);
        android.media.session.MediaController pick = null;
        if (syncPinned()) {
            for (android.media.session.MediaController m : c) if (m.getPackageName().equals(pref)) pick = m;
        } else {
            for (android.media.session.MediaController m : c)
                if (isPlaying(m) && (pick == null || m.getPackageName().equals(pref))) pick = m;
            if (pick == null) for (android.media.session.MediaController m : c) if (m.getPackageName().equals(pref)) pick = m;
            if (pick == null && c.size() == 1) pick = c.get(0);
        }
        if (pick != null) { attachTo(pick); return; }
        if (allowDialog) showPlayerPicker();
    }

    private long lastAutoSwitch;

    /** Not pinned: when the connected player is not playing but another one is, follow the one that plays. */
    private void autoSwitchTick() {
        long now = SystemClock.uptimeMillis();
        if (now - lastAutoSwitch < 1500) return;
        lastAutoSwitch = now;
        if (syncPinned()) return;
        android.media.session.MediaController cur = sync.current();
        if (cur != null && isPlaying(cur)) return;
        for (android.media.session.MediaController m : sync.candidates()) {
            if (isPlaying(m) && (cur == null || !m.getPackageName().equals(cur.getPackageName()))) { attachTo(m); return; }
        }
    }

    /** Lists every active player so the user can switch (e.g. from YouTube to Web Video Caster). */
    private void showPlayerPicker() {
        if (!sync.isWanted()) { startSync(); return; }
        List<android.media.session.MediaController> c = sync.candidates();
        if (c.isEmpty()) { toast(getString(R.string.sync_waiting)); return; }
        android.media.session.MediaController cur = sync.current();
        String[] labels = new String[c.size() + 2];
        Runnable[] acts = new Runnable[c.size() + 2];
        labels[0] = getString(R.string.sync_auto) + (syncPinned() ? "" : "  ✓");
        acts[0] = () -> { prefs.edit().putBoolean("syncPinned", false).apply(); lastAutoSwitch = 0; chooseAndAttach(false); };
        for (int i = 0; i < c.size(); i++) {
            final android.media.session.MediaController m = c.get(i);
            String t = PlayerSync.titleOf(m);
            boolean isCur = cur != null && m.getPackageName().equals(cur.getPackageName());
            labels[i + 1] = (isPlaying(m) ? "▶  " : "⏸  ") + sync.labelOf(m) + (t.isEmpty() ? "" : "  —  " + t)
                    + (isCur && syncPinned() ? "  ✓" : "");
            acts[i + 1] = () -> { prefs.edit().putBoolean("syncPinned", true).apply(); attachTo(m); };
        }
        labels[c.size() + 1] = getString(R.string.cancel);
        cardDialog(getString(R.string.pick_player), null, labels, acts, -1);
    }

    private void attachTo(android.media.session.MediaController m) {
        prefs.edit().putString("syncPkg", m.getPackageName()).apply();
        unknownWarned = false;
        sync.attach(m);
        toast(getString(R.string.sync_connected) + ": " + sync.label());
    }

    private String syncStatus() {
        if (sync.active()) {
            String t = sync.title();
            return getString(R.string.sync_connected) + ": " + sync.label() + (t.isEmpty() ? "" : "  —  " + t);
        }
        return sync.isWanted() ? getString(R.string.sync_waiting) : getString(R.string.sync_off);
    }

    private void showSyncStatus() {
        cardDialog(getString(R.string.sync_title), syncStatus(),
                new String[]{getString(R.string.sync_change), getString(R.string.sync_stop), getString(R.string.cancel)},
                new Runnable[]{this::showPlayerPicker, this::stopSync, null}, 0);
    }

    private void showAccessDialog() {
        final boolean restricted = Build.VERSION.SDK_INT >= 33;
        String msg = getString(R.string.sync_need_msg) + (restricted ? getString(R.string.sync_restricted) : "");
        List<String> labels = new ArrayList<>();
        List<Runnable> acts = new ArrayList<>();
        labels.add(getString(R.string.open_access));
        acts.add(() -> {
            try { startActivity(sync.accessIntent()); }
            catch (Exception e) {
                try { startActivity(new Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")); }
                catch (Exception e2) { toast(getString(R.string.no_picker)); }
            }
        });
        if (restricted) {
            labels.add(getString(R.string.app_info));
            acts.add(() -> startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName()))));
        }
        labels.add(getString(R.string.cancel));
        acts.add(() -> pendingSync = false);
        cardDialog(getString(R.string.sync_need_title), msg, labels.toArray(new String[0]), acts.toArray(new Runnable[0]), 0);
    }

    /** Styled popup: title, optional message, and a column of full-width buttons (index `primary` highlighted). */
    private android.app.Dialog cardDialog(String title, String msg, String[] labels, final Runnable[] actions, int primary) {
        final android.app.Dialog d = new android.app.Dialog(this, android.R.style.Theme_Material_Dialog_NoActionBar);
        int screenW = root.getWidth() > 0 ? root.getWidth() : getResources().getDisplayMetrics().widthPixels;
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        card.setBackground(shape(C_CARD, 22, 0, 0));
        card.setPadding(dp(22), dp(20), dp(22), dp(20));
        card.addView(text(title, 20, Color.WHITE, true));
        if (msg != null) {
            TextView m = text(msg, 15, C_TEXT, false);
            m.setLineSpacing(0, 1.25f);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.topMargin = dp(12);
            card.addView(m, lp);
        }
        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            TextView b = chip(labels[i], -1, 48, 16, v -> { d.dismiss(); if (actions[idx] != null) actions[idx].run(); });
            b.setSingleLine(true);
            b.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
            b.setBackground(chipBg(i == primary ? C_ACCENT : C_FIELD, C_ACCENT, 12));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(48));
            lp.topMargin = dp(i == 0 ? 18 : 10);
            b.setLayoutParams(lp);
            card.addView(b);
        }
        ScrollView sv = capScroll();
        sv.setVerticalScrollBarEnabled(false);
        sv.addView(card, new ScrollView.LayoutParams(-1, -2));
        d.setContentView(sv);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setLayout(Math.min(dp(440), (int) (screenW * 0.92f)), ViewGroup.LayoutParams.WRAP_CONTENT);
            w.setDimAmount(0.65f);
        }
        d.show();
        return d;
    }

    // ---------- settings dialog ----------
    private static final int[] COLORS = {0xFFFFFFFF, 0xFFFFEB3B, 0xFF76FF03, 0xFF40C4FF, 0xFFFFAB40, 0xFFBDBDBD};
    private static final int C_CARD = 0xFF1F2124, C_FIELD = 0xFF2E3033, C_ACCENT = 0xFF4FA3FF,
            C_TEXT = 0xFFEDEDED, C_MUTED = 0xFF9AA0A6;

    private interface Pick { void on(int index); }

    private GradientDrawable shape(int fill, int radiusDp, int strokeDp, int stroke) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        if (strokeDp > 0) g.setStroke(dp(strokeDp), stroke);
        return g;
    }

    /** normal / selected / focused(TV remote) / pressed look for a rounded control. */
    private StateListDrawable chipBg(int normal, int selected, int radiusDp) {
        StateListDrawable sl = new StateListDrawable();
        sl.addState(new int[]{android.R.attr.state_focused, android.R.attr.state_selected}, shape(selected, radiusDp, 2, 0xFFFFFFFF));
        sl.addState(new int[]{android.R.attr.state_focused}, shape(0xFF3A3D40, radiusDp, 2, C_ACCENT));
        sl.addState(new int[]{android.R.attr.state_pressed}, shape(0xFF4A4E52, radiusDp, 0, 0));
        sl.addState(new int[]{android.R.attr.state_selected}, shape(selected, radiusDp, 0, 0));
        sl.addState(new int[]{}, shape(normal, radiusDp, 0, 0));
        return sl;
    }

    private TextView chip(String text, int widthPx, int heightDp, float sp, View.OnClickListener l) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(sp);
        t.setTextColor(C_TEXT);
        t.setGravity(Gravity.CENTER);
        t.setClickable(true);
        t.setFocusable(true);
        t.setMinHeight(dp(heightDp));
        t.setMinWidth(dp(heightDp));
        t.setPadding(dp(10), 0, dp(10), 0);
        t.setLayoutParams(new LinearLayout.LayoutParams(widthPx, dp(heightDp)));
        if (l != null) t.setOnClickListener(l);
        return t;
    }

    private TextView text(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(null, android.graphics.Typeface.BOLD);
        return t;
    }

    /** Scroll container whose height is capped at ~92% of the window, so tall dialogs scroll (landscape / short screens). */
    private ScrollView capScroll() {
        final int max = (int) ((root.getHeight() > 0 ? root.getHeight() : getResources().getDisplayMetrics().heightPixels) * 0.92f);
        ScrollView sv = new ScrollView(this) {
            @Override protected void onMeasure(int w, int h) {
                super.onMeasure(w, MeasureSpec.makeMeasureSpec(max, MeasureSpec.AT_MOST));
            }
        };
        sv.setVerticalScrollBarEnabled(false);
        sv.setClipToPadding(false);
        return sv;
    }

    private LinearLayout section(LinearLayout parent, String title, View control) {
        TextView t = text(title, 12, C_MUTED, false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(10);
        lp.bottomMargin = dp(5);
        parent.addView(t, lp);
        parent.addView(control, new LinearLayout.LayoutParams(-1, -2));
        return parent;
    }

    /** Segmented control: one pill with N options, the selected one highlighted. */
    private LinearLayout segmented(String[] labels, int selected, final Pick pick) {
        final LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setBackground(shape(C_FIELD, 14, 0, 0));
        box.setPadding(dp(4), dp(4), dp(4), dp(4));
        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            TextView t = chip(labels[i], 0, 38, 14, null);
            t.setLayoutParams(new LinearLayout.LayoutParams(0, dp(38), 1f));
            t.setBackground(chipBg(Color.TRANSPARENT, C_ACCENT, 11));
            t.setSelected(i == selected);
            t.setOnClickListener(v -> {
                for (int j = 0; j < box.getChildCount(); j++) box.getChildAt(j).setSelected(j == idx);
                pick.on(idx);
            });
            box.addView(t);
        }
        return box;
    }

    private void showSettings() {
        showUI();
        if (settingsDialog != null && settingsDialog.isShowing()) settingsDialog.dismiss();
        final android.app.Dialog d = new android.app.Dialog(this, android.R.style.Theme_Material_Dialog_NoActionBar);
        settingsDialog = d;
        final int screenW = root.getWidth() > 0 ? root.getWidth() : getResources().getDisplayMetrics().widthPixels;
        final int dialogW = Math.min(dp(440), (int) (screenW * 0.92f));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        card.setBackground(shape(C_CARD, 22, 0, 0));
        card.setPadding(dp(18), dp(10), dp(18), dp(12));

        // header
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text("⚙  " + getString(R.string.settings_title), 18, Color.WHITE, true);
        head.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView close = chip("✕", dp(38), 38, 16, v -> d.dismiss());
        close.setBackground(chipBg(Color.TRANSPARENT, C_ACCENT, 22));
        head.addView(close);
        card.addView(head, new LinearLayout.LayoutParams(-1, -2));

        // player sync
        LinearLayout syncBox = new LinearLayout(this);
        syncBox.setOrientation(LinearLayout.VERTICAL);
        TextView st = text(syncStatus(), 13, sync.active() ? 0xFF76FF03 : C_TEXT, false);
        syncBox.addView(st, new LinearLayout.LayoutParams(-1, -2));
        final boolean syncOn = sync.active() || sync.isWanted();
        TextView sb = chip(getString(syncOn ? R.string.sync_stop : R.string.sync_connect), -1, 38, 14, v -> {
            d.dismiss();
            if (syncOn) stopSync(); else startSync();
        });
        sb.setBackground(chipBg(syncOn ? C_FIELD : C_ACCENT, C_ACCENT, 12));
        LinearLayout.LayoutParams sbl = new LinearLayout.LayoutParams(-1, dp(38));
        sbl.topMargin = dp(6);
        syncBox.addView(sb, sbl);
        if (sync.isWanted()) {
            TextView ch = chip(getString(R.string.sync_change), -1, 38, 14, v -> { d.dismiss(); showPlayerPicker(); });
            ch.setBackground(chipBg(C_FIELD, C_ACCENT, 12));
            syncBox.addView(ch, mt0(38, 6));
        }
        section(card, getString(R.string.sync_title), syncBox);

        // font size  [ − | 100% | + ]
        final TextView sizeV = text(scale + "%", 16, Color.WHITE, true);
        sizeV.setGravity(Gravity.CENTER);
        LinearLayout stepper = new LinearLayout(this);
        stepper.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        stepper.setGravity(Gravity.CENTER_VERTICAL);
        stepper.setBackground(shape(C_FIELD, 14, 0, 0));
        stepper.setPadding(dp(3), dp(3), dp(3), dp(3));
        TextView minus = chip("−", dp(56), 38, 20, v -> changeScale(-10, sizeV));
        TextView plus = chip("+", dp(56), 38, 20, v -> changeScale(10, sizeV));
        minus.setBackground(chipBg(Color.TRANSPARENT, C_ACCENT, 11));
        plus.setBackground(chipBg(Color.TRANSPARENT, C_ACCENT, 11));
        stepper.addView(minus);
        stepper.addView(sizeV, new LinearLayout.LayoutParams(0, -2, 1f));
        stepper.addView(plus);
        section(card, getString(R.string.font_size), stepper);

        // colour swatches
        int avail = dialogW - dp(44);
        int sw = Math.min(dp(36), (avail - COLORS.length * dp(10)) / COLORS.length);
        LinearLayout colors = new LinearLayout(this);
        colors.setGravity(Gravity.CENTER_VERTICAL);
        final List<TextView> swatches = new ArrayList<>();
        for (int i = 0; i < COLORS.length; i++) {
            final int c = COLORS[i];
            final TextView s = chip("", sw, 36, 16, null);
            s.setLayoutParams(lpMargin(sw, sw, 0, 0, dp(10), 0));
            s.setMinWidth(0); s.setMinHeight(0); s.setPadding(0, 0, 0, 0);
            s.setTextColor(0xFF111111);
            StateListDrawable sl = new StateListDrawable();
            sl.addState(new int[]{android.R.attr.state_focused}, ovalRing(c, C_ACCENT, 3));
            sl.addState(new int[]{android.R.attr.state_selected}, ovalRing(c, 0xFFFFFFFF, 3));
            sl.addState(new int[]{}, ovalRing(c, 0x44FFFFFF, 1));
            s.setBackground(sl);
            s.setSelected(c == color);
            s.setText(c == color ? "✓" : "");
            s.setOnClickListener(v -> {
                color = c;
                prefs.edit().putInt("color", c).apply();
                sub.setTextColor(c);
                for (TextView o : swatches) { boolean on = o == v; o.setSelected(on); o.setText(on ? "✓" : ""); }
            });
            swatches.add(s);
            colors.addView(s);
        }
        section(card, getString(R.string.font_color), colors);

        // text direction
        String[] dirOpts = {getString(R.string.auto), "RTL  عربي", "LTR  English"};
        section(card, getString(R.string.text_dir), segmented(dirOpts,
                "rtl".equals(dirMode) ? 1 : "ltr".equals(dirMode) ? 2 : 0, i -> {
                    dirMode = i == 1 ? "rtl" : i == 2 ? "ltr" : "auto";
                    prefs.edit().putString("dir", dirMode).apply();
                    reprepare();
                }));

        // reversed punctuation fix
        String[] fixOpts = {getString(R.string.auto), getString(R.string.on), getString(R.string.off)};
        section(card, getString(R.string.fix_punct), segmented(fixOpts,
                "on".equals(fixMode) ? 1 : "off".equals(fixMode) ? 2 : 0, i -> {
                    fixMode = i == 1 ? "on" : i == 2 ? "off" : "auto";
                    prefs.edit().putString("fix", fixMode).apply();
                    reprepare();
                }));

        // file encoding (for files whose letters look broken)
        TextView encB = chip(Srt.encodingLabel(prefs.getString("enc", "auto")), -1, 38, 14, v -> { d.dismiss(); showEncodingPicker(); });
        encB.setBackground(chipBg(C_FIELD, C_ACCENT, 12));
        section(card, getString(R.string.encoding), encB);

        if (!cues.isEmpty()) {
            TextView langV = text(getString(R.string.language) + ": "
                    + ("ar".equals(info.lang) ? "عربي" : "he".equals(info.lang) ? "עברית" : "Latin")
                    + "  ·  " + getString(R.string.reversed) + ": " + (info.reversed ? "✔" : "✘")
                    + (info.ltrFix ? "  (" + getString(R.string.fixed) + ")" : ""), 12, C_MUTED, false);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.topMargin = dp(8);
            card.addView(langV, lp);
        }

        // divider + updates
        View line = new View(this);
        line.setBackgroundColor(0x22FFFFFF);
        LinearLayout.LayoutParams lpl = new LinearLayout.LayoutParams(-1, dp(1));
        lpl.topMargin = dp(10); lpl.bottomMargin = dp(8);
        card.addView(line, lpl);

        LinearLayout foot = new LinearLayout(this);
        foot.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        foot.setGravity(Gravity.CENTER_VERTICAL);
        foot.addView(text("v" + BuildConfig.VERSION_NAME, 14, C_MUTED, false), new LinearLayout.LayoutParams(0, -2, 1f));
        TextView upd = chip(getString(R.string.check_updates), -2, 38, 14, v -> updater.check(true));
        upd.setLayoutParams(new LinearLayout.LayoutParams(-2, dp(38)));
        upd.setPadding(dp(14), 0, dp(14), 0);
        upd.setBackground(chipBg(C_FIELD, C_ACCENT, 12));
        foot.addView(upd);
        card.addView(foot, new LinearLayout.LayoutParams(-1, -2));
        card.addView(new View(this), new LinearLayout.LayoutParams(-1, dp(28)));    // breathing room so the last row clears the screen edge when scrolled

        ScrollView sv = capScroll();
        sv.setVerticalScrollBarEnabled(false);
        sv.addView(card, new ScrollView.LayoutParams(-1, -2));
        d.setContentView(sv);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setLayout(dialogW, ViewGroup.LayoutParams.WRAP_CONTENT);
            w.setDimAmount(0.65f);
        }
        d.show();
        if (w != null) w.getDecorView().setSystemUiVisibility(getWindow().getDecorView().getSystemUiVisibility());
        close.requestFocus();
    }

    private interface CodePick { void on(String code); }

    /** {OpenSubtitles code, native name · Arabic name} for every language except Arabic / English. */
    private static final String[][] OTHER_LANGS = {
            {"", "الكل · All languages"},
            {"fr", "Français · فرنسي"}, {"es", "Español · إسباني"}, {"de", "Deutsch · ألماني"}, {"it", "Italiano · إيطالي"},
            {"pt-br", "Português (Brasil) · برتغالي"}, {"pt-pt", "Português (Portugal) · برتغالي"},
            {"tr", "Türkçe · تركي"}, {"ru", "Русский · روسي"}, {"fa", "فارسی · فارسي"}, {"he", "עברית · عبري"},
            {"hi", "हिन्दी · هندي"}, {"ur", "اردو · أردو"}, {"bn", "বাংলা · بنغالي"}, {"ta", "தமிழ் · تاميلي"},
            {"id", "Indonesia · إندونيسي"}, {"ms", "Melayu · ماليزي"}, {"tl", "Filipino · فلبيني"},
            {"zh-cn", "中文 简体 · صيني مبسّط"}, {"zh-tw", "中文 繁體 · صيني تقليدي"}, {"ja", "日本語 · ياباني"},
            {"ko", "한국어 · كوري"}, {"th", "ไทย · تايلندي"}, {"vi", "Tiếng Việt · فيتنامي"},
            {"nl", "Nederlands · هولندي"}, {"pl", "Polski · بولندي"}, {"sv", "Svenska · سويدي"}, {"no", "Norsk · نرويجي"},
            {"da", "Dansk · دنماركي"}, {"fi", "Suomi · فنلندي"}, {"is", "Íslenska · آيسلندي"},
            {"el", "Ελληνικά · يوناني"}, {"cs", "Čeština · تشيكي"}, {"sk", "Slovenčina · سلوفاكي"}, {"hu", "Magyar · مجري"},
            {"ro", "Română · روماني"}, {"bg", "Български · بلغاري"}, {"uk", "Українська · أوكراني"},
            {"sr", "Српски · صربي"}, {"hr", "Hrvatski · كرواتي"}, {"bs", "Bosanski · بوسني"}, {"sl", "Slovenščina · سلوفيني"},
            {"mk", "Македонски · مقدوني"}, {"sq", "Shqip · ألباني"}, {"lt", "Lietuvių · ليتواني"}, {"lv", "Latviešu · لاتفي"},
            {"et", "Eesti · إستوني"}, {"ca", "Català · كتالونية"}, {"ka", "ქართული · جورجي"}, {"hy", "Հայերեն · أرميني"},
            {"az", "Azərbaycan · أذربيجاني"}, {"kk", "Қазақша · كازاخي"}, {"uz", "Oʻzbek · أوزبكي"},
            {"ku", "Kurdî · كردي"}, {"sw", "Kiswahili · سواحيلي"}};

    private String languageName(String code) {
        for (String[] l : OTHER_LANGS) if (l[0].equals(code)) return l[1].split(" · ")[0].replace("All languages", getString(R.string.lang_all));
        return code.toUpperCase(Locale.ROOT);
    }

    private android.app.Dialog showLanguagePicker(final CodePick pick) {
        int n = OTHER_LANGS.length;
        String[] labels = new String[n + 1];
        Runnable[] acts = new Runnable[n + 1];
        String cur = prefs.getString("osLang", "ar");
        for (int i = 0; i < n; i++) {
            final String code = OTHER_LANGS[i][0];
            labels[i] = (code.equals(cur) ? "✓  " : "") + OTHER_LANGS[i][1];
            acts[i] = () -> pick.on(code);
        }
        labels[n] = getString(R.string.cancel);
        return cardDialog(getString(R.string.lang_other), null, labels, acts, -1);
    }

    private void showEncodingPicker() {
        int n = Srt.ENCODINGS.length;
        String[] labels = new String[n + 1];
        Runnable[] acts = new Runnable[n + 1];
        String cur = prefs.getString("enc", "auto");
        for (int i = 0; i < n; i++) {
            final String code = Srt.ENCODINGS[i][0];
            labels[i] = (code.equalsIgnoreCase(cur) ? "✓  " : "") + Srt.ENCODINGS[i][1];
            acts[i] = () -> {
                prefs.edit().putString("enc", code).apply();
                if (rawBytes != null) loadText(curName, Srt.decode(rawBytes, code), true);   // same file, new decoding, keep position
                else toast(getString(R.string.enc_reopen));
            };
        }
        labels[n] = getString(R.string.cancel);
        cardDialog(getString(R.string.encoding), null, labels, acts, -1);
    }

    private void changeScale(int delta, TextView label) {
        scale = Math.max(30, Math.min(200, scale + delta));
        label.setText(scale + "%");
        prefs.edit().putInt("scale", scale).apply();
        applyFont();
    }

    private GradientDrawable ovalRing(int fill, int ring, int ringDp) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(fill);
        g.setStroke(dp(ringDp), ring);
        return g;
    }

    private LinearLayout.LayoutParams lpMargin(int w, int h, int l, int t, int r, int b) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h);
        lp.setMargins(l, t, r, b);
        return lp;
    }

    private void reprepare() {
        if (cues.isEmpty()) return;
        info = Srt.prepare(cues, dirMode, fixMode);
        relayout();
    }

    // ---------- system UI ----------
    @SuppressWarnings("deprecation")
    private void hideSystemBars() {
        Window w = getWindow();
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
            WindowInsetsController c = w.getInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.systemBars());
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        }
    }

    /** Keep content out from under camera cut-outs / punch holes. */
    private void keepClearOfCutout() {
        if (Build.VERSION.SDK_INT < 28) return;
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            DisplayCutout c = insets.getDisplayCutout();
            // same inset on both sides, so a camera cut-out on one side can't push the text off-centre
            int side = c != null ? Math.max(c.getSafeInsetLeft(), c.getSafeInsetRight()) : 0;
            if (c != null) v.setPadding(side, c.getSafeInsetTop(), side, c.getSafeInsetBottom());
            else v.setPadding(0, 0, 0, 0);
            return insets;
        });
    }

    // ---------- helpers ----------
    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }

    private static String fmt(double t) {
        long s = Math.max(0, (long) Math.floor(t));
        return String.format(Locale.US, "%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60);
    }
}
