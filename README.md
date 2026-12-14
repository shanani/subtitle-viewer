# Subtitle Viewer

Full-screen SRT subtitle player — shows only the subtitles on a black screen, like a movie, without the video.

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

## Android app (phones, tablets, Android TV)
The `android/` folder wraps `index.html` in a native app (WebView). It runs full screen, keeps the screen on, works with a TV remote (D-pad, OK, media keys) and appears in the Android TV launcher. You can also open an `.srt` from a file manager with **Open with › Subtitle Viewer**.

### Automatic builds
`.github/workflows/android.yml` builds the APK on every push:
- **Any branch:** the APK is attached to the workflow run (Actions › run › *Artifacts*).
- **`main`:** also publishes a GitHub Release `v1.0.<build number>` with `SubtitleViewer-*.apk`.

**One-time setup:** in *Settings › Secrets and variables › Actions*, add a repository secret named `SIGNING_PASSWORD` (any password, 6+ characters). The first build on `main` creates the app's signing key and commits it, encrypted with that password, to `android/signing/release.p12.enc`. Every later build reuses it. Android only installs an update if it's signed with the same key, so don't change this password or delete that file.

### Auto-update
When it starts, the app checks this repo's latest Release. If the version is newer, it asks to download and install it. The first time, Android asks you to allow *Install unknown apps* for Subtitle Viewer. You can also check manually: ⚙ › *Check for updates*.

Install the first APK by downloading it from the Releases page on the device (or `adb install`). After that, updates come through the app.
