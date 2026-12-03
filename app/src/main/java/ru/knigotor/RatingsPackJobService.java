package ru.knigotor;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

public final class RatingsPackJobService extends JobService {
    static final int PERIODIC = 0x4F4C5041;
    static final int FIRST = 0x4F4C5042;
    static final int MANUAL = 0x4F4C5043;
    private static final long INTERVAL = TimeUnit.DAYS.toMillis(1);
    private static final String PREFS = "ratings-pack-sync";
    private static final String ENABLED = "automatic-wifi";
    private static final String LAST_OK = "last-success";
    private static final String MANUAL_RESULT = "manual-result";

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    // Start and stop parameters can be different parcels for the same JobScheduler job.
    private final Map<Integer, Running> active = new HashMap<>();

    private static final class Running {
        final RatingsUpdateNotification notification;
        Future<?> future;
        Running(Context context, int jobId) {
            notification = new RatingsUpdateNotification(context, jobId);
        }
        void cancel() {
            future.cancel(true);
            notification.close();
        }
    }

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences(PREFS, MODE_PRIVATE);
    }

    static boolean enabled(Context context) {
        return preferences(context).getBoolean(ENABLED, true);
    }

    static void setEnabled(Context context, boolean active) {
        preferences(context).edit().putBoolean(ENABLED, active).apply();
        schedule(context);
    }

    static void schedule(Context context) {
        JobScheduler jobs = context.getSystemService(JobScheduler.class);
        if (jobs == null) return;
        if (!enabled(context)) {
            jobs.cancel(PERIODIC);
            jobs.cancel(FIRST);
            return;
        }
        if (jobs.getPendingJob(PERIODIC) == null) jobs.schedule(spec(context, PERIODIC));
        if (!fresh(context) && jobs.getPendingJob(FIRST) == null) {
            jobs.schedule(spec(context, FIRST));
        }
    }

    static boolean requestNow(Context context) {
        JobScheduler jobs = context.getSystemService(JobScheduler.class);
        if (jobs == null) return false;
        if (jobs.getPendingJob(MANUAL) != null) return true;
        if (jobs.schedule(spec(context, MANUAL)) != JobScheduler.RESULT_SUCCESS) return false;
        preferences(context).edit().remove(MANUAL_RESULT).apply();
        return true;
    }

    static int manualStatus(Context context) {
        JobScheduler jobs = context.getSystemService(JobScheduler.class);
        if (jobs != null && jobs.getPendingJob(MANUAL) != null) return R.string.ol_manual_queued;
        switch (preferences(context).getInt(MANUAL_RESULT, 0)) {
            case 1: return R.string.ol_manual_done;
            case 2: return R.string.ol_download_failed;
            case 3: return R.string.qa_rating_match_incomplete;
            default: return 0;
        }
    }

    static void markChecked(Context context) {
        preferences(context).edit().putLong(LAST_OK, System.currentTimeMillis()).apply();
    }

    private static boolean fresh(Context context) {
        long age = System.currentTimeMillis() - preferences(context).getLong(LAST_OK, 0);
        return age >= 0 && age < INTERVAL / 2;
    }

    static JobInfo spec(Context context, int id) {
        JobInfo.Builder job = new JobInfo.Builder(id,
                new ComponentName(context, RatingsPackJobService.class)).setPersisted(true);
        if (id == MANUAL) {
            job.setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY);
        } else if (Build.VERSION.SDK_INT >= 28) {
            job.setRequiredNetwork(new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED).build());
        } else {
            job.setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED);
        }
        if (id == PERIODIC) job.setPeriodic(INTERVAL);
        else job.setBackoffCriteria(TimeUnit.MINUTES.toMillis(30), JobInfo.BACKOFF_POLICY_EXPONENTIAL);
        return job.build();
    }

    @Override public boolean onStartJob(JobParameters parameters) {
        final int jobId = parameters.getJobId();
        final boolean manual = jobId == MANUAL;
        if (!manual && (!enabled(this) || fresh(this))) return false;
        ConnectivityManager manager = getSystemService(ConnectivityManager.class);
        Network network = manager == null ? null : manager.getActiveNetwork();
        if (network == null || (!manual && !safeWifi(manager.getNetworkCapabilities(network)))) {
            if (manual) preferences(this).edit().putInt(MANUAL_RESULT, 2).apply();
            return false;
        }
        BooleanSupplier allowed = () -> !Thread.currentThread().isInterrupted()
                && network.equals(manager.getActiveNetwork())
                && (manual || (enabled(this) && safeWifi(manager.getNetworkCapabilities(network))));
        Running run = new Running(this, jobId);
        Running previous = active.put(jobId, run);
        if (previous != null) previous.cancel();
        run.future = worker.submit(() -> {
            boolean retry = false, completed = false;
            int result = 0;
            try {
                if (!manual && fresh(this)) return;
                if (manual) run.notification.checking();
                RatingsPackDownload.update(this, network::openConnection, allowed,
                        run.notification::downloading, run.notification::importing,
                        () -> { if (manual) run.notification.waiting(); },
                        run.notification::matching);
                completed = allowed.getAsBoolean();
                result = completed ? 1 : 0;
            } catch (IOException | RuntimeException error) {
                retry = allowed.getAsBoolean();
                result = error instanceof RatingsPackDownload.ProjectionIncompleteException ? 3 : 2;
                Log.w("RatingsPackJobService", "No ratings check completed");
            } finally {
                run.notification.close();
                final boolean reschedule = retry && jobId == FIRST;
                final boolean succeeded = completed;
                final int outcome = result;
                main.post(() -> {
                    if (!active.remove(jobId, run)) return;
                    if (succeeded && allowed.getAsBoolean()) markChecked(this);
                    if (manual && outcome != 0) preferences(this).edit().putInt(MANUAL_RESULT, outcome).apply();
                    jobFinished(parameters, reschedule);
                });
            }
        });
        return true;
    }

    static boolean safeWifi(NetworkCapabilities capabilities) {
        return capabilities != null
                && capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
    }

    @Override public boolean onStopJob(JobParameters parameters) {
        Running work = active.remove(parameters.getJobId());
        if (work != null) work.cancel();
        return work != null && (parameters.getJobId() == MANUAL
                || (enabled(this) && parameters.getJobId() == FIRST));
    }

    @Override public void onDestroy() {
        for (Running work : active.values()) work.cancel();
        active.clear();
        worker.shutdownNow();
        super.onDestroy();
    }
}
