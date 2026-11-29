package com.pricealert.app;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.time.Instant;
import java.time.format.DateTimeFormatter;

/**
 * Daily record of each account's fund value (broker balance + delivery stock value), used by the
 * Fund growth chart on the Account tab. One point per day (IST); it is overwritten during the day,
 * so after market close it holds the closing value.
 */
public final class FundLog {
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private FundLog() { }

    static String today() {
        return Instant.now().atZone(Market.IST).format(DAY);
    }

    private static boolean isFno(JSONObject h) {
        Object f = h.opt("fno");
        if (f instanceof Boolean) return (Boolean) f;
        if (f instanceof Number) return ((Number) f).intValue() == 1;
        return f != null && String.valueOf(f).toLowerCase().startsWith("y");
    }

    /** Works out today's fund value per account and saves it. Safe to call often. */
    static void record(Context c) {
        try {
            Store s = Store.get(c);
            JSONObject st = s.settings();
            JSONArray accs = st.optJSONArray("accounts");
            if (accs == null || accs.length() == 0) {
                accs = new JSONArray().put(new JSONObject().put("id", "a1").put("name", "My account"));
            }
            String first = accs.getJSONObject(0).optString("id", "a1");
            JSONObject per = new JSONObject();
            for (int i = 0; i < accs.length(); i++) per.put(accs.getJSONObject(i).optString("id"), 0.0);

            JSONObject bal = st.optJSONObject("balances");
            boolean any = false;
            if (bal != null) {
                JSONArray names = bal.names();
                if (names != null) for (int i = 0; i < names.length(); i++) {
                    String id = names.getString(i);
                    JSONObject b = bal.optJSONObject(id);
                    if (b == null || !per.has(id)) continue;
                    per.put(id, per.getDouble(id) + b.optDouble("v", 0));
                    any = true;
                }
            }
            JSONObject q = s.quotes();
            JSONArray hs = s.holdings();
            for (int i = 0; i < hs.length(); i++) {
                JSONObject h = hs.optJSONObject(i);
                if (h == null) continue;
                String sym = h.optString("sym", "");
                double qty = h.optDouble("qty", 0);
                if (sym.isEmpty() || !(qty > 0) || isFno(h)) continue;
                String id = per.has(h.optString("acct", "")) ? h.optString("acct") : first;
                JSONObject qt = q.optJSONObject(sym);
                double p = qt != null && qt.optDouble("price", 0) > 0 ? qt.optDouble("price") : h.optDouble("buy", 0);
                per.put(id, per.getDouble(id) + p * qty);
                any = true;
            }
            if (!any) return;
            double total = 0;
            JSONObject a = new JSONObject();
            JSONArray ids = per.names();
            if (ids != null) for (int i = 0; i < ids.length(); i++) {
                String id = ids.getString(i);
                double v = Math.round(per.getDouble(id) * 100) / 100.0;
                a.put(id, v);
                total += v;
            }
            JSONObject pt = new JSONObject();
            pt.put("t", System.currentTimeMillis());
            pt.put("total", Math.round(total * 100) / 100.0);
            pt.put("a", a);
            s.putFundPoint(today(), pt);
        } catch (JSONException ignored) { }
    }
}
