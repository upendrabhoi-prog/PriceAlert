package com.pricealert.app;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.util.Xml;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.StringReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * News for the stocks in Alerts and My Stocks, plus important market news, from Google News
 * (which brings stories from Economic Times, Moneycontrol, Mint, Business Standard and others).
 * Fetched only five times a day (IST): 08:30, 09:30, 14:00, 19:00 and 22:00. No notifications.
 */
public class NewsJob extends JobService {
    private static final int JOB_ID = 7301;
    /** Minutes after midnight IST. */
    static final int[] SLOTS = {8 * 60 + 30, 9 * 60 + 30, 14 * 60, 19 * 60, 22 * 60};
    private static final long KEEP_MS = 4L * 24 * 3600 * 1000;   // old stories stay 4 days
    private static final int MAX_ITEMS = 400, PER_STOCK = 5, PER_MARKET = 8, MAX_STOCKS = 60;
    private static final String UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36";
    private static volatile boolean running = false;
    private static final String MKT = "#MARKET";

    // ---------- schedule ----------
    static long slotTime(LocalDate d, int min) {
        return ZonedDateTime.of(d, LocalTime.of(min / 60, min % 60), Market.IST).toInstant().toEpochMilli();
    }

    /** Next of the five daily times after `now`. */
    static long nextSlot(long now) {
        LocalDate d = Instant.ofEpochMilli(now).atZone(Market.IST).toLocalDate();
        for (int day = 0; day < 2; day++) {
            for (int m : SLOTS) {
                long t = slotTime(d.plusDays(day), m);
                if (t > now + 60_000L) return t;
            }
        }
        return now + 6 * 3600_000L;
    }

    /** Most recent of the five daily times that has already passed. */
    static long lastSlot(long now) {
        LocalDate d = Instant.ofEpochMilli(now).atZone(Market.IST).toLocalDate();
        for (int day = 0; day < 2; day++) {
            for (int i = SLOTS.length - 1; i >= 0; i--) {
                long t = slotTime(d.minusDays(day), SLOTS[i]);
                if (t <= now) return t;
            }
        }
        return 0;
    }

    /** v4.6: News tab removed. Stops the daily job and frees the stored headlines. */
    static void cancel(Context c) {
        try {
            JobScheduler js = c.getSystemService(JobScheduler.class);
            if (js != null) js.cancel(JOB_ID);
        } catch (Exception ignored) { }
        try {
            Store s = Store.get(c);
            if (s.news().length() > 0) s.saveNews(new JSONObject());
            if (s.gift().length() > 0) s.saveGift(new JSONObject());
            if (s.global().length() > 0) s.saveGlobal(new JSONObject());
        } catch (Exception ignored) { }
    }

    static void schedule(Context c) {
        try {
            JobScheduler js = c.getSystemService(JobScheduler.class);
            if (js == null) return;
            long now = System.currentTimeMillis(), next = nextSlot(now), delay = Math.max(0, next - now);
            JobInfo job = new JobInfo.Builder(JOB_ID, new ComponentName(c, NewsJob.class))
                    .setMinimumLatency(delay)
                    .setOverrideDeadline(delay + 20 * 60_000L)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true)
                    .build();
            js.schedule(job);
            JSONObject n = Store.get(c).news();
            n.put("next", next);
            Store.get(c).saveNews(n);
        } catch (Exception ignored) { }
    }

    /** When the app opens: fetch once if a daily time was missed (phone off, no network). */
    static void catchUp(Context c) {
        long now = System.currentTimeMillis(), last = Store.get(c).news().optLong("t", 0), slot = lastSlot(now);
        if (slot > 0 && last < slot && now - slot < 3 * 3600_000L) {
            new Thread(() -> fetch(c), "news").start();
        }
    }

    @Override
    public boolean onStartJob(JobParameters p) {
        Context c = getApplicationContext();
        cancel(c);                            // left over from an older version
        return false;
    }

    @Override
    public boolean onStopJob(JobParameters p) {
        return false;
    }

    // ---------- fetching ----------
    private static boolean isIndex(String s) {
        return s.contains("NIFTY") || s.equals("SENSEX") || s.startsWith("MIDCAP") || s.startsWith("BANKEX");
    }

    private static String cleanName(String n) {
        return n.replaceAll("(?i)\\b(limited|ltd\\.?)\\s*$", "").replace(".", "").trim();
    }

    /** Fetches news for all stocks and the market and stores it. Returns false if nothing could be fetched. */
    static boolean fetch(Context c) {
        if (running) return false;
        running = true;
        try {
            Store s = Store.get(c);
            JSONObject q = s.quotes();
            Map<String, String> alerts = new LinkedHashMap<>(), mine = new LinkedHashMap<>();
            JSONArray hs = s.holdings();
            for (int i = 0; i < hs.length(); i++) {
                JSONObject h = hs.optJSONObject(i);
                String sym = h == null ? "" : h.optString("sym", "");
                if (!sym.isEmpty() && !isIndex(sym)) mine.put(sym, sym);
            }
            JSONArray sl = s.slots();
            for (int i = 0; i < sl.length(); i++) {
                JSONObject a = sl.optJSONObject(i);
                String sym = a == null ? "" : a.optString("sym", "");
                if (!sym.isEmpty() && !isIndex(sym)) alerts.put(sym, sym);
            }
            Set<String> all = new java.util.LinkedHashSet<>();
            all.addAll(mine.keySet());
            all.addAll(alerts.keySet());

            // newest story already in the tab, per stock and for market news: only newer stories are added
            Map<String, Long> newest = new HashMap<>();
            JSONArray before = s.news().optJSONArray("items");
            if (before != null) for (int i = 0; i < before.length(); i++) {
                JSONObject o = before.optJSONObject(i);
                if (o == null) continue;
                long ts = o.optLong("ts", 0);
                JSONArray sy = o.optJSONArray("syms");
                if (sy != null) for (int k = 0; k < sy.length(); k++) {
                    Long cur = newest.get(sy.optString(k));
                    if (cur == null || ts > cur) newest.put(sy.optString(k), ts);
                }
                if (o.optBoolean("mkt")) { Long cur = newest.get(MKT); if (cur == null || ts > cur) newest.put(MKT, ts); }
            }
            Map<String, JSONObject> got = new LinkedHashMap<>();
            int ok = 0, n = 0;
            for (String sym : all) {
                if (n++ >= MAX_STOCKS) break;
                JSONObject qt = q.optJSONObject(sym);
                String name = qt == null ? "" : cleanName(qt.optString("name", ""));
                String query = name.length() > 3 && !name.equalsIgnoreCase(sym)
                        ? "\"" + name + "\" share when:4d" : sym + " NSE share when:4d";
                try {
                    List<JSONObject> items = rss(query, PER_STOCK);
                    ok++;
                    Long nw = newest.get(sym);
                    for (JSONObject it : items) if (nw == null || it.optLong("ts", 0) > nw) add(got, it, sym, false);
                } catch (Exception ignored) { }
            }
            for (String query : new String[]{"Sensex Nifty stock market when:1d", "Indian stock market RBI SEBI FII when:2d"}) {
                try {
                    List<JSONObject> items = rss(query, PER_MARKET);
                    ok++;
                    Long nw = newest.get(MKT);
                    for (JSONObject it : items) if (nw == null || it.optLong("ts", 0) > nw) add(got, it, null, true);
                } catch (Exception ignored) { }
            }

            JSONObject prev = s.news();
            JSONArray old = prev.optJSONArray("items");
            long now = System.currentTimeMillis();
            if (old != null) for (int i = 0; i < old.length(); i++) {
                JSONObject o = old.optJSONObject(i);
                if (o == null) continue;
                JSONObject g = got.get(o.optString("id"));
                if (now - o.optLong("ts", 0) >= KEEP_MS) { got.remove(o.optString("id")); continue; }
                if (g != null) {
                    if (o.optBoolean("read")) g.put("read", true);
                    mergeSyms(g, o.optJSONArray("syms"));
                    if (o.optBoolean("mkt")) g.put("mkt", true);
                } else if (now - o.optLong("ts", 0) < KEEP_MS) {
                    got.put(o.optString("id"), o);
                }
            }
            List<JSONObject> list = new ArrayList<>(got.values());
            Collections.sort(list, (a, b) -> Long.compare(b.optLong("ts", 0), a.optLong("ts", 0)));   // latest first
            JSONArray out = new JSONArray();
            for (int i = 0; i < list.size() && out.length() < MAX_ITEMS; i++) {
                if (now - list.get(i).optLong("ts", 0) < KEEP_MS) out.put(list.get(i));   // only the last 4 days
            }
            JSONObject res = new JSONObject();
            res.put("items", out);
            res.put("t", ok > 0 ? now : prev.optLong("t", 0));
            res.put("next", nextSlot(now));
            if (ok == 0) res.put("err", "Could not reach the news sites. Will try again at the next update time.");
            s.saveNews(res);
            return ok > 0;
        } catch (Exception e) {
            return false;
        } finally {
            running = false;
        }
    }

    private static void mergeSyms(JSONObject g, JSONArray more) throws JSONException {
        if (more == null) return;
        JSONArray syms = g.optJSONArray("syms");
        if (syms == null) { syms = new JSONArray(); g.put("syms", syms); }
        Set<String> have = new HashSet<>();
        for (int i = 0; i < syms.length(); i++) have.add(syms.optString(i));
        for (int i = 0; i < more.length(); i++) if (have.add(more.optString(i))) syms.put(more.optString(i));
    }

    private static void add(Map<String, JSONObject> got, JSONObject it, String sym, boolean mkt) throws JSONException {
        String key = it.optString("title").toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        if (key.isEmpty()) return;
        it.put("id", key.length() > 80 ? key.substring(0, 80) : key);
        JSONObject g = got.get(it.optString("id"));
        if (g == null) { g = it; got.put(it.optString("id"), g); g.put("syms", new JSONArray()); }
        if (sym != null) mergeSyms(g, new JSONArray().put(sym));
        if (mkt) g.put("mkt", true);
    }

    private static List<JSONObject> rss(String query, int max) throws Exception {
        String url = "https://news.google.com/rss/search?q=" + URLEncoder.encode(query, "UTF-8") + "&hl=en-IN&gl=IN&ceid=IN:en";
        String xml = get(url);
        List<JSONObject> out = new ArrayList<>();
        XmlPullParser p = Xml.newPullParser();
        p.setInput(new StringReader(xml));
        SimpleDateFormat df = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.ENGLISH);
        String tag = null, title = null, link = null, src = null, date = null;
        boolean inItem = false;
        for (int ev = p.getEventType(); ev != XmlPullParser.END_DOCUMENT && out.size() < max; ev = p.next()) {
            if (ev == XmlPullParser.START_TAG) {
                tag = p.getName();
                if ("item".equals(tag)) { inItem = true; title = link = src = date = null; }
            } else if (ev == XmlPullParser.TEXT && inItem && tag != null) {
                String t = p.getText();
                if ("title".equals(tag)) title = (title == null ? "" : title) + t;
                else if ("link".equals(tag)) link = (link == null ? "" : link) + t;
                else if ("source".equals(tag)) src = (src == null ? "" : src) + t;
                else if ("pubDate".equals(tag)) date = (date == null ? "" : date) + t;
            } else if (ev == XmlPullParser.END_TAG) {
                if ("item".equals(p.getName()) && title != null && link != null) {
                    inItem = false;
                    String s = src == null ? "" : src.trim();
                    String h = title.trim();
                    if (!s.isEmpty() && h.endsWith(" - " + s)) h = h.substring(0, h.length() - s.length() - 3).trim();
                    long ts = 0;
                    try { ts = df.parse(date == null ? "" : date.trim()).getTime(); } catch (Exception ignored) { }
                    if (ts == 0) ts = System.currentTimeMillis();
                    JSONObject o = new JSONObject();
                    o.put("title", h);
                    o.put("src", s);
                    o.put("link", link.trim());
                    o.put("ts", ts);
                    out.add(o);
                }
                tag = null;
            }
        }
        return out;
    }

    private static String get(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(15000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Accept-Language", "en-IN,en;q=0.9");
        try {
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) throw new Exception("HTTP " + code);
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                return new String(out.toByteArray(), StandardCharsets.UTF_8);
            }
        } finally {
            c.disconnect();
        }
    }
}
