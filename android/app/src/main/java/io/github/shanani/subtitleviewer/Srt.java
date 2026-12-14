package io.github.shanani.subtitleviewer;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** SRT parsing, encoding detection, language / direction logic (port of the web version). */
final class Srt {
    static final class Cue {
        double s, e;
        List<String> lines = new ArrayList<>();
        String text = "";
        boolean rtl;
        int maxLen;
    }

    /** Result of analysing a whole file. */
    static final class Info {
        boolean fileRtl;
        String lang = "en";          // ar | he | en
        boolean reversed;            // punctuation moved to the start (old LTR-player files)
        boolean ltrFix;              // reversed file rendered with LTR base direction
    }

    private static final Pattern RE = Pattern.compile(
            "(\\d{1,2}):(\\d{2}):(\\d{2})[,.](\\d{1,3})\\s*-->\\s*(\\d{1,2}):(\\d{2}):(\\d{2})[,.](\\d{1,3})");
    private static final String P = ".!?؟،,:;…";
    private static final Pattern LEAD_P = Pattern.compile("^[" + P + "]+\\s*[^\\s" + P + "]");
    private static final Pattern END_P = Pattern.compile("[" + P + "]$");

    private Srt() { }

    // ---------- decoding ----------
    static String decode(byte[] b) {
        if (b.length >= 2 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xFE) return new String(b, 2, b.length - 2, Charset.forName("UTF-16LE"));
        if (b.length >= 2 && (b[0] & 0xFF) == 0xFE && (b[1] & 0xFF) == 0xFF) return new String(b, 2, b.length - 2, Charset.forName("UTF-16BE"));
        try {
            return Charset.forName("UTF-8").newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(b)).toString();
        } catch (CharacterCodingException ex) {
            return new String(b, Charset.forName("windows-1256"));
        }
    }

    // ---------- parsing ----------
    private static double ts(Matcher m, int i) {
        String ms = m.group(i + 3);
        while (ms.length() < 3) ms += "0";
        return Integer.parseInt(m.group(i)) * 3600 + Integer.parseInt(m.group(i + 1)) * 60
                + Integer.parseInt(m.group(i + 2)) + Integer.parseInt(ms) / 1000.0;
    }

    static List<Cue> parse(String txt) {
        txt = txt.replace("﻿", "").replace("\r", "");
        List<Cue> out = new ArrayList<>();
        for (String block : txt.split("\n\\s*\n")) {
            String[] lines = block.split("\n");
            int idx = -1;
            Matcher m = null;
            for (int i = 0; i < lines.length; i++) {
                Matcher mm = RE.matcher(lines[i]);
                if (mm.find()) { idx = i; m = mm; break; }
            }
            if (idx < 0) continue;
            Cue c = new Cue();
            c.s = ts(m, 1);
            c.e = ts(m, 5);
            for (int i = idx + 1; i < lines.length; i++) {
                String l = lines[i].replaceAll("<[^>]+>", "").replaceAll("\\{\\\\[^}]*\\}", "").trim();
                if (!l.isEmpty()) c.lines.add(l);
            }
            if (!c.lines.isEmpty()) out.add(c);
        }
        Collections.sort(out, (a, b) -> Double.compare(a.s, b.s));
        return out;
    }

    // ---------- character classes ----------
    static boolean isRtlChar(char c) {
        return (c >= 0x0590 && c <= 0x08FF) || (c >= 0xFB1D && c <= 0xFDFF) || (c >= 0xFE70 && c <= 0xFEFF);
    }

    static boolean isLatinChar(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= 0xC0 && c <= 0x24F) || (c >= 0x400 && c <= 0x4FF);
    }

    static boolean hasRtl(String s) {
        for (int i = 0; i < s.length(); i++) if (isRtlChar(s.charAt(i))) return true;
        return false;
    }

    static boolean hasLatin(String s) {
        for (int i = 0; i < s.length(); i++) if (isLatinChar(s.charAt(i))) return true;
        return false;
    }

    // ---------- analysis ----------
    /**
     * @param dirMode "auto" | "rtl" | "ltr"
     * @param fixMode "auto" | "on" | "off"  (reversed-punctuation fix)
     */
    static Info prepare(List<Cue> cues, String dirMode, String fixMode) {
        Info info = new Info();
        int ar = 0, he = 0, la = 0;
        int rev = 0, ok = 0;
        for (Cue c : cues) {
            for (String l : c.lines) {
                for (int i = 0; i < l.length(); i++) {
                    char ch = l.charAt(i);
                    if ((ch >= 0x0600 && ch <= 0x06FF) || (ch >= 0x0750 && ch <= 0x077F)
                            || (ch >= 0xFB50 && ch <= 0xFDFF) || (ch >= 0xFE70 && ch <= 0xFEFF)) ar++;
                    else if (ch >= 0x0590 && ch <= 0x05FF) he++;
                    else if (isLatinChar(ch)) la++;
                }
                if (!hasRtl(l)) continue;
                String t = l.trim();
                boolean lead = LEAD_P.matcher(t).find(), end = END_P.matcher(t).find();
                if (lead && !end) rev++;
                else if (end && !lead) ok++;
            }
        }
        if (ar >= he && ar > la) { info.fileRtl = true; info.lang = "ar"; }
        else if (he > la) { info.fileRtl = true; info.lang = "he"; }
        info.reversed = rev >= 3 && rev > ok;
        // reversed files were authored for LTR players, so the correct look = LTR base direction, untouched
        info.ltrFix = "on".equals(fixMode) || ("auto".equals(fixMode) && info.reversed);

        for (Cue c : cues) {
            String text = c.lines.size() > 2 ? join(c.lines, " ") : join(c.lines, "\n");
            boolean rtl;
            if (!"auto".equals(dirMode)) rtl = "rtl".equals(dirMode);
            else if (hasRtl(text)) rtl = !info.ltrFix;
            else rtl = hasLatin(text) ? false : info.fileRtl;
            if (rtl) {
                StringBuilder sb = new StringBuilder();
                for (String l : text.split("\n", -1)) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append('‏').append(l).append('‏');
                }
                text = sb.toString();
            }
            c.text = text;
            c.rtl = rtl;
            int ml = 0;
            for (String l : text.split("\n", -1)) ml = Math.max(ml, l.length());
            c.maxLen = ml;
        }
        return info;
    }

    private static String join(List<String> l, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < l.size(); i++) { if (i > 0) sb.append(sep); sb.append(l.get(i)); }
        return sb.toString();
    }

    /** Index of the cue showing at time t, or -1. */
    static int find(List<Cue> cues, double t) {
        int lo = 0, hi = cues.size() - 1, r = -1;
        while (lo <= hi) {
            int m = (lo + hi) >>> 1;
            if (cues.get(m).s <= t) { r = m; lo = m + 1; } else hi = m - 1;
        }
        return r >= 0 && t < cues.get(r).e ? r : -1;
    }
}
