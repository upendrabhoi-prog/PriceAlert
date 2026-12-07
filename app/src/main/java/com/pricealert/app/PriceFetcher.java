package com.pricealert.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.CookieHandler;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Gets live prices. For each stock: NSE India first, then Google Finance,
 * then Yahoo Finance. All three also return the last price after market hours.
 */
public final class PriceFetcher {

    public static final class Quote {
        public String sym;
        public String name = "";
        public String src;
        public double price;
        public double chg;
        public double pchg;
        public boolean hasChange;
    }

    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final String NSE = "https://www.nseindia.in";
    private static final CookieManager COOKIES = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
    private static long cookieTime = 0;
    public static volatile String lastError = "";

    static {
        CookieHandler.setDefault(COOKIES);
    }

    private static final class HttpError extends IOException {
        final int code;
        HttpError(int code) { super("HTTP " + code); this.code = code; }
    }

    private PriceFetcher() { }

    private static String get(String url, String referer, boolean json) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(15000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Accept-Language", "en-IN,en;q=0.9");
        c.setRequestProperty("Accept", json ? "application/json, text/plain, */*"
                : "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");
        if (referer != null) c.setRequestProperty("Referer", referer);
        // v4.7: no disconnect() on success, so the same connection is reused for the next
        // request (fewer handshakes = less radio time).
        try {
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) throw new HttpError(code);
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                return new String(out.toByteArray(), StandardCharsets.UTF_8);
            }
        } catch (IOException e) {
            c.disconnect();
            throw e;
        }
    }

    private static String enc(String s) {
        try { return URLEncoder.encode(s, "UTF-8"); } catch (Exception e) { return s; }
    }

    private static double num(String s) { return Double.parseDouble(s.replace(",", "")); }

    // ---------------- Indices ----------------

    /** Typed name -> {Google Finance code, Yahoo Finance code, display name}. */
    private static final Map<String, String[]> INDICES = new HashMap<>();
    static {
        String[] nifty = {"NIFTY_50:INDEXNSE", "^NSEI", "NIFTY 50"};
        INDICES.put("NIFTY", nifty);
        INDICES.put("NIFTY50", nifty);
        String[] bank = {"NIFTY_BANK:INDEXNSE", "^NSEBANK", "NIFTY BANK"};
        INDICES.put("BANKNIFTY", bank);
        INDICES.put("NIFTYBANK", bank);
        String[] fin = {"NIFTY_FIN_SERVICE:INDEXNSE", "NIFTY_FIN_SERVICE.NS", "NIFTY FINANCIAL SERVICES"};
        INDICES.put("FINNIFTY", fin);
        INDICES.put("NIFTYFIN", fin);
        INDICES.put("NIFTYIT", new String[]{"NIFTY_IT:INDEXNSE", "^CNXIT", "NIFTY IT"});
        INDICES.put("SENSEX", new String[]{"SENSEX:INDEXBOM", "^BSESN", "BSE SENSEX"});
        String[] mid100 = {null, "NIFTY_MIDCAP_100.NS", "NIFTY MIDCAP 100"};
        INDICES.put("MIDCAP100", mid100);
        INDICES.put("NIFTYMIDCAP100", mid100);
        String[] mid50 = {null, "^NSEMDCP50", "NIFTY MIDCAP 50"};
        INDICES.put("MIDCAP50", mid50);
        INDICES.put("NIFTYMIDCAP50", mid50);
    }

    public static boolean isIndex(String sym) { return INDICES.containsKey(sym); }

    // ---------------- NSE India ----------------

    /** Visit the home page once in a while so NSE's cookies are set. */
    private static synchronized void warmNse(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - cookieTime < 5 * 60 * 1000L) return;
        if (force) COOKIES.getCookieStore().removeAll();
        try { get(NSE + "/", null, false); } catch (IOException ignored) { }
        cookieTime = System.currentTimeMillis();
    }

    /**
     * GIFT Nifty (NSE IX NIFTY futures) from NSE's market status. Only called when the person taps
     * refresh on the News tab. Returns {last, chg, pct, prev, ts (exchange time), t (fetch time)}.
     */
    public static JSONObject giftNifty() throws Exception {
        warmNse(false);
        String body;
        try {
            body = get(NSE + "/api/marketStatus", NSE + "/", true);
        } catch (HttpError e) {
            warmNse(true);
            body = get(NSE + "/api/marketStatus", NSE + "/", true);
        }
        JSONObject g = new JSONObject(body).optJSONObject("giftnifty");
        if (g == null || !(g.optDouble("LASTPRICE", 0) > 0)) throw new IOException("GIFT Nifty value not available right now");
        double last = g.optDouble("LASTPRICE"), chg = g.optDouble("DAYCHANGE", 0);
        JSONObject o = new JSONObject();
        o.put("last", last);
        o.put("chg", chg);
        o.put("pct", g.optDouble("PERCHANGE", last - chg != 0 ? chg / (last - chg) * 100 : 0));
        o.put("prev", last - chg);
        o.put("ts", g.optString("TIMESTMP", ""));
        o.put("t", System.currentTimeMillis());
        return o;
    }

    /** Global indices for the Global Indices tab: id, name, country, code, region, Google code, Yahoo code. */
    private static final String[][] GLOBAL = {
            {"DJI", "Dow Jones", "United States", "US", "AMERICAS", ".DJI:INDEXDJX", "^DJI"},
            {"SPX", "S&P 500", "United States", "US", "AMERICAS", ".INX:INDEXSP", "^GSPC"},
            {"IXIC", "Nasdaq", "United States", "US", "AMERICAS", ".IXIC:INDEXNASDAQ", "^IXIC"},
            {"TSX", "S&P/TSX", "Canada", "CA", "AMERICAS", "OSPTX:INDEXTSI", "^GSPTSE"},
            {"BVSP", "Bovespa", "Brazil", "BR", "AMERICAS", "IBOV:INDEXBVMF", "^BVSP"},
            {"FTSE", "FTSE 100", "United Kingdom", "UK", "EUROPE", "UKX:INDEXFTSE", "^FTSE"},
            {"DAX", "DAX", "Germany", "DE", "EUROPE", "DAX:INDEXDB", "^GDAXI"},
            {"CAC", "CAC 40", "France", "FR", "EUROPE", "PX1:INDEXEURO", "^FCHI"},
            {"SX5E", "Euro Stoxx 50", "Eurozone", "EU", "EUROPE", "SX5E:INDEXSTOXX", "^STOXX50E"},
            {"N225", "Nikkei 225", "Japan", "JP", "ASIA-PACIFIC", "NI225:INDEXNIKKEI", "^N225"},
            {"HSI", "Hang Seng", "Hong Kong", "HK", "ASIA-PACIFIC", "HSI:INDEXHANGSENG", "^HSI"},
            {"SSE", "Shanghai", "China", "CN", "ASIA-PACIFIC", "000001:SHA", "000001.SS"},
            {"KOSPI", "KOSPI", "South Korea", "KR", "ASIA-PACIFIC", "KOSPI:KRX", "^KS11"},
            {"ASX", "S&P/ASX 200", "Australia", "AU", "ASIA-PACIFIC", "XJO:INDEXASX", "^AXJO"},
            {"TWII", "Taiwan Weighted", "Taiwan", "TW", "ASIA-PACIFIC", "IX0001:TPE", "^TWII"},
    };

    /** Fetches all global indices (only when the person taps refresh on the Global Indices tab). */
    public static JSONObject globalIndices() throws Exception {
        List<java.util.concurrent.Future<Quote>> fut = new ArrayList<>();
        for (String[] g : GLOBAL) {
            fut.add(POOL.submit(() -> {
                Quote q = null;
                try { q = yahoo(g[6], g[0]); } catch (Exception ignored) { }
                if (q == null || !q.hasChange) {
                    try { Quote q2 = google(g[5], g[0]); if (q2 != null) q = q2; } catch (Exception ignored) { }
                }
                return q;
            }));
        }
        JSONArray items = new JSONArray();
        int ok = 0;
        for (int i = 0; i < GLOBAL.length; i++) {
            String[] g = GLOBAL[i];
            Quote q = null;
            try { q = fut.get(i).get(25, java.util.concurrent.TimeUnit.SECONDS); } catch (Exception ignored) { }
            JSONObject o = new JSONObject();
            o.put("id", g[0]); o.put("name", g[1]); o.put("ctry", g[2]); o.put("cc", g[3]); o.put("reg", g[4]);
            if (q != null && q.price > 0) {
                o.put("last", q.price); o.put("chg", q.chg); o.put("pct", q.pchg); o.put("has", q.hasChange);
                ok++;
            }
            items.put(o);
        }
        if (ok == 0) throw new IOException("Could not reach the market data sites");
        JSONObject r = new JSONObject();
        r.put("items", items);
        r.put("t", System.currentTimeMillis());
        return r;
    }

    private static Quote nse(String sym) throws Exception {
        warmNse(false);
        String url = NSE + "/api/NextApi/apiClient/GetQuoteApi?functionName=getSymbolData&marketType=N&series=EQ&symbol=" + enc(sym);
        String ref = NSE + "/get-quote/equity/" + enc(sym);
        String body;
        try {
            body = get(url, ref, true);
        } catch (HttpError e) {
            if (e.code == 404) return null;          // unknown symbol
            if (e.code != 401 && e.code != 403) throw e;
            warmNse(true);
            body = get(url, ref, true);
        }
        JSONArray arr = new JSONObject(body).optJSONArray("equityResponse");
        JSONObject r = arr == null ? null : arr.optJSONObject(0);
        if (r == null) return null;
        JSONObject meta = r.optJSONObject("metaData");
        JSONObject trade = r.optJSONObject("tradeInfo");
        JSONObject book = r.optJSONObject("orderBook");
        double p = Double.NaN;
        if (book != null) p = book.optDouble("lastPrice", Double.NaN);
        if ((Double.isNaN(p) || p <= 0) && trade != null) p = trade.optDouble("lastPrice", Double.NaN);
        if ((Double.isNaN(p) || p <= 0) && meta != null) p = meta.optDouble("closePrice", Double.NaN);
        if (Double.isNaN(p) || p <= 0) return null;
        Quote q = new Quote();
        q.sym = sym;
        q.price = p;
        q.src = "NSE";
        if (meta != null) {
            q.name = meta.optString("companyName", "");
            double prev = meta.optDouble("previousClose", 0);
            if (prev > 0) {
                q.chg = p - prev;
                q.pchg = q.chg / prev * 100.0;
                q.hasChange = true;
            }
        }
        return q;
    }

    // ---------------- Google Finance ----------------

    private static final Pattern G_SPAN = Pattern.compile("jsname=\"Pdsbrc\"[^>]*><span>[^0-9<]*([0-9][0-9,]*(?:\\.[0-9]+)?)<");
    private static final Pattern G_PREV = Pattern.compile("Prev(?:ious|\\.) close.{0,400}?[^0-9]([0-9][0-9,]*\\.[0-9]+)", Pattern.DOTALL);
    private static final Pattern G_OLD = Pattern.compile("data-last-price=\"([0-9.]+)\"");

    /** code is like "SBIN:NSE" for a stock or "NIFTY_50:INDEXNSE" for an index. */
    private static Quote google(String code, String sym) throws Exception {
        String[] parts = code.split(":");
        String html = get("https://www.google.com/finance/quote/" + enc(parts[0]) + ":" + parts[1] + "?hl=en", null, false);
        Quote q = new Quote();
        q.sym = sym;
        q.src = "Google Finance";
        // Page data block: ["SBIN","NSE"],"State Bank of India",0,"INR",[price,change,changePct,...]
        // (for an index the currency is null)
        Pattern data = Pattern.compile("\\[\"" + Pattern.quote(parts[0]) + "\",\"" + Pattern.quote(parts[1])
                + "\"\\],\"([^\"]*)\",\\d+,(?:\"[A-Z]{3}\"|null),\\[([0-9.]+),(-?[0-9.Ee-]+),(-?[0-9.Ee-]+)");
        Matcher m = data.matcher(html);
        if (m.find()) {
            q.name = m.group(1);
            q.price = Double.parseDouble(m.group(2));
            q.chg = Double.parseDouble(m.group(3));
            q.pchg = Double.parseDouble(m.group(4));
            q.hasChange = true;
        } else {
            Matcher s = G_SPAN.matcher(html);
            Matcher o = G_OLD.matcher(html);
            if (s.find()) q.price = num(s.group(1));
            else if (o.find()) q.price = num(o.group(1));
            else return null;
            Matcher pm = G_PREV.matcher(html);
            if (pm.find()) {
                double prev = num(pm.group(1));
                if (prev > 0) {
                    q.chg = q.price - prev;
                    q.pchg = q.chg / prev * 100.0;
                    q.hasChange = true;
                }
            }
        }
        return q.price > 0 ? q : null;
    }

    // ---------------- Yahoo Finance ----------------

    /** code is like "SBIN.NS" for a stock or "^NSEI" for an index. */
    private static Quote yahoo(String code, String sym) throws Exception {
        String body;
        try {
            body = get("https://query1.finance.yahoo.com/v8/finance/chart/" + enc(code) + "?range=1d&interval=1d", null, true);
        } catch (HttpError e) {
            if (e.code == 404) return null;
            throw e;
        }
        JSONObject chart = new JSONObject(body).optJSONObject("chart");
        JSONArray res = chart == null ? null : chart.optJSONArray("result");
        JSONObject meta = res == null || res.optJSONObject(0) == null ? null : res.optJSONObject(0).optJSONObject("meta");
        if (meta == null) return null;
        double p = meta.optDouble("regularMarketPrice", Double.NaN);
        if (Double.isNaN(p) || p <= 0) return null;
        Quote q = new Quote();
        q.sym = sym;
        q.price = p;
        q.src = "Yahoo Finance";
        q.name = meta.optString("longName", meta.optString("shortName", ""));
        double prev = meta.optDouble("chartPreviousClose", meta.optDouble("previousClose", 0));
        if (prev > 0) {
            q.chg = p - prev;
            q.pchg = q.chg / prev * 100.0;
            q.hasChange = true;
        }
        return q;
    }

    /** Fetch every symbol it can; symbols it can't price are left out of the map. */
    /** Fetches several stocks at once so a full list finishes within a 15-second check. */
    private static final java.util.concurrent.ExecutorService POOL =
            java.util.concurrent.Executors.newFixedThreadPool(6, r -> {
                Thread t = new Thread(r, "price-fetch");
                t.setDaemon(true);
                return t;
            });

    private static Quote one(String s, List<String> errors) {
        Quote q = null;
        String[] idx = INDICES.get(s);
        if (idx == null) {
            try { q = nse(s); } catch (Exception e) { errors.add("NSE " + s + ": " + e.getMessage()); }
        }
        String gCode = idx == null ? s + ":NSE" : idx[0];
        if (q == null && gCode != null) {
            try { q = google(gCode, s); } catch (Exception e) { errors.add("Google " + s + ": " + e.getMessage()); }
        }
        if (q == null) {
            try { q = yahoo(idx == null ? s + ".NS" : idx[1], s); } catch (Exception e) { errors.add("Yahoo " + s + ": " + e.getMessage()); }
        }
        if (q != null && idx != null) q.name = idx[2];
        if (q == null) errors.add(s + ": symbol not found");
        return q;
    }

    /** During market hours a batch price older than this is not trusted; NSE is asked instead. */
    private static final long BATCH_STALE_MS = 3 * 60_000L;

    /**
     * v4.7 battery saver: up to 20 stocks in one small request (about 1 KB each), instead of one
     * request per stock (and a ~200 KB Google page for NIFTY / BANK NIFTY). Anything missing or
     * not fresh is left out, and fetchAll then asks NSE / Google / Yahoo for it the old way.
     */
    private static void batch(Collection<String> want, Map<String, Quote> out, List<String> errors) {
        Map<String, String> code2sym = new HashMap<>();
        List<String> codes = new ArrayList<>();
        for (String s : want) {
            String[] idx = INDICES.get(s);
            String code = idx == null ? s + ".NS" : idx[1];
            if (code == null || code2sym.containsKey(code)) continue;
            code2sym.put(code, s);
            codes.add(code);
        }
        long now = System.currentTimeMillis();
        boolean open = Market.isOpen(now);
        for (int i = 0; i < codes.size(); i += 20) {
            List<String> part = codes.subList(i, Math.min(codes.size(), i + 20));
            StringBuilder q = new StringBuilder();
            for (String c : part) { if (q.length() > 0) q.append(','); q.append(enc(c)); }
            try {
                String body = get("https://query1.finance.yahoo.com/v7/finance/spark?symbols=" + q
                        + "&range=1d&interval=1d", null, true);
                JSONObject spark = new JSONObject(body).optJSONObject("spark");
                JSONArray res = spark == null ? null : spark.optJSONArray("result");
                if (res == null) continue;
                for (int k = 0; k < res.length(); k++) {
                    JSONObject r = res.optJSONObject(k);
                    if (r == null) continue;
                    String sym = code2sym.get(r.optString("symbol", ""));
                    JSONArray rs = r.optJSONArray("response");
                    JSONObject meta = rs == null || rs.optJSONObject(0) == null ? null : rs.optJSONObject(0).optJSONObject("meta");
                    if (sym == null || meta == null) continue;
                    double p = meta.optDouble("regularMarketPrice", Double.NaN);
                    if (Double.isNaN(p) || p <= 0) continue;
                    long t = meta.optLong("regularMarketTime", 0) * 1000L;
                    if (open && now - t > BATCH_STALE_MS) continue;     // not fresh: ask NSE
                    Quote qt = new Quote();
                    qt.sym = sym;
                    qt.price = p;
                    qt.src = "Yahoo Finance";
                    String[] idx = INDICES.get(sym);
                    qt.name = idx != null ? idx[2] : meta.optString("longName", meta.optString("shortName", ""));
                    double prev = meta.optDouble("chartPreviousClose", meta.optDouble("previousClose", 0));
                    if (prev > 0) {
                        qt.chg = p - prev;
                        qt.pchg = qt.chg / prev * 100.0;
                        qt.hasChange = true;
                    }
                    out.put(sym, qt);
                }
            } catch (Exception e) {
                errors.add("Yahoo batch: " + e.getMessage());
            }
        }
    }

    public static Map<String, Quote> fetchAll(Collection<String> symbols) {
        Set<String> want = new LinkedHashSet<>(symbols);
        Map<String, Quote> out = new HashMap<>();
        List<String> errors = java.util.Collections.synchronizedList(new ArrayList<>());
        if (want.isEmpty()) { lastError = ""; return out; }
        batch(want, out, errors);
        want.removeAll(out.keySet());
        if (want.isEmpty()) { lastError = ""; return out; }
        Map<String, java.util.concurrent.Future<Quote>> jobs = new HashMap<>();
        for (String s : want) jobs.put(s, POOL.submit(() -> one(s, errors)));
        for (Map.Entry<String, java.util.concurrent.Future<Quote>> e : jobs.entrySet()) {
            try {
                Quote q = e.getValue().get(60, java.util.concurrent.TimeUnit.SECONDS);
                if (q != null) out.put(e.getKey(), q);
            } catch (Exception ex) {
                errors.add(e.getKey() + ": timed out");
            }
        }
        synchronized (errors) { lastError = errors.isEmpty() ? "" : errors.get(0); }
        return out;
    }
}
