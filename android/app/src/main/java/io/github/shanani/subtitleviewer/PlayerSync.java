package io.github.shanani.subtitleviewer;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.SystemClock;
import android.provider.Settings;

import java.util.ArrayList;
import java.util.List;

/** Follows another app's media session (YouTube, VLC, Chrome, Cast sender…) to sync subtitles. */
final class PlayerSync {
    interface Host {
        void onSyncChanged();       // attached / detached / state or title changed
        void onSessionsChanged();   // the set of active players changed
    }

    static final class Pos { boolean playing, unknown; double t; }

    private final Context ctx;
    private final Handler h;
    private final Host host;
    private final ComponentName cn;
    private final MediaSessionManager msm;
    private MediaController ctl;
    private boolean wanted, listening;

    private final MediaSessionManager.OnActiveSessionsChangedListener sessionsListener;
    private final MediaController.Callback cb;

    PlayerSync(Context ctx, Handler h, Host host) {
        this.ctx = ctx;
        this.h = h;
        this.host = host;
        this.cn = new ComponentName(ctx, MediaListenerService.class);
        this.msm = (MediaSessionManager) ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);
        this.sessionsListener = list -> this.host.onSessionsChanged();
        this.cb = new MediaController.Callback() {
            @Override public void onSessionDestroyed() { drop(); PlayerSync.this.host.onSyncChanged(); PlayerSync.this.host.onSessionsChanged(); }
            @Override public void onPlaybackStateChanged(PlaybackState st) { PlayerSync.this.host.onSyncChanged(); }
            @Override public void onMetadataChanged(MediaMetadata m) { PlayerSync.this.host.onSyncChanged(); }
        };
    }

    // ---------- permission ----------
    static boolean hasAccess(Context c) {
        String flat = Settings.Secure.getString(c.getContentResolver(), "enabled_notification_listeners");
        if (flat == null) return false;
        for (String s : flat.split(":")) {
            ComponentName n = ComponentName.unflattenFromString(s);
            if (n != null && n.getPackageName().equals(c.getPackageName())) return true;
        }
        return false;
    }

    /** Opens this app's own toggle on Android 11+, the general list on older versions. */
    Intent accessIntent() {
        if (Build.VERSION.SDK_INT >= 30) {
            return new Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                    .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, cn.flattenToString());
        }
        return new Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS");
    }

    // ---------- lifecycle ----------
    boolean isWanted() { return wanted; }
    boolean active() { return ctl != null; }
    MediaController current() { return ctl; }

    void setWanted() {
        wanted = true;
        if (!listening && msm != null) {
            try { msm.addOnActiveSessionsChangedListener(sessionsListener, cn, h); listening = true; }
            catch (SecurityException ignored) { }
        }
    }

    void stop() {
        wanted = false;
        drop();
        if (listening && msm != null) {
            try { msm.removeOnActiveSessionsChangedListener(sessionsListener); } catch (Exception ignored) { }
            listening = false;
        }
        host.onSyncChanged();
    }

    private void drop() {
        if (ctl != null) { try { ctl.unregisterCallback(cb); } catch (Exception ignored) { } }
        ctl = null;
    }

    void attach(MediaController c) {
        drop();
        ctl = c;
        try { c.registerCallback(cb, h); } catch (Exception ignored) { }
        host.onSyncChanged();
    }

    List<MediaController> candidates() {
        List<MediaController> out = new ArrayList<>();
        if (msm == null) return out;
        try {
            for (MediaController m : msm.getActiveSessions(cn))
                if (!m.getPackageName().equals(ctx.getPackageName()) && m.getPlaybackState() != null) out.add(m);
        } catch (SecurityException ignored) { }
        return out;
    }

    // ---------- reading ----------
    Pos read() {
        if (ctl == null) return null;
        PlaybackState st = ctl.getPlaybackState();
        if (st == null) return null;
        Pos p = new Pos();
        long pos = st.getPosition();
        if (pos < 0) { p.unknown = true; return p; }
        int s = st.getState();
        p.playing = s == PlaybackState.STATE_PLAYING || s == PlaybackState.STATE_FAST_FORWARDING || s == PlaybackState.STATE_REWINDING;
        double t = pos / 1000.0;
        if (p.playing) {
            long upd = st.getLastPositionUpdateTime();
            if (upd > 0) t += (SystemClock.elapsedRealtime() - upd) * st.getPlaybackSpeed() / 1000.0;
        }
        p.t = Math.max(0, t);
        return p;
    }

    String label() { return ctl == null ? "" : labelOf(ctl); }

    String title() {
        if (ctl == null) return "";
        MediaMetadata m = ctl.getMetadata();
        String t = m == null ? null : m.getString(MediaMetadata.METADATA_KEY_TITLE);
        return t == null ? "" : t;
    }

    static String titleOf(MediaController c) {
        MediaMetadata m = c.getMetadata();
        String t = m == null ? null : m.getString(MediaMetadata.METADATA_KEY_TITLE);
        return t == null ? "" : t;
    }

    String labelOf(MediaController c) {
        try {
            PackageManager pm = ctx.getPackageManager();
            return pm.getApplicationLabel(pm.getApplicationInfo(c.getPackageName(), 0)).toString();
        } catch (Exception e) {
            return c.getPackageName();
        }
    }

    String packageName() { return ctl == null ? null : ctl.getPackageName(); }

    // ---------- control (forwarded to the player) ----------
    void playPause() {
        if (ctl == null) return;
        Pos p = read();
        try {
            if (p != null && p.playing) ctl.getTransportControls().pause(); else ctl.getTransportControls().play();
        } catch (Exception ignored) { }
    }

    void seekTo(double seconds) {
        if (ctl == null) return;
        try { ctl.getTransportControls().seekTo((long) (Math.max(0, seconds) * 1000)); } catch (Exception ignored) { }
    }
}
