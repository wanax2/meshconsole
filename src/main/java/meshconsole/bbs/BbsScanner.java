package meshconsole.bbs;

import meshconsole.analysis.Json;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Scanner on the BBS, from a ScannerDeck page (its transcripts and incidents): SCAN, FIRE / POLICE / EMS, INC, and
 * SUB SCAN alerts for new fire and crash incidents. Replies are pulled on request, so nothing floods the channel.
 */
final class BbsScanner {
    private BbsScanner() { }
    static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault());

    private static String base(String url) { return url.trim().replaceAll("/+$", ""); }

    /**
     * 1.29.20: the Scanner box may hold several ScannerDeck addresses separated by commas or spaces (Arlington on
     * arlscan, DC on dcscan …); their lists are merged. A scanner that doesn't answer is skipped; all failing throws.
     */
    static List<Object> fetchAll(String urls, String pathAndQuery, String sortKey) throws java.io.IOException {
        List<Object> all = new ArrayList<>(); int ok = 0; java.io.IOException last = null;
        for (String u : urls.trim().split("[,\\s]+")) {
            if (u.isBlank()) continue;
            try { Object root = Json.parse(BbsExtras.get(base(u) + pathAndQuery)); if (root instanceof List<?> l) all.addAll(l); ok++; }
            catch (java.io.IOException e) { last = e; }
            catch (Exception e) { last = new java.io.IOException(e.getMessage()); }
        }
        if (ok == 0) throw last != null ? last : new java.io.IOException("no scanner address");
        if (sortKey != null) all.sort(Comparator.comparingDouble(o -> o instanceof Map<?, ?> m ? num(m.get(sortKey)) : 0));
        return all;
    }
    private static double num(Object o) { try { return Double.parseDouble(Json.str(o)); } catch (Exception e) { return 0; } }

    /** Short label for a system: ARL, ALX, DC, CAY … (shown on each line so people know where a call is from). */
    static String code(String sysLabel) {
        String l = sysLabel.toLowerCase();
        if (l.startsWith("alex")) return "ALX";
        if (l.startsWith("arl")) return "ARL";
        if (l.contains("district of columbia") || l.startsWith("dc") || l.startsWith("washington")) return "DC";
        String c = sysLabel.replaceAll("[^A-Za-z]", "").toUpperCase();
        return c.length() > 3 ? c.substring(0, 3) : c;
    }

    /** Does a system match the area asked for ("ALX", "Alexandria", "ARL", "DC" …)? Blank = everything. */
    static boolean area(String sysLabel, String want) {
        if (want == null || want.isBlank()) return true;
        String w = want.trim().toLowerCase();
        return code(sysLabel).equalsIgnoreCase(w) || sysLabel.toLowerCase().startsWith(w);
    }

    /** The newest transcribed calls in the last hour, optionally only groups/talkgroups matching a filter. */
    static List<String> latest(String url, String filter, int n) { return latest(url, filter, n, null); }

    static List<String> latest(String url, String filter, int n, String want) {
        List<String> out = new ArrayList<>();
        try {
            long from = System.currentTimeMillis() - 3600_000L;
            List<Object> calls = fetchAll(url, "/api/calls?from=" + from + "&limit=2000", "start");
            String re = filter == null ? null : "(?i).*(" + filter + ").*";
            for (int i = calls.size() - 1; i >= 0 && out.size() < n; i--) {
                Map<?, ?> c = (Map<?, ?>) calls.get(i);
                String text = Json.str(c.get("text")).trim(), tg = Json.str(c.get("tgLabel")), group = Json.str(c.get("group"));
                if (text.isEmpty()) continue;
                if (re != null && !(tg + " " + group).matches(re)) continue;
                String sys = Json.str(c.get("sysLabel"));
                if (!area(sys, want)) continue;
                long t = (long) Double.parseDouble(Json.str(c.get("start")));
                out.add(code(sys) + " " + HM.format(Instant.ofEpochMilli(t)) + " " + shortTg(tg) + ": " + clip(text, 105));
            }
        } catch (Exception e) { out.add("Scanner not reachable right now."); }
        if (out.isEmpty()) out.add("Nothing transcribed in the last hour" + (filter == null ? "." : " for that."));
        return out;
    }

    // ---- 1.29.19: "what's happening" instead of the newest calls, which are mostly "copy" and "10-4"
    private static final java.util.regex.Pattern ROUTINE = java.util.regex.Pattern.compile(
            "(?i)^[\\s.,!?-]*(copy( that)?|10-4|received|roger|ok(ay)?|affirm(ative)?|negative|thank(s| you)( very much)?|go ahead|stand ?by|"
            + "clear|en ?route|on scene|responding|yes( sir| ma'?am)?|no( sir| ma'?am)?|that'?s correct|correct|understood|"
            + "\\[?blank_audio\\]?|\\(?music\\)?|\\.\\.\\.|you)[\\s.,!?-]*$");
    private static final java.util.regex.Pattern EVENT = java.util.regex.Pattern.compile(
            "(?i)\\b(fire|smoke|alarm|crash|collision|accident|wreck|injur\\w*|shot|shots|shooting|stab\\w*|assault|robbery|burglar\\w*|"
            + "medical|unconscious|cardiac|breathing|overdose|seizure|fall|fell|rescue|hazmat|gas leak|odor|pursuit|missing|structure|"
            + "entrap\\w*|transport|hospital|trauma|bleeding|weapon|gun|suspect|fight|disturbance|alarm|flood|wires down|tree down)\\b");
    private static final java.util.regex.Pattern PLACE = java.util.regex.Pattern.compile(
            "(?i)(\\b\\d{2,5}\\s+(block\\b|[a-z]+\\s+(st|street|rd|road|ave|avenue|blvd|boulevard|pike|pkwy|parkway|dr|drive|ln|lane|way|pl|place|ct|court|hwy|highway)\\b)"
            + "|\\bintersection\\b|\\b(route|rt|i)-?\\s?\\d{1,3}\\b|\\bmetro\\b|\\bstation\\b)");

    /** How informative a transcript is: 0 for "copy", "10-4" and other routine chatter; higher with events and places. */
    static int score(String text) {
        String t = text.trim();
        if (t.length() < 20 || ROUTINE.matcher(t).matches()) return 0;
        String[] w = t.split("\\s+");
        if (w.length < 4) return 0;
        Set<String> uniq = new HashSet<>(); for (String x : w) uniq.add(x.toLowerCase());
        if (uniq.size() * 2 < w.length) return 0;                       // "you you you you" – transcription noise
        int sc = Math.min(3, w.length / 6);
        if (EVENT.matcher(t).find()) sc += 3;
        if (PLACE.matcher(t).find()) sc += 2;
        return sc;
    }

    /** The most informative calls of the last hour (newest first among them), or a "quiet" line. */
    static List<String> notable(String url, String filter, int n, String want) {
        List<String> out = new ArrayList<>();
        int seen = 0;
        try {
            long from = System.currentTimeMillis() - 3600_000L;
            List<Object> calls = fetchAll(url, "/api/calls?from=" + from + "&limit=2000", "start");
            String re = filter == null ? null : "(?i).*(" + filter + ").*";
            record C(long t, int sc, String line) { }
            List<C> good = new ArrayList<>();
            Set<String> dup = new HashSet<>();
            for (Object o : calls) {
                Map<?, ?> c = (Map<?, ?>) o;
                String text = Json.str(c.get("text")).trim(), tg = Json.str(c.get("tgLabel")), group = Json.str(c.get("group"));
                if (text.isEmpty()) continue;
                if (re != null && !(tg + " " + group).matches(re)) continue;
                String sys = Json.str(c.get("sysLabel"));
                if (!area(sys, want)) continue;
                seen++;
                int sc = score(text);
                if (sc < 3 || !dup.add(text.toLowerCase().replaceAll("\\W+", ""))) continue;
                long t = (long) Double.parseDouble(Json.str(c.get("start")));
                good.add(new C(t, sc, code(sys) + " " + HM.format(Instant.ofEpochMilli(t)) + " " + shortTg(tg) + ": " + clip(text, 105)));
            }
            good.sort((a, b) -> Long.compare(b.t(), a.t()));   // the newest of the informative calls
            for (C c : good.subList(0, Math.min(n, good.size()))) out.add(c.line());
        } catch (Exception e) { return List.of("Scanner not reachable right now."); }
        if (out.isEmpty()) out.add(seen == 0 ? "Nothing transcribed in the last hour" + (filter == null ? "." : " for that.")
                : "Quiet: " + seen + " calls in the last hour, all routine. SCAN ALL for the raw latest.");
        return out;
    }

    /** SCAN: incidents of the last 2 h, then the most informative calls of the last hour. */
    static List<String> summary(String url, String want) {
        List<String> out = new ArrayList<>();
        List<String> inc = incidents(url, 2, 3, want);
        boolean hasInc = !inc.isEmpty() && !inc.get(0).startsWith("No incidents") && !inc.get(0).startsWith("Scanner not");
        if (hasInc) out.addAll(inc);
        List<String> calls = notable(url, null, hasInc ? 2 : 3, want);
        if (hasInc && calls.size() == 1 && calls.get(0).startsWith("Quiet")) return out;
        out.addAll(calls);
        return out;
    }

    /** Recent incidents (places named in transcripts), newest first. */
    static List<String> incidents(String url, int hours, int n) { return incidents(url, hours, n, null); }

    static List<String> incidents(String url, int hours, int n, String want) {
        List<String> out = new ArrayList<>();
        try {
            List<Object> list = fetchAll(url, "/api/incidents?hours=" + hours, "last"); Collections.reverse(list);   // newest first
            for (Object o : list) {
                if (out.size() >= n) break;
                Map<?, ?> i = (Map<?, ?>) o;
                if (!area(Json.str(i.get("sysLabel")), want)) continue;
                long t = (long) Double.parseDouble(Json.str(i.get("last")));
                int calls = i.get("calls") instanceof List<?> cl ? cl.size() : 1;
                out.add(code(Json.str(i.get("sysLabel"))) + " " + HM.format(Instant.ofEpochMilli(t)) + " " + Json.str(i.get("type")).toUpperCase() + " " + Json.str(i.get("place")) + " (" + calls + ")");
            }
        } catch (Exception e) { return List.of("Scanner not reachable right now."); }
        if (out.isEmpty()) out.add("No incidents in the last " + hours + " h.");
        return out;
    }

    /** New fire/crash incidents since the last check, as one-line alerts; ids already sent are skipped. */
    static List<String> newAlerts(String url, Set<String> sent) {
        List<String> out = new ArrayList<>();
        try {
            List<Object> list = fetchAll(url, "/api/incidents?hours=1", null);
            for (Object o : list) {
                Map<?, ?> i = (Map<?, ?>) o;
                String id = Json.str(i.get("id")), type = Json.str(i.get("type"));
                if (sent.contains(id) || !(type.equals("fire") || type.equals("crash"))) continue;
                sent.add(id);
                String first = "";
                if (i.get("notes") instanceof List<?> notes && !notes.isEmpty()) first = Json.str(((Map<?, ?>) notes.get(0)).get("text"));
                long t = (long) Double.parseDouble(Json.str(i.get("first")));
                out.add("Scanner " + code(Json.str(i.get("sysLabel"))) + " " + HM.format(Instant.ofEpochMilli(t)) + ": " + type.toUpperCase() + " at " + Json.str(i.get("place")) + (first.isEmpty() ? "" : " - " + clip(first, 90)));
            }
        } catch (Exception ignored) { }
        return out;
    }

    /** Packs lines into as few ~190-character messages as possible (at most two). */
    static List<String> pack(String head, List<String> lines) {
        List<String> msgs = new ArrayList<>();
        StringBuilder sb = new StringBuilder(head);
        boolean fresh = true;   // nothing after the heading yet
        for (String l : lines) {
            if (sb.length() + l.length() + 3 > 190) { msgs.add(sb.toString()); if (msgs.size() == 2) return msgs; sb = new StringBuilder(); fresh = true; }
            if (!fresh) sb.append(" | ");
            sb.append(l); fresh = false;
        }
        if (sb.length() > 0) msgs.add(sb.toString());
        return msgs;
    }

    static String shortTg(String tg) { return tg.length() > 18 ? tg.substring(0, 18) : tg; }
    static String clip(String s, int n) { return s.length() <= n ? s : s.substring(0, n - 1) + "…"; }
}
