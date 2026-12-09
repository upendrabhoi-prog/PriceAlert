package com.pricealert.app;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Fetches prices for every stock in the list and sends any alerts that are due. */
public final class Checker {

    private Checker() { }

    public static final class Result {
        public int asked;
        public int got;
        public String error = "";
    }

    public static Result run(Context ctx, boolean evaluate) {
        return run(ctx, evaluate, null);
    }

    /**
     * Battery saver: the stocks that must be checked at full speed even while the phone is
     * locked, because an alert, near-warning or target could fire soon (or has no price yet).
     */
    public static Set<String> closeSymbols(Store store) {
        Set<String> out = new LinkedHashSet<>();
        JSONObject quotes = store.quotes();
        JSONObject settings = store.settings();
        double nearPct = settings.optBoolean("nearWarn", true) ? settings.optDouble("nearPct", 2) : 0;
        JSONArray slots = store.slots();
        for (int i = 0; i < slots.length(); i++) {
            JSONObject s = slots.optJSONObject(i);
            if (s == null) continue;
            String sym = s.optString("sym", "").trim();
            double alert = s.optDouble("alert", 0);
            if (sym.isEmpty() || alert <= 0) continue;
            JSONObject q = quotes.optJSONObject(sym);
            double p = q == null ? 0 : q.optDouble("price", 0);
            if (p <= 0 || p <= alert * (1 + (nearPct + 1) / 100.0)) out.add(sym);
        }
        JSONArray holds = store.holdings();
        for (int i = 0; i < holds.length(); i++) {
            JSONObject h = holds.optJSONObject(i);
            if (h == null) continue;
            String sym = h.optString("sym", "").trim();
            double target = h.optDouble("target", 0);
            if (sym.isEmpty() || target <= 0) continue;
            JSONObject q = quotes.optJSONObject(sym);
            double p = q == null ? 0 : q.optDouble("price", 0);
            if (p <= 0 || p >= target * 0.99) out.add(sym);
        }
        return out;
    }

    /** v4.8: which stocks need a price now, and when the next one will. */
    public static final class Plan {
        public final Set<String> due = new LinkedHashSet<>();
        public long next = Long.MAX_VALUE;
    }

    /** Longest wait between checks of any stock while the app is closed. */
    private static final long MAX_GAP = 5 * 60_000L;
    /** Stocks due within this window join the current check, so they share one wake-up. */
    private static final long JOIN_MS = 2 * 60_000L;

    /** Wait for a stock this far (in %) from its next alert: 0.5% -> 1 min, 1% -> 2 min ... 2.5%+ -> 5 min. */
    private static long gap(double distPct, long step) {
        if (distPct <= 0) return 0;
        long min = (long) Math.ceil(distPct / 0.5);
        long g = Math.max(1, Math.min(5, min)) * 60_000L;
        return Math.max(g, step);
    }

    private static void due(Map<String, Long> at, String sym, long t) {
        Long old = at.get(sym);
        if (old == null || t < old) at.put(sym, t);
    }

    /**
     * Battery saver for when Wealthora is closed: each stock is checked as often as its distance
     * from its next alert (buy alert, near-warning or sell target) needs. Stocks that already hit
     * are checked when the repeat alert is due; paused stocks only every 5 minutes.
     * step = the shortest gap allowed (your chosen speed, at least 1 minute).
     */
    public static Plan plan(Store store, long now, long step) {
        Map<String, Long> at = new HashMap<>();
        JSONObject quotes = store.quotes();
        JSONObject settings = store.settings();
        long repeatMs = Math.max(1, settings.optInt("repeatMin", 5)) * 60_000L;
        boolean nearWarn = settings.optBoolean("nearWarn", true);
        double nearPct = settings.optDouble("nearPct", 2);
        JSONObject aState = store.alertState();
        JSONObject tState = store.targetState();

        JSONArray slots = store.slots();
        for (int i = 0; i < slots.length(); i++) {
            JSONObject s = slots.optJSONObject(i);
            if (s == null) continue;
            String sym = s.optString("sym", "").trim();
            if (sym.isEmpty()) continue;
            JSONObject q = quotes.optJSONObject(sym);
            long last = q == null ? 0 : q.optLong("t", 0);
            double p = q == null ? 0 : q.optDouble("price", 0);
            due(at, sym, last + MAX_GAP);
            double alert = s.optDouble("alert", 0);
            if (alert <= 0) continue;
            JSONObject st = aState.optJSONObject(sym);
            if (st == null) st = new JSONObject();
            if (st.optLong("pausedUntil", 0) > now) continue;
            if (p <= 0) { due(at, sym, now); continue; }
            if (p <= alert) {
                long hit = st.optLong("lastHit", 0);
                due(at, sym, hit == 0 ? now : hit + repeatMs - 5_000L);
            } else {
                double level = nearWarn && !st.optBoolean("nearSent", false) ? alert * (1 + nearPct / 100.0) : alert;
                due(at, sym, last + gap((p - level) / level * 100.0, step));
            }
        }

        JSONArray holds = store.holdings();
        for (int i = 0; i < holds.length(); i++) {
            JSONObject h = holds.optJSONObject(i);
            if (h == null) continue;
            String sym = h.optString("sym", "").trim();
            if (sym.isEmpty()) continue;
            JSONObject q = quotes.optJSONObject(sym);
            long last = q == null ? 0 : q.optLong("t", 0);
            double p = q == null ? 0 : q.optDouble("price", 0);
            due(at, sym, last + MAX_GAP);
            double target = h.optDouble("target", 0);
            if (target <= 0) continue;
            JSONObject ps = aState.optJSONObject(sym);
            if (ps != null && ps.optLong("pausedUntil", 0) > now) continue;
            if (p <= 0) { due(at, sym, now); continue; }
            if (p >= target) {
                JSONObject st = tState.optJSONObject(String.valueOf(i));
                long hit = st == null ? 0 : st.optLong("lastHit", 0);
                due(at, sym, hit == 0 ? now : hit + repeatMs - 5_000L);
            } else {
                due(at, sym, last + gap((target - p) / target * 100.0, step));
            }
        }

        Plan pl = new Plan();
        for (Map.Entry<String, Long> e : at.entrySet()) {
            if (e.getValue() <= now + 5_000L) pl.due.add(e.getKey());
            else pl.next = Math.min(pl.next, e.getValue());
        }
        if (!pl.due.isEmpty()) {
            // Waking anyway: bring in everything due soon, so it doesn't need its own wake-up.
            for (Map.Entry<String, Long> e : at.entrySet()) {
                if (e.getValue() <= now + JOIN_MS) pl.due.add(e.getKey());
            }
        }
        return pl;
    }

    /** only == null: every stock (plus NIFTY / BANK NIFTY). Otherwise just those symbols. */
    public static synchronized Result run(Context ctx, boolean evaluate, Set<String> only) {
        Store store = Store.get(ctx);
        JSONArray slots = store.slots();
        Set<String> syms = new LinkedHashSet<>();
        for (int i = 0; i < slots.length(); i++) {
            JSONObject s = slots.optJSONObject(i);
            if (s == null) continue;
            String sym = s.optString("sym", "").trim();
            if (!sym.isEmpty()) syms.add(sym);
        }
        JSONArray holds = store.holdings();
        for (int i = 0; i < holds.length(); i++) {
            JSONObject h = holds.optJSONObject(i);
            if (h == null) continue;
            String sym = h.optString("sym", "").trim();
            if (!sym.isEmpty()) syms.add(sym);
        }

        if (only == null) {
            syms.add("NIFTY");                   // always shown at the top of Dashboard / Watchlist
            syms.add("BANKNIFTY");
        } else {
            syms.retainAll(only);
        }
        Result r = new Result();
        r.asked = syms.size();
        Map<String, PriceFetcher.Quote> got = PriceFetcher.fetchAll(syms);
        r.got = got.size();
        r.error = PriceFetcher.lastError;
        long now = System.currentTimeMillis();

        JSONObject quotes = store.quotes();
        List<String> sources = new ArrayList<>();
        for (PriceFetcher.Quote q : got.values()) {
            JSONObject o = new JSONObject();
            try {
                o.put("price", q.price);
                o.put("chg", q.chg);
                o.put("pchg", q.pchg);
                o.put("hasChg", q.hasChange);
                o.put("name", q.name);
                o.put("src", q.src);
                o.put("t", now);
                quotes.put(q.sym, o);
            } catch (JSONException ignored) { }
            if (!sources.contains(q.src)) sources.add(q.src);
        }
        store.saveQuotes(quotes);
        FundLog.record(ctx);

        JSONObject lf = new JSONObject();
        try {
            lf.put("t", now);
            lf.put("asked", r.asked);
            lf.put("got", r.got);
            lf.put("src", sources.isEmpty() ? "—" : String.join(" + ", sources));
            lf.put("err", r.got < r.asked ? r.error : "");
        } catch (JSONException ignored) { }
        store.saveLastFetch(lf);

        if (evaluate) {
            evaluate(ctx, store, slots, got, now);
            evaluateTargets(ctx, store, holds, got, now);
        }
        Bridge.notifyUpdated();
        return r;
    }

    private static void evaluate(Context ctx, Store store, JSONArray slots,
                                 Map<String, PriceFetcher.Quote> got, long now) {
        JSONObject settings = store.settings();
        long repeatMs = Math.max(1, settings.optInt("repeatMin", 5)) * 60_000L;
        boolean nearWarn = settings.optBoolean("nearWarn", true);
        double nearPct = settings.optDouble("nearPct", 2);
        JSONObject state = store.alertState();

        for (int i = 0; i < slots.length(); i++) {
            JSONObject s = slots.optJSONObject(i);
            if (s == null) continue;
            String sym = s.optString("sym", "").trim();
            double alert = s.optDouble("alert", 0);
            if (sym.isEmpty() || alert <= 0) continue;
            PriceFetcher.Quote q = got.get(sym);
            if (q == null) continue;

            JSONObject st = state.optJSONObject(sym);
            if (st == null) st = new JSONObject();
            try {
                if (st.optLong("pausedUntil", 0) > now) {
                    state.put(sym, st);
                    continue;
                }
                if (q.price <= alert) {
                    long last = st.optLong("lastHit", 0);
                    if (last == 0 || now - last >= repeatMs - 5_000L) {
                        int count = st.optInt("count", 0) + 1;
                        st.put("lastHit", now);
                        st.put("count", count);
                        Notifier.alertHit(ctx, i, q, alert, count);
                        store.addHistory(hist(sym, q, alert, now, "hit", count));
                    }
                    st.put("nearSent", true);
                } else {
                    st.put("lastHit", 0);
                    st.put("count", 0);
                    boolean near = q.price <= alert * (1 + nearPct / 100.0);
                    if (nearWarn && near && !st.optBoolean("nearSent", false)) {
                        st.put("nearSent", true);
                        Notifier.alertNear(ctx, i, q, alert);
                        store.addHistory(hist(sym, q, alert, now, "near", 0));
                    } else if (!near) {
                        st.put("nearSent", false);
                    }
                }
                state.put(sym, st);
            } catch (JSONException ignored) { }
        }
        store.saveAlertState(state);
    }

    /** My Stocks: notify when price is at or above the target, repeating at the user's interval. */
    private static void evaluateTargets(Context ctx, Store store, JSONArray holds,
                                        Map<String, PriceFetcher.Quote> got, long now) {
        long repeatMs = Math.max(1, store.settings().optInt("repeatMin", 5)) * 60_000L;
        JSONObject paused = store.alertState();
        JSONObject state = store.targetState();
        for (int i = 0; i < holds.length(); i++) {
            JSONObject h = holds.optJSONObject(i);
            if (h == null) continue;
            String sym = h.optString("sym", "").trim();
            double target = h.optDouble("target", 0);
            if (sym.isEmpty() || target <= 0) continue;
            PriceFetcher.Quote q = got.get(sym);
            if (q == null) continue;
            String key = String.valueOf(i);
            JSONObject st = state.optJSONObject(key);
            if (st == null) st = new JSONObject();
            try {
                JSONObject ps = paused.optJSONObject(sym);
                if (ps != null && ps.optLong("pausedUntil", 0) > now) { state.put(key, st); continue; }
                if (q.price >= target) {
                    long last = st.optLong("lastHit", 0);
                    if (last == 0 || now - last >= repeatMs - 5_000L) {
                        int count = st.optInt("count", 0) + 1;
                        st.put("lastHit", now);
                        st.put("count", count);
                        Notifier.targetHit(ctx, i, q, target, count);
                        store.addHistory(hist(sym, q, target, now, "target", count));
                    }
                } else {
                    st.put("lastHit", 0);
                    st.put("count", 0);
                }
                state.put(key, st);
            } catch (JSONException ignored) { }
        }
        store.saveTargetState(state);
    }

    private static JSONObject hist(String sym, PriceFetcher.Quote q, double alert, long t, String kind, int n) {
        JSONObject h = new JSONObject();
        try {
            h.put("sym", sym);
            h.put("price", q.price);
            h.put("alert", alert);
            h.put("t", t);
            h.put("kind", kind);
            h.put("n", n);
            h.put("src", q.src);
        } catch (JSONException ignored) { }
        return h;
    }
}
