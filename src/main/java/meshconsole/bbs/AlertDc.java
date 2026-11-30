package meshconsole.bbs;

import meshconsole.analysis.Json;

import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;

/**
 * 1.29.11: alerts from an Everbridge public notification page – AlertDC is organisation 1332612387832012.
 * The page (member.everbridge.net/&lt;org&gt;/notif) is a script that loads /rest/notif/page?orgId=…&amp;pageNo=1&amp;pageSize=25,
 * which wants the session cookie the page itself hands out; pageSize must be 25.
 */
final class AlertDc {
    private AlertDc() { }

    static final String DC_ORG = "1332612387832012";
    private static final String BASE = "https://member.everbridge.net";
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
            .cookieHandler(new CookieManager()).followRedirects(HttpClient.Redirect.NORMAL).build();
    private static volatile long cookieAt;

    enum Kind { URGENT, ROUTINE, CRIME }

    record Item(String id, String title, String text, long sent, boolean expired, boolean priority, boolean lifeSafety) {
        Kind kind() {
            String t = (title + " " + text).toLowerCase(Locale.ROOT);
            if (title.toLowerCase(Locale.ROOT).startsWith("crime alert") || t.contains("do not take action call 911")) return Kind.CRIME;
            if (priority || lifeSafety) return Kind.URGENT;
            for (String w : URGENT_WORDS) if (t.contains(w)) return Kind.URGENT;
            return Kind.ROUTINE;
        }
        boolean fromNws() { String t = (title + " " + text).toLowerCase(Locale.ROOT); return t.contains("national weather service") || t.contains("nws "); }
        /** One mesh message: "AlertDC: …", the "[AlertDC]" tag and line breaks removed. */
        String line() {
            String body = text.isBlank() ? title : text;
            body = body.replace("[AlertDC]", "").replaceAll("\\s+", " ").trim();
            return BbsAi.clip("AlertDC: " + body, 200);
        }
    }

    /** Words that make an alert worth sending to everyone on the channel. */
    static final String[] URGENT_WORDS = {"shelter in place", "shelter-in-place", "evacuat", "emergency", "boil water", "water main",
            "power outage", "outage", "cold alert", "hot weather alert", "heat alert", "extreme heat", "hazmat", "hazardous",
            "gas leak", "explosion", "tornado", "flash flood", "flood warning", "severe thunderstorm", "winter storm", "blizzard",
            "snow emergency", "air quality alert", "code red", "lockdown", "amber alert", "missing child"};

    /** The latest 25 alerts, newest first. Throws on any network or format problem. */
    static List<Item> latest(String org) throws Exception {
        long now = System.currentTimeMillis();
        if (now - cookieAt > 30 * 60_000L) {   // the page hands out the session cookie the list needs
            HTTP.send(HttpRequest.newBuilder(URI.create(BASE + "/" + org + "/notif")).timeout(Duration.ofSeconds(20))
                    .header("User-Agent", "MeshConsole-BBS").GET().build(), HttpResponse.BodyHandlers.discarding());
            cookieAt = now;
        }
        HttpResponse<String> r = HTTP.send(HttpRequest.newBuilder(URI.create(BASE + "/rest/notif/page?orgId=" + org + "&pageNo=1&pageSize=25"))
                .timeout(Duration.ofSeconds(20)).header("Accept", "application/json").header("User-Agent", "MeshConsole-BBS").GET().build(),
                HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) { cookieAt = 0; throw new Exception("HTTP " + r.statusCode()); }
        return parse(r.body());
    }

    static List<Item> parse(String json) throws Exception {
        Object root = Json.parse(json);
        if (!(root instanceof Map<?, ?> m) || !(m.get("data") instanceof List<?> data)) throw new Exception("unexpected reply: " + json.substring(0, Math.min(120, json.length())));
        List<Item> out = new ArrayList<>();
        for (Object o : data) {
            if (!(o instanceof Map<?, ?> a)) continue;
            String id = Json.str(a.get("notificationId"));
            if (id.isEmpty()) continue;
            out.add(new Item(id, Json.str(a.get("title")), Json.str(a.get("textMessage")), (long) Json.num(a.get("sendDate"), 0),
                    Boolean.TRUE.equals(a.get("expired")), Boolean.TRUE.equals(a.get("priority")), Boolean.TRUE.equals(a.get("enableLifeSafety"))));
        }
        return out;
    }
}
