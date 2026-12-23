package com.gathin.tvhome;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;
import org.xmlpull.v1.XmlPullParserFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * The screensaver's three small feeds: news headlines (RSS), the team's next game (ESPN's public
 * schedule JSON) and the weather (Open-Meteo, no key). Fetching is plain HttpURLConnection and the
 * parsers are pure functions of the response body, so they run (and are tested) off the TV too.
 */
final class DreamFeeds {

    private static final int TIMEOUT_MS = 8000;
    /** Feeds are small; anything bigger than this is not what we asked for and is dropped. */
    private static final int MAX_BYTES = 1 << 20;

    private DreamFeeds() {}

    static String fetch(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(TIMEOUT_MS);
        c.setReadTimeout(TIMEOUT_MS);
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android TV) tvhome-screensaver");
        try {
            if (c.getResponseCode() != HttpURLConnection.HTTP_OK) {
                throw new IOException("HTTP " + c.getResponseCode() + " from " + url);
            }
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
                byte[] buf = new byte[16 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    if (out.size() > MAX_BYTES) throw new IOException("response too large: " + url);
                }
                return out.toString(StandardCharsets.UTF_8.name());
            }
        } finally {
            c.disconnect();
        }
    }

    // ---- Headlines ---------------------------------------------------------------------------

    /** The first {@code max} item titles of an RSS feed, in feed order. */
    static List<String> parseHeadlines(String rss, int max) throws XmlPullParserException, IOException {
        List<String> titles = new ArrayList<>();
        XmlPullParser p = XmlPullParserFactory.newInstance().newPullParser();
        p.setInput(new StringReader(rss));
        boolean inItem = false;
        for (int e = p.getEventType(); e != XmlPullParser.END_DOCUMENT && titles.size() < max; e = p.next()) {
            if (e == XmlPullParser.START_TAG) {
                if ("item".equals(p.getName())) {
                    inItem = true;
                } else if (inItem && "title".equals(p.getName())) {
                    String t = p.nextText().replaceAll("\\s+", " ").trim();
                    if (!t.isEmpty()) titles.add(t);
                }
            } else if (e == XmlPullParser.END_TAG && "item".equals(p.getName())) {
                inItem = false;
            }
        }
        return titles;
    }

    // ---- Next game ---------------------------------------------------------------------------

    /** What the screensaver shows for a game: a small label, the matchup and a detail line. */
    static final class Game {
        final boolean live;
        final String matchup;
        final String detail;

        Game(boolean live, String matchup, String detail) {
            this.live = live;
            this.matchup = matchup;
            this.detail = detail;
        }
    }

    /**
     * The game in progress, or else the next one that has not started, from an ESPN team schedule.
     * Null when the schedule has nothing left (season over).
     */
    static Game parseNextGame(String json, String teamId, String teamName, long now, TimeZone zone, Locale locale)
            throws JSONException {
        JSONArray events = new JSONObject(json).optJSONArray("events");
        if (events == null) return null;
        for (int i = 0; i < events.length(); i++) {
            JSONObject event = events.getJSONObject(i);
            JSONObject comp = event.optJSONArray("competitions") != null
                    ? event.getJSONArray("competitions").optJSONObject(0) : null;
            if (comp == null) continue;
            JSONObject statusType = comp.optJSONObject("status") != null
                    ? comp.getJSONObject("status").optJSONObject("type") : null;
            String state = statusType != null ? statusType.optString("state") : "";
            if ("post".equals(state)) continue;
            Date start = parseIsoDate(event.optString("date", comp.optString("date")));
            if (start == null) continue;
            // A game still marked "pre" hours after tip-off was postponed or the feed is stale.
            if (!"in".equals(state) && start.getTime() < now - 6 * 3600_000L) continue;

            JSONObject us = null, them = null;
            JSONArray competitors = comp.optJSONArray("competitors");
            for (int j = 0; competitors != null && j < competitors.length(); j++) {
                JSONObject c = competitors.getJSONObject(j);
                JSONObject team = c.optJSONObject("team");
                if (team != null && teamId.equals(team.optString("id"))) us = c; else them = c;
            }
            if (us == null || them == null) continue;
            String opponent = rank(them) + teamLabel(them.optJSONObject("team"));

            if ("in".equals(state)) {
                String score = teamName + " " + score(us) + " \u2013 " + score(them) + " " + opponent;
                return new Game(true, score, statusType.optString("shortDetail", ""));
            }
            boolean home = "home".equals(us.optString("homeAway"));
            boolean neutral = comp.optBoolean("neutralSite");
            String matchup = (home || neutral ? "vs " : "at ") + opponent;
            String detail = when(start, now, zone, locale);
            String tv = broadcast(comp);
            if (!tv.isEmpty()) detail += "  \u00b7  " + tv;
            return new Game(false, matchup, detail);
        }
        return null;
    }

    private static String teamLabel(JSONObject team) {
        if (team == null) return "TBD";
        for (String key : new String[]{"shortDisplayName", "location", "displayName", "abbreviation"}) {
            String v = team.optString(key);
            if (!v.isEmpty()) return v;
        }
        return "TBD";
    }

    /** "#12 " for an AP top-25 team, else "". ESPN uses 99 for unranked. */
    private static String rank(JSONObject competitor) {
        JSONObject r = competitor.optJSONObject("curatedRank");
        int n = r != null ? r.optInt("current", 99) : 99;
        return n >= 1 && n <= 25 ? "#" + n + " " : "";
    }

    /** The schedule endpoint gives scores as {"displayValue": "45"}, the scoreboard as "45". */
    private static String score(JSONObject competitor) {
        Object s = competitor.opt("score");
        if (s instanceof JSONObject) return ((JSONObject) s).optString("displayValue", "0");
        return s != null ? s.toString() : "0";
    }

    private static String broadcast(JSONObject comp) {
        JSONArray b = comp.optJSONArray("broadcasts");
        if (b == null || b.length() == 0) return "";
        JSONObject first = b.optJSONObject(0);
        if (first == null) return "";
        JSONObject media = first.optJSONObject("media");
        if (media != null && !media.optString("shortName").isEmpty()) return media.optString("shortName");
        JSONArray names = first.optJSONArray("names");
        return names != null ? names.optString(0, "") : "";
    }

    /** "Tonight 7:00 PM", "Tomorrow 1:00 PM" or "Sat, Dec 27  7:00 PM", in the TV's time zone. */
    static String when(Date start, long now, TimeZone zone, Locale locale) {
        SimpleDateFormat time = new SimpleDateFormat("h:mm a", locale);
        time.setTimeZone(zone);
        Calendar today = Calendar.getInstance(zone, locale);
        today.setTimeInMillis(now);
        Calendar game = Calendar.getInstance(zone, locale);
        game.setTime(start);
        int days = dayNumber(game) - dayNumber(today);
        if (days == 0) {
            return (game.get(Calendar.HOUR_OF_DAY) >= 17 ? "Tonight " : "Today ") + time.format(start);
        }
        if (days == 1) return "Tomorrow " + time.format(start);
        SimpleDateFormat day = new SimpleDateFormat(days < 7 ? "EEEE" : "EEE, MMM d", locale);
        day.setTimeZone(zone);
        return day.format(start) + "  " + time.format(start);
    }

    private static int dayNumber(Calendar c) {
        return c.get(Calendar.YEAR) * 400 + c.get(Calendar.DAY_OF_YEAR);
    }

    /** ESPN writes dates like 2026-12-29T01:00Z, sometimes with seconds. */
    static Date parseIsoDate(String s) {
        for (String pattern : new String[]{"yyyy-MM-dd'T'HH:mmX", "yyyy-MM-dd'T'HH:mm:ssX"}) {
            try {
                SimpleDateFormat f = new SimpleDateFormat(pattern, Locale.US);
                f.setLenient(false);
                return f.parse(s);
            } catch (ParseException ignored) {
                // try the next pattern
            }
        }
        return null;
    }

    // ---- Weather -----------------------------------------------------------------------------

    /** {temperature, "Partly cloudy  ·  H 41°  L 28°"} from an Open-Meteo forecast. */
    static String[] parseWeather(String json) throws JSONException {
        JSONObject root = new JSONObject(json);
        JSONObject current = root.getJSONObject("current");
        String temp = Math.round(current.getDouble("temperature_2m")) + "\u00b0";
        String detail = describe(current.optInt("weather_code", -1));
        JSONObject daily = root.optJSONObject("daily");
        if (daily != null && daily.optJSONArray("temperature_2m_max") != null
                && daily.optJSONArray("temperature_2m_min") != null) {
            long hi = Math.round(daily.getJSONArray("temperature_2m_max").getDouble(0));
            long lo = Math.round(daily.getJSONArray("temperature_2m_min").getDouble(0));
            detail += "  \u00b7  H " + hi + "\u00b0  L " + lo + "\u00b0";
        }
        return new String[]{temp, detail};
    }

    /** WMO weather interpretation codes, as Open-Meteo reports them. */
    static String describe(int code) {
        if (code == 0) return "Clear";
        if (code == 1) return "Mostly clear";
        if (code == 2) return "Partly cloudy";
        if (code == 3) return "Cloudy";
        if (code == 45 || code == 48) return "Fog";
        if (code >= 51 && code <= 57) return "Drizzle";
        if (code == 66 || code == 67) return "Freezing rain";
        if (code >= 61 && code <= 65) return "Rain";
        if (code >= 71 && code <= 77) return "Snow";
        if (code >= 80 && code <= 82) return "Showers";
        if (code == 85 || code == 86) return "Snow showers";
        if (code >= 95) return "Thunderstorms";
        return "";
    }
}
