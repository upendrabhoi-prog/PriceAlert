package com.pricealert.app;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Methods the screen (index.html) calls as window.Android.*. */
public class Bridge {
    private final MainActivity act;
    private final WebView web;
    private final ExecutorService bg = Executors.newSingleThreadExecutor();
    volatile int focusSlot = -1;
    volatile String openTab = "";
    /** The bridge of the screen that is open right now, if any. */
    static volatile Bridge current;

    Bridge(MainActivity act, WebView web) {
        this.act = act;
        this.web = web;
        current = this;
    }

    void shutdown() {
        if (current == this) current = null;
        bg.shutdownNow();
    }

    /** Tells the open screen (if any) that new prices were saved, so every tab refreshes. */
    static void notifyUpdated() {
        Bridge b = current;
        if (b != null) b.emit("updated", "");
    }

    @JavascriptInterface
    public String takeTab() {
        String t = openTab;
        openTab = "";
        return t == null ? "" : t;
    }

    /** Calls window.onNative(event, data) in the page. */
    void emit(String event, String data) {
        String js = "window.onNative && window.onNative(" + JSONObject.quote(event) + ","
                + JSONObject.quote(data == null ? "" : data) + ")";
        act.runOnUiThread(() -> {
            try { web.evaluateJavascript(js, null); } catch (Exception ignored) { }
        });
    }

    private Context ctx() { return act.getApplicationContext(); }

    @JavascriptInterface
    public String getState() {
        Store s = Store.get(ctx());
        JSONObject o = new JSONObject();
        try {
            o.put("slots", s.slots());
            o.put("holdings", s.holdings());
            o.put("settings", s.settings());
            o.put("quotes", s.quotes());
            o.put("history", s.history());
            o.put("alertState", s.alertState());
            o.put("lastFetch", s.lastFetch());
            o.put("realised", Sheets.state(ctx()));
            o.put("fundLog", s.fundLog());
            o.put("lock", Lock.state(ctx()));
            o.put("news", s.news());
            o.put("gift", s.gift());
            o.put("global", s.global());
            try { o.put("appVersion", act.getPackageManager().getPackageInfo(act.getPackageName(), 0).versionName); } catch (Exception ignored) { }
            JSONObject bk = s.backupInfo();
            JSONObject bo = new JSONObject();
            bo.put("last", bk.optLong("last", 0));
            bo.put("where", bk.optString("where", ""));
            bo.put("every", s.settings().optString("backupEvery", "month"));
            o.put("backup", bo);
            o.put("running", PriceService.running != null);
            o.put("marketOpen", Market.isOpen(System.currentTimeMillis()));
            o.put("nextOpen", Market.nextOpen(System.currentTimeMillis()));
            o.put("notifAllowed", notificationsAllowed());
            o.put("batteryFree", batteryUnrestricted());
            o.put("now", System.currentTimeMillis());
        } catch (JSONException ignored) { }
        return o.toString();
    }

    @JavascriptInterface
    public int takeFocusSlot() {
        int f = focusSlot;
        focusSlot = -1;
        return f;
    }

    /** Save one slot, then check its price right away and report back. */
    @JavascriptInterface
    public void saveSlot(int i, String sym, String alert) {
        String s = sym == null ? "" : sym.trim().toUpperCase();
        double a;
        try { a = Double.parseDouble(alert == null ? "0" : alert.trim()); } catch (Exception e) { a = 0; }
        if (a < 0) a = 0;
        Store store = Store.get(ctx());
        store.setSlot(i, s, a);
        if (!s.isEmpty()) store.resetAlertState(s);
        final double alertVal = a;
        bg.execute(() -> {
            JSONObject r = new JSONObject();
            try {
                Checker.run(ctx(), true);
                JSONObject q = Store.get(ctx()).quotes().optJSONObject(s);
                boolean fresh = q != null && System.currentTimeMillis() - q.optLong("t", 0) < 60_000L;
                r.put("i", i);
                r.put("sym", s);
                r.put("alert", alertVal);
                r.put("ok", s.isEmpty() || fresh);
                if (q != null) {
                    r.put("price", q.optDouble("price", 0));
                    r.put("name", q.optString("name", ""));
                    r.put("src", q.optString("src", ""));
                }
            } catch (Exception e) {
                try { r.put("i", i); r.put("ok", false); } catch (JSONException ignored) { }
            }
            emit("slot", r.toString());
        });
    }

    /** Save one My Stocks entry (empty symbol clears it), then fetch its price and report back. */
    @JavascriptInterface
    public void saveHolding(int i, String sym, String buy, String qty, String target, String acct) {
        String s = sym == null ? "" : sym.trim().toUpperCase();
        double b = num(buy), q = num(qty), t = num(target);
        Store store = Store.get(ctx());
        store.setHolding(i, s, b, q, t, acct);
        store.resetTargetState(i);
        bg.execute(() -> {
            JSONObject r = new JSONObject();
            try {
                Checker.run(ctx(), true);
                JSONObject qt = Store.get(ctx()).quotes().optJSONObject(s);
                boolean fresh = qt != null && System.currentTimeMillis() - qt.optLong("t", 0) < 60_000L;
                r.put("i", i);
                r.put("sym", s);
                r.put("target", t);
                r.put("ok", s.isEmpty() || fresh);
                if (qt != null) r.put("price", qt.optDouble("price", 0));
            } catch (Exception e) {
                try { r.put("i", i); r.put("sym", s); r.put("ok", false); } catch (JSONException ignored) { }
            }
            emit("holding", r.toString());
        });
    }

    private static double num(String v) {
        try { double d = Double.parseDouble(v == null ? "0" : v.trim()); return d > 0 ? d : 0; }
        catch (Exception e) { return 0; }
    }

    @JavascriptInterface
    public void resume(String sym) {
        if (sym != null) Store.get(ctx()).resetAlertState(sym);
    }

    @JavascriptInterface
    public void saveSettings(String json) {
        try {
            JSONObject changes = new JSONObject(json);
            Store store = Store.get(ctx());
            store.mergeSettings(changes);
            if (changes.has("balances") || changes.has("accounts")) FundLog.record(ctx());
            if (changes.has("monitoring")) {
                if (store.monitoring()) PriceService.start(act);
                else PriceService.stop(act);
            } else {
                PriceService.kick();
            }
        } catch (JSONException ignored) { }
    }

    @JavascriptInterface
    public void refresh() {
        bg.execute(() -> {
            JSONObject r = new JSONObject();
            try {
                Checker.Result res = Checker.run(ctx(), true);
                r.put("asked", res.asked);
                r.put("got", res.got);
                r.put("err", res.error);
            } catch (Exception e) {
                try { r.put("err", String.valueOf(e.getMessage())); } catch (JSONException ignored) { }
            }
            emit("refreshed", r.toString());
            if (Store.get(ctx()).monitoring() && PriceService.running == null) {
                act.runOnUiThread(() -> PriceService.start(act));
            }
        });
    }

    @JavascriptInterface
    public void setHoldingFno(int i, boolean fno) {
        Store.get(ctx()).setHoldingFno(i, fno);
        Widgets.updateAll(ctx());
    }

    @JavascriptInterface
    public void setSlotSector(int i, String sector) {
        Store.get(ctx()).setSlotSector(i, sector);
    }

    // ---------- backup & restore ----------
    volatile JSONObject pendingRestore;

    /** Opens the phone's "Save to" screen (Downloads, Google Drive...). Result: "backup" event. */
    @JavascriptInterface
    public void backupSave() {
        act.runOnUiThread(act::pickBackupDestination);
    }

    /** Shares the backup file to Google Drive, WhatsApp, email... */
    @JavascriptInterface
    public void backupShare() {
        act.runOnUiThread(act::shareBackup);
    }

    /** Opens the phone's file picker to choose a backup. Result: "restorePreview" event. */
    @JavascriptInterface
    public void backupRestore() {
        act.runOnUiThread(act::pickBackupFile);
    }

    /** Restores the backup that was just previewed. Result: "restored" event. */
    @JavascriptInterface
    public void backupApply(String token) {
        JSONObject o = pendingRestore;
        pendingRestore = null;
        if (o == null) return;
        bg.execute(() -> {
            JSONObject r = new JSONObject();
            try {
                JSONObject pv = Backup.preview(o, "");
                Backup.apply(ctx(), o);
                Lock.unlocked = true;                // already inside the app: don't lock straight after restoring
                r.put("alerts", pv.optInt("alerts"));
                r.put("stocks", pv.optInt("stocks"));
                emit("restored", r.toString());
                act.runOnUiThread(() -> { if (Store.get(ctx()).monitoring()) PriceService.start(act); });
                Checker.run(ctx(), false);           // load prices for the restored stocks
            } catch (Exception e) {
                emit("backup", "{\"ok\":false,\"err\":" + JSONObject.quote("Restore failed: " + e.getMessage()) + "}");
            }
        });
    }

    /** Re-reads the Google Sheet now; the result arrives as the "sheet" event. */
    @JavascriptInterface
    public void syncSheet() {
        bg.execute(() -> Sheets.sync(ctx()));
    }

    /** Adds a sold trade to the sheet. Result: "realisedAdded" event, then a fresh "sheet" event. */
    @JavascriptInterface
    public void addRealised(String json) {
        bg.execute(() -> {
            JSONObject r;
            try { r = Sheets.append(ctx(), new JSONObject(json)); }
            catch (Exception e) {
                r = new JSONObject();
                try { r.put("ok", false); r.put("err", String.valueOf(e.getMessage())); } catch (Exception ignored) { }
            }
            emit("realisedAdded", r.toString());
            if (r.optBoolean("ok")) Sheets.sync(ctx());
        });
    }

    /** Saves and tests the Apps Script link. Result: "sheetWrite" event. */
    @JavascriptInterface
    public void setSheetWrite(String url) {
        bg.execute(() -> {
            String u = url == null ? "" : url.trim();
            JSONObject r = u.isEmpty() ? new JSONObject() : Sheets.testWrite(ctx(), u);
            try {
                if (u.isEmpty() || r.optBoolean("ok")) {
                    Store.get(ctx()).mergeSettings(new JSONObject().put("sheetWrite", u));
                    if (u.isEmpty()) r.put("ok", true).put("off", true);
                }
            } catch (Exception ignored) { }
            emit("sheetWrite", r.toString());
        });
    }

    @JavascriptInterface
    public void copyText(String text) {
        act.runOnUiThread(() -> {
            try {
                android.content.ClipboardManager cm = (android.content.ClipboardManager) act.getSystemService(android.content.Context.CLIPBOARD_SERVICE);
                cm.setPrimaryClip(android.content.ClipData.newPlainText("Wealthora helper", text));
            } catch (Exception ignored) { }
        });
    }

    // ---------- news ----------
    /** Fetches news now (only when the person taps refresh). Result: "news" event. */
    @JavascriptInterface
    public void newsRefresh() {
        new Thread(() -> {
            boolean ok = NewsJob.fetch(ctx());
            emit("news", ok ? "ok" : "err");
        }, "news-now").start();
    }

    /** Fetches GIFT Nifty, only when the person taps refresh. Result: "gift" event ("ok" or an error). */
    @JavascriptInterface
    public void giftRefresh() {
        new Thread(() -> {
            try {
                Store.get(ctx()).saveGift(PriceFetcher.giftNifty());
                emit("gift", "ok");
            } catch (Exception e) {
                emit("gift", "Could not get GIFT Nifty right now. Try again in a moment.");
            }
        }, "gift").start();
    }

    /** Fetches the global indices, only when the person taps refresh. Result: "global" event. */
    @JavascriptInterface
    public void globalRefresh() {
        new Thread(() -> {
            try {
                try { Store.get(ctx()).saveGift(PriceFetcher.giftNifty()); } catch (Exception ignored) { }
                Store.get(ctx()).saveGlobal(PriceFetcher.globalIndices());
                emit("global", "ok");
            } catch (Exception e) {
                emit("global", "Could not get the global indices right now. Try again in a moment.");
            }
        }, "global").start();
    }

    /** Marks one story read ("all" = every story). */
    @JavascriptInterface
    public void newsRead(String id) {
        try {
            Store st = Store.get(ctx());
            JSONObject n = st.news();
            JSONArray items = n.optJSONArray("items");
            if (items == null) return;
            for (int i = 0; i < items.length(); i++) {
                JSONObject it = items.optJSONObject(i);
                if (it != null && ("all".equals(id) || id.equals(it.optString("id")))) it.put("read", true);
            }
            st.saveNews(n);
        } catch (Exception ignored) { }
    }

    /** Opens a news story in the phone's browser (web links only). */
    @JavascriptInterface
    public void openLink(String url) {
        if (url == null || !(url.startsWith("https://") || url.startsWith("http://"))) return;
        act.runOnUiThread(() -> {
            try { act.startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))); } catch (Exception ignored) { }
        });
    }

    // ---------- app lock ----------
    /** Unlock the app: method "fp", "pin" or "auto". Result: "auth" event with an empty token. */
    @JavascriptInterface
    public void unlock(String method) {
        act.runOnUiThread(() -> act.askUnlock(method == null ? "auto" : method, "", false));
    }

    /** Confirms it's the owner before a lock setting changes (or for Test unlock). Result: "auth" event with this token. */
    @JavascriptInterface
    public void confirmOwner(String token) {
        act.runOnUiThread(() -> act.askUnlock("auto", token == null || token.isEmpty() ? "check" : token, true));
    }

    /** Private tabs: true after the owner verified (stays until the app is removed from recent apps), false to lock now. */
    @JavascriptInterface
    public void privOpen(boolean open) { Lock.privOpen = open; }

    /** Opens the phone's security settings (fingerprint, screen lock). */
    @JavascriptInterface
    public void openSecuritySettings() {
        act.runOnUiThread(() -> {
            try { act.startActivity(new Intent(Settings.ACTION_SECURITY_SETTINGS)); }
            catch (Exception e) { try { act.startActivity(new Intent(Settings.ACTION_SETTINGS)); } catch (Exception ignored) { } }
        });
    }

    @JavascriptInterface
    public void testNotification() { Notifier.test(ctx()); }

    @JavascriptInterface
    public void clearHistory() { Store.get(ctx()).clearHistory(); }

    @JavascriptInterface
    public boolean notificationsAllowed() {
        if (Build.VERSION.SDK_INT >= 33) {
            return act.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    @JavascriptInterface
    public void askNotificationPermission() {
        act.runOnUiThread(() -> {
            if (Build.VERSION.SDK_INT >= 33) {
                act.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
            }
            if (!notificationsAllowed() || Build.VERSION.SDK_INT < 33) {
                Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
                i.putExtra(Settings.EXTRA_APP_PACKAGE, act.getPackageName());
                try { act.startActivity(i); } catch (Exception ignored) { }
            }
        });
    }

    @JavascriptInterface
    public boolean batteryUnrestricted() {
        PowerManager pm = (PowerManager) act.getSystemService(Context.POWER_SERVICE);
        return pm != null && pm.isIgnoringBatteryOptimizations(act.getPackageName());
    }

    @JavascriptInterface
    public void openBatterySettings() {
        act.runOnUiThread(() -> {
            try {
                act.startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception e) {
                try {
                    Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                    i.setData(Uri.parse("package:" + act.getPackageName()));
                    act.startActivity(i);
                } catch (Exception ignored) { }
            }
        });
    }

    /** Opens the settings page of the background-service notification so it can be switched off. */
    @JavascriptInterface
    public void hideServiceNotification() {
        act.runOnUiThread(() -> {
            Intent i = new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS);
            i.putExtra(Settings.EXTRA_APP_PACKAGE, act.getPackageName());
            i.putExtra(Settings.EXTRA_CHANNEL_ID, Notifier.CH_MONITOR);
            try { act.startActivity(i); } catch (Exception e) { openChannelSettings(); }
        });
    }

    @JavascriptInterface
    public void openChannelSettings() {
        act.runOnUiThread(() -> {
            Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            i.putExtra(Settings.EXTRA_APP_PACKAGE, act.getPackageName());
            try { act.startActivity(i); } catch (Exception ignored) { }
        });
    }
}
