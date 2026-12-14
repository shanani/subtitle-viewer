package io.github.shanani.subtitleviewer;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Color;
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
    private int saveTick;

    private final Runnable hideRunnable = this::hideUI;
    private final Runnable loop = new Runnable() {
        @Override public void run() {
            render();
            if (++saveTick >= 40) { saveTick = 0; savePos(); }
            h.postDelayed(this, 50);
        }
    };

    // ---------- lifecycle ----------
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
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
        sub.setTextColor(color);

        keepClearOfCutout();
        hideSystemBars();
        wireControls();
        updater = new Updater(this);

        root.addOnLayoutChangeListener((v, l, t, r, bt, ol, ot, or, ob) -> {
            int w = r - l, hh = bt - t;
            if (w != lastW || hh != lastH) { lastW = w; lastH = hh; root.post(this::relayout); }
        });

        showHint(getString(R.string.pick_hint));
        String savedText = prefs.getString("srtText", null);
        if (savedText != null) loadText(prefs.getString("srtName", "subtitle.srt"), savedText, true);
        handleIntent(getIntent());
        showUI();
        updater.check(false);
    }

    @Override protected void onResume() {
        super.onResume();
        hideSystemBars();
        updater.onResume();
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

    @Override public void onWindowFocusChanged(boolean f) {
        super.onWindowFocusChanged(f);
        if (f) hideSystemBars();
    }

    // ---------- wiring ----------
    private void wireControls() {
        openBtn.setOnClickListener(v -> openPicker());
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
                String text = Srt.decode(readAll(u));
                runOnUiThread(() -> loadText(name, text, false));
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
            prefs.edit().putString("srtName", name).putString("srtText", text).apply();
        }
        offV(); pause(); seek(pos);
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

    // ---------- playback ----------
    private double now() { return playing ? base + (SystemClock.elapsedRealtime() - t0) / 1000.0 : base; }

    private void render() {
        if (cues.isEmpty()) return;
        double t = now();
        if (playing && t >= dur) { pause(); base = t = dur; }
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

    private void toggle() { if (playing) pause(); else play(); }

    private void seek(double t) {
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

    // ---------- settings dialog ----------
    private static final int[] COLORS = {0xFFFFFFFF, 0xFFFFEB3B, 0xFF76FF03, 0xFF40C4FF, 0xFFFFAB40, 0xFFBDBDBD};

    private void showSettings() {
        showUI();
        final LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(20), dp(8), dp(20), dp(8));
        col.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);

        // font size
        LinearLayout sizeRow = row();
        final TextView sizeV = label(scale + "%");
        sizeRow.addView(label(getString(R.string.font_size)));
        sizeRow.addView(button("−", v -> { scale = Math.max(30, scale - 10); sizeV.setText(scale + "%"); prefs.edit().putInt("scale", scale).apply(); applyFont(); }));
        sizeRow.addView(sizeV);
        sizeRow.addView(button("+", v -> { scale = Math.min(200, scale + 10); sizeV.setText(scale + "%"); prefs.edit().putInt("scale", scale).apply(); applyFont(); }));
        col.addView(sizeRow);

        // color
        LinearLayout colorRow = row();
        colorRow.addView(label(getString(R.string.font_color)));
        for (final int c : COLORS) {
            Button b = button("●", v -> { color = c; prefs.edit().putInt("color", c).apply(); sub.setTextColor(c); });
            b.setTextColor(c);
            colorRow.addView(b);
        }
        col.addView(colorRow);

        // direction
        final Button dirB = button(dirLabel(), null);
        dirB.setOnClickListener(v -> {
            dirMode = "auto".equals(dirMode) ? "rtl" : "rtl".equals(dirMode) ? "ltr" : "auto";
            prefs.edit().putString("dir", dirMode).apply();
            dirB.setText(dirLabel()); reprepare();
        });
        LinearLayout dirRow = row();
        dirRow.addView(label(getString(R.string.text_dir)));
        dirRow.addView(dirB);
        col.addView(dirRow);

        // reversed punctuation fix
        final Button fixB = button(fixLabel(), null);
        fixB.setOnClickListener(v -> {
            fixMode = "auto".equals(fixMode) ? "on" : "on".equals(fixMode) ? "off" : "auto";
            prefs.edit().putString("fix", fixMode).apply();
            fixB.setText(fixLabel()); reprepare();
        });
        LinearLayout fixRow = row();
        fixRow.addView(label(getString(R.string.fix_punct)));
        fixRow.addView(fixB);
        col.addView(fixRow);

        if (!cues.isEmpty()) {
            TextView langV = label(getString(R.string.language) + ": " + ("ar".equals(info.lang) ? "عربي" : "he".equals(info.lang) ? "עברית" : "Latin")
                    + " · " + getString(R.string.reversed) + ": " + (info.reversed ? "✔" : "✘") + (info.ltrFix ? " (" + getString(R.string.fixed) + ")" : ""));
            langV.setTextSize(13);
            col.addView(langV);
        }

        // updates
        LinearLayout updRow = row();
        updRow.addView(label("v" + BuildConfig.VERSION_NAME));
        updRow.addView(button(getString(R.string.check_updates), v -> updater.check(true)));
        col.addView(updRow);

        AlertDialog d = new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("⚙").setView(col).setPositiveButton(android.R.string.ok, null).create();
        d.show();
        hideBarsFor(d);
    }

    private void hideBarsFor(AlertDialog d) {
        Window w = d.getWindow();
        if (w != null) w.getDecorView().setSystemUiVisibility(getWindow().getDecorView().getSystemUiVisibility());
    }

    private String dirLabel() {
        return "rtl".equals(dirMode) ? "RTL (عربي)" : "ltr".equals(dirMode) ? "LTR (English)" : getString(R.string.auto);
    }

    private String fixLabel() {
        return "on".equals(fixMode) ? getString(R.string.on) : "off".equals(fixMode) ? getString(R.string.off) : getString(R.string.auto);
    }

    private void reprepare() {
        if (cues.isEmpty()) return;
        info = Srt.prepare(cues, dirMode, fixMode);
        relayout();
    }

    private LinearLayout row() {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        return r;
    }

    private TextView label(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(16);
        t.setTextColor(0xFFEEEEEE);
        t.setPadding(dp(6), dp(6), dp(6), dp(6));
        return t;
    }

    private Button button(String s, View.OnClickListener l) {
        Button b = new Button(this, null, 0, R.style.Btn);
        b.setText(s);
        if (l != null) b.setOnClickListener(l);
        return b;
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
            if (c != null) v.setPadding(c.getSafeInsetLeft(), c.getSafeInsetTop(), c.getSafeInsetRight(), c.getSafeInsetBottom());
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
