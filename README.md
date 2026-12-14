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
