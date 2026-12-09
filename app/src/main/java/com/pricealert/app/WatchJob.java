package com.pricealert.app;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;

/**
 * Safety net run by Android about every 15 minutes, even if the phone has stopped the
 * monitoring service: restarts it when allowed, and otherwise checks prices and sends
 * any due alerts itself.
 */
public class WatchJob extends JobService {
    private static final int JOB_ID = 4242;

    public static void schedule(Context c) {
        try {
            JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null) return;
            // v4.8: every 15 minutes during market hours only; otherwise one wake-up at the next open.
            long now = System.currentTimeMillis();
            boolean open = Market.isOpen(now);
            JobInfo pending = js.getPendingJob(JOB_ID);
            if (pending != null && pending.isPeriodic() == open) return;
            JobInfo.Builder b = new JobInfo.Builder(JOB_ID, new ComponentName(c, WatchJob.class))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true);
            if (open) b.setPeriodic(15 * 60_000L);
            else b.setMinimumLatency(Math.max(60_000L, Market.nextOpen(now) - now));
            js.schedule(b.build());
        } catch (Exception ignored) { }
    }

    @Override
    public boolean onStartJob(JobParameters params) {
        Context c = getApplicationContext();
        Store store = Store.get(c);
        if (store.monitoring() && PriceService.running == null) PriceService.start(c);
        new Thread(() -> {
            try {
                try { Sheets.maybeSync(c); } catch (Exception ignored) { }
                try { Backup.maybeRemind(c); } catch (Exception ignored) { }
                long now = System.currentTimeMillis();
                boolean marketOnly = store.settings().optBoolean("marketOnly", true);
                boolean stale = now - store.lastFetch().optLong("t", 0) > 5 * 60_000L;
                // Only a safety net: checks here only if the main checker has stopped.
                if (store.monitoring() && PriceService.running == null && stale
                        && (!marketOnly || Market.isOpen(now))) {
                    Checker.run(c, true);
                }
            } catch (Exception ignored) {
            } finally {
                jobFinished(params, false);
                schedule(c);                        // switch between market-hours and overnight timing
            }
        }, "watch-job").start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return true;
    }
}
