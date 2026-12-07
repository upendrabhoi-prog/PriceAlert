package com.pricealert.app;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.BroadcastReceiver;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Set;

/** Foreground service that checks prices on a timer while monitoring is switched on. */
public class PriceService extends Service {
    public static final String ACTION_STOP = "com.pricealert.app.STOP";
    public static volatile PriceService running;

    private HandlerThread thread;
    private Handler handler;
    private PowerManager.WakeLock wakeLock;
    private final Runnable tick = this::tick;
    private PowerManager pm;
    /** Last time every stock was checked. */
    private long lastFull = 0;
    /** While the phone is locked, stocks far from any alert / target are checked this often. */
    private static final long SLOW_MS = 5 * 60_000L;
    /** While the app is closed, stocks close to an alert / target are checked at most this often. */
    private static final long CLOSE_MS = 60_000L;
    /** Screen on: check everything now so the screen is fresh. Screen off: switch to the slow pace. */
    private final BroadcastReceiver screenOn = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) { }   // v4.7: pace follows the app being open, not the screen
    };

    public static void start(Context c) {
        Intent i = new Intent(c, PriceService.class);
        try { c.startForegroundService(i); } catch (Exception ignored) { }
    }

    public static void stop(Context c) {
        PriceService s = running;
        if (s != null) s.stopSelf();
        else c.stopService(new Intent(c, PriceService.class));
    }

    /** Re-check now (for example after settings changed). */
    public static void kick() {
        PriceService s = running;
        if (s != null && s.handler != null) {
            // Keep the phone awake long enough for the check to start (alarm / screen wake-ups).
            if (s.wakeLock != null) s.wakeLock.acquire(90_000L);
            s.handler.removeCallbacks(s.tick);
            s.handler.post(s.tick);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        Notifier.ensureChannels(this);
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(Notifier.MONITOR_ID, Notifier.monitor(this, "Starting…"),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(Notifier.MONITOR_ID, Notifier.monitor(this, "Starting…"));
        }
        thread = new HandlerThread("price-check");
        thread.start();
        handler = new Handler(thread.getLooper());
        pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Wealthora:check");
        wakeLock.setReferenceCounted(false);
        running = this;
        try { IntentFilter sf = new IntentFilter(Intent.ACTION_SCREEN_ON);
            sf.addAction(Intent.ACTION_SCREEN_OFF);
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenOn, sf, Context.RECEIVER_NOT_EXPORTED);
            else registerReceiver(screenOn, sf); } catch (Exception ignored) { }
        WatchJob.schedule(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!Store.get(this).monitoring()) {
            stopSelf();
            return START_NOT_STICKY;
        }
        handler.removeCallbacks(tick);
        handler.post(tick);
        return START_STICKY;
    }

    private static String time(long ms) {
        ZonedDateTime z = Instant.ofEpochMilli(ms).atZone(Market.IST);
        return z.format(DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH));
    }

    private static String day(long ms) {
        ZonedDateTime z = Instant.ofEpochMilli(ms).atZone(Market.IST);
        return z.format(DateTimeFormatter.ofPattern("EEE h:mm a", Locale.ENGLISH));
    }

    private void tick() {
        Store store = Store.get(this);
        if (!store.monitoring()) {
            stopSelf();
            return;
        }
        long now = System.currentTimeMillis();
        boolean marketOnly = store.settings().optBoolean("marketOnly", true);
        long pollMs = store.pollMs();
        try { Sheets.maybeSync(this); } catch (Exception ignored) { }

        if (!marketOnly || Market.isOpen(now)) {
            // v4.7: full speed only while Wealthora itself is on screen (not just any app).
            boolean screen = MainActivity.visible;
            boolean full = screen || now - lastFull >= SLOW_MS - 5_000L;
            Set<String> close = full ? null : Checker.closeSymbols(store);
            if (full || !close.isEmpty()) {
                // Keep the phone awake only for the check itself.
                wakeLock.acquire(90_000L);
                try {
                    Checker.run(this, true, close);
                    if (full) lastFull = System.currentTimeMillis();
                } catch (Exception ignored) {
                } finally {
                    if (wakeLock.isHeld()) wakeLock.release();
                }
            }
            long spent = System.currentTimeMillis() - now;
            long next = Math.max(3_000L, pollMs - spent);
            if (!MainActivity.visible) {
                if (Checker.closeSymbols(store).isEmpty()) {
                    // Nothing close to an alert / target: next look at the 5-minute check.
                    next = Math.max(next, lastFull + SLOW_MS - System.currentTimeMillis());
                } else {
                    // A stock is close: your speed, but at most once a minute while the app is closed.
                    next = Math.max(next, CLOSE_MS - spent);
                }
                // An exact alarm wakes the phone for the next check; it sleeps in between.
                scheduleExact(System.currentTimeMillis() + next);
            }
            handler.postDelayed(tick, next);
        } else {
            if (wakeLock.isHeld()) wakeLock.release();
            long open = Market.nextOpen(now);
            scheduleWake(open);
            handler.postDelayed(tick, Math.min(15 * 60_000L, Math.max(60_000L, open - now)));
        }
    }

    /** Wakes the phone at exactly this time (falls back to an inexact wake-up if not allowed). */
    private void scheduleExact(long at) {
        AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
        Intent i = new Intent(this, ActionReceiver.class);
        i.setAction(ActionReceiver.ACTION_KICK);
        PendingIntent pi = PendingIntent.getBroadcast(this, 7, i,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        try {
            if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
                return;
            }
        } catch (Exception ignored) { }
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
    }

    private void scheduleWake(long at) {
        AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
        Intent i = new Intent(this, ActionReceiver.class);
        i.setAction(ActionReceiver.ACTION_KICK);
        PendingIntent pi = PendingIntent.getBroadcast(this, 7, i,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
    }

    /** Swiped away from recent apps: the app lock asks again next time. */
    @Override
    public void onTaskRemoved(Intent rootIntent) {
        Lock.onTaskGone();
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        running = null;
        try { unregisterReceiver(screenOn); } catch (Exception ignored) { }
        if (handler != null) handler.removeCallbacksAndMessages(null);
        if (thread != null) thread.quitSafely();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
