# Subtitle Viewer

Full-screen subtitle player (SRT, WebVTT, ASS/SSA, MicroDVD/SubViewer/MPL2/TMP .sub, SBV, TTML/DFXP, YouTube timedtext, SAMI/SMI, LRC; zip/gz opened directly; selectable encoding) — shows only the subtitles on a black screen, like a movie, without the video.

## Features
- Pick an `.srt` file from the device; auto-detects UTF-8 / UTF-16 / Windows-1256 (Arabic).
- Biggest font that fits in max 2 rows; recalculated only when the screen size changes (rotate / fold / unfold).
- Font size (+/−) and color pickers in settings (⚙).
- Timing offset buttons (−2, −0.5, +0.5, +2 s).
- Tap anywhere to show controls; double-tap left/right to seek −/+5 s (keep tapping to add more).
- Arabic/RTL aware: language detection, per-line direction, and LTR mode for "reversed" files made for old LTR players.
- Remembers the file, position and timing in `localStorage` across reloads.
- Keyboard: Space = play/pause, ←/→ = seek 5 s, F = fullscreen.

## Use
Open `index.html` in a browser (or host it, e.g. GitHub Pages).

## Android app (native – phones, tablets, Android TV)
`android/` is a fully **native** Android app (Java, no WebView, no dependencies) with the same features as the web page: black full-screen subtitles, auto-fit font, Arabic/RTL logic, timing offset, double-tap seek, remembers file and position. It adds TV-remote support (D-pad, OK, media keys), a TV launcher banner, keeps the screen on, handles notches/foldables/rotation, and opens `.srt` files via **Open with** / **Share**. The web page (`index.html`) still works on its own.

### Releasing (GitHub Actions)
`.github/workflows/android.yml` builds the APK on every push:
- **Any branch:** APK attached to the run (Actions › run › *Artifacts*).
- **`main`:** also publishes a Release `v1.0.<build number>` containing `SubtitleViewer-*.apk`.
- **Manual:** Actions › *Android APK* › *Run workflow* (on `main`, tick *release*).

**One-time setup:** add a repository secret `SIGNING_PASSWORD` (Settings › Secrets and variables › Actions › New repository secret; any password, 6+ characters). The first build on `main` creates the signing key and stores it encrypted with that password in `android/signing/release.p12.enc`; all later builds reuse it. Don't change the password or delete the file — Android only accepts updates signed with the same key.

### Auto-update
On launch the app checks this repo's latest Release; if it is newer it offers to download and install it (first time, Android asks to allow *Install unknown apps* for the app). Manual check: ⚙ › *Check for updates*. Install the very first APK from the Releases page (or `adb install`); after that updates arrive from inside the app.

### Player sync (🔗)
Tap 🔗 (or ⚙ › *Sync with player*) to make the subtitles follow another app's player (YouTube, VLC, Chrome, a Cast sender…): play/pause and seeking are mirrored automatically, and the ±0.5 / ±2 s buttons fine-tune the timing. The app asks for **Notification access** itself (it opens the right settings page and continues automatically when you come back; on Android 13+ it also guides you through *Allow restricted settings*). It only reads the player's time and state — never notification content. The player must publish its position; live streams and some sites don't.

### Subtitle search (🔍)
Tap 🔍 to search OpenSubtitles directly. The query is pre-filled from the title of the player you're synced with (or the loaded file name); pick a language, tap a result, and it downloads and loads. First use asks for your own free OpenSubtitles API key + account (opensubtitles.com › API consumers); they are stored only on your device, never in this repo.

### History & player switching
The last 10 loaded/downloaded subtitles are kept on the device: tap the file name (or long-press the 📂 button, or 🕘 in the search window) to reload one. Long-press 🔗 to switch the synced player; by default the app follows whichever player is actually playing, and picking one by hand pins it.
