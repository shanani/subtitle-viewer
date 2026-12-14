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
            "(?:(\\d+):)?(\\d{1,2}):(\\d{2})[,.](\\d{1,3})\\s*-->\\s*(?:(\\d+):)?(\\d{1,2}):(\\d{2})[,.](\\d{1,3})");
    private static final String P = ".!?؟،,:;…";
    private static final Pattern LEAD_P = Pattern.compile("^[" + P + "]+\\s*[^\\s" + P + "]");
    private static final Pattern END_P = Pattern.compile("[" + P + "]$");

    private Srt() { }

    // ---------- decoding ----------
    /** {charset name, label}; "auto" = BOM / UTF-8 / else Windows-1256 (Arabic). */
    static final String[][] ENCODINGS = {
            {"auto", "تلقائي"}, {"UTF-8", "UTF-8"}, {"UTF-16", "UTF-16"},
            {"windows-1256", "Windows-1256 · عربي"}, {"windows-1255", "Windows-1255 · עברית"},
            {"windows-1252", "Windows-1252 · Latin"}, {"windows-1250", "Windows-1250 · Central Europe"},
            {"windows-1251", "Windows-1251 · Cyrillic"}, {"windows-1253", "Windows-1253 · Ελληνικά"},
            {"windows-1254", "Windows-1254 · Türkçe"}, {"windows-874", "Windows-874 · ไทย"},
            {"GBK", "GBK · 简体中文"}, {"Big5", "Big5 · 繁體中文"}, {"Shift_JIS", "Shift-JIS · 日本語"}, {"EUC-KR", "EUC-KR · 한국어"}};

    static String encodingLabel(String enc) {
        for (String[] e : ENCODINGS) if (e[0].equalsIgnoreCase(enc)) return e[1];
        return ENCODINGS[0][1];
    }

    static String decode(byte[] b) { return decode(b, "auto"); }

    static String decode(byte[] b, String enc) {
        if (enc != null && !"auto".equalsIgnoreCase(enc)) {
            try { return new String(b, Charset.forName(enc)); } catch (Exception ignored) { }
        }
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
        int h = m.group(i) == null ? 0 : Integer.parseInt(m.group(i));      // hours are optional in WebVTT
        return h * 3600 + Integer.parseInt(m.group(i + 1)) * 60
                + Integer.parseInt(m.group(i + 2)) + Integer.parseInt(ms) / 1000.0;
    }

    /** Detects the format from the content: SRT, WebVTT, ASS/SSA, MicroDVD (.sub) or SBV. */
    static List<Cue> parse(String txt) {
        txt = txt.replace("\uFEFF", "").replace("\r", "");
        List<Cue> out;
        if (txt.contains("[Events]") && txt.contains("Dialogue:")) out = parseAss(txt);
        else if (MICRODVD.matcher(txt).find()) out = parseMicroDvd(txt);
        else if (SBV.matcher(txt).find()) out = parseSbv(txt);
        else if (SAMI.matcher(txt).find()) out = parseSami(txt);
        else if (XMLTT.matcher(txt).find()) out = parseXml(txt);
        else if (SUBV2.matcher(txt).find()) out = parseSubViewer(txt);
        else if (MPL2.matcher(txt).find()) out = parseMpl2(txt);
        else if (txt.contains("-->")) out = parseSrt(txt);        // SRT and WebVTT (header/NOTE/STYLE blocks have no timing line)
        else if (LRC.matcher(txt).find()) out = parseLrc(txt);
        else if (TMP.matcher(txt).find()) out = parseTmp(txt);
        else out = parseSrt(txt);
        Collections.sort(out, (a, b) -> Double.compare(a.s, b.s));
        return out;
    }

    private static final Pattern MICRODVD = Pattern.compile("(?m)^\\{\\d+\\}\\{\\d+\\}.+$");
    private static final Pattern SAMI = Pattern.compile("(?i)<sync\\s");
    private static final Pattern XMLTT = Pattern.compile("(?is)<(?:p|text)\\b[^>]*\\b(?:begin|start|t)\\s*=\\s*[\"'][^\"']*[\"']");
    private static final Pattern SUBV2 = Pattern.compile("(?m)^\\d{1,2}:\\d{2}:\\d{2}[.,]\\d{1,3},\\d{1,2}:\\d{2}:\\d{2}[.,]\\d{1,3}\\s*$");
    private static final Pattern MPL2 = Pattern.compile("(?m)^\\[\\d+\\]\\[\\d+\\].+$");
    private static final Pattern LRC = Pattern.compile("(?m)^\\s*\\[\\d{1,3}:\\d{2}(?:[.:]\\d{1,3})?\\]");
    private static final Pattern TMP = Pattern.compile("(?m)^\\d{1,2}:\\d{2}:\\d{2}[:=].+$");
    private static final Pattern NUMENT = Pattern.compile("(?i)&#(x?)([0-9a-f]+);");
    private static final Pattern SBV = Pattern.compile("(?m)^\\d+:\\d{2}:\\d{2}\\.\\d{3},\\d+:\\d{2}:\\d{2}\\.\\d{3}\\s*$");

    private static void addCue(List<Cue> out, double s, double e, String text) {
        Cue c = new Cue();
        c.s = s;
        c.e = e;
        for (String l : text.split("\n")) {
            l = l.replaceAll("<[^>]+>", "").replaceAll("\\{[^}]*\\}", "").trim();
            if (!l.isEmpty()) c.lines.add(l);
        }
        if (!c.lines.isEmpty() && e > s) out.add(c);
    }

    // ----- ASS / SSA -----
    private static double assTime(String t) {
        String[] p = t.trim().split(":");
        if (p.length != 3) return -1;
        return Integer.parseInt(p[0]) * 3600 + Integer.parseInt(p[1]) * 60 + Double.parseDouble(p[2]);
    }

    private static List<Cue> parseAss(String txt) {
        List<Cue> out = new ArrayList<>();
        boolean inEvents = false;
        int iStart = -1, iEnd = -1, iText = -1, n = 0;
        for (String line : txt.split("\n")) {
            String t = line.trim();
            if (t.startsWith("[")) { inEvents = t.equalsIgnoreCase("[Events]"); continue; }
            if (!inEvents) continue;
            if (t.regionMatches(true, 0, "Format:", 0, 7)) {
                String[] f = t.substring(7).split(",");
                n = f.length;
                for (int i = 0; i < n; i++) {
                    String name = f[i].trim().toLowerCase(java.util.Locale.ROOT);
                    if (name.equals("start")) iStart = i; else if (name.equals("end")) iEnd = i; else if (name.equals("text")) iText = i;
                }
            } else if (t.regionMatches(true, 0, "Dialogue:", 0, 9) && iText >= 0 && iStart >= 0 && iEnd >= 0) {
                String[] parts = t.substring(9).trim().split(",", n);
                if (parts.length < n) continue;
                try {
                    String text = parts[iText].replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " ");
                    addCue(out, assTime(parts[iStart]), assTime(parts[iEnd]), text);
                } catch (NumberFormatException ignored) { }
            }
        }
        return out;
    }

    // ----- MicroDVD (.sub): frame based; the first cue may carry the fps ({1}{1}23.976) -----
    private static List<Cue> parseMicroDvd(String txt) {
        List<Cue> out = new ArrayList<>();
        Pattern line = Pattern.compile("^\\{(\\d+)\\}\\{(\\d+)\\}(.*)$");
        double fps = 23.976;
        boolean first = true;
        for (String l : txt.split("\n")) {
            Matcher m = line.matcher(l.trim());
            if (!m.matches()) continue;
            String body = m.group(3);
            if (first) {
                first = false;
                if (Integer.parseInt(m.group(1)) <= 1) {
                    try { double f = Double.parseDouble(body.trim()); if (f >= 10 && f <= 120) { fps = f; continue; } } catch (NumberFormatException ignored) { }
                }
            }
            addCue(out, Long.parseLong(m.group(1)) / fps, Long.parseLong(m.group(2)) / fps, body.replace("|", "\n"));
        }
        return out;
    }

    // ----- SBV (YouTube): "0:00:01.000,0:00:03.000" -----
    private static List<Cue> parseSbv(String txt) {
        List<Cue> out = new ArrayList<>();
        Pattern t = Pattern.compile("^(\\d+):(\\d{2}):(\\d{2})\\.(\\d{3}),(\\d+):(\\d{2}):(\\d{2})\\.(\\d{3})$");
        for (String block : txt.split("\n\\s*\n")) {
            String[] lines = block.trim().split("\n", 2);
            Matcher m = t.matcher(lines[0].trim());
            if (!m.matches() || lines.length < 2) continue;
            double s = Integer.parseInt(m.group(1)) * 3600 + Integer.parseInt(m.group(2)) * 60 + Integer.parseInt(m.group(3)) + Integer.parseInt(m.group(4)) / 1000.0;
            double e = Integer.parseInt(m.group(5)) * 3600 + Integer.parseInt(m.group(6)) * 60 + Integer.parseInt(m.group(7)) + Integer.parseInt(m.group(8)) / 1000.0;
            addCue(out, s, e, lines[1]);
        }
        return out;
    }

    // ----- shared helpers -----
    /** Decodes HTML/XML entities (twice, because YouTube timedtext is escaped inside escaped XML). */
    private static String unescape(String s) {
        for (int round = 0; round < 2; round++) {
            s = s.replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'");
            Matcher m = NUMENT.matcher(s);
            StringBuffer sb = new StringBuffer();
            while (m.find()) {
                String rep = m.group(0);
                try {
                    int cp = m.group(1).isEmpty() ? Integer.parseInt(m.group(2)) : Integer.parseInt(m.group(2), 16);
                    if (cp > 0 && cp <= 0x10FFFF) rep = new String(Character.toChars(cp));
                } catch (NumberFormatException ignored) { }
                m.appendReplacement(sb, Matcher.quoteReplacement(rep));
            }
            m.appendTail(sb);
            s = sb.toString().replace("&amp;", "&");
        }
        return s;
    }

    private static String markupToText(String s) {
        return unescape(s.replaceAll("(?i)<br\\s*/?>", "\n").replaceAll("<[^>]+>", "")).trim();
    }

    private static double frac(String digits) {
        if (digits == null || digits.isEmpty()) return 0;
        return Integer.parseInt(digits) / Math.pow(10, digits.length());
    }

    // ----- TTML / DFXP / YouTube timedtext (XML) -----
    private static final Pattern XMLEL = Pattern.compile("(?is)<(p|text)\\b([^>]*?)(?:/>|>(.*?)</\\1\\s*>)");
    private static final Pattern ATTR = Pattern.compile("([\\w:.-]+)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)')");

    private static double clock(String v, boolean plainIsMs) {
        v = v.trim();
        try {
            if (v.endsWith("ms")) return Double.parseDouble(v.substring(0, v.length() - 2)) / 1000;
            if (v.endsWith("s")) return Double.parseDouble(v.substring(0, v.length() - 1));
            if (v.endsWith("t")) return Double.parseDouble(v.substring(0, v.length() - 1)) / 10000000.0;
            if (v.contains(":")) {
                String[] p = v.replace(',', '.').split(":");
                if (p.length >= 3) return Integer.parseInt(p[0]) * 3600 + Integer.parseInt(p[1]) * 60 + Double.parseDouble(p[2]);
                if (p.length == 2) return Integer.parseInt(p[0]) * 60 + Double.parseDouble(p[1]);
            }
            double d = Double.parseDouble(v);
            return plainIsMs ? d / 1000 : d;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static List<Cue> parseXml(String txt) {
        List<Cue> out = new ArrayList<>();
        Matcher m = XMLEL.matcher(txt);
        while (m.find()) {
            java.util.Map<String, String> a = new java.util.HashMap<>();
            Matcher am = ATTR.matcher(m.group(2));
            while (am.find()) a.put(am.group(1).toLowerCase(java.util.Locale.ROOT), am.group(2) != null ? am.group(2) : am.group(3));
            double s = -1, e = -1;
            if (a.containsKey("begin")) {                       // TTML / DFXP
                s = clock(a.get("begin"), false);
                if (a.containsKey("end")) e = clock(a.get("end"), false);
                else if (a.containsKey("dur")) e = s + clock(a.get("dur"), false);
            } else if (a.containsKey("start")) {                // timedtext v1: seconds
                s = clock(a.get("start"), false);
                if (a.containsKey("dur")) e = s + clock(a.get("dur"), false);
            } else if (a.containsKey("t")) {                    // timedtext v3: milliseconds
                s = clock(a.get("t"), true);
                if (a.containsKey("d")) e = s + clock(a.get("d"), true);
            }
            if (s < 0 || e <= s || m.group(3) == null) continue;
            addCue(out, s, e, markupToText(m.group(3)));
        }
        return out;
    }

    // ----- SAMI / SMI -----
    private static List<Cue> parseSami(String txt) {
        Pattern sync = Pattern.compile("(?is)<sync\\b[^>]*?start\\s*=\\s*[\"']?(\\d+)[\"']?[^>]*>(.*?)(?=<sync\\b|</body|\\z)");
        Pattern par = Pattern.compile("(?is)<p\\b([^>]*)>(.*?)(?=<p\\b|\\z)");
        Pattern cls = Pattern.compile("(?i)class\\s*=\\s*[\"']?([\\w-]+)");
        java.util.Map<String, List<Object[]>> byClass = new java.util.LinkedHashMap<>();
        Matcher sm = sync.matcher(txt);
        while (sm.find()) {
            double t = Long.parseLong(sm.group(1)) / 1000.0;
            String inner = sm.group(2);
            Matcher pm = par.matcher(inner);
            boolean any = false;
            while (pm.find()) {
                any = true;
                Matcher cm = cls.matcher(pm.group(1));
                String c = cm.find() ? cm.group(1) : "_";
                if (!byClass.containsKey(c)) byClass.put(c, new ArrayList<Object[]>());
                byClass.get(c).add(new Object[]{t, markupToText(pm.group(2))});
            }
            if (!any) {
                if (!byClass.containsKey("_")) byClass.put("_", new ArrayList<Object[]>());
                byClass.get("_").add(new Object[]{t, markupToText(inner)});
            }
        }
        List<Object[]> best = new ArrayList<>();
        int bestN = -1;
        for (List<Object[]> l : byClass.values()) {          // several languages in one file: keep the fullest track
            int n = 0;
            for (Object[] o : l) if (!((String) o[1]).trim().isEmpty()) n++;
            if (n > bestN) { bestN = n; best = l; }
        }
        List<Cue> out = new ArrayList<>();
        for (int i = 0; i < best.size(); i++) {
            String text = (String) best.get(i)[1];
            if (text.trim().isEmpty()) continue;             // &nbsp; = clear the screen
            double s = (Double) best.get(i)[0];
            double e = i + 1 < best.size() ? (Double) best.get(i + 1)[0] : s + 4;
            addCue(out, s, e, text);
        }
        return out;
    }

    // ----- LRC (lyrics) -----
    private static List<Cue> parseLrc(String txt) {
        Pattern tag = Pattern.compile("\\[(\\d{1,3}):(\\d{2})(?:[.:](\\d{1,3}))?\\]");
        List<Object[]> entries = new ArrayList<>();
        for (String line : txt.split("\n")) {
            Matcher m = tag.matcher(line);
            List<Double> times = new ArrayList<>();
            int last = 0;
            while (m.find()) {
                times.add(Integer.parseInt(m.group(1)) * 60 + Integer.parseInt(m.group(2)) + frac(m.group(3)));
                last = m.end();
            }
            if (times.isEmpty()) continue;
            String text = line.substring(last).replaceAll("<\\d+:\\d+(?:[.:]\\d+)?>", "").trim();
            for (double t : times) entries.add(new Object[]{t, text});
        }
        Collections.sort(entries, (x, y) -> Double.compare((Double) x[0], (Double) y[0]));
        List<Cue> out = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) {
            String text = (String) entries.get(i)[1];
            if (text.isEmpty()) continue;
            double s = (Double) entries.get(i)[0];
            double e = i + 1 < entries.size() ? (Double) entries.get(i + 1)[0] : s + 5;
            addCue(out, s, e, text);
        }
        return out;
    }

    // ----- MPL2: [start][end]text, in tenths of a second -----
    private static List<Cue> parseMpl2(String txt) {
        List<Cue> out = new ArrayList<>();
        Pattern p = Pattern.compile("^\\[(\\d+)\\]\\[(\\d+)\\](.*)$");
        for (String l : txt.split("\n")) {
            Matcher m = p.matcher(l.trim());
            if (!m.matches()) continue;
            String body = m.group(3).replace("|", "\n").replaceAll("(?m)^/", "");
            addCue(out, Long.parseLong(m.group(1)) / 10.0, Long.parseLong(m.group(2)) / 10.0, body);
        }
        return out;
    }

    // ----- TMPlayer: hh:mm:ss:text (start time only) -----
    private static List<Cue> parseTmp(String txt) {
        Pattern p = Pattern.compile("^(\\d{1,2}):(\\d{2}):(\\d{2})[:=](.*)$");
        List<double[]> times = new ArrayList<>();
        List<String> texts = new ArrayList<>();
        for (String l : txt.split("\n")) {
            Matcher m = p.matcher(l.trim());
            if (!m.matches()) continue;
            times.add(new double[]{Integer.parseInt(m.group(1)) * 3600 + Integer.parseInt(m.group(2)) * 60 + Integer.parseInt(m.group(3))});
            texts.add(m.group(4).replace("|", "\n"));
        }
        List<Cue> out = new ArrayList<>();
        for (int i = 0; i < times.size(); i++) {
            double s = times.get(i)[0];
            double e = i + 1 < times.size() ? Math.min(times.get(i + 1)[0], s + 7) : s + 4;
            addCue(out, s, e, texts.get(i));
        }
        return out;
    }

    // ----- SubViewer 2: "hh:mm:ss.cc,hh:mm:ss.cc" then text with [br] -----
    private static List<Cue> parseSubViewer(String txt) {
        List<Cue> out = new ArrayList<>();
        Pattern t = Pattern.compile("^(\\d{1,2}):(\\d{2}):(\\d{2})[.,](\\d{1,3}),(\\d{1,2}):(\\d{2}):(\\d{2})[.,](\\d{1,3})$");
        double s = -1, e = -1;
        StringBuilder body = new StringBuilder();
        for (String l : (txt + "\n\n").split("\n")) {
            String line = l.trim();
            Matcher m = t.matcher(line);
            if (m.matches()) {
                if (s >= 0) addCue(out, s, e, body.toString());
                s = Integer.parseInt(m.group(1)) * 3600 + Integer.parseInt(m.group(2)) * 60 + Integer.parseInt(m.group(3)) + frac(m.group(4));
                e = Integer.parseInt(m.group(5)) * 3600 + Integer.parseInt(m.group(6)) * 60 + Integer.parseInt(m.group(7)) + frac(m.group(8));
                body.setLength(0);
            } else if (line.isEmpty()) {
                if (s >= 0) addCue(out, s, e, body.toString());
                s = -1;
                body.setLength(0);
            } else if (s >= 0) {
                body.append(body.length() > 0 ? "\n" : "").append(line.replace("[br]", "\n"));
            }
        }
        if (s >= 0) addCue(out, s, e, body.toString());      // split() drops trailing blanks, so flush the last cue
        return out;
    }

    // ----- SRT / WebVTT -----
    private static List<Cue> parseSrt(String txt) {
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
